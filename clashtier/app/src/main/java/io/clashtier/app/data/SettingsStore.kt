package io.clashtier.app.data

import android.content.Context
import io.clashtier.app.routing.MatchKind
import io.clashtier.app.routing.PolicyRule
import io.clashtier.app.routing.RouteTarget
import io.clashtier.app.routing.RoutingSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** SharedPreferences + JSON 的简单持久化。配置量小（单份 YAML + 若干网络/策略），不引入 Room。 */
class SettingsStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): AppState {
        val raw = prefs.getString(KEY_STATE, null) ?: return AppState()
        return runCatching { decode(JSONObject(raw)) }.getOrElse { AppState() }
    }

    fun save(state: AppState) {
        prefs.edit().putString(KEY_STATE, encode(state).toString()).apply()
    }

    // ---------------------------------------------------------------- 云同步本地辅助数据（1.0.5）

    /** 最近一次同步成功时的设置基线（明文 JSON，仅本机保存，用于多端冲突三方合并） */
    fun loadSyncBase(): String = prefs.getString(KEY_SYNC_BASE, "").orEmpty()

    fun saveSyncBase(json: String) {
        prefs.edit().putString(KEY_SYNC_BASE, json).apply()
    }

    /** 本机安装标识（随机生成，随同步数据上报，仅用于在云端元数据里区分来源设备） */
    fun deviceId(): String {
        prefs.getString(KEY_DEVICE_ID, null)?.takeIf { it.isNotBlank() }?.let { return it }
        val id = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        prefs.edit().putString(KEY_DEVICE_ID, id).apply()
        return id
    }

    // ---------------------------------------------------------------- PLANET

    fun planetFile(): File = File(appContext.filesDir, "planet.custom")

    /** 与 ZerotierFix 的校验一致：首字节 0x01（World type = planet），且不超过 libzt 的 roots 缓冲区上限 4096 */
    fun savePlanet(bytes: ByteArray): Boolean {
        if (!isValidPlanet(bytes)) return false
        planetFile().writeBytes(bytes)
        return true
    }

    fun deletePlanet() {
        planetFile().delete()
    }

    fun hasPlanet(): Boolean = planetFile().let { it.isFile && isValidPlanet(it.readBytes()) }

    // ---------------------------------------------------------------- JSON

    private fun encode(s: AppState): JSONObject = JSONObject().apply {
        put("profiles", JSONArray().apply {
            for (p in s.profiles) put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("url", p.url)
                put("yaml", p.yaml)
                put("updatedAt", p.updatedAt)
                put("fetchedAt", p.fetchedAt)
                put("lastError", p.lastError)
            })
        })
        put("activeProfileId", s.activeProfileId)
        put("autoUpdateMinutes", s.autoUpdateMinutes)
        // 旧字段仍同步写入当前配置，降级安装旧版时仍可读取当前配置
        put("profileName", s.profileName)
        put("profileYaml", s.profileYaml)
        put("useCustomPlanet", s.useCustomPlanet)
        put("tunStack", s.tunStack)
        put("clashIpv6", s.clashIpv6)
        put("ztIpv6", s.ztIpv6)
        put("ztMihomo", s.ztMihomo)
        put("logLevel", normalizeLogLevel(s.logLevel))
        put("allowIpv6", s.clashIpv6) // 兼容 1.0.0 字段
        put("ztNetworks", JSONArray().apply {
            for (n in s.ztNetworks) put(JSONObject().apply {
                put("networkId", n.hexId)
                put("name", n.name)
                put("enabled", n.enabled)
                put("dnsServers", JSONArray(n.dnsServers))
                put("dnsDomains", JSONArray(n.dnsDomains))
            })
        })
        put("moons", JSONArray().apply {
            for (m in s.moons) put(JSONObject().apply {
                put("worldId", IdCodec.toHex(m.worldId))
                put("seed", IdCodec.toHex(m.seed))
                put("name", m.name)
            })
        })
        put("bypassPackages", JSONArray(s.bypassPackages))
        put("webDav", JSONObject().apply {
            put("url", s.webDav.url)
            put("username", s.webDav.username)
            put("password", s.webDav.password)
            put("syncPassword", s.webDav.syncPassword)
            put("lastSyncAt", s.webDav.lastSyncAt)
            put("autoSync", s.webDav.autoSync)
            put("syncIntervalMinutes", s.webDav.syncIntervalMinutes)
            put("syncedRev", s.webDav.syncedRev)
            put("baseFingerprint", s.webDav.baseFingerprint)
            put("remoteFingerprint", s.webDav.remoteFingerprint)
            put("lastAttemptAt", s.webDav.lastAttemptAt)
            put("lastSyncOk", s.webDav.lastSyncOk)
            put("lastSyncMessage", s.webDav.lastSyncMessage)
        })
        put("routing", JSONObject().apply {
            put("defaultPriority", s.routing.defaultPriority.name)
            put("ztProxyName", s.routing.ztProxyName)
            put("policies", JSONArray().apply {
                for (p in s.routing.policies) put(JSONObject().apply {
                    put("id", p.id)
                    put("enabled", p.enabled)
                    put("kind", p.kind.name)
                    put("value", p.value)
                    put("target", p.target.name)
                    put("clashTarget", p.clashTarget ?: JSONObject.NULL)
                    put("note", p.note)
                })
            })
        })
    }

    private fun decode(o: JSONObject): AppState {
        val routingObj = o.optJSONObject("routing") ?: JSONObject()
        val policies = ArrayList<PolicyRule>()
        routingObj.optJSONArray("policies")?.let { arr ->
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                policies.add(
                    PolicyRule(
                        id = p.optString("id", "p$i"),
                        enabled = p.optBoolean("enabled", true),
                        kind = enumOr(MatchKind.CIDR, p.optString("kind")),
                        value = p.optString("value"),
                        target = enumOr(RouteTarget.ZERO_TIER, p.optString("target")),
                        clashTarget = p.optString("clashTarget").takeIf { it.isNotBlank() && it != "null" },
                        note = p.optString("note"),
                    )
                )
            }
        }
        val networks = ArrayList<ZtNetworkConfig>()
        o.optJSONArray("ztNetworks")?.let { arr ->
            for (i in 0 until arr.length()) {
                val n = arr.optJSONObject(i) ?: continue
                val id = IdCodec.parse(n.optString("networkId")) ?: continue
                networks.add(
                    ZtNetworkConfig(
                        networkId = id,
                        name = n.optString("name"),
                        enabled = n.optBoolean("enabled", true),
                        dnsServers = n.optJSONArray("dnsServers").strings(),
                        dnsDomains = n.optJSONArray("dnsDomains").strings(),
                    )
                )
            }
        }
        val moons = ArrayList<MoonConfig>()
        o.optJSONArray("moons")?.let { arr ->
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val w = IdCodec.parse(m.optString("worldId")) ?: continue
                val seed = IdCodec.parse(m.optString("seed")) ?: continue
                moons.add(MoonConfig(w, seed, m.optString("name")))
            }
        }
        val profiles = ArrayList<ClashProfile>()
        o.optJSONArray("profiles")?.let { arr ->
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                val id = p.optString("id").takeIf { it.isNotBlank() } ?: "p$i"
                val yaml = p.optString("yaml").ifBlank { AppState.DEFAULT_PROFILE }
                profiles.add(
                    ClashProfile(
                        id = id,
                        name = p.optString("name").ifBlank { "配置 ${i + 1}" },
                        url = p.optString("url"),
                        yaml = yaml,
                        updatedAt = p.optLong("updatedAt", 0L),
                        fetchedAt = p.optLong("fetchedAt", 0L),
                        lastError = p.optString("lastError"),
                    )
                )
            }
        }
        if (profiles.isEmpty()) {
            // 1.0.1 及以前的单配置结构：profileName + profileYaml → 迁移为一个配置
            profiles.add(
                ClashProfile(
                    id = AppState.DEFAULT_PROFILE_ID,
                    name = o.optString("profileName", "默认配置").ifBlank { "默认配置" },
                    yaml = o.optString("profileYaml").ifBlank { AppState.DEFAULT_PROFILE },
                )
            )
        }
        val activeId = o.optString("activeProfileId").takeIf { id -> profiles.any { it.id == id } }
            ?: profiles.first().id
        val autoMinutes = o.optInt("autoUpdateMinutes", 0).coerceIn(0, AppState.MAX_AUTO_UPDATE_MINUTES)
        return AppState(
            profiles = profiles,
            activeProfileId = activeId,
            autoUpdateMinutes = autoMinutes,
            ztNetworks = networks,
            moons = moons,
            useCustomPlanet = o.optBoolean("useCustomPlanet", false),
            routing = RoutingSettings(
                defaultPriority = enumOr(RouteTarget.ZERO_TIER, routingObj.optString("defaultPriority")),
                policies = policies,
                ztProxyName = routingObj.optString("ztProxyName").ifBlank { RoutingSettings.DEFAULT_ZT_PROXY_NAME },
            ),
            // 只接受 gvisor：Android 上 App 没有 CAP_NET_RAW，system/mixed 栈建好 TUN 也转发不了任何包。
            // 旧版本默认把 "mixed" 写进了 prefs，直接忽略历史值统一归一，避免升级后仍然断网。
            tunStack = "gvisor",
            // 1.0.0 只有 allowIpv6（同时控制 Clash 与 ZT）；升级后沿用为 Clash IPv6，ZT IPv6 默认开启
            clashIpv6 = if (o.has("clashIpv6")) o.optBoolean("clashIpv6", true) else o.optBoolean("allowIpv6", true),
            ztIpv6 = o.optBoolean("ztIpv6", true),
            ztMihomo = o.optBoolean("ztMihomo", false),
            logLevel = normalizeLogLevel(o.optString("logLevel", "info")),
            bypassPackages = o.optJSONArray("bypassPackages").strings(),
            webDav = o.optJSONObject("webDav")?.let { w ->
                WebDavConfig(
                    url = w.optString("url"),
                    username = w.optString("username"),
                    password = w.optString("password"),
                    syncPassword = w.optString("syncPassword"),
                    lastSyncAt = w.optLong("lastSyncAt", 0L),
                    autoSync = w.optBoolean("autoSync", false),
                    syncIntervalMinutes = WebDavConfig.normalizeInterval(
                        w.optInt("syncIntervalMinutes", WebDavConfig.DEFAULT_SYNC_INTERVAL_MINUTES)
                    ),
                    syncedRev = w.optInt("syncedRev", 0).coerceAtLeast(0),
                    baseFingerprint = w.optString("baseFingerprint"),
                    remoteFingerprint = w.optString("remoteFingerprint"),
                    lastAttemptAt = w.optLong("lastAttemptAt", 0L),
                    lastSyncOk = w.optBoolean("lastSyncOk", true),
                    lastSyncMessage = w.optString("lastSyncMessage"),
                )
            } ?: WebDavConfig(),
        )
    }

    private fun JSONArray?.strings(): List<String> {
        if (this == null) return emptyList()
        val out = ArrayList<String>(length())
        for (i in 0 until length()) optString(i).takeIf { it.isNotBlank() }?.let { out.add(it) }
        return out
    }

    private inline fun <reified T : Enum<T>> enumOr(default: T, name: String): T =
        enumValues<T>().firstOrNull { it.name == name } ?: default

    companion object {
        const val PREFS = "clashtier"
        const val KEY_STATE = "state_v1"
        const val KEY_SYNC_BASE = "sync_base_v1"
        const val KEY_DEVICE_ID = "device_id_v1"

        const val LOG_INFO = "info"
        const val LOG_WARNING = "warning"
        const val LOG_DEBUG = "debug"
        const val LOG_OFF = "silent"

        val LOG_LEVELS = listOf(LOG_INFO, LOG_WARNING, LOG_DEBUG, LOG_OFF)

        fun normalizeLogLevel(raw: String): String {
            val v = raw.trim().lowercase()
            return when (v) {
                LOG_INFO, LOG_WARNING, LOG_DEBUG, LOG_OFF -> v
                "off", "close", "none" -> LOG_OFF
                else -> LOG_INFO
            }
        }

        fun logLevelLabel(level: String): String = when (normalizeLogLevel(level)) {
            LOG_INFO -> "信息"
            LOG_WARNING -> "警告"
            LOG_DEBUG -> "调试"
            else -> "关闭"
        }

        fun isValidPlanet(bytes: ByteArray): Boolean =
            bytes.size in 64..4096 && (bytes[0].toInt() and 0xFF) == 0x01
    }
}
