package io.clashtier.app

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import io.clashtier.app.data.AppState
import io.clashtier.app.data.ClashProfile
import io.clashtier.app.data.MoonConfig
import io.clashtier.app.data.ProfileFetcher
import io.clashtier.app.data.ProfileUpdater
import io.clashtier.app.data.SettingsSync
import io.clashtier.app.data.SettingsStore
import io.clashtier.app.data.SettingsTransfer
import io.clashtier.app.data.WebDavClient
import io.clashtier.app.data.WebDavConfig
import io.clashtier.app.data.ZtNetworkConfig
import io.clashtier.app.routing.MatchKind
import io.clashtier.app.routing.PolicyRule
import io.clashtier.app.routing.RouteTarget
import io.clashtier.app.util.AppLog
import io.clashtier.app.util.LogFiles
import io.clashtier.app.vpn.VpnStatus
import io.clashtier.app.vpn.ClashTierVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.attach(applicationContext)
        setContent {
            MaterialTheme(colorScheme = appColors()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    HomeScreen()
                }
            }
        }
    }
}

private fun appColors(): ColorScheme = lightColorScheme(
    primary = Color(0xFF2F6FED),
    secondary = Color(0xFF00897B),
    tertiary = Color(0xFF6750A4),
)

private enum class HomeScreenId { HOME, YAML, BYPASS, CLASH, ZEROTIER, LOGS, PRIORITY }

