package io.clashtier.app.data

import android.content.Context
import android.os.Build
import io.clashtier.app.util.AppLog

/**
 * WebDAV 设置同步（1.0.4 起手动上传/恢复；1.0.5 加入多端自动同步）。
 *
 * 同步内容与「导出设置」完全相同（不含 YAML 正文、不含 WebDAV 连接信息），上传前用同步密码加密
 * （[SyncCrypto]）。云端文档明文 JSON 顶层带 `sync` 元数据：`rev`（版本号，每次上传 +1）、
 * `updatedAt`、`device`（本机安装标识）、`deviceName`（机型）。元数据在密文内部，只有持有同步密码才能读取。
 *
 * 自动同步（[tick]）在 App 打开或 VPN 连接期间每 20 秒检查一次，距上次尝试达到设定间隔才执行：
 *  - 云端没有文件 → 上传本机设置（rev=1）；
 *  - 本机从未与云端建立基线（新设备/首次开启）→ 采用云端设置（内容相同则只记录基线）；
 *  - 本机有改动、云端没变 → 上传（rev+1）；
 *  - 云端有更新、本机没变 → 拉取并应用（与「从云端恢复」同一套规则）；
 *  - 两端都有改动 → 以本机上次同步基线做三方合并（[SyncMerge]）：只一边改的块采用改动方，
 *    同一块两边改得不一样则保留本机并记录说明，然后上传合并结果；缺少基线时采用云端设置。
 *  - 本机/云端内容指纹忽略配置的订阅时间戳等易变字段，避免多端反复判定「有改动」。
 *
 * 连接信息与同步密码只保存在本机，不进入同步/导出数据。阻塞调用，必须在 IO 线程执行。
 */
object SettingsSync {
    private const val TAG = "SettingsSync"

    private const val KEY_REV = "rev"
    private const val KEY_UPDATED_AT = "updatedAt"
    private const val KEY_DEVICE = "device"
    private const val KEY_DEVICE_NAME = "deviceName"

    /** 云端文档元数据（随明文 JSON 的 sync 段保存，整体在密文内） */
    data class Meta(
        val rev: Int = 0,
        val updatedAt: Long = 0L,
        val device: String = "",
        val deviceName: String = "",
    )

    /** 云端同步文档（已解密、已解析） */
    data class RemoteDoc(
        val backup: SettingsTransfer.Backup,
        val raw: String,
        val meta: Meta,
    )

    /** 自动同步调度检查结果（供界面/VPN 日志使用） */
    data class TickReport(
        val attempted: Boolean = false,
        val ok: Boolean = true,
        val message: String = "",
        val skipped: Boolean = false,
    )

    /** 自动同步的动作判定（纯函数，便于单测） */
    enum class Action { NOOP, PUSH, PULL, MERGE }

    // ---------------------------------------------------------------- 手动：上传 / 恢复

    /**
     * 手动「上传到云端」：强制用本机设置覆盖云端（忽略冲突）。
     * 会先尽力读取云端当前版本号，新版本号 = max(云端版本, 本机已同步版本) + 1；读不到时按本机版本 +1。
     * 返回更新了同步记录（版本号/基线/上次同步时间）的新状态；失败抛异常。
     */
    fun upload(
        ctx: Context,
        state: AppState,
        cfg: WebDavConfig,
        now: Long = System.currentTimeMillis(),
    ): AppState {
        val store = SettingsStore(ctx)
        val c = normalizeCfg(cfg)
        requireSyncReady(c, "上传")
        val remoteRev = runCatching { fetchRemote(c)?.meta?.rev ?: 0 }.getOrDefault(0)
        val rev = maxOf(remoteRev, c.syncedRev) + 1
        val planet = planetOf(store, state)
        val msg = "手动上传成功（版本 v$rev）"
        return push(
            store = store,
            state = state,
            cfg = c,
            rev = rev,
            now = now,
            planet = planet,
            deviceId = store.deviceId(),
            deviceName = deviceName(),
            message = msg,
        )
    }

