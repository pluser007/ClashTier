package io.clashtier.app.data

import android.content.Context
import io.clashtier.app.routing.MatchKind
import io.clashtier.app.routing.PolicyRule
import io.clashtier.app.routing.RouteTarget
import io.clashtier.app.routing.RoutingSettings
import io.clashtier.app.util.LogFiles
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale

/**
 * 设置导入/导出（JSON，写入与日志导出相同的目录 `手机存储/下载/ClashTier/`）。
 *
 * 导出内容（1.0.2 起）：
 *  - Clash：配置列表（id/名称/订阅地址/更新时间/fetchedAt）、当前配置、自动更新间隔（**不含 YAML 正文**）；
 *  - ZeroTier：网络列表（ID/名称/启用/DNS 服务器与域名后缀）、Moon、是否使用自定义 PLANET 及 PLANET 文件字节（Base64）；
 *  - 日志选项（日志级别）；
 *  - 路由优先级配置（默认优先级、ZT 代理名、手动策略）；
 *  - 分应用代理名单（`apps.bypassPackages`：走 ClashTier 的应用包名列表，空列表 = 所有应用）。
 *
 * 导入时按上面各块替换；Clash 配置的 YAML 不会被文件覆盖：同 id/同名配置保留本地 YAML，
 * 新增配置使用内置默认 YAML（填写了订阅地址的可随后「拉取并保存」）；
 * 旧版设置文件没有 `apps` 段时（或该段缺失），应用名单保持本地不变。
 *
 * 编码手写 JSON、解码用 SnakeYAML（JSON 是 YAML 子集），纯 Kotlin 可在 JVM 单测直接运行。
 */
object SettingsTransfer {
    const val FORMAT = "clashtier-settings"
    const val FORMAT_VERSION = 1
    const val MIME = "application/json"
    const val MAX_IMPORT_BYTES = 1024 * 1024

    data class BackupProfile(
        val id: String,
        val name: String,
        val url: String,
        val updatedAt: Long,
        val fetchedAt: Long,
    )

    data class BackupZt(
        val networks: List<ZtNetworkConfig>,
        val moons: List<MoonConfig>,
        val useCustomPlanet: Boolean,
        val planetBytes: ByteArray?,
    )

    data class Backup(
        val profiles: List<BackupProfile>,
        val activeProfileId: String,
        val autoUpdateMinutes: Int,
        val zt: BackupZt? = null,
        val logLevel: String? = null,
        val routing: RoutingSettings? = null,
        /** 分应用代理名单（包名）；null = 文件未包含该段，导入时保持本地不变 */
        val bypassPackages: List<String>? = null,
    )

    data class ImportOutcome(val state: AppState, val summary: String)

    fun fileName(now: Long = System.currentTimeMillis()): String =
        "ClashTier-settings-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now)) + ".json"

    // ---------------------------------------------------------------- encode

    /**
     * 生成设置 JSON。
     * [syncMeta] 非空时写入顶层 `sync` 段（1.0.5：仅用于 WebDAV 同步的版本号/来源设备元数据，
     * 导出文件不带该段；[decode] 不解析它，由 SettingsSync 单独读取）。
     */
    fun encode(
        state: AppState,
        planetBytes: ByteArray?,
        now: Long = System.currentTimeMillis(),
        syncMeta: Map<String, Any?>? = null,
    ): String {
        val root = LinkedHashMap<String, Any?>()
        root["format"] = FORMAT
        root["version"] = FORMAT_VERSION
        root["exportedAt"] = now
        if (syncMeta != null) root["sync"] = syncMeta

        root["clash"] = linkedMapOf(
            "activeProfileId" to state.activeProfileId,
            "autoUpdateMinutes" to state.autoUpdateMinutes,
            "profiles" to state.profiles.map { p ->
                linkedMapOf(
                    "id" to p.id,
                    "name" to p.name,
                    "url" to p.url,
                    "updatedAt" to p.updatedAt,
                    "fetchedAt" to p.fetchedAt,
                )
            },
        )

        val zt = LinkedHashMap<String, Any?>()
        zt["useCustomPlanet"] = state.useCustomPlanet
        if (state.useCustomPlanet && planetBytes != null && planetBytes.isNotEmpty()) {
            zt["planetBase64"] = Base64.getEncoder().encodeToString(planetBytes)
        }
        zt["networks"] = state.ztNetworks.map { n ->
            linkedMapOf(
                "networkId" to n.hexId,
                "name" to n.name,
                "enabled" to n.enabled,
                "dnsServers" to n.dnsServers,
                "dnsDomains" to n.dnsDomains,
            )
        }
        zt["moons"] = state.moons.map { m ->
            linkedMapOf(
                "worldId" to IdCodec.toHex(m.worldId),
                "seed" to IdCodec.toHex(m.seed),
                "name" to m.name,
            )
        }
        root["zerotier"] = zt

        root["logLevel"] = SettingsStore.normalizeLogLevel(state.logLevel)
        root["routing"] = linkedMapOf(
            "defaultPriority" to state.routing.defaultPriority.name,
            "ztProxyName" to state.routing.ztProxyName,
            "policies" to state.routing.policies.map { p ->
                linkedMapOf(
                    "id" to p.id,
                    "enabled" to p.enabled,
                    "kind" to p.kind.name,
                    "value" to p.value,
                    "target" to p.target.name,
                    "clashTarget" to p.clashTarget,
                    "note" to p.note,
                )
            },
        )
        root["apps"] = linkedMapOf(
            "bypassPackages" to state.bypassPackages.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
        )
        return toJson(root, pretty = true) + "\n"
    }