@Composable
private fun HomeScreen() {
    val ctx = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val store = remember { SettingsStore(ctx) }
    var state by remember { mutableStateOf(store.load()) }
    val status by ClashTierVpnService.status.collectAsState()
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    var screen by remember { mutableStateOf(HomeScreenId.HOME) }

    fun update(s: AppState) {
        state = s
        store.save(s)
    }

    // 后台更新（VPN 服务或本页定时任务）写入 prefs 后，界面同步刷新
    DisposableEffect(store) {
        val prefs = ctx.getSharedPreferences(SettingsStore.PREFS, android.content.Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == SettingsStore.KEY_STATE) {
                runCatching { state = store.load() }
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    // App 在前台时也做订阅定时检查与云同步检查（VPN 服务里另有一份 20s 检查）
    LaunchedEffect(store) {
        while (true) {
            runCatching { withContext(Dispatchers.IO) { ProfileUpdater.tick(ctx) } }
            runCatching { withContext(Dispatchers.IO) { SettingsSync.tick(ctx) } }
            delay(20_000)
        }
    }

    val vpnConsent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            ContextCompat.startForegroundService(ctx, ClashTierVpnService.startIntent(ctx))
        } else {
            message = "未授予 VPN 权限"
        }
    }

    val pickPlanet = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                val bytes = withContext(Dispatchers.IO) {
                    runCatching { ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
                }
                if (bytes != null && SettingsStore.isValidPlanet(bytes)) {
                    store.savePlanet(bytes)
                    update(state.copy(useCustomPlanet = true))
                    message = "已导入自定义 PLANET (${bytes.size} 字节)，重连后生效"
                } else {
                    message = "planet 文件无效（需首字节 0x01 且大小 64~4096 字节）"
                }
            }
        }
    }

    // 独立页面：YAML 查看/编辑（从 Clash 配置页进入，保存/返回都回到 Clash 配置页）
    if (screen == HomeScreenId.YAML) {
        YamlScreen(
            initialName = state.profileName,
            initialYaml = state.profileYaml,
            onBack = { screen = HomeScreenId.CLASH },
            onSave = { yaml ->
                update(state.updateActive { it.copy(yaml = yaml, updatedAt = System.currentTimeMillis()) })
                message = "YAML 已保存" + (if (status.running) "（将自动热重载）" else "")
                screen = HomeScreenId.CLASH
            },
        )
        return
    }
    if (screen == HomeScreenId.BYPASS) {
        BypassScreen(
            selected = state.bypassPackages.toSet(),
            onBack = { screen = HomeScreenId.HOME },
            onSave = { pkgs ->
                update(state.copy(bypassPackages = pkgs))
                message = "分应用代理已保存（重连 VPN 后生效；本 App 自身始终绕过）"
                screen = HomeScreenId.HOME
            },
        )
        return
    }
    if (screen == HomeScreenId.CLASH) {
        ClashScreen(
            state = state,
            message = message,
            onBack = { screen = HomeScreenId.HOME },
            onState = { update(it) },
            onOpenYaml = { screen = HomeScreenId.YAML },
            onMessage = { message = it },
        )
        return
    }
    if (screen == HomeScreenId.LOGS) {
        LogScreen(
            state = state,
            message = message,
            onBack = { screen = HomeScreenId.HOME },
            onLogLevel = { level -> update(state.copy(logLevel = level)) },
            onState = { update(it) },
            onMessage = { message = it },
        )
        return
    }
    if (screen == HomeScreenId.PRIORITY) {
        PriorityScreen(
            state = state,
            message = message,
            onBack = { screen = HomeScreenId.HOME },
            onChange = { update(it) },
        )
        return
    }
    if (screen == HomeScreenId.ZEROTIER) {
        ZeroTierScreen(
            state = state,
            status = status,
            store = store,
            message = message,
            onBack = { screen = HomeScreenId.HOME },
            onChange = { update(it) },
            onPickFile = { pickPlanet.launch(arrayOf("*/*")) },
            onMessage = { message = it },
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("ClashTier", style = MaterialTheme.typography.headlineSmall)
        Text(
            "一个 VPN 同时承载 Clash(mihomo) 与自定义 PLANET 的 ZeroTier",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // 状态面板：当前连接状态 / 连接按钮
        ConnectionCard(
            status = status,
            onConnect = {
                val prepare = VpnService.prepare(ctx)
                if (prepare != null) vpnConsent.launch(prepare)
                else ContextCompat.startForegroundService(ctx, ClashTierVpnService.startIntent(ctx))
            },
            onDisconnect = { ctx.startService(ClashTierVpnService.stopIntent(ctx)) },
        )

        message?.let {
            Text(it, color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall)
        }

        // 入口按钮：分应用代理 / Clash 配置 / ZeroTier 网络 / 路由优先级 / 日志和配置（1.0.4 交换后两者顺序）
        val enabledZt = state.ztNetworks.count { it.enabled }
        EntryCard(
            title = "分应用代理",
            summary = if (state.bypassPackages.isEmpty()) "未选择（所有应用都走 ClashTier）"
            else "仅选中的 ${state.bypassPackages.size} 个应用走 ClashTier，其余直连",
            buttonText = "选择应用",
            onClick = { screen = HomeScreenId.BYPASS },
        )
        EntryCard(
            title = "Clash 配置",
            summary = "${state.profileName} · 共 ${state.profiles.size} 个配置 · YAML ${state.profileYaml.lines().size} 行 / " +
                "${state.profileYaml.toByteArray(Charsets.UTF_8).size} 字节 · " +
                (if (state.clashIpv6) "IPv6 开" else "仅 IPv4") +
                " · " + (if (state.autoUpdateMinutes > 0) "每 ${state.autoUpdateMinutes} 分钟自动更新" else "自动更新关"),
            buttonText = "打开",
            onClick = { screen = HomeScreenId.CLASH },
        )
        EntryCard(
            title = "ZeroTier 网络",
            summary = "已配置 ${state.ztNetworks.size} 个网络（启用 $enabledZt 个） · " +
                (if (state.useCustomPlanet) "自定义 PLANET" else "官方 PLANET") +
                " · Moon ${state.moons.size} 个",
            buttonText = "管理",
            onClick = { screen = HomeScreenId.ZEROTIER },
        )
        EntryCard(
            title = "路由优先级",
            summary = "冲突默认：优先走 " + (if (state.routing.defaultPriority == RouteTarget.ZERO_TIER) "ZeroTier" else "Clash") +
                " · 手动策略 ${state.routing.policies.size} 条",
            buttonText = "设置",
            onClick = { screen = HomeScreenId.PRIORITY },
        )
        EntryCard(
            title = "日志和配置",
            summary = "日志级别：${SettingsStore.logLevelLabel(state.logLevel)} · 设置导入导出 / WebDAV 云同步 · 文件导出到 下载/ClashTier/",
            buttonText = "打开",
            onClick = { screen = HomeScreenId.LOGS },
        )

        // 注入冲突与注入规则面板
        PlanCard(status = status)
    }
}

@Composable
private fun ConnectionCard(status: VpnStatus, onConnect: () -> Unit, onDisconnect: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("状态", style = MaterialTheme.typography.titleMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        if (status.running) "● 已连接" else "○ 未连接",
                        style = MaterialTheme.typography.titleMedium,
                        color = if (status.running) Color(0xFF1B7F3B) else MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        if (status.running) "VPN 已建立" else status.phase.ifBlank { "未连接" },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (status.running) {
                    OutlinedButton(onClick = onDisconnect) { Text("断开") }
                } else {
                    Button(onClick = onConnect) { Text("连接") }
                }
            }
            if (status.nodeId.isNotEmpty()) {
                Text("ZeroTier 节点: ${status.nodeId}  (${if (status.online) "在线" else "离线"})", style = MaterialTheme.typography.bodySmall)
            }
            if (status.ztSocksPort > 0) {
                Text("ZT SOCKS5 桥: 127.0.0.1:${status.ztSocksPort}  →  出站代理 ${status.ztProxyName}", style = MaterialTheme.typography.bodySmall)
            }
            status.error?.let {
                Text("错误: $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            for (n in status.ztNetworks) {
                Text(
                    "ZT ${n.hexId}: ${n.statusText}  ${n.addresses.joinToString(" ")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (n.authorized) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun ProfileCard(
    state: AppState,
    onState: (AppState) -> Unit,
    onOpenYaml: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val active = state.activeProfile
    var name by remember(active.id) { mutableStateOf(active.name) }
    var url by remember(active.id) { mutableStateOf(active.url) }
    var pulling by remember { mutableStateOf(false) }
    var pullStatus by remember { mutableStateOf<String?>(null) }
    var pullOk by remember { mutableStateOf(false) }

    var intervalText by remember(state.autoUpdateMinutes) { mutableStateOf(state.autoUpdateMinutes.toString()) }
    var intervalStatus by remember { mutableStateOf<String?>(null) }
    var intervalOk by remember { mutableStateOf(true) }
    var updatingAll by remember { mutableStateOf(false) }
    var updStatus by remember { mutableStateOf<String?>(null) }
    var updOk by remember { mutableStateOf(true) }

    // ---- 配置列表：切换当前 / 删除 / 新建 ----
    SectionCard("配置列表（${state.profiles.size} 个 · 当前使用：${active.name}）") {
        for (p in state.profiles) {
            val isActive = p.id == active.id
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(
                        width = 1.dp,
                        color = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                        shape = RoundedCornerShape(8.dp),
                    )
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        (if (isActive) "● " else "○ ") + p.name,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    if (isActive) {
                        Text("当前使用", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
                Text(
                    if (p.url.isBlank()) "未设置订阅地址（手动 YAML）" else "订阅：${p.url}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "上次更新：" + (if (p.updatedAt > 0L) formatTime(p.updatedAt) else "从未拉取"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (p.lastError.isNotBlank()) {
                    Text(
                        "最近拉取失败：${p.lastError}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (!isActive) {
                        OutlinedButton(onClick = {
                            onState(state.copy(activeProfileId = p.id))
                            onMessage("已切换到配置「${p.name}」（连接中会自动热重载）")
                        }) { Text("设为当前") }
                    }
                    OutlinedButton(
                        enabled = state.profiles.size > 1,
                        onClick = {
                            val rest = state.profiles.filterNot { it.id == p.id }
                            val nextName = rest.firstOrNull()?.name
                            onState(state.removeProfile(p.id))
                            onMessage(
                                if (isActive && nextName != null) "已删除配置「${p.name}」，已自动切换到「$nextName」"
                                else "已删除配置「${p.name}」"
                            )
                        },
                    ) { Text("删除") }
                }
            }
        }
        OutlinedButton(onClick = {
            val existing = state.profiles.map { it.name }.toSet()
            var i = state.profiles.size + 1
            while ("配置 $i" in existing) i++
            val id = "p" + java.util.UUID.randomUUID().toString().take(8)
            val np = ClashProfile(id = id, name = "配置 $i")
            onState(state.addProfile(np))
            name = np.name
            url = ""
            pullStatus = null
            onMessage("已新建配置「${np.name}」并设为当前，可填写名称与订阅地址")
        }) { Text("新建配置") }
        Text(
            "点击「设为当前」切换要使用的配置（当前配置的 YAML 即 mihomo 使用的配置，连接中切换会热重载）；" +
                "下面的编辑区始终编辑当前配置。至少保留一个配置。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    // ---- 当前配置：名称 / 订阅地址 / YAML ----
    SectionCard("当前配置：${active.name}") {
        OutlinedTextField(
            value = name, onValueChange = { name = it },
            label = { FieldLabel("配置名称") }, singleLine = true,
            modifier = Modifier.fillMaxWidth().height(FieldHeight),
        )
        OutlinedTextField(
            value = url, onValueChange = { url = it; pullStatus = null },
            label = { FieldLabel("订阅地址（可选）") }, singleLine = true,
            modifier = Modifier.fillMaxWidth().height(FieldHeight),
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                enabled = !pulling,
                onClick = {
                    val target = url.trim()
                    if (target.isEmpty()) {
                        pullOk = false
                        pullStatus = "请输入订阅链接"
                        return@Button
                    }
                    pulling = true
                    pullOk = false
                    pullStatus = "正在拉取…"
                    scope.launch {
                        val result = withContext(Dispatchers.IO) { ProfileFetcher.fetch(target) }
                        pulling = false
                        val now = System.currentTimeMillis()
                        val nm = name.trim().ifBlank { active.name }
                        result.fold(
                            onSuccess = { body ->
                                pullOk = true
                                val bytes = body.toByteArray(Charsets.UTF_8).size
                                onState(
                                    state.updateActive {
                                        it.copy(
                                            name = nm, url = target, yaml = body,
                                            updatedAt = now, fetchedAt = now, lastError = "",
                                        )
                                    }
                                )
                                pullStatus = "拉取成功：$bytes 字节 / ${body.lines().size} 行，已保存到当前配置"
                                onMessage("订阅已拉取并保存，将自动热重载")
                            },
                            onFailure = { e ->
                                pullOk = false
                                val reason = ProfileFetcher.describeError(e)
                                onState(
                                    state.updateActive {
                                        it.copy(name = nm, url = target, fetchedAt = now, lastError = reason)
                                    }
                                )
                                pullStatus = "拉取失败：$reason（保留原 YAML）"
                                onMessage("订阅拉取失败：$reason")
                            },
                        )
                    }
                },
            ) { Text(if (pulling) "拉取中…" else "拉取并保存") }
            OutlinedButton(onClick = {
                val nm = name.trim().ifBlank { active.name }
                val target = url.trim()
                val urlChanged = target != active.url
                onState(
                    state.updateActive {
                        it.copy(name = nm, url = target, lastError = "", fetchedAt = if (urlChanged) 0L else it.fetchedAt)
                    }
                )
                pullStatus = "已保存名称与订阅地址" + if (urlChanged && target.isNotEmpty()) "（新地址将在启用自动更新后的下次检查或手动拉取时获取）" else ""
                onMessage("配置名称与订阅地址已保存")
            }) { Text("保存名称与地址") }
        }
        pullStatus?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = if (pulling) MaterialTheme.colorScheme.primary
                else if (pullOk) Color(0xFF1B7F3B) else MaterialTheme.colorScheme.error,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val bytes = active.yaml.toByteArray(Charsets.UTF_8).size
            Text(
                "YAML：${active.yaml.lines().size} 行 / $bytes 字节",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = onOpenYaml) { Text("查看 / 编辑 YAML") }
        }
    }

    // ---- 自动更新（分钟）----
    SectionCard("定时自动更新") {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = intervalText,
                onValueChange = { v ->
                    if (v.length <= 5 && v.all { it.isDigit() }) {
                        intervalText = v
                        intervalStatus = null
                    }
                },
                label = { FieldLabel("更新间隔（分钟，0 = 关闭）") },
                singleLine = true,
                modifier = Modifier.weight(1f).height(FieldHeight),
                textStyle = MaterialTheme.typography.bodySmall,
            )
            Button(onClick = {
                val v = intervalText.trim().toIntOrNull()
                if (v == null || v < 0 || v > AppState.MAX_AUTO_UPDATE_MINUTES) {
                    intervalOk = false
                    intervalStatus = "请输入 0~${AppState.MAX_AUTO_UPDATE_MINUTES} 的整数（0 = 关闭）"
                } else {
                    intervalOk = true
                    onState(state.copy(autoUpdateMinutes = v))
                    intervalStatus = if (v == 0) "已关闭自动更新" else "已设置为每 $v 分钟自动更新"
                    onMessage(intervalStatus ?: "")
                }
            }) { Text("保存间隔") }
        }
        intervalStatus?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = if (intervalOk) Color(0xFF1B7F3B) else MaterialTheme.colorScheme.error,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                enabled = !updatingAll,
                onClick = {
                    if (updatingAll) return@OutlinedButton
                    updatingAll = true
                    updOk = false
                    updStatus = "正在更新全部订阅…"
                    scope.launch {
                        val report = withContext(Dispatchers.IO) { ProfileUpdater.updateAll(ctx) }
                        updatingAll = false
                        updStatus = when {
                            report.noSubscriptions -> "没有填写订阅地址的配置"
                            else -> {
                                updOk = report.failed.isEmpty()
                                val okPart = if (report.updated.isNotEmpty()) "成功 ${report.updated.size} 个：${report.updated.joinToString("、")}" else ""
                                val failPart = if (report.failed.isNotEmpty()) "失败 ${report.failed.size} 个：" + report.failed.joinToString("；") { "${it.first}（${it.second}）" } else ""
                                listOf(okPart, failPart).filter { it.isNotBlank() }.joinToString("；").ifBlank { "未找到可更新的配置" }
                            }
                        }
                        onMessage(updStatus ?: "")
                    }
                },
            ) { Text(if (updatingAll) "更新中…" else "立即更新全部订阅") }
        }
        updStatus?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = if (updatingAll) MaterialTheme.colorScheme.primary
                else if (updOk) Color(0xFF1B7F3B) else MaterialTheme.colorScheme.error,
            )
        }
        val subCount = state.profiles.count { it.url.isNotBlank() }
        val nextAt = ProfileUpdater.nextDueAt(state)
        val nextText = when {
            state.autoUpdateMinutes <= 0 -> "自动更新已关闭"
            subCount == 0 -> "没有填写订阅地址的配置"
            nextAt <= System.currentTimeMillis() -> "即将检查"
            else -> formatTime(nextAt)
        }
        Text(
            "有订阅地址的配置：$subCount 个 · 下次自动更新：$nextText",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "按分钟计时：每个配置距上次拉取超过间隔就重新拉取，全部配置各自计时；" +
                "更新到当前配置会热重载 mihomo，更新其他配置只刷新存储。" +
                "检查在 App 打开或 VPN 连接期间每 20 秒进行一次，失败保留原 YAML 并记录原因。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    SectionCard("连接选项") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = state.clashIpv6, onCheckedChange = { onState(state.copy(clashIpv6 = it)) })
            Spacer(Modifier.width(6.dp))
            Text(
                if (state.clashIpv6) "Clash 启用 IPv6（重连后生效）" else "Clash 仅 IPv4（重连后生效）",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

private fun formatTime(ms: Long): String {
    if (ms <= 0L) return "—"
    return runCatching {
        java.text.SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(java.util.Date(ms))
    }.getOrDefault("—")
}

@Composable
private fun LogLevelRow(selected: String, onSelect: (String) -> Unit) {
    val current = SettingsStore.normalizeLogLevel(selected)
    var expanded by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("日志级别", style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.width(10.dp))
        Box {
            OutlinedButton(onClick = { expanded = true }) {
                Text("${SettingsStore.logLevelLabel(current)} ▾")
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                for (level in SettingsStore.LOG_LEVELS) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                if (level == current) "${SettingsStore.logLevelLabel(level)} ✓"
                                else SettingsStore.logLevelLabel(level),
                            )
                        },
                        onClick = {
                            expanded = false
                            onSelect(level)
                        },
                    )
                }
            }
        }
    }
}