    /**
     * 手动「从云端恢复」：强制用云端设置覆盖本机（忽略冲突），并更新同步记录。
     * 返回应用后的新状态与摘要；失败抛异常。
     */
    fun download(
        ctx: Context,
        current: AppState,
        cfg: WebDavConfig,
        now: Long = System.currentTimeMillis(),
    ): SettingsTransfer.ImportOutcome {
        val store = SettingsStore(ctx)
        val c = normalizeCfg(cfg)
        requireSyncReady(c, "解密")
        val doc = fetchRemote(c)
            ?: throw WebDavException("云端还没有同步文件（HTTP 404），请先上传")
        return pull(
            ctx = ctx,
            store = store,
            current = current,
            cfg = c,
            doc = doc,
            now = now,
            message = "手动恢复成功（版本 v${doc.meta.rev}）",
        )
    }

    // ---------------------------------------------------------------- 自动同步调度

    /** 距上次尝试是否已到达同步间隔；从未尝试、时间回拨时视为到期 */
    fun isDue(lastAttemptAt: Long, intervalMinutes: Int, now: Long): Boolean {
        val interval = WebDavConfig.normalizeInterval(intervalMinutes) * 60_000L
        if (lastAttemptAt <= 0L || lastAttemptAt > now) return true
        return now - lastAttemptAt >= interval
    }

    /** 下一次自动同步时间（毫秒）；未开启/未配置完整时返回 0，从未尝试时返回 0（界面显示「即将同步」） */
    fun nextDueAt(state: AppState): Long {
        val cfg = state.webDav
        if (!cfg.autoSync || cfg.url.isBlank() || cfg.syncPassword.isBlank()) return 0L
        if (cfg.lastAttemptAt <= 0L) return 0L
        return cfg.lastAttemptAt + WebDavConfig.normalizeInterval(cfg.syncIntervalMinutes) * 60_000L
    }

    /**
     * 自动同步动作判定：
     * @param hasBaseline 本机是否已与云端建立过同步基线
     * @param localChanged 本机当前内容指纹 != 基线指纹
     * @param remoteChanged 云端版本号 != 已同步版本，或云端内容指纹 != 上次同步时的云端指纹
     */
    fun decide(
        hasBaseline: Boolean,
        localChanged: Boolean,
        remoteChanged: Boolean,
    ): Action = when {
        !hasBaseline -> Action.PULL
        !localChanged && !remoteChanged -> Action.NOOP
        localChanged && !remoteChanged -> Action.PUSH
        !localChanged && remoteChanged -> Action.PULL
        else -> Action.MERGE
    }

    /**
     * 自动同步检查入口（App 前台循环与 VPN 前台服务循环每 20 秒调用一次，内部同步互斥）。
     * 未开启自动同步、配置不完整或未到间隔时直接跳过。
     */
    @Synchronized
    fun tick(ctx: Context, now: Long = System.currentTimeMillis()): TickReport {
        val store = SettingsStore(ctx)
        val state = store.load()
        val cfg = state.webDav
        if (!cfg.autoSync) return TickReport(skipped = true, message = "自动同步未开启")
        if (cfg.url.isBlank() || cfg.syncPassword.isBlank()) {
            return TickReport(skipped = true, message = "自动同步未配置完整（需要 WebDAV 地址与同步密码）")
        }
        if (!isDue(cfg.lastAttemptAt, cfg.syncIntervalMinutes, now)) {
            return TickReport(skipped = true, message = "未到同步间隔")
        }
        return try {
            val c = normalizeCfg(cfg)
            val beforeFp = fingerprintOf(state, planetOf(store, state))
            val outcome = autoSyncOnce(ctx, store, state, c, now)
            val next = outcome.state
            // 同步期间用户可能改了本机设置：上传/无改动路径只更新同步记录，保留最新本机设置
            val saved = if (outcome.remoteApplied) {
                next
            } else {
                val fresh = store.load()
                val freshFp = fingerprintOf(fresh, planetOf(store, fresh))
                if (freshFp == beforeFp) next else fresh.copy(webDav = next.webDav)
            }
            store.save(saved)
            AppLog.i(TAG, "auto sync: ${next.webDav.lastSyncMessage}")
            TickReport(attempted = true, ok = true, message = next.webDav.lastSyncMessage)
        } catch (t: Throwable) {
            val msg = "自动同步失败：${syncErrorText(t)}"
            runCatching {
                store.save(
                    state.copy(
                        webDav = cfg.copy(
                            lastAttemptAt = now,
                            lastSyncOk = false,
                            lastSyncMessage = msg,
                        )
                    )
                )
            }
            AppLog.w(TAG, msg)
            TickReport(attempted = true, ok = false, message = msg)
        }
    }