    // ---------------------------------------------------------------- decode

    fun decode(text: String): Backup {
        if (text.length > MAX_IMPORT_BYTES) error("设置文件过大（上限 1 MB）")
        val rootMap = parseMap(text)
        val fmt = rootMap["format"]?.toString()?.trim()
        if (fmt != FORMAT) error("不是 ClashTier 设置导出文件（缺少 format=$FORMAT）")
        val ver = asInt(rootMap["version"], FORMAT_VERSION)
        if (ver > FORMAT_VERSION) error("设置文件版本过新（v$ver），请升级 App")

        // ---- Clash 配置列表（无 YAML）----
        val clash = rootMap["clash"] as? Map<*, *> ?: error("设置文件缺少 clash 配置")
        val rawProfiles = clash["profiles"] as? List<*> ?: error("设置文件缺少 clash.profiles")
        val profiles = ArrayList<BackupProfile>()
        val ids = HashSet<String>()
        for ((i, item) in rawProfiles.withIndex()) {
            val o = item as? Map<*, *> ?: continue
            var id = o["id"]?.toString()?.trim().orEmpty().ifBlank { "p$i" }
            if (!ids.add(id)) {
                var k = 2
                while (!ids.add("$id-$k")) k++
                id = "$id-$k"
            }
            profiles.add(
                BackupProfile(
                    id = id,
                    name = o["name"]?.toString()?.trim().orEmpty().ifBlank { "配置 ${i + 1}" },
                    url = o["url"]?.toString()?.trim().orEmpty(),
                    updatedAt = asLong(o["updatedAt"], 0L).coerceAtLeast(0L),
                    fetchedAt = asLong(o["fetchedAt"], 0L).coerceAtLeast(0L),
                )
            )
        }
        if (profiles.isEmpty()) error("设置文件中没有任何 Clash 配置")
        val wantedActive = clash["activeProfileId"]?.toString()?.trim().orEmpty()
        val activeId = wantedActive.takeIf { id -> profiles.any { it.id == id } } ?: profiles.first().id
        val autoMinutes = asInt(clash["autoUpdateMinutes"], 0).coerceIn(0, AppState.MAX_AUTO_UPDATE_MINUTES)

        // ---- ZeroTier（自定义 PLANET / Moon / 网络 ID / DNS）----
        var zt: BackupZt? = null
        rootMap["zerotier"]?.let { section ->
            val z = section as? Map<*, *> ?: error("设置文件 zerotier 段格式错误")
            val networks = ArrayList<ZtNetworkConfig>()
            (z["networks"] as? List<*>)?.forEach { item ->
                val o = item as? Map<*, *> ?: return@forEach
                val netId = IdCodec.parse(o["networkId"]?.toString().orEmpty()) ?: return@forEach
                networks.add(
                    ZtNetworkConfig(
                        networkId = netId,
                        name = o["name"]?.toString().orEmpty(),
                        enabled = o["enabled"] as? Boolean ?: true,
                        dnsServers = stringList(o["dnsServers"]),
                        dnsDomains = stringList(o["dnsDomains"]),
                    )
                )
            }
            val moons = ArrayList<MoonConfig>()
            (z["moons"] as? List<*>)?.forEach { item ->
                val o = item as? Map<*, *> ?: return@forEach
                val world = IdCodec.parse(o["worldId"]?.toString().orEmpty()) ?: return@forEach
                val seed = IdCodec.parse(o["seed"]?.toString().orEmpty()) ?: return@forEach
                moons.add(MoonConfig(world, seed, o["name"]?.toString().orEmpty()))
            }
            val useCustomPlanet = z["useCustomPlanet"] as? Boolean ?: false
            val b64 = z["planetBase64"]?.toString()?.trim().orEmpty()
            val planetBytes: ByteArray? = if (b64.isEmpty()) null else {
                val bytes = runCatching { Base64.getDecoder().decode(b64) }.getOrElse { error("自定义 PLANET 数据损坏（Base64 无效）") }
                if (!SettingsStore.isValidPlanet(bytes)) error("自定义 PLANET 数据无效（需首字节 0x01 且 64~4096 字节）")
                bytes
            }
            zt = BackupZt(networks, moons, useCustomPlanet, planetBytes)
        }

        // ---- 日志选项 ----
        val logLevel: String? = when {
            rootMap.containsKey("logLevel") -> rootMap["logLevel"]?.toString()
            rootMap["log"] is Map<*, *> -> (rootMap["log"] as Map<*, *>)["level"]?.toString()
            else -> null
        }

        // ---- 路由优先级 ----
        var routing: RoutingSettings? = null
        rootMap["routing"]?.let { section ->
            val r = section as? Map<*, *> ?: error("设置文件 routing 段格式错误")
            val policies = ArrayList<PolicyRule>()
            (r["policies"] as? List<*>)?.forEachIndexed { i, item ->
                val p = item as? Map<*, *> ?: return@forEachIndexed
                policies.add(
                    PolicyRule(
                        id = p["id"]?.toString()?.takeIf { it.isNotBlank() } ?: "p$i",
                        enabled = p["enabled"] as? Boolean ?: true,
                        kind = enumOr(MatchKind.CIDR, p["kind"]?.toString().orEmpty()),
                        value = p["value"]?.toString().orEmpty(),
                        target = enumOr(RouteTarget.ZERO_TIER, p["target"]?.toString().orEmpty()),
                        clashTarget = p["clashTarget"]?.toString()?.takeIf { it.isNotBlank() && it != "null" },
                        note = p["note"]?.toString().orEmpty(),
                    )
                )
            }
            routing = RoutingSettings(
                defaultPriority = enumOr(RouteTarget.ZERO_TIER, r["defaultPriority"]?.toString().orEmpty()),
                policies = policies,
                ztProxyName = r["ztProxyName"]?.toString()?.takeIf { it.isNotBlank() } ?: RoutingSettings.DEFAULT_ZT_PROXY_NAME,
            )
        }

        // ---- 分应用代理名单（apps.bypassPackages）----
        var bypassPackages: List<String>? = null
        rootMap["apps"]?.let { section ->
            val a = section as? Map<*, *> ?: error("设置文件 apps 段格式错误")
            if (a.containsKey("bypassPackages")) {
                bypassPackages = stringList(a["bypassPackages"]).distinct()
            }
        }

        return Backup(profiles, activeId, autoMinutes, zt, logLevel, routing, bypassPackages)
    }