/** 入口卡片：标题 + 摘要 + 右侧按钮（整卡也可点击） */
@Composable
private fun EntryCard(title: String, summary: String, buttonText: String, onClick: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(2.dp))
                Text(
                    summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = onClick) { Text(buttonText) }
        }
    }
}

/** 子页面返回按钮：按钮样式 + 较大字号（1.0.4） */
@Composable
private fun BackButton(onClick: () -> Unit) {
    OutlinedButton(onClick = onClick) {
        Text("← 返回", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** 子页面标题栏：返回按钮 + 页面标题 */
@Composable
private fun PageHeader(title: String, onBack: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        BackButton(onBack)
        Spacer(Modifier.width(8.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
    }
}

// ---------------------------------------------------------------- 独立页面：Clash 配置

@Composable
private fun ClashScreen(
    state: AppState,
    message: String?,
    onBack: () -> Unit,
    onState: (AppState) -> Unit,
    onOpenYaml: () -> Unit,
    onMessage: (String) -> Unit,
) {
    BackHandler { onBack() }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PageHeader("Clash 配置", onBack)
        message?.let {
            Text(it, color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall)
        }
        ProfileCard(
            state = state,
            onState = onState,
            onOpenYaml = onOpenYaml,
            onMessage = onMessage,
        )
    }
}

// ---------------------------------------------------------------- 独立页面：ZeroTier 网络

@Composable
private fun ZeroTierScreen(
    state: AppState,
    status: VpnStatus,
    store: SettingsStore,
    message: String?,
    onBack: () -> Unit,
    onChange: (AppState) -> Unit,
    onPickFile: () -> Unit,
    onMessage: (String) -> Unit,
) {
    BackHandler { onBack() }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PageHeader("ZeroTier 网络", onBack)
        message?.let {
            Text(it, color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall)
        }
        ZeroTierCard(
            state = state,
            status = status,
            onChange = onChange,
            onMessage = onMessage,
        )
        PlanetCard(
            state = state,
            store = store,
            onChange = onChange,
            onPickFile = onPickFile,
            onMessage = onMessage,
        )
    }
}

@Composable
private fun ZeroTierCard(state: AppState, status: VpnStatus, onChange: (AppState) -> Unit, onMessage: (String) -> Unit) {
    var newId by remember { mutableStateOf("") }
    var newName by remember { mutableStateOf("") }

    SectionCard("ZeroTier 网络") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(
                checked = state.ztIpv6,
                onCheckedChange = { checked -> onChange(state.copy(ztIpv6 = checked)) },
            )
            Spacer(Modifier.width(6.dp))
            Text(
                if (state.ztIpv6) "ZeroTier 允许 IPv6（立即生效）" else "ZeroTier 仅 IPv4（拒绝所有 v6 目标）",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(
                checked = state.ztMihomo,
                onCheckedChange = { checked ->
                    onChange(state.copy(ztMihomo = checked))
                    onMessage(if (checked) "ZeroTier 已切换为 mihomo 内置出站（实验），重连 VPN 生效" else "ZeroTier 已切回 libzt + SOCKS5 桥，重连 VPN 生效")
                },
            )
            Spacer(Modifier.width(6.dp))
            Text(
                if (state.ztMihomo) "ZeroTier 后端：mihomo 内置出站（实验，重连生效）" else "ZeroTier 后端：libzt + SOCKS5 桥（默认）",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (state.ztMihomo) {
            Text(
                "实验后端：不再启动 libzt/SOCKS5 桥，由 mihomo 的 zerotier 出站直接拨号；每个网络独立出站与身份目录，" +
                    "首个网络会沿用原 libzt 节点身份。首次加入或重新授权后最多约 5 秒自动识别网段并热重载；" +
                    "ZeroTier IPv6 开关在该后端下不生效。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            "DNS 与域名后缀留空时自动使用 controller 下发（解析 networks.d 缓存）；只有新网络首次加入前需要手填。" +
                "修改后连接中会自动热重载。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        state.ztNetworks.forEachIndexed { idx, net ->
            val view = status.ztNetworks.firstOrNull { it.networkId == net.networkId }
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = net.enabled,
                        onCheckedChange = { checked ->
                            onChange(state.copy(ztNetworks = state.ztNetworks.toMutableList().also { it[idx] = net.copy(enabled = checked) }))
                        },
                    )
                    Spacer(Modifier.width(6.dp))
                    Column(Modifier.weight(1f)) {
                        Text(net.name.ifBlank { net.hexId }, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "${net.hexId} · ${view?.statusText ?: if (net.enabled) "未连接" else "未启用"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (view != null && view.addresses.isNotEmpty()) {
                            Text("地址: ${view.addresses.joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    TextButton(onClick = {
                        onChange(state.copy(ztNetworks = state.ztNetworks.filterIndexed { i, _ -> i != idx }))
                    }) { Text("删除") }
                }
                var dns by remember(net.networkId, net.dnsServers) { mutableStateOf(net.dnsServers.joinToString(",")) }
                var domains by remember(net.networkId, net.dnsDomains) { mutableStateOf(net.dnsDomains.joinToString(",")) }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = dns, onValueChange = { dns = it },
                        label = { FieldLabel("ZT DNS（留空自动）") }, singleLine = true,
                        modifier = Modifier.weight(1f).height(FieldHeight),
                        textStyle = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = domains, onValueChange = { domains = it },
                        label = { FieldLabel("内网域名后缀（留空自动）") }, singleLine = true,
                        modifier = Modifier.weight(1f).height(FieldHeight),
                        textStyle = MaterialTheme.typography.bodySmall,
                    )
                }
                TextButton(onClick = {
                    val updated = net.copy(
                        dnsServers = dns.split(',').map { it.trim() }.filter { it.isNotEmpty() },
                        dnsDomains = domains.split(',').map { it.trim() }.filter { it.isNotEmpty() },
                    )
                    onChange(state.copy(ztNetworks = state.ztNetworks.toMutableList().also { it[idx] = updated }))
                }) { Text("保存 DNS 设置") }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(
                value = newId, onValueChange = { newId = it },
                label = { FieldLabel("网络 ID (16 位十六进制)") }, singleLine = true,
                modifier = Modifier.weight(1.4f).height(FieldHeight),
                textStyle = MaterialTheme.typography.bodySmall,
            )
            OutlinedTextField(
                value = newName, onValueChange = { newName = it },
                label = { FieldLabel("备注名") }, singleLine = true,
                modifier = Modifier.weight(1f).height(FieldHeight),
                textStyle = MaterialTheme.typography.bodySmall,
            )
        }
        Button(onClick = {
            val id = parseHexId(newId)
            if (id == null) {
                onMessage("网络 ID 需为 16 位十六进制，例如 8056c2e21c000001")
                return@Button
            }
            if (state.ztNetworks.any { it.networkId == id }) {
                onMessage("该网络已存在")
                return@Button
            }
            onChange(state.copy(ztNetworks = state.ztNetworks + ZtNetworkConfig(networkId = id, name = newName.trim())))
            newId = ""
            newName = ""
        }) { Text("添加网络") }
    }
}

@Composable
private fun PlanetCard(
    state: AppState,
    store: SettingsStore,
    onChange: (AppState) -> Unit,
    onPickFile: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var planetUrl by remember { mutableStateOf("") }
    var moonWorld by remember { mutableStateOf("") }
    var moonSeed by remember { mutableStateOf("") }

    SectionCard("自定义 PLANET / Moon") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(
                checked = state.useCustomPlanet,
                onCheckedChange = { checked ->
                    if (checked && !store.hasPlanet()) {
                        onMessage("请先导入 planet 文件，再开启自定义 PLANET")
                    } else {
                        onChange(state.copy(useCustomPlanet = checked))
                    }
                },
            )
            Spacer(Modifier.width(6.dp))
            Text(if (state.useCustomPlanet) "使用自定义 PLANET（重连后生效）" else "使用官方 PLANET")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onPickFile) { Text("选择 planet 文件") }
            OutlinedButton(onClick = {
                store.deletePlanet()
                onChange(state.copy(useCustomPlanet = false))
                onMessage("已删除自定义 planet，使用官方 PLANET")
            }) { Text("删除") }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = planetUrl, onValueChange = { planetUrl = it },
                label = { FieldLabel("或从 URL 下载 planet") }, singleLine = true,
                modifier = Modifier.weight(1f).height(FieldHeight),
                textStyle = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = {
                if (planetUrl.isBlank()) return@OutlinedButton
                scope.launch {
                    val bytes = withContext(Dispatchers.IO) { httpGetBytes(planetUrl) }
                    if (bytes != null && store.savePlanet(bytes)) {
                        onChange(state.copy(useCustomPlanet = true))
                        onMessage("planet 下载成功 (${bytes.size} 字节)，重连后生效")
                    } else {
                        onMessage("planet 下载失败或格式无效")
                    }
                }
            }) { Text("下载") }
        }
        Text(
            "说明：libzt 用 zts_init_set_roots(planet 字节) 加载自定义根，优先级高于 home/roots 缓存；" +
                "从自定义切回官方需重启 App 进程（libzt 内部标记无法复位）。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (state.moons.isNotEmpty()) {
            Text("Moon 列表（worldId / seed）", style = MaterialTheme.typography.bodySmall)
            state.moons.forEachIndexed { i, m ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${String.format(Locale.US, "%016x", m.worldId)} / ${String.format(Locale.US, "%016x", m.seed)}",
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { onChange(state.copy(moons = state.moons.filterIndexed { j, _ -> j != i })) }) { Text("删除") }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(
                value = moonWorld, onValueChange = { moonWorld = it },
                label = { FieldLabel("Moon worldId") }, singleLine = true,
                modifier = Modifier.weight(1f).height(FieldHeight),
                textStyle = MaterialTheme.typography.bodySmall,
            )
            OutlinedTextField(
                value = moonSeed, onValueChange = { moonSeed = it },
                label = { FieldLabel("Moon seed") }, singleLine = true,
                modifier = Modifier.weight(1f).height(FieldHeight),
                textStyle = MaterialTheme.typography.bodySmall,
            )
        }
        OutlinedButton(onClick = {
            val w = parseHexId(moonWorld)
            val s = parseHexId(moonSeed)
            if (w != null && s != null) {
                onChange(state.copy(moons = state.moons + MoonConfig(w, s)))
                moonWorld = ""
                moonSeed = ""
            } else {
                onMessage("Moon 的 worldId / seed 需为十六进制")
            }
        }) { Text("添加 Moon") }
    }
}

