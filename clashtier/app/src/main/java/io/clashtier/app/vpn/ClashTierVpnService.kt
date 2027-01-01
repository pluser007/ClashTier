package io.clashtier.app.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import io.clashtier.app.BuildConfig
import io.clashtier.app.MainActivity
import io.clashtier.app.config.ProfileComposer
import io.clashtier.app.core.MihomoCore
import io.clashtier.app.core.ZeroTierEngine
import io.clashtier.app.core.ZeroTierEventSink
import io.clashtier.app.core.ZtNetconf
import io.clashtier.app.core.ZtNetworkState
import io.clashtier.app.data.AppState
import io.clashtier.app.data.SettingsStore
import io.clashtier.app.data.ProfileUpdater
import io.clashtier.app.data.ZtNetworkConfig
import io.clashtier.app.util.AppLog
import io.clashtier.app.routing.ZeroTierCidrSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 全应用唯一的 VpnService —— 这是"单 VPN 同时承载 Clash 与 ZeroTier"的关键：
 *
 *   1. TUN 设备由本服务建立，流量进入 mihomo（libclash.so）按规则分流；
 *   2. ZeroTier 以 libzt 用户态协议栈运行（libztbridge.so），对外暴露一个只监听 127.0.0.1 的 SOCKS5 桥；
 *   3. mihomo 配置里注入一个指向该 SOCKS5 桥的 socks5 出站 + 由 PriorityResolver 生成的 IP 规则；
 *   4. 分应用代理：未选择应用时 `addDisallowedApplication(packageName)` 仅排除本 App（mihomo 上游连接、
 *      libzt 去往 PLANET/对端的 UDP 9993、SOCKS5 桥监听的 loopback 全部走物理网络，不会回环）；
 *      选择了应用时改用 `addAllowedApplication` 仅允许所选应用进入 VPN，其余应用直连；
 *   5. ZT 网络地址变化（controller 重新分配/新网络授权）时，重新合成配置并热重载 mihomo（TUN 不断）。
 */