    // ---------------------------------------------------------------- sync metadata

    /** 读取设置 JSON 顶层的 `sync` 元数据段（1.0.5 同步专用）；没有或格式不对返回 null */
    fun readSyncMeta(text: String): Map<*, *>? {
        val root = runCatching { parseMap(text) }.getOrNull() ?: return null
        return root["sync"] as? Map<*, *>
    }

    // ---------------------------------------------------------------- apply

    /**
     * 把导入内容应用到当前状态：
     *  - Clash 配置列表替换为导入列表，YAML 保留本地同 id（或同名）配置的正文，新配置用默认 YAML；
     *  - ZeroTier 网络/Moon 替换；自定义 PLANET 仅在导入带有效文件或本地已有 planet 文件时启用；
     *  - 日志级别、路由优先级替换。
     */
    fun apply(current: AppState, backup: Backup, localPlanetAvailable: Boolean): AppState {
        val byId = current.profiles.associateBy { it.id }
        val byName = current.profiles.associateBy { it.name }
        val profiles = backup.profiles.map { bp ->
            val old = byId[bp.id] ?: byName[bp.name]
            ClashProfile(
                id = bp.id,
                name = bp.name,
                url = bp.url,
                yaml = old?.yaml ?: AppState.DEFAULT_PROFILE,
                updatedAt = bp.updatedAt,
                fetchedAt = bp.fetchedAt,
                lastError = "",
            )
        }
        var out = current.copy(
            profiles = profiles,
            activeProfileId = backup.activeProfileId.takeIf { id -> profiles.any { it.id == id } } ?: profiles.first().id,
            autoUpdateMinutes = backup.autoUpdateMinutes.coerceIn(0, AppState.MAX_AUTO_UPDATE_MINUTES),
        )
        backup.zt?.let { z ->
            out = out.copy(
                ztNetworks = z.networks,
                moons = z.moons,
                useCustomPlanet = z.useCustomPlanet && (z.planetBytes != null || localPlanetAvailable),
            )
        }
        backup.logLevel?.let { out = out.copy(logLevel = SettingsStore.normalizeLogLevel(it)) }
        backup.routing?.let { out = out.copy(routing = it) }
        backup.bypassPackages?.let { out = out.copy(bypassPackages = it.distinct()) }
        return out
    }

    // ---------------------------------------------------------------- file I/O