    // ---------------------------------------------------------------- 自动同步核心

    private data class AutoOutcome(val state: AppState, val remoteApplied: Boolean)

    private fun autoSyncOnce(
        ctx: Context,
        store: SettingsStore,
        state: AppState,
        cfg: WebDavConfig,
        now: Long,
    ): AutoOutcome {
        val planet = planetOf(store, state)
        val localBackup = backupOf(state, planet)
        val localFp = SyncMerge.fingerprint(localBackup)
        val doc = fetchRemote(cfg)

        // 云端没有同步文件：首次上传本机设置
        if (doc == null) {
            val rev = cfg.syncedRev.coerceAtLeast(0) + 1
            val pushed = push(
                store, state, cfg, rev, now, planet,
                store.deviceId(), deviceName(),
                "自动同步：云端无同步文件，已上传本机设置（v$rev）",
            )
            return AutoOutcome(pushed, remoteApplied = false)
        }

        val remoteFp = SyncMerge.fingerprint(doc.backup)
        val hasBaseline = cfg.syncedRev != 0 || cfg.baseFingerprint.isNotEmpty() || cfg.remoteFingerprint.isNotEmpty()

        // 新设备 / 首次开启自动同步：采用云端设置，避免本机旧设置覆盖云端
        if (!hasBaseline) {
            if (remoteFp == localFp) {
                val c = cfg.copy(
                    syncedRev = doc.meta.rev,
                    baseFingerprint = localFp,
                    remoteFingerprint = remoteFp,
                    lastSyncAt = now,
                    lastAttemptAt = now,
                    lastSyncOk = true,
                    lastSyncMessage = "自动同步：已与云端一致（v${doc.meta.rev}）",
                )
                store.saveSyncBase(doc.raw)
                return AutoOutcome(state.copy(webDav = c), remoteApplied = false)
            }
            val pulled = pull(
                ctx, store, state, cfg, doc, now,
                "自动同步：首次同步已采用云端设置（v${doc.meta.rev}）",
            )
            return AutoOutcome(pulled.state, remoteApplied = true)
        }

        val localChanged = localFp != cfg.baseFingerprint
        val remoteChanged = doc.meta.rev != cfg.syncedRev || remoteFp != cfg.remoteFingerprint
        return when (decide(true, localChanged, remoteChanged)) {
            Action.NOOP -> {
                val c = cfg.copy(
                    lastAttemptAt = now,
                    lastSyncOk = true,
                    lastSyncMessage = "自动同步：已是最新（v${doc.meta.rev}）",
                )
                AutoOutcome(state.copy(webDav = c), remoteApplied = false)
            }

            Action.PUSH -> {
                val rev = maxOf(doc.meta.rev, cfg.syncedRev) + 1
                val pushed = push(
                    store, state, cfg, rev, now, planet,
                    store.deviceId(), deviceName(),
                    "自动同步：已上传本机改动（v$rev）",
                )
                AutoOutcome(pushed, remoteApplied = false)
            }

            Action.PULL -> {
                val pulled = pull(
                    ctx, store, state, cfg, doc, now,
                    "自动同步：已拉取云端更新（v${doc.meta.rev}）",
                )
                AutoOutcome(pulled.state, remoteApplied = true)
            }

            Action.MERGE -> mergeAndSync(ctx, store, state, cfg, doc, localBackup, remoteFp, now)
        }
    }