@Composable
private fun PriorityCard(state: AppState, onChange: (AppState) -> Unit) {
    var kind by remember { mutableStateOf(MatchKind.CIDR) }
    var value by remember { mutableStateOf("") }
    var target by remember { mutableStateOf(RouteTarget.ZERO_TIER) }
    var clashTarget by remember { mutableStateOf("") }

    fun setPolicies(list: List<PolicyRule>) {
        onChange(state.copy(routing = state.routing.copy(policies = list)))
    }

    SectionCard("默认优先级与手动策略") {
        Text("ZT 网段与 Clash 的 IP-CIDR 规则重叠时：", style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                RadioButton(
                    selected = state.routing.defaultPriority == RouteTarget.ZERO_TIER,
                    onClick = { onChange(state.copy(routing = state.routing.copy(defaultPriority = RouteTarget.ZERO_TIER))) },
                )
                Text(
                    "优先走 ZeroTier",
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                RadioButton(
                    selected = state.routing.defaultPriority == RouteTarget.CLASH,
                    onClick = { onChange(state.copy(routing = state.routing.copy(defaultPriority = RouteTarget.CLASH))) },
                )
                Text(
                    "优先走 Clash",
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }

        Text("手动策略（列表顺序即优先级，永远排在内置规则之前）：", style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            for (k in listOf(MatchKind.CIDR to "网段", MatchKind.DOMAIN_SUFFIX to "域名后缀", MatchKind.DOMAIN to "精确域名")) {
                RadioButton(selected = kind == k.first, onClick = { kind = k.first })
                Text(k.second, style = MaterialTheme.typography.bodySmall)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(
                value = value, onValueChange = { value = it },
                label = { FieldLabel(if (kind == MatchKind.CIDR) "10.147.0.0/16" else "corp.internal") },
                singleLine = true, modifier = Modifier.weight(1f).height(FieldHeight),
                textStyle = MaterialTheme.typography.bodySmall,
            )
            OutlinedTextField(
                value = clashTarget, onValueChange = { clashTarget = it },
                label = { FieldLabel("Clash 目标策略(可选)") }, singleLine = true,
                modifier = Modifier.weight(1.35f).height(FieldHeight),
                textStyle = MaterialTheme.typography.bodySmall,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = target == RouteTarget.ZERO_TIER, onClick = { target = RouteTarget.ZERO_TIER })
            Text("走 ZeroTier")
            Spacer(Modifier.width(10.dp))
            RadioButton(selected = target == RouteTarget.CLASH, onClick = { target = RouteTarget.CLASH })
            Text("走 Clash")
        }
        Text(
            "选择\"走 Clash\"且不填目标策略时：只把该网段从 ZeroTier 自动规则中剔除，交给原 Clash 规则决定；" +
                "域名走 Clash 必须填写目标策略名（代理或策略组）。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(onClick = {
            val v = value.trim()
            if (v.isEmpty()) return@Button
            if (kind == MatchKind.CIDR && io.clashtier.app.routing.Cidr.parseOrNull(v) == null) return@Button
            val rule = PolicyRule(
                id = "p" + System.currentTimeMillis(),
                kind = kind,
                value = v,
                target = target,
                clashTarget = clashTarget.trim().ifBlank { null },
            )
            setPolicies(state.routing.policies + rule)
            value = ""
            clashTarget = ""
        }) { Text("添加策略") }

        state.routing.policies.forEachIndexed { i, p ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${p.kind.name} ${p.value} → " + (if (p.target == RouteTarget.ZERO_TIER) "ZeroTier" else "Clash" + (p.clashTarget?.let { "($it)" } ?: "")),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(onClick = {
                    if (i > 0) setPolicies(state.routing.policies.toMutableList().also { val t = it[i]; it[i] = it[i - 1]; it[i - 1] = t })
                }) { Text("↑") }
                TextButton(onClick = {
                    if (i < state.routing.policies.lastIndex) setPolicies(state.routing.policies.toMutableList().also { val t = it[i]; it[i] = it[i + 1]; it[i + 1] = t })
                }) { Text("↓") }
                TextButton(onClick = { setPolicies(state.routing.policies.filterIndexed { j, _ -> j != i }) }) { Text("删") }
            }
        }
    }
}