    /** 导出设置到 `下载/ClashTier/ClashTier-settings-yyyyMMdd-HHmmss.json` */
    fun exportFile(ctx: Context, state: AppState, now: Long = System.currentTimeMillis()): Result<String> = runCatching {
        val store = SettingsStore(ctx)
        val planet = if (state.useCustomPlanet && store.hasPlanet()) store.planetFile().readBytes() else null
        val content = encode(state, planet, now)
        LogFiles.writeDownload(ctx, fileName(now), content, MIME)
    }

    /** 解析并应用导入文本；自定义 PLANET 有内容时一并写入 filesDir/planet.custom */
    fun importText(ctx: Context, current: AppState, text: String): ImportOutcome =
        applyBackup(ctx, current, decode(text))

    /** 应用已解码的备份（导入设置与 WebDAV 下载恢复共用） */
    fun applyBackup(ctx: Context, current: AppState, backup: Backup): ImportOutcome {
        val store = SettingsStore(ctx)
        val z = backup.zt
        if (z != null && z.useCustomPlanet && z.planetBytes != null) {
            if (!store.savePlanet(z.planetBytes)) error("自定义 PLANET 保存失败")
        }
        val applied = apply(current, backup, store.hasPlanet())
        val notes = ArrayList<String>()
        notes.add("Clash 配置 ${backup.profiles.size} 个")
        z?.let {
            notes.add("ZT 网络 ${it.networks.size} 个")
            if (it.moons.isNotEmpty()) notes.add("Moon ${it.moons.size} 个")
            if (it.useCustomPlanet) {
                if (!applied.useCustomPlanet) notes.add("缺少自定义 PLANET 文件，已改用官方 PLANET")
                else notes.add("自定义 PLANET")
            }
        }
        notes.add("日志级别 ${SettingsStore.logLevelLabel(applied.logLevel)}")
        backup.routing?.let { notes.add("路由策略 ${it.policies.size} 条") }
        backup.bypassPackages?.let {
            notes.add(if (it.isEmpty()) "应用名单：未选择（所有应用）" else "应用名单 ${it.size} 个")
        }
        return ImportOutcome(applied, notes.joinToString("，"))
    }

    // ---------------------------------------------------------------- helpers

    private fun parseMap(text: String): Map<*, *> {
        val loader = LoaderOptions().apply {
            isAllowDuplicateKeys = true
            codePointLimit = MAX_IMPORT_BYTES
            maxAliasesForCollections = 32
        }
        val loaded = runCatching { Yaml(SafeConstructor(loader)).load<Any?>(text) }
            .getOrElse { error("解析设置文件失败：${it.message ?: "格式错误"}") }
            ?: error("设置文件为空")
        return loaded as? Map<*, *> ?: error("设置文件格式错误（顶层应为 JSON 对象）")
    }

    private fun asLong(v: Any?, def: Long): Long = when (v) {
        is Number -> v.toLong()
        is String -> v.trim().toLongOrNull() ?: def
        else -> def
    }

    private fun asInt(v: Any?, def: Int): Int = when (v) {
        is Number -> v.toInt()
        is String -> v.trim().toIntOrNull() ?: def
        else -> def
    }

    private fun stringList(v: Any?): List<String> {
        val list = v as? List<*> ?: return emptyList()
        return list.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
    }

    private inline fun <reified T : Enum<T>> enumOr(default: T, name: String): T =
        enumValues<T>().firstOrNull { it.name == name } ?: default

    // ---------------------------------------------------------------- minimal JSON writer

    private fun toJson(v: Any?, pretty: Boolean, depth: Int = 0): String {
        return when (v) {
            null -> "null"
            is String -> quote(v)
            is Boolean -> if (v) "true" else "false"
            is Number -> v.toString()
            is Map<*, *> -> {
                if (v.isEmpty()) "{}" else {
                    val indent = if (pretty) "\n" + "  ".repeat(depth + 1) else ""
                    val sep = if (pretty) ": " else ":"
                    val close = if (pretty) "\n" + "  ".repeat(depth) else ""
                    v.entries.joinToString(if (pretty) ",\n" else ",", "{${indent}", "$close}") { (k, value) ->
                        quote(k.toString()) + sep + toJson(value, pretty, depth + 1)
                    }
                }
            }
            is Collection<*> -> {
                if (v.isEmpty()) "[]" else {
                    val indent = if (pretty) "\n" + "  ".repeat(depth + 1) else ""
                    val close = if (pretty) "\n" + "  ".repeat(depth) else ""
                    v.joinToString(if (pretty) ",\n" else ",", "[$indent", "$close]") { toJson(it, pretty, depth + 1) }
                }
            }
            else -> quote(v.toString())
        }
    }

    private fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append(String.format(Locale.US, "\\u%04x", c.code)) else sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }
}