class ClashTierVpnService : VpnService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var zt: ZeroTierEngine? = null
    private var systemDns: List<String> = emptyList()
    private var socksPort: Int = 0
    private var sessionJob: Job? = null
    private var tunStarted = false
    private var signature: String = ""
    private var currentState: AppState? = null

    /** 本次会话实际使用的 ZeroTier 后端（启动时锁定；连接中切换开关需重连才生效，避免两个节点抢同一身份） */
    private var activeZtMihomo = false

    /** 唤醒信号：libzt 事件 / 配置变更 / 兜底心跳 都投递到这里，refreshLoop 消费后做一次全量对比 */
    private val refreshSignal = Channel<Unit>(Channel.CONFLATED)

    /** 订阅定时更新循环：连接期间每 20s 检查一次是否有到期配置需要拉取 */
    private var autoUpdateJob: Job? = null
    private var prefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null

    override fun onCreate() {
        super.onCreate()
        AppLog.attach(applicationContext)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action ?: ACTION_START) {
            ACTION_STOP -> {
                scope.launch { requestStop() }
                return START_NOT_STICKY
            }
            else -> {
                if (isRunning || sessionJob?.isActive == true) return START_NOT_STICKY
                startForeground(NOTIFICATION_ID, buildNotification("正在启动…"))
                sessionJob = scope.launch { runVpn() }
            }
        }
        // 不返回 START_STICKY：启动失败/停止后系统不要反复拉起服务（否则会在无界面时反复尝试连接）
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        scope.launch { requestStop() }
        super.onRevoke()
    }

    override fun onDestroy() {
        // 正常路径下 teardown() 已在 runVpn 的 finally 中完成；这里只做兜底清理
        isRunning = false
        scope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- session

    private suspend fun requestStop() {
        sessionJob?.cancel()
        sessionJob?.join()
        stopSelf()
    }

    private suspend fun runVpn() {
        installEventSources()
        try {
            startSession()
            startAutoUpdateLoop()
            refreshLoop()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            AppLog.e(TAG, "VPN session failed", t)
            val msg = describeThrowable(t)
            update { it.copy(running = false, phase = "启动失败", error = msg) }
            showNotification("启动失败: $msg")
        } finally {
            autoUpdateJob?.cancel()
            autoUpdateJob = null
            withContext(NonCancellable) { teardown() }
            uninstallEventSources()
            stopSelf()
        }
    }

    /**
     * 订阅自动更新：按 AppState.autoUpdateMinutes 检查所有带订阅地址的配置，到期则拉取；
     * 写入 SharedPreferences 后 installEventSources 的监听会立刻唤醒 refreshLoop，
     * 若当前配置内容变化即热重载 mihomo（不中断连接）。
     */
    private fun startAutoUpdateLoop() {
        if (autoUpdateJob?.isActive == true) return
        autoUpdateJob = scope.launch {
            while (isActive) {
                runCatching { ProfileUpdater.tick(applicationContext) }
                    .onFailure { AppLog.w(TAG, "auto update tick failed", it) }
                // 1.0.5：云同步自动检查（未开启自动同步或未到间隔时直接跳过）
                runCatching { io.clashtier.app.data.SettingsSync.tick(applicationContext) }
                    .onFailure { AppLog.w(TAG, "auto sync tick failed", it) }
                delay(AUTO_UPDATE_CHECK_MS)
            }
        }
    }

    /** 事件驱动：不再 1.5s 轮询。libzt 事件回调与 SharedPreferences 变更都变成 refreshSignal 的一次写入 */
    private fun installEventSources() {
        ZeroTierEventSink.handler = { refreshSignal.trySend(Unit) }
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == SettingsStore.KEY_STATE) refreshSignal.trySend(Unit)
        }
        getSharedPreferences(SettingsStore.PREFS, MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(listener)
        prefsListener = listener
    }

    private fun uninstallEventSources() {
        ZeroTierEventSink.handler = null
        prefsListener?.let {
            runCatching {
                getSharedPreferences(SettingsStore.PREFS, MODE_PRIVATE)
                    .unregisterOnSharedPreferenceChangeListener(it)
            }
        }
        prefsListener = null
    }

    /** 把异常及其 cause 链拼成一行，避免只看到外层 NoClassDefFoundError 而丢失真正原因 */
    private fun describeThrowable(t: Throwable): String {
        val parts = ArrayList<String>()
        var cur: Throwable? = t
        while (cur != null && parts.size < 6) {
            val m = cur.message?.takeIf { it.isNotBlank() }
            parts.add(if (m != null) "${cur.javaClass.simpleName}: $m" else cur.javaClass.simpleName)
            val next = cur.cause
            if (next === cur) break
            cur = next
        }
        return parts.joinToString(" <- ")
    }

    private suspend fun startSession() {
        val store = SettingsStore(this)
        val state = store.load()
        currentState = state
        activeZtMihomo = state.ztMihomo
        val enabled = state.ztNetworks.filter { it.enabled }
        if (state.profileYaml.isBlank()) throw IllegalStateException("Clash 配置为空，请先粘贴或导入订阅")

        val base = java.io.File(filesDir, "clashtier").apply { mkdirs() }
        val ztHome = java.io.File(base, "zt").apply { mkdirs() }
        val clashHome = java.io.File(base, "clash").apply { mkdirs() }
        systemDns = readSystemDns()
        socksPort = 0
        tunStarted = false
        signature = ""

        // ---- 1/2. ZeroTier：未启用任何网络时直接跳过（只用 Clash）；否则默认 libzt 节点，实验开关开启时由 mihomo 内置 zerotier 出站拨号 ----
        var nodeLabel: String
        if (enabled.isEmpty()) {
            nodeLabel = ""
            update {
                it.copy(
                    running = false, phase = "启动 Clash（未配置 ZeroTier 网络）…", error = null,
                    nodeId = "", online = false, ztSocksPort = 0, ztNetworks = emptyList(),
                )
            }
            AppLog.i(TAG, "clash-only mode: no enabled ZeroTier networks")
        } else if (state.ztMihomo) {
            if (state.useCustomPlanet && !store.planetFile().isFile) {
                throw IllegalStateException("已启用自定义 PLANET 但 planet 文件不存在，请重新导入")
            }
            prepareZtMihomoDirs(state, enabled)
            nodeLabel = readMihomoNodeId(state, enabled)
            update { it.copy(running = false, phase = "ZeroTier 出站由 mihomo 接管（实验）…", error = null) }
            showNotification("正在启动 ZeroTier（mihomo 出站）…")
            AppLog.i(TAG, "zt backend=mihomo node=$nodeLabel networks=${enabled.map { it.hexId }}")
        } else {
            // 自定义 PLANET 只在 libzt 后端使用
            val planet: ByteArray?
            if (state.useCustomPlanet) {
                val f = store.planetFile()
                if (!f.isFile) throw IllegalStateException("已启用自定义 PLANET 但 planet 文件不存在，请重新导入")
                planet = f.readBytes()
            } else {
                // 清理上一次自定义 PLANET 留下的 roots 缓存，否则 libzt 会继续使用旧 world
                java.io.File(ztHome, "roots").delete()
                planet = null
            }
            update { it.copy(running = false, phase = "启动 ZeroTier 节点…", error = null) }
            showNotification("正在启动 ZeroTier 节点…")
            val engine = ZeroTierEngine()
            zt = engine
            engine.setAllowIpv6(state.ztIpv6)
            val rc = engine.start(ztHome.absolutePath, planet)
            if (rc != 0) throw IllegalStateException("ZeroTier 节点启动失败 (rc=$rc) ${engine.lastErrorValue}")
            engine.setDns(mergedZtDns(state))
            socksPort = engine.startSocks()
            if (socksPort <= 0) throw IllegalStateException("ZeroTier SOCKS5 桥启动失败 (port=$socksPort)")
            for (net in enabled) {
                val r = engine.join(net.networkId)
                if (r != 0) AppLog.w(TAG, "join ${net.hexId} rc=$r")
            }
            for (m in state.moons) {
                val r = engine.orbit(m.worldId, m.seed)
                if (r != 0) AppLog.w(TAG, "orbit ${java.lang.Long.toHexString(m.worldId)} rc=$r")
            }
            nodeLabel = engine.nodeId
            AppLog.i(TAG, "libzt started, node=${engine.nodeId} socks=$socksPort")
        }

        // ---- 3. mihomo 内核 ----
        // GEOIP/GEOSITE 规则依赖本地 geoip.metadb / geosite.dat；缺失时 mihomo 会去 GitHub 下载并超时失败，
        // 因此随 APK 内置（gzip 压缩）并在首次启动时释放到 clash home。
        update { it.copy(phase = "准备地理数据库…") }
        ensureGeoAssets(clashHome)
        update { it.copy(phase = "初始化 mihomo 内核…") }
        if (!MihomoCore.init(clashHome.absolutePath, BuildConfig.VERSION_NAME, Build.VERSION.SDK_INT, systemDns)) {
            throw IllegalStateException("mihomo 初始化失败: ${MihomoCore.lastError}")
        }

        // 等待 controller 下发地址（最多 8 秒，事件驱动：libzt 的 NETWORK_READY 等事件会唤醒信号）
        // mihomo 后端是懒启动 + 从磁盘缓存读地址，这里不等待（首次接入由后续心跳识别）
        val deadline = SystemClock.elapsedRealtime() + ZT_WAIT_MS
        if (enabled.isNotEmpty() && !state.ztMihomo) {
            while (SystemClock.elapsedRealtime() < deadline) {
                if (snapshot(enabled, state).any { it.second.addresses.isNotEmpty() }) break
                withTimeoutOrNull(250) { refreshSignal.receive() }
            }
        }

        // ---- 4. 合成配置并装载（此时还没有 TUN，纯规则就绪）----
        var snap = snapshot(enabled, state)
        var resp = compose(state, snap)
        if (!MihomoCore.loadConfig(state.profileYaml, resp.specJson)) {
            throw IllegalStateException("装载 mihomo 配置失败: ${MihomoCore.lastError}")
        }
        signature = stateSignature(state, snap)
        publishPlan(resp, snap, phase = "建立 TUN 设备…")

        // ---- 5. 唯一的 VpnService：建立 TUN 并把 fd 交给 mihomo ----
        val fd = establishTun(state)
        if (fd < 0) throw IllegalStateException("VpnService.Builder.establish() 返回空（未授权或已有其它 VPN 在运行）")
        val stack = state.tunStack
        val gateway = if (state.clashIpv6) "$TUN_ADDRESS/$TUN_PREFIX,$TUN_ADDRESS6/$TUN_PREFIX6" else "$TUN_ADDRESS/$TUN_PREFIX"
        val dns = if (state.clashIpv6) "$TUN_DNS,$TUN_DNS6" else TUN_DNS
        if (!MihomoCore.startTun(fd, stack, gateway, TUN_GATEWAY, dns)) {
            runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
            throw IllegalStateException("启动 TUN 失败: ${MihomoCore.lastError}")
        }
        tunStarted = true
        isRunning = true
        publishPlan(resp, snap, phase = "已连接")
        showNotification(
            if (nodeLabel.isBlank()) "已连接 · Clash · ${resp.plan.rules.size} 条注入规则"
            else "已连接 · node ${nodeLabel.take(10)}… · ${resp.plan.rules.size} 条注入规则"
        )
        AppLog.i(TAG, "VPN established: stack=$stack socks=$socksPort rules=${resp.plan.rules.size} ztBackend=${if (enabled.isEmpty()) "none" else if (state.ztMihomo) "mihomo" else "libzt"}")
    }

    /**
     * 常驻等待：事件驱动（libzt 节点/网络事件、SharedPreferences 配置变更），
     * 仅在完全没有任何事件时每 HEARTBEAT_MS 做一次兜底刷新（防止事件丢失导致状态不更新）。
     * 刷新时对比配置签名：签名变化 → 重新合成注入参数并热重载 mihomo（TUN 不断）。
     */
    private suspend fun refreshLoop() {
        val store = SettingsStore(this)
        while (true) {
            // mihomo 后端没有 libzt 事件源，首次加入/授权只能靠心跳发现写盘的 networks.d 配置，缩短到 5s
            val hb = if (activeZtMihomo) 5_000L else HEARTBEAT_MS
            withTimeoutOrNull(hb) { refreshSignal.receive() }
            // 合并短时间内的多次信号（debounce）
            while (refreshSignal.tryReceive().isSuccess) {
            }
            val loaded = runCatching { store.load() }.getOrElse { currentState ?: return }
            // 后端切换只在重连时生效；其余配置（YAML/路由/DNS/日志等）照常热重载
            val state = if (loaded.ztMihomo != activeZtMihomo) loaded.copy(ztMihomo = activeZtMihomo) else loaded
            currentState = loaded
            val enabled = state.ztNetworks.filter { it.enabled }
            runCatching {
                zt?.setAllowIpv6(state.ztIpv6)
                zt?.setDns(mergedZtDns(state))
            }
            val snap = snapshot(enabled, state)
            val newSig = stateSignature(state, snap)

            if (newSig != signature) {
                try {
                    val resp = compose(state, snap)
                    if (MihomoCore.loadConfig(state.profileYaml, resp.specJson)) {
                        signature = newSig
                        publishPlan(resp, snap, phase = "已连接")
                        showNotification("已连接 · ${resp.plan.rules.size} 条注入规则（已重载）")
                        AppLog.i(TAG, "config reloaded, rules=${resp.plan.rules.size}")
                    } else {
                        publishPlan(resp, snap, phase = "已连接（重载失败）")
                        AppLog.w(TAG, "reload failed: ${MihomoCore.lastError}")
                    }
                } catch (t: Throwable) {
                    AppLog.e(TAG, "compose/reload failed", t)
                }
            } else {
                update {
                    val st0 = snap.firstOrNull()?.second
                    it.copy(
                        phase = "已连接",
                        online = zt?.isOnline ?: (st0?.online ?: false),
                        nodeId = zt?.nodeId?.takeIf { id -> id.isNotBlank() }
                            ?: st0?.nodeId?.takeIf { id -> id.isNotBlank() }
                            ?: it.nodeId,
                        ztNetworks = toViews(snap),
                    )
                }
            }
        }
    }

    /** 生成影响注入规则的配置签名（配置文本 / 路由策略 / ZT 地址与路由 / DNS 设置 / IPv6 / 日志级别） */
    private fun stateSignature(state: AppState, snap: List<Pair<ZtNetworkConfig, ZtNetworkState>>): String {
        val sb = StringBuilder()
        sb.append(state.profileYaml.hashCode()).append('|')
        sb.append(state.routing.hashCode()).append('|')
        sb.append(state.clashIpv6).append('|')
        sb.append(state.ztIpv6).append('|')
        sb.append(state.ztMihomo).append('|')
        sb.append(state.logLevel).append('|')
        for ((net, st) in snap) {
            sb.append(net.hexId).append(':')
            for (a in st.addresses) sb.append(a.text).append(',')
            sb.append(';')
            sb.append(net.dnsServers.joinToString(",")).append(';')
            sb.append(net.dnsDomains.joinToString(",")).append(';')
            // controller 在 networks.d/<id>.conf 里下发的 DNS / managed routes（自动解析）
            val conf = ztConf(state, net)
            sb.append(conf.dnsServers.joinToString(",")).append(';')
            sb.append(conf.routes.joinToString(",") { it.text }).append(';')
            sb.append((net.name)).append('|')
        }
        return sb.toString()
    }

    private fun snapshot(enabled: List<ZtNetworkConfig>, state: AppState): List<Pair<ZtNetworkConfig, ZtNetworkState>> {
        if (state.ztMihomo) {
            val nodeId = readMihomoNodeId(state, enabled)
            return enabled.map { net ->
                val conf = ztConf(state, net)
                val addrs = conf.assigned
                val st = ZtNetworkState(
                    nodeId = nodeId,
                    online = addrs.isNotEmpty(),
                    status = if (addrs.isNotEmpty()) 1 else 0,
                    addresses = addrs,
                    // 展示用原始地址（保留主机位，如 10.147.0.5/16），CIDR 仅用于生成规则
                    rawAddresses = conf.assignedText,
                )
                net to st
            }
        }
        val engine = zt ?: return emptyList()
        return enabled.map { net -> net to engine.networkState(net.networkId) }
    }

    private fun compose(state: AppState, snap: List<Pair<ZtNetworkConfig, ZtNetworkState>>): ProfileComposer.Response {
        // 本次会话是否真的在跑 ZeroTier：会话以 Clash-only 启动时 zt==null 且 socksPort==0；
        // 之后用户即使新增 ZT 网络，在重连之前也只按 Clash-only 合成，不注入不存在的 ZT 出站。
        val ztActive = snap.isNotEmpty() && (state.ztMihomo || (zt != null && socksPort > 0))
        val sources = ArrayList<ZeroTierCidrSource>()
        for ((net, st) in snap) {
            if (!ztActive) break
            for (c in st.addresses) sources.add(ZeroTierCidrSource(net.networkId, c))
            // controller 下发的 managed routes 前缀也导进 ZeroTier（默认路由 0.0.0.0/0 会被 PriorityResolver 忽略）
            for (r in ztConf(state, net).routes) {
                sources.add(ZeroTierCidrSource(net.networkId, r))
            }
        }
        val ztDns = if (!ztActive) emptyList() else state.ztNetworks.filter { it.enabled }.mapNotNull { net ->
            val conf = ztConf(state, net)
            val servers = net.dnsServers.ifEmpty { conf.dnsServers }
            val domains = net.dnsDomains.ifEmpty { conf.dnsDomains }
            if (servers.isEmpty()) null else ProfileComposer.ZtDns(servers, domains, net.networkId)
        }
        val mihomoReq = if (ztActive && state.ztMihomo) {
            ProfileComposer.ZtMihomoRequest(
                planet = if (state.useCustomPlanet) SettingsStore(this).planetFile().absolutePath else "",
                orbit = state.moons.map { m ->
                    ProfileComposer.ZtMihomoOrbit(
                        world = String.format(java.util.Locale.US, "%016x", m.worldId),
                        seed = String.format(java.util.Locale.US, "%010x", m.seed and 0xFFFFFFFFFFL),
                    )
                },
                networks = state.ztNetworks.filter { it.enabled }.map { net ->
                    ProfileComposer.ZtMihomoNetwork(net.networkId, ztStateDir(state, net).absolutePath)
                },
            )
        } else {
            null
        }
        return ProfileComposer.compose(
            ProfileComposer.Request(
                profileYaml = state.profileYaml,
                ztSources = sources,
                settings = state.routing,
                ztSocksPort = if (ztActive && !state.ztMihomo) socksPort else 0,
                systemDns = systemDns,
                ztDns = ztDns,
                ipv6 = state.clashIpv6,
                logLevel = state.logLevel,
                ztMihomo = mihomoReq,
            )
        )
    }

    /** 每个启用网络的 DNS 服务器列表：用户手填优先，否则用 networks.d/<id>.conf 里 controller 下发的 DNS */
    private fun mergedZtDns(state: AppState): List<String> {
        val out = ArrayList<String>()
        for (net in state.ztNetworks.filter { it.enabled }) {
            val servers = if (net.dnsServers.isNotEmpty()) net.dnsServers else ztConf(state, net).dnsServers
            for (s in servers) if (s !in out) out.add(s)
        }
        return out
    }

    // ---------------------------------------------------------------- ZeroTier 状态目录

    private fun clashHomeDir(): java.io.File = java.io.File(filesDir, "clashtier/clash")

    private fun legacyZtHome(): java.io.File = java.io.File(filesDir, "clashtier/zt")

    /** libzt 用共享目录 clashtier/zt；mihomo 后端每个网络一个独立身份目录 clashtier/clash/zt-mihomo/<hexId> */
    private fun ztStateDir(state: AppState, net: ZtNetworkConfig): java.io.File =
        if (state.ztMihomo) java.io.File(java.io.File(clashHomeDir(), "zt-mihomo"), net.hexId) else legacyZtHome()

    private fun ztConf(state: AppState, net: ZtNetworkConfig): ZtNetconf = ZtNetconf.read(ztStateDir(state, net), net.hexId)

    private fun readMihomoNodeId(state: AppState, enabled: List<ZtNetworkConfig>): String {
        for (net in enabled) {
            val f = java.io.File(ztStateDir(state, net), "identity.public")
            if (f.isFile) {
                // identity.public 首段是 10 位节点地址；补足 16 位与 libzt 的 zts_node_get_id 展示一致
                return runCatching {
                    f.readText().trim().substringBefore(':').take(10).padStart(16, '0')
                }.getOrDefault("")
            }
        }
        return ""
    }

    /**
     * 实验后端准备：每个网络建独立目录；首个网络若目录为空，从 libzt 的 clashtier/zt 迁移
     * identity.secret/identity.public 与 networks.d/<id>.conf —— 沿用同一个 ZeroTier 节点号与缓存配置，
     * 已有网络无需在 controller 重新授权。
     */
    private fun prepareZtMihomoDirs(state: AppState, enabled: List<ZtNetworkConfig>) {
        val legacy = legacyZtHome()
        enabled.forEachIndexed { idx, net ->
            val dir = ztStateDir(state, net)
            dir.mkdirs()
            if (idx == 0 && !java.io.File(dir, "identity.secret").isFile) {
                for (name in listOf("identity.secret", "identity.public")) {
                    val src = java.io.File(legacy, name)
                    if (src.isFile) runCatching { src.copyTo(java.io.File(dir, name), overwrite = true) }
                }
                val confSrc = java.io.File(legacy, "networks.d/${net.hexId}.conf")
                if (confSrc.isFile) {
                    java.io.File(dir, "networks.d").mkdirs()
                    runCatching { confSrc.copyTo(java.io.File(dir, "networks.d/${net.hexId}.conf"), overwrite = true) }
                }
                AppLog.i(TAG, "zt-mihomo: prepared ${dir.absolutePath} (migrate=$legacy)")
            }
        }
    }

    // ---------------------------------------------------------------- TUN

    private fun establishTun(state: AppState): Int {
        val builder = Builder()
        builder.addAddress(TUN_ADDRESS, TUN_PREFIX)
        if (state.clashIpv6) builder.addAddress(TUN_ADDRESS6, TUN_PREFIX6)
        builder.addRoute("0.0.0.0", 0)
        if (state.clashIpv6) builder.addRoute("::", 0)
        builder.addDnsServer(TUN_DNS)
        if (state.clashIpv6) builder.addDnsServer(TUN_DNS6)
        builder.setMtu(TUN_MTU)
        builder.setBlocking(false)
        builder.setSession(SESSION)
        if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false)

        // 分应用代理：
        // - 未选择任何应用：全部应用走 VPN，仅本 App 自身绕过（mihomo 上游、libzt、loopback 监听不能回环进 TUN）
        // - 选择了应用：仅这些应用走 VPN（addAllowedApplication），其余应用直接走物理网络；
        //   本 App 不在允许列表内，天然绕过 VPN，无需也不能再加入 disallowed 列表。
        val allowed = state.bypassPackages.distinct()
        if (allowed.isEmpty()) {
            runCatching { builder.addDisallowedApplication(packageName) }
                .onFailure { AppLog.w(TAG, "addDisallowedApplication(self) failed", it) }
        } else {
            for (pkg in allowed) {
                if (pkg == packageName) continue
                runCatching { builder.addAllowedApplication(pkg) }
                    .onFailure { AppLog.w(TAG, "allow $pkg failed", it) }
            }
        }

        val pfd = builder.establish() ?: return -1
        return pfd.detachFd()
    }

    private suspend fun teardown() {
        val wasActive = tunStarted || zt != null
        tunStarted = false
        isRunning = false
        runCatching { MihomoCore.stop() }
        runCatching { zt?.stop() }
        runCatching { zt?.close() }
        zt = null
        socksPort = 0
        if (wasActive) {
            AppLog.i(TAG, "VPN stopped")
            update {
                val err = it.error
                VpnStatus(running = false, phase = if (err != null) "启动失败" else "已停止", error = err)
            }
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { stopSelf() }
    }

    // ---------------------------------------------------------------- helpers

    /**
     * 释放随 APK 内置的 geoip.metadb / geosite.dat（位于 assets/geo/）到 clash home。
     *
     * 用 assets/geo/version.txt 里的版本标记与 clash home 下的 .geo_bundle_version 比对：
     * 升级 APK 换了内置库、或标记/文件缺失时，重新覆盖释放；标记一致则保留本地文件
     * （这样 mihomo 的 geo-auto-update 自动下载的新库不会被下次启动盖回旧版）。
     * 只升版本时，同步替换 assets/geo 两个 .gz 并改 version.txt 即可。
     */
    private fun ensureGeoAssets(clashHome: java.io.File) {
        val required = listOf("geoip.metadb" to 1_000_000L, "geosite.dat" to 500_000L)
        val marker = java.io.File(clashHome, ".geo_bundle_version")
        val version = runCatching { assets.open("geo/version.txt").bufferedReader().use { it.readText().trim() } }
            .getOrDefault("")
        val filesOk = required.all { (name, minSize) ->
            val f = java.io.File(clashHome, name)
            f.isFile && f.length() >= minSize
        }
        val sameVersion = version.isNotEmpty() && marker.isFile && marker.readText().trim() == version
        if (filesOk && sameVersion) return

        for ((name, minSize) in required) {
            val out = java.io.File(clashHome, name)
            val outOk = out.isFile && out.length() >= minSize
            if (outOk && (sameVersion || version.isEmpty())) continue
            val tmp = java.io.File(clashHome, "$name.part")
            // AAPT 会把 .gz 资源自动解压并以去掉 .gz 的名字打包，因此这里直接读 assets/geo/<name>
            assets.open("geo/$name").use { raw ->
                tmp.outputStream().use { os -> raw.copyTo(os, 64 * 1024) }
            }
            if (tmp.length() < minSize) {
                tmp.delete()
                throw IllegalStateException("内置地理数据库 $name 释放失败")
            }
            if (out.exists()) out.delete()
            if (!tmp.renameTo(out)) {
                tmp.copyTo(out, overwrite = true)
                tmp.delete()
            }
            AppLog.i(TAG, "geo asset ready: $name ${out.length()} bytes (bundle=$version)")
        }
        if (version.isNotEmpty()) {
            runCatching {
                val tmp = java.io.File(clashHome, ".geo_bundle_version.part")
                tmp.writeText(version)
                if (marker.exists()) marker.delete()
                if (!tmp.renameTo(marker)) { tmp.copyTo(marker, overwrite = true); tmp.delete() }
            }
        }
    }

    private fun readSystemDns(): List<String> {
        return runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return emptyList()
            val lp = cm.getLinkProperties(network) ?: return emptyList()
            lp.dnsServers.mapNotNull { it.hostAddress }.filter { it.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    private fun toViews(snap: List<Pair<ZtNetworkConfig, ZtNetworkState>>): List<ZtNetworkView> =
        snap.map { (net, st) ->
            ZtNetworkView(
                networkId = net.networkId,
                hexId = net.hexId,
                name = net.name,
                statusText = st.statusText,
                authorized = st.authorized,
                addresses = st.rawAddresses,
                routes = st.routes.map { "${it.target} via ${it.via} (metric ${it.metric})" },
            )
        }

    private fun publishPlan(resp: ProfileComposer.Response, snap: List<Pair<ZtNetworkConfig, ZtNetworkState>>, phase: String) {
        if (currentState == null) return
        val engine = zt
        val st0 = snap.firstOrNull()?.second
        update {
            it.copy(
                running = tunStarted,
                phase = phase,
                nodeId = engine?.nodeId?.takeIf { id -> id.isNotBlank() }
                    ?: st0?.nodeId?.takeIf { id -> id.isNotBlank() }
                    ?: it.nodeId,
                online = engine?.isOnline ?: (st0?.online ?: false),
                ztSocksPort = socksPort,
                ztNetworks = toViews(snap),
                ztProxyName = resp.ztProxyName,
                injectedRules = resp.plan.rules,
                conflicts = resp.plan.conflicts,
                warnings = resp.warnings + resp.plan.warnings,
                error = null,
            )
        }
    }

    private fun update(transform: (VpnStatus) -> VpnStatus) {
        synchronized(this) {
            _status.value = transform(_status.value)
        }
    }

    // ---------------------------------------------------------------- notification

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(CHANNEL_ID, "ClashTier VPN", NotificationManager.IMPORTANCE_LOW).apply {
                description = "VPN 连接状态"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val content = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val stop = PendingIntent.getService(this, 1, Intent(this, ClashTierVpnService::class.java).setAction(ACTION_STOP), flags)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("ClashTier")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(content)
            .addAction(0, "断开", stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun showNotification(text: String) {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildNotification(text))
        }
    }

    companion object {
        private const val TAG = "ClashTierVpn"

        const val ACTION_START = "io.clashtier.app.action.START"
        const val ACTION_STOP = "io.clashtier.app.action.STOP"

        private const val CHANNEL_ID = "clashtier_vpn"
        private const val NOTIFICATION_ID = 1001
        private const val SESSION = "ClashTier"

        // 与 CMFA 一致的 TUN 参数
        private const val TUN_ADDRESS = "172.19.0.1"
        private const val TUN_ADDRESS6 = "fdfe:dcba:9876::1"
        private const val TUN_PREFIX = 30
        private const val TUN_PREFIX6 = 126
        private const val TUN_DNS = "172.19.0.2"
        private const val TUN_DNS6 = "fdfe:dcba:9876::2"
        private const val TUN_GATEWAY = "172.19.0.1"
        private const val TUN_MTU = 9000

        private const val ZT_WAIT_MS = 8000L

        /** 事件驱动后仅在完全无事件时的兜底心跳（原 1.5s 轮询） */
        private const val HEARTBEAT_MS = 20_000L
        private const val AUTO_UPDATE_CHECK_MS = 20_000L

        @Volatile
        var isRunning: Boolean = false
            private set

        private val _status = MutableStateFlow(VpnStatus())
        val status: StateFlow<VpnStatus> = _status

        /** 给 UI 用：是否需要（以及如何）发起 startService */
        fun startIntent(context: Context): Intent =
            Intent(context, ClashTierVpnService::class.java).setAction(ACTION_START)

        fun stopIntent(context: Context): Intent =
            Intent(context, ClashTierVpnService::class.java).setAction(ACTION_STOP)
    }
}