    private fun mergeAndSync(
        ctx: Context,
        store: SettingsStore,
        state: AppState,
        cfg: WebDavConfig,
        doc: RemoteDoc,
        localBackup: SettingsTransfer.Backup,
        remoteFp: String,
        now: Long,
    ): AutoOutcome {
        val baseRaw = store.loadSyncBase()
        val base = baseRaw.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { SettingsTransfer.decode(raw) }.getOrNull()
        }
        // 缺少可用基线：无法三方合并，采用云端设置（下一次本机改动会整体上传）
        if (base == null) {
            val pulled = pull(
                ctx, store, state, cfg, doc, now,
                "自动同步：两端都有改动且缺少基线，已采用云端设置（v${doc.meta.rev}）",
            )
            return AutoOutcome(pulled.state, remoteApplied = true)
        }

        val merge = SyncMerge.merge(base, localBackup, doc.backup)
        val conflictNote = if (merge.conflicts.isEmpty()) "" else {
            "；同一项两端都有改动，已保留本机：" + merge.conflicts.joinToString("、")
        }
        // 合并结果与云端一致（本机改动已被云端包含）：直接应用云端即可收敛
        if (SyncMerge.fingerprint(merge.backup) == remoteFp) {
            val pulled = pull(
                ctx, store, state, cfg, doc, now,
                "自动同步：已合并两端改动，与云端一致（v${doc.meta.rev}）",
            )
            return AutoOutcome(pulled.state, remoteApplied = true)
        }