// ---------------------------------------------------------------- 独立页面：日志和配置

@Composable
private fun LogScreen(
    state: AppState,
    message: String?,
    onBack: () -> Unit,
    onLogLevel: (String) -> Unit,
    onState: (AppState) -> Unit,
    onMessage: (String) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableStateOf(0) }
    var sizes by remember { mutableStateOf<Pair<Long, Long>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var statusOk by remember { mutableStateOf(false) }
    var settingsStatus by remember { mutableStateOf<String?>(null) }
    var settingsOk by remember { mutableStateOf(false) }
    // WebDAV 云同步（1.0.4，1.0.5 加入自动同步）
    var wdUrl by remember { mutableStateOf(state.webDav.url) }
    var wdUser by remember { mutableStateOf(state.webDav.username) }
    var wdPass by remember { mutableStateOf(state.webDav.password) }
    var syncPass by remember { mutableStateOf(state.webDav.syncPassword) }
    var autoSyncOn by remember(state.webDav.autoSync) { mutableStateOf(state.webDav.autoSync) }
    var autoIntervalText by remember(state.webDav.syncIntervalMinutes) {
        mutableStateOf(state.webDav.syncIntervalMinutes.toString())
    }
    var syncStatus by remember { mutableStateOf<String?>(null) }
    var syncOk by remember { mutableStateOf(false) }
    var syncing by remember { mutableStateOf(false) }
    BackHandler { onBack() }

    LaunchedEffect(tick) {
        sizes = withContext(Dispatchers.IO) {
            LogFiles.sizeOf(LogFiles.appLog(ctx)) to LogFiles.sizeOf(LogFiles.coreLog(ctx))
        }
    }

    fun doExport() {
        if (busy) return
        busy = true
        statusOk = false
        status = "正在导出…"
        scope.launch {
            val result = withContext(Dispatchers.IO) { LogFiles.export(ctx) }
            busy = false
            result.fold(
                onSuccess = { path ->
                    statusOk = true
                    status = "已导出到 $path"
                    onMessage("日志已导出到 $path")
                },
                onFailure = { e ->
                    statusOk = false
                    status = "导出失败：${e.message ?: e.javaClass.simpleName}"
                    onMessage(status ?: "导出失败")
                },
            )
            tick++
        }
    }

    val storagePerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            doExport()
        } else {
            statusOk = false
            status = "未授予存储权限，无法导出到 下载/ClashTier/"
            onMessage(status ?: "未授予存储权限")
        }
    }

    fun doExportSettings() {
        if (busy) return
        busy = true
        settingsOk = false
        settingsStatus = "正在导出设置…"
        scope.launch {
            val result = withContext(Dispatchers.IO) { SettingsTransfer.exportFile(ctx, state) }
            busy = false
            result.fold(
                onSuccess = { path ->
                    settingsOk = true
                    settingsStatus = "设置已导出到 $path"
                    onMessage("设置已导出到 $path")
                },
                onFailure = { e ->
                    settingsOk = false
                    settingsStatus = "导出失败：${e.message ?: e.javaClass.simpleName}"
                    onMessage(settingsStatus ?: "导出失败")
                },
            )
        }
    }

    val settingsPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            doExportSettings()
        } else {
            settingsOk = false
            settingsStatus = "未授予存储权限，无法导出到 下载/ClashTier/"
            onMessage(settingsStatus ?: "未授予存储权限")
        }
    }

    val pickSettings = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null || busy) return@rememberLauncherForActivityResult
        busy = true
        settingsOk = false
        settingsStatus = "正在导入设置…"
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val text = ctx.contentResolver.openInputStream(uri)?.use { input ->
                        val buf = java.io.ByteArrayOutputStream()
                        val chunk = ByteArray(8192)
                        while (true) {
                            val n = input.read(chunk)
                            if (n < 0) break
                            buf.write(chunk, 0, n)
                            if (buf.size() > SettingsTransfer.MAX_IMPORT_BYTES) error("设置文件过大（上限 1 MB）")
                        }
                        buf.toString("UTF-8")
                    } ?: error("无法读取所选文件")
                    SettingsTransfer.importText(ctx, state, text)
                }
            }
            busy = false
            result.fold(
                onSuccess = { outcome ->
                    onState(outcome.state)
                    settingsOk = true
                    settingsStatus = "导入完成：${outcome.summary}"
                    onMessage("设置已导入")
                },
                onFailure = { e ->
                    settingsOk = false
                    settingsStatus = "导入失败：${e.message ?: e.javaClass.simpleName}"
                    onMessage(settingsStatus ?: "导入失败")
                },
            )
        }
    }

    fun currentWebDav(): WebDavConfig = state.webDav.copy(
        url = wdUrl.trim(),
        username = wdUser.trim(),
        password = wdPass,
        syncPassword = syncPass,
    )

    /** 校验并保存连接信息；失败时把原因写到同步状态行。[requireUrl]=false 时允许地址为空（仅关闭自动同步用） */
    fun persistWebDav(cfg: WebDavConfig, requireUrl: Boolean = true): Boolean {
        return try {
            val url = if (cfg.url.isBlank() && !requireUrl) "" else WebDavClient.validateUrl(cfg.url)
            onState(state.copy(webDav = cfg.copy(url = url)))
            true
        } catch (e: Exception) {
            syncOk = false
            syncStatus = e.message ?: "WebDAV 地址无效"
            onMessage(syncStatus ?: "WebDAV 地址无效")
            false
        }
    }

    fun doSaveWebDav() {
        if (busy) return
        val cfg = currentWebDav()
        if (!persistWebDav(cfg)) return
        syncOk = true
        syncStatus = if (cfg.syncPassword.isBlank()) "连接信息已保存（同步密码为空，同步前请填写）" else "连接信息已保存"
        onMessage("WebDAV 连接信息已保存")
    }

    /** 保存自动同步开关与间隔（1.0.5）；连接地址或同步密码变化时重置同步基线（下次按新云端文件重新同步） */
    fun doSaveAutoSync() {
        if (busy) return
        val interval = autoIntervalText.trim().toIntOrNull()
        if (interval == null || interval < WebDavConfig.MIN_SYNC_INTERVAL_MINUTES || interval > WebDavConfig.MAX_SYNC_INTERVAL_MINUTES) {
            syncOk = false
            syncStatus = "同步间隔请输入 ${WebDavConfig.MIN_SYNC_INTERVAL_MINUTES}~${WebDavConfig.MAX_SYNC_INTERVAL_MINUTES} 的整数（分钟）"
            onMessage(syncStatus ?: "同步间隔无效")
            return
        }
        var cfg = currentWebDav().copy(autoSync = autoSyncOn, syncIntervalMinutes = interval)
        if (cfg.autoSync && (cfg.url.isBlank() || cfg.syncPassword.isBlank())) {
            syncOk = false
            syncStatus = "开启自动同步前请先填写 WebDAV 地址与同步密码"
            onMessage(syncStatus ?: "请先填写 WebDAV 地址与同步密码")
            return
        }
        if (cfg.url.isBlank() && !cfg.autoSync && state.webDav.url.isBlank()) {
            // 从未配置地址、只是保持自动同步关闭：直接保存，不做地址校验
            persistWebDav(cfg, requireUrl = false)
            syncOk = true
            syncStatus = "自动同步已关闭"
            onMessage("自动同步已关闭")
            return
        }
        if (!persistWebDav(cfg)) return
        val old = state.webDav
        val identityChanged = cfg.url.trim() != old.url || cfg.syncPassword != old.syncPassword
        if (identityChanged) {
            cfg = cfg.copy(
                syncedRev = 0,
                baseFingerprint = "",
                remoteFingerprint = "",
                lastSyncAt = 0L,
                lastAttemptAt = 0L,
                lastSyncOk = true,
                lastSyncMessage = "",
            )
            onState(state.copy(webDav = cfg))
            scope.launch { withContext(Dispatchers.IO) { runCatching { SettingsStore(ctx).saveSyncBase("") } } }
        } else if (cfg.autoSync && (old.lastAttemptAt == 0L || cfg.syncIntervalMinutes != old.syncIntervalMinutes)) {
            // 开启/重新保存间隔后尽快触发一次检查
            cfg = cfg.copy(lastAttemptAt = 0L)
            onState(state.copy(webDav = cfg))
        }
        syncOk = true
        syncStatus = if (cfg.autoSync) {
            "自动同步已开启：每 ${cfg.syncIntervalMinutes} 分钟检查一次" + if (identityChanged) "（地址或同步密码已变化，将按新云端文件重新同步）" else ""
        } else {
            "自动同步已关闭（手动上传/恢复仍可使用）"
        }
        onMessage(syncStatus ?: "自动同步设置已保存")
        if (cfg.autoSync) {
            scope.launch {
                val report = withContext(Dispatchers.IO) { runCatching { SettingsSync.tick(ctx) }.getOrNull() }
                if (report != null && report.attempted) {
                    syncOk = report.ok
                    syncStatus = report.message
                }
            }
        }
    }

    fun doSyncUpload() {
        if (busy || syncing) return
        val cfg = currentWebDav()
        if (!persistWebDav(cfg)) return
        if (cfg.syncPassword.isBlank()) {
            syncOk = false
            syncStatus = "请先设置同步密码（用于加密云端数据）"
            onMessage(syncStatus ?: "请先设置同步密码")
            return
        }
        busy = true
        syncing = true
        syncOk = false
        syncStatus = "正在加密并上传到 WebDAV…"
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { SettingsSync.upload(ctx, state, cfg) } }
            busy = false
            syncing = false
            result.fold(
                onSuccess = { next ->
                    onState(next)
                    syncOk = true
                    syncStatus = "上传成功：${next.webDav.lastSyncMessage}（${formatTime(next.webDav.lastSyncAt)}）"
                    onMessage("设置已加密上传到 WebDAV")
                },
                onFailure = { e ->
                    syncOk = false
                    syncStatus = "上传失败：${e.message ?: e.javaClass.simpleName}"
                    onMessage(syncStatus ?: "上传失败")
                },
            )
        }
    }

    fun doSyncDownload() {
        if (busy || syncing) return
        val cfg = currentWebDav()
        if (!persistWebDav(cfg)) return
        if (cfg.syncPassword.isBlank()) {
            syncOk = false
            syncStatus = "请先设置同步密码（用于解密云端数据）"
            onMessage(syncStatus ?: "请先设置同步密码")
            return
        }
        busy = true
        syncing = true
        syncOk = false
        syncStatus = "正在从 WebDAV 下载并解密…"
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { SettingsSync.download(ctx, state, cfg) } }
            busy = false
            syncing = false
            result.fold(
                onSuccess = { outcome ->
                    onState(outcome.state)
                    syncOk = true
                    syncStatus = "恢复成功（${formatTime(outcome.state.webDav.lastSyncAt)}）：${outcome.summary}"
                    onMessage("已从 WebDAV 恢复设置")
                },
                onFailure = { e ->
                    syncOk = false
                    syncStatus = "恢复失败：${e.message ?: e.javaClass.simpleName}"
                    onMessage(syncStatus ?: "恢复失败")
                },
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PageHeader("日志和配置", onBack)
        message?.let {
            Text(it, color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall)
        }
        SectionCard("日志级别") {
            LogLevelRow(selected = state.logLevel, onSelect = onLogLevel)
            Text(
                "控制 mihomo 写入内部日志 mihomo.log 的详细程度：信息（默认）/ 警告 / 调试（最详细，耗电、占空间）/ 关闭（不写内核日志）。修改后立即热生效。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SectionCard("日志文件") {
            val s = sizes
            Text(
                "应用日志 app.log：" + (s?.let { LogFiles.formatSize(it.first) } ?: "读取中…"),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                "mihomo 内核日志 mihomo.log：" + (s?.let { LogFiles.formatSize(it.second) } ?: "读取中…"),
                style = MaterialTheme.typography.bodySmall,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = !busy,
                    onClick = {
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                            ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
                            PackageManager.PERMISSION_GRANTED
                        ) {
                            storagePerm.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        } else {
                            doExport()
                        }
                    },
                ) { Text(if (busy) "处理中…" else "导出日志") }
                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        if (busy) return@OutlinedButton
                        busy = true
                        statusOk = false
                        status = "正在清空…"
                        scope.launch {
                            withContext(Dispatchers.IO) { LogFiles.clearInternal(ctx) }
                            busy = false
                            statusOk = true
                            status = "已清空内部日志记录（已导出的文件不受影响）"
                            onMessage("已清空内部日志记录")
                            tick++
                        }
                    },
                ) { Text("清空日志") }
            }
            status?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (statusOk) Color(0xFF1B7F3B) else MaterialTheme.colorScheme.error,
                )
            }
            Text(
                "导出位置：手机存储/下载/ClashTier/ClashTier-log-日期-时间.txt（合并应用日志与 mihomo 内核日志，单个文件最多保留末尾 2 MB）。" +
                    "清空日志只清空内部记录，已导出的文件不动。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SectionCard("设置导入导出") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = !busy,
                    onClick = {
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
                            ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
                            PackageManager.PERMISSION_GRANTED
                        ) {
                            settingsPerm.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        } else {
                            doExportSettings()
                        }
                    },
                ) { Text(if (busy) "处理中…" else "导出设置") }
                OutlinedButton(
                    enabled = !busy,
                    onClick = { pickSettings.launch(arrayOf("application/json", "text/plain", "*/*")) },
                ) { Text("导入设置") }
            }
            settingsStatus?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (settingsOk) Color(0xFF1B7F3B) else MaterialTheme.colorScheme.error,
                )
            }
            Text(
                "导出内容：Clash 配置列表（仅名称/订阅地址/更新时间等，不含 YAML 正文）、当前配置与自动更新间隔；ZeroTier 网络 ID / DNS / Moon / 自定义 PLANET；日志级别；路由优先级配置；分应用代理名单（走 ClashTier 的应用包名列表）。" +
                    "文件为 JSON，导出到 手机存储/下载/ClashTier/ClashTier-settings-日期-时间.json；导入时选择之前导出的 JSON 文件。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "导入规则：按导出内容替换上述设置。Clash 配置列表按导入文件替换，YAML 不导出也不覆盖——同 id/同名配置保留本地 YAML，新配置使用内置默认 YAML（可随后「拉取并保存」订阅）；" +
                    "自定义 PLANET 文件随设置一并保存，导入文件未带且本地不存在时会关闭自定义 PLANET；分应用名单按导出内容替换（空名单 = 所有应用走 ClashTier，旧版设置文件不含该段时保持本地不变）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        SectionCard("WebDAV 云同步") {
            OutlinedTextField(
                value = wdUrl,
                onValueChange = { wdUrl = it },
                label = { FieldLabel("WebDAV 地址（完整文件地址）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().height(FieldHeight),
            )
            OutlinedTextField(
                value = wdUser,
                onValueChange = { wdUser = it },
                label = { FieldLabel("用户名") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().height(FieldHeight),
            )
            OutlinedTextField(
                value = wdPass,
                onValueChange = { wdPass = it },
                label = { FieldLabel("密码（WebDAV 登录密码）") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth().height(FieldHeight),
            )
            OutlinedTextField(
                value = syncPass,
                onValueChange = { syncPass = it },
                label = { FieldLabel("同步密码（自行设定，用于加密/解密）") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth().height(FieldHeight),
            )
            Text(
                "地址示例：https://dav.example.com/dav/ClashTier/clashtier-sync.json（写到具体文件名；父目录不存在时会尝试自动创建）。" +
                    "同步内容与「导出设置」完全相同，上传前用同步密码加密（PBKDF2-HMAC-SHA256 120,000 次 + AES-256-GCM），云端只保存密文。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // 自动同步（1.0.5）：开关 + 间隔，多台客户端填同一个 WebDAV 文件地址与同步密码即可自动保持一致
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("自动同步", style = MaterialTheme.typography.bodyMedium)
                Switch(checked = autoSyncOn, onCheckedChange = { autoSyncOn = it })
                Text(
                    if (autoSyncOn) "已开启" else "已关闭",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = autoIntervalText,
                    onValueChange = { autoIntervalText = it },
                    label = {
                        FieldLabel(
                            "同步间隔（分钟，${WebDavConfig.MIN_SYNC_INTERVAL_MINUTES}~${WebDavConfig.MAX_SYNC_INTERVAL_MINUTES}）"
                        )
                    },
                    singleLine = true,
                    modifier = Modifier.weight(1f).height(FieldHeight),
                    textStyle = MaterialTheme.typography.bodySmall,
                )
                Button(enabled = !busy, onClick = { doSaveAutoSync() }) { Text("保存同步设置") }
            }
            val nextSyncAt = SettingsSync.nextDueAt(state)
            val autoNextText = when {
                !state.webDav.autoSync -> "自动同步已关闭"
                state.webDav.url.isBlank() || state.webDav.syncPassword.isBlank() -> "未配置完整（需要 WebDAV 地址与同步密码）"
                state.webDav.lastAttemptAt <= 0L || nextSyncAt <= 0L -> "即将同步"
                nextSyncAt <= System.currentTimeMillis() -> "即将同步"
                else -> formatTime(nextSyncAt)
            }
            Text(
                "自动同步状态：" + (if (state.webDav.autoSync) "已开启（每 ${state.webDav.syncIntervalMinutes} 分钟）" else "已关闭") +
                    " · 下次自动同步：$autoNextText",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state.webDav.lastSyncMessage.isNotBlank()) {
                Text(
                    "最近同步（${formatTime(state.webDav.lastAttemptAt)}）：${state.webDav.lastSyncMessage}",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state.webDav.lastSyncOk) Color(0xFF1B7F3B) else MaterialTheme.colorScheme.error,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = !busy, onClick = { doSaveWebDav() }) { Text("保存连接信息") }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !busy, onClick = { doSyncUpload() }) { Text(if (syncing) "同步中…" else "手动上传到云端") }
                OutlinedButton(enabled = !busy, onClick = { doSyncDownload() }) { Text("手动从云端恢复") }
            }
            syncStatus?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (syncOk) Color(0xFF1B7F3B) else MaterialTheme.colorScheme.error,
                )
            }
            val lastSyncText = "上次同步：" + (if (state.webDav.lastSyncAt > 0) formatTime(state.webDav.lastSyncAt) else "从未同步") +
                (if (state.webDav.syncedRev > 0) " · 云端版本 v${state.webDav.syncedRev}" else "")
            Text(
                lastSyncText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "说明：WebDAV 地址、用户名、密码和同步密码只保存在本机，不随设置导出或上传；" +
                    "多台客户端填写同一个 WebDAV 文件地址和相同的同步密码，开启「自动同步」后会按间隔自动保持一致：" +
                    "本机有改动就上传，云端有更新就拉取，两端同时改动则按分块三方合并（Clash 配置、自动更新间隔、ZeroTier、日志级别、路由优先级、分应用名单各自判断），" +
                    "同一项两端改得不同时保留本机改动并在结果里注明。" +
                    "自动同步在 App 打开或 VPN 连接期间每 20 秒检查一次、到间隔才执行；App 未打开且 VPN 未连接时不会后台联网。" +
                    "首次开启（或更换地址/同步密码）时以云端文件为准；「手动上传/手动恢复」仍可强制用本机覆盖云端或反向覆盖本机。" +
                    "同步密码遗忘后云端旧文件无法解密，可重新设定同步密码后再上传覆盖。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ---------------------------------------------------------------- 独立页面：路由优先级

@Composable
private fun PriorityScreen(
    state: AppState,
    message: String?,
    onBack: () -> Unit,
    onChange: (AppState) -> Unit,
) {
    BackHandler { onBack() }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PageHeader("路由优先级", onBack)
        message?.let {
            Text(it, color = MaterialTheme.colorScheme.tertiary, style = MaterialTheme.typography.bodySmall)
        }
        PriorityCard(state = state, onChange = onChange)
    }
}

@Composable
private fun PlanCard(status: VpnStatus) {
    SectionCard("注入冲突与注入规则") {
        if (status.injectedRules.isEmpty()) {
            Text("连接后显示注入到 mihomo 的规则与冲突判定。", style = MaterialTheme.typography.bodySmall)
        }
        for (c in status.conflicts) {
            Text(
                "冲突 ${c.overlap.text}: Clash 规则 [${c.clashRule.target}] vs ZeroTier → 生效方 " +
                    (if (c.winner == RouteTarget.ZERO_TIER) "ZeroTier" else "Clash") +
                    (if (c.fromManualPolicy) "（手动策略）" else "（默认优先级）"),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        for (w in status.warnings) {
            Text("⚠ $w", style = MaterialTheme.typography.bodySmall, color = Color(0xFFB26A00))
        }
        if (status.injectedRules.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text("注入规则 ${status.injectedRules.size} 条（位于用户规则之前）：", style = MaterialTheme.typography.bodySmall)
            for (r in status.injectedRules.take(40)) {
                Text(r, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
            }
            if (status.injectedRules.size > 40) {
                Text("… 其余 ${status.injectedRules.size - 40} 条略", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** 所有单行输入框统一高度，避免标签换行时框高不一致 */
private val FieldHeight = 58.dp

@Composable
private fun FieldLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp, lineHeight = 14.sp),
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * YAML 编辑框：固定高度、内部滚动，右侧带可拖动滚动条。
 * 不直接用 OutlinedTextField，因为它的内部滚动状态拿不到，无法挂滚动条。
 */
@Composable
private fun YamlEditorField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    fillHeight: Boolean = false,
) {
    val scrollState = rememberScrollState()
    var viewportPx by remember { mutableStateOf(0) }
    val maxScroll = scrollState.maxValue
    val contentPx = viewportPx + maxScroll
    val thumbFraction = if (contentPx > 0 && viewportPx > 0) viewportPx.toFloat() / contentPx else 1f
    val showBar = maxScroll > 0 && viewportPx > 0

    Box(
        modifier = modifier
            .fillMaxWidth()
            .then(if (fillHeight) Modifier.fillMaxSize() else Modifier.height(240.dp))
            .clip(RoundedCornerShape(4.dp))
            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 12.dp, end = 22.dp, top = 6.dp, bottom = 8.dp),
        ) {
            Text(
                "Clash / mihomo YAML",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clipToBounds()
                    .onSizeChanged { viewportPx = it.height },
            ) {
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    textStyle = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(scrollState),
                )
            }
        }
        if (showBar) {
            YamlScrollbar(
                scrollState = scrollState,
                maxScroll = maxScroll,
                thumbFraction = thumbFraction,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(top = 8.dp, bottom = 8.dp, end = 4.dp)
                    .width(8.dp)
                    .fillMaxHeight(),
            )
        }
    }
}

@Composable
private fun YamlScrollbar(
    scrollState: ScrollState,
    maxScroll: Int,
    thumbFraction: Float,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    var trackHeightPx by remember { mutableStateOf(0) }
    val minThumbPx = with(density) { 28.dp.toPx() }
    val thumbPx = if (trackHeightPx > 0) {
        (trackHeightPx * thumbFraction).coerceIn(
            minOf(minThumbPx, trackHeightPx.toFloat()),
            trackHeightPx.toFloat(),
        )
    } else 0f
    val travelPx = (trackHeightPx - thumbPx).coerceAtLeast(1f)

    Box(
        modifier = modifier
            .onSizeChanged { trackHeightPx = it.height }
            .clip(RoundedCornerShape(4.dp))
            .background(Color(0x1F000000))
            .pointerInput(maxScroll, trackHeightPx, thumbPx) {
                awaitEachGesture {
                    // 在 Initial 阶段消费事件，避免被外层页面的 verticalScroll 抢走手势
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    down.consume()
                    val downY = down.position.y
                    val thumbTop = travelPx * (scrollState.value.toFloat() / maxScroll.coerceAtLeast(1))
                    // 点到滑块以外的地方：先把滑块中心跳到手指位置
                    if (downY < thumbTop || downY > thumbTop + thumbPx) {
                        val targetY = (downY - thumbPx / 2f).coerceIn(0f, travelPx)
                        scrollState.dispatchRawDelta(targetY / travelPx * maxScroll - scrollState.value)
                    }
                    val pointerId = down.id
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                        if (!change.pressed) break
                        val dy = change.positionChange().y
                        if (dy != 0f) {
                            scrollState.dispatchRawDelta(dy / travelPx * maxScroll)
                        }
                        change.consume()
                    }
                }
            },
    ) {
        val offsetY = if (maxScroll > 0) {
            travelPx * (scrollState.value.toFloat() / maxScroll)
        } else 0f
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(with(density) { thumbPx.toDp() })
                .graphicsLayer { translationY = offsetY }
                .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(4.dp)),
        )
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

private fun parseHexId(text: String): Long? {
    val s = text.trim().lowercase().removePrefix("0x").replace(":", "").replace(" ", "")
    if (s.isEmpty() || s.length > 16 || !s.all { it in '0'..'9' || it in 'a'..'f' }) return null
    return s.toULong(16).toLong()
}

private fun httpGetBytes(url: String): ByteArray? {
    var conn: HttpURLConnection? = null
    return try {
        conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 15000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "ClashTier/1.0 (mihomo)")
        }
        if (conn.responseCode !in 200..299) return null
        conn.inputStream.use { it.readBytes() }
    } catch (t: Throwable) {
        null
    } finally {
        conn?.disconnect()
    }
}

// ---------------------------------------------------------------- 独立页面：YAML 查看/编辑

@Composable
private fun YamlScreen(
    initialName: String,
    initialYaml: String,
    onBack: () -> Unit,
    onSave: (String) -> Unit,
) {
    var yaml by remember { mutableStateOf(initialYaml) }
    BackHandler { onBack() }
    Column(
        modifier = Modifier.fillMaxSize().padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BackButton(onBack)
            Spacer(Modifier.width(8.dp))
            Text("Clash YAML 查看 / 编辑", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        }
        Text(
            "配置：$initialName · ${yaml.lines().size} 行 · ${yaml.toByteArray(Charsets.UTF_8).size} 字节",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        YamlEditorField(
            value = yaml,
            onValueChange = { yaml = it },
            modifier = Modifier.weight(1f),
            fillHeight = true,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onSave(yaml) }) { Text("保存") }
            OutlinedButton(onClick = { yaml = initialYaml }) { Text("还原") }
            Text("保存后自动热重载", style = MaterialTheme.typography.bodySmall)
        }
    }
}

// ---------------------------------------------------------------- 独立页面：分应用绕过

private data class InstalledApp(val pkg: String, val label: String, val icon: ImageBitmap?)

private fun loadInstalledApps(ctx: android.content.Context): List<InstalledApp> {
    val pm = ctx.packageManager
    val seen = HashSet<String>()
    val out = ArrayList<InstalledApp>()

    // 1) 有桌面入口的应用
    val launcherIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
    val resolved = runCatching { pm.queryIntentActivities(launcherIntent, 0) }.getOrDefault(emptyList())
    for (ri in resolved) {
        val pkg = ri.activityInfo?.packageName ?: continue
        if (pkg == ctx.packageName) continue
        if (!seen.add(pkg)) continue
        val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg)
        val icon = runCatching { ri.loadIcon(pm).toBitmap(96, 96).asImageBitmap() }.getOrNull()
        out.add(InstalledApp(pkg, label.ifBlank { pkg }, icon))
    }

    // 2) 其余已安装应用（无桌面图标但具备联网权限的，例如系统组件、后台应用）
    val installed = runCatching {
        pm.getInstalledApplications(PackageManager.GET_META_DATA)
    }.getOrDefault(emptyList())
    for (ai in installed) {
        val pkg = ai.packageName ?: continue
        if (pkg == ctx.packageName) continue
        if (!seen.add(pkg)) continue
        val hasLauncher = runCatching { pm.getLaunchIntentForPackage(pkg) != null }.getOrDefault(false)
        val hasInternet = runCatching {
            pm.checkPermission(android.Manifest.permission.INTERNET, pkg) == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (!hasLauncher && !hasInternet) {
            seen.remove(pkg)
            continue
        }
        val label = runCatching { ai.loadLabel(pm).toString() }.getOrDefault(pkg)
        val icon = runCatching { ai.loadIcon(pm).toBitmap(96, 96).asImageBitmap() }.getOrNull()
        out.add(InstalledApp(pkg, label.ifBlank { pkg }, icon))
    }

    out.sortWith(compareBy({ it.label.lowercase() }, { it.pkg }))
    return out
}

@Composable
private fun BypassScreen(
    selected: Set<String>,
    onBack: () -> Unit,
    onSave: (List<String>) -> Unit,
) {
    val ctx = LocalContext.current
    var apps by remember { mutableStateOf<List<InstalledApp>?>(null) }
    var picked by remember { mutableStateOf(selected) }
    var query by remember { mutableStateOf("") }
    BackHandler { onBack() }

    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) { loadInstalledApps(ctx) }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BackButton(onBack)
            Spacer(Modifier.width(8.dp))
            Text("选择走 ClashTier 的应用", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Button(onClick = { onSave(picked.toList().sorted()) }) { Text("保存（${picked.size}）") }
        }
        Text(
            "勾选的应用才走 ClashTier（经 VPN → Clash / ZeroTier）；未勾选的应用直接走物理网络，不消耗它们的算力。全部不选 = 所有应用都走 ClashTier；本 App 自身始终直连。修改后重连 VPN 生效。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        OutlinedTextField(
            value = query, onValueChange = { query = it },
            label = { FieldLabel("搜索应用名 / 包名") }, singleLine = true,
            modifier = Modifier.fillMaxWidth().height(FieldHeight),
        )
        val all = apps
        if (all == null) {
            Text("正在读取已安装应用…", style = MaterialTheme.typography.bodySmall)
        } else {
            val q = query.trim()
            val filtered = if (q.isEmpty()) all else all.filter {
                it.label.contains(q, ignoreCase = true) || it.pkg.contains(q, ignoreCase = true)
            }
            Text(
                "共列出 ${all.size} 个应用，当前匹配 ${filtered.size} 个",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f)) {
                items(filtered, key = { it.pkg }) { app ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    ) {
                        Checkbox(
                            checked = app.pkg in picked,
                            onCheckedChange = { checked ->
                                picked = if (checked) picked + app.pkg else picked - app.pkg
                            },
                        )
                        val icon = app.icon
                        if (icon != null) {
                            androidx.compose.foundation.Image(
                                bitmap = icon,
                                contentDescription = null,
                                modifier = Modifier.size(32.dp).padding(end = 2.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                        }
                        Column(Modifier.weight(1f)) {
                            Text(
                                app.label,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                app.pkg,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}