        // 先把合并结果应用到本机，再上传（rev+1）
        val applied = SettingsTransfer.applyBackup(ctx, state, merge.backup).state
        val appliedPlanet = planetOf(store, applied)
        val rev = maxOf(doc.meta.rev, cfg.syncedRev) + 1
        val pushed = push(
            store, applied, cfg, rev, now, appliedPlanet,
            store.deviceId(), deviceName(),
            "自动同步：已合并两端改动并上传（v$rev）$conflictNote",
        )
        return AutoOutcome(pushed, remoteApplied = false)
    }

    // ---------------------------------------------------------------- 上传 / 拉取公共实现

    private fun push(
        store: SettingsStore,
        state: AppState,
        cfg: WebDavConfig,
        rev: Int,
        now: Long,
        planet: ByteArray?,
        deviceId: String,
        deviceName: String,
        message: String,
    ): AppState {
        requireSyncReady(cfg, "上传")
        val payload = encodeDoc(state, planet, Meta(rev, now, deviceId, deviceName))
        val bytes = payload.toByteArray(Charsets.UTF_8)
        WebDavClient.put(cfg.url, cfg.username, cfg.password, bytes)
        val fp = SyncMerge.fingerprint(backupOf(state, planet))
        store.saveSyncBase(payload)
        AppLog.i(TAG, "uploaded encrypted settings v$rev (${bytes.size} bytes) to ${cfg.url}")
        return state.copy(
            webDav = cfg.copy(
                syncedRev = rev,
                baseFingerprint = fp,
                remoteFingerprint = fp,
                lastSyncAt = now,
                lastAttemptAt = now,
                lastSyncOk = true,
                lastSyncMessage = message,
            )
        )
    }

    private fun pull(
        ctx: Context,
        store: SettingsStore,
        current: AppState,
        cfg: WebDavConfig,
        doc: RemoteDoc,
        now: Long,
        message: String,
    ): SettingsTransfer.ImportOutcome {
        val outcome = SettingsTransfer.applyBackup(ctx, current, doc.backup)
        val applied = outcome.state
        val fp = fingerprintOf(applied, planetOf(store, applied))
        val remoteFp = SyncMerge.fingerprint(doc.backup)
        val newState = applied.copy(
            webDav = cfg.copy(
                syncedRev = doc.meta.rev,
                baseFingerprint = fp,
                remoteFingerprint = remoteFp,
                lastSyncAt = now,
                lastAttemptAt = now,
                lastSyncOk = true,
                lastSyncMessage = message,
            )
        )
        store.saveSyncBase(doc.raw)
        AppLog.i(TAG, "applied remote settings v${doc.meta.rev}: ${outcome.summary}")
        return outcome.copy(state = newState)
    }

    // ---------------------------------------------------------------- 云端读取与编解码

    /** 读取云端同步文档；文件不存在（HTTP 404）返回 null，其它错误抛出 */
    private fun fetchRemote(cfg: WebDavConfig): RemoteDoc? {
        val bytes = try {
            WebDavClient.get(cfg.url, cfg.username, cfg.password)
        } catch (e: WebDavNotFoundException) {
            return null
        }
        val raw = bytes.toString(Charsets.UTF_8)
        val json = SyncCrypto.decrypt(raw, cfg.syncPassword)
        val backup = SettingsTransfer.decode(json)
        val metaMap = SettingsTransfer.readSyncMeta(json)
        val meta = Meta(
            rev = (metaMap?.get(KEY_REV)?.let { intOf(it) } ?: 0).coerceAtLeast(0),
            updatedAt = metaMap?.get(KEY_UPDATED_AT)?.let { longOf(it) } ?: 0L,
            device = metaMap?.get(KEY_DEVICE)?.toString().orEmpty(),
            deviceName = metaMap?.get(KEY_DEVICE_NAME)?.toString().orEmpty(),
        )
        return RemoteDoc(backup, json, meta)
    }

    private fun encodeDoc(state: AppState, planet: ByteArray?, meta: Meta): String {
        val sync = linkedMapOf<String, Any?>(
            KEY_REV to meta.rev,
            KEY_UPDATED_AT to meta.updatedAt,
            KEY_DEVICE to meta.device,
            KEY_DEVICE_NAME to meta.deviceName,
        )
        return SettingsTransfer.encode(state, planet, meta.updatedAt, sync)
    }

    // ---------------------------------------------------------------- 辅助

    private fun normalizeCfg(cfg: WebDavConfig): WebDavConfig = cfg.copy(
        url = WebDavClient.validateUrl(cfg.url),
        username = cfg.username.trim(),
        syncIntervalMinutes = WebDavConfig.normalizeInterval(cfg.syncIntervalMinutes),
    )

    private fun requireSyncReady(cfg: WebDavConfig, action: String) {
        if (cfg.syncPassword.isBlank()) {
            throw WebDavException("请先设置同步密码（用于${if (action == "上传") "加密" else "解密"}云端数据）")
        }
    }

    private fun deviceName(): String = runCatching { Build.MODEL }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Android"

    /** 读取本机自定义 PLANET（仅开启自定义且文件存在时） */
    private fun planetOf(store: SettingsStore, state: AppState): ByteArray? =
        if (state.useCustomPlanet && store.hasPlanet()) {
            runCatching { store.planetFile().readBytes() }.getOrNull()
        } else {
            null
        }

    /** 本机设置 → 规范化导出结构（与上传内容一致；exportedAt=0 保证不含当前时间） */
    private fun backupOf(state: AppState, planet: ByteArray?): SettingsTransfer.Backup =
        SettingsTransfer.decode(SettingsTransfer.encode(state, planet, 0L))

    private fun fingerprintOf(state: AppState, planet: ByteArray?): String =
        SyncMerge.fingerprint(backupOf(state, planet))

    private fun intOf(v: Any?): Int? = when (v) {
        is Number -> v.toInt()
        is String -> v.trim().toIntOrNull()
        else -> null
    }

    private fun longOf(v: Any?): Long = when (v) {
        is Number -> v.toLong()
        is String -> v.trim().toLongOrNull() ?: 0L
        else -> 0L
    }

    private fun syncErrorText(t: Throwable): String =
        t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
}
