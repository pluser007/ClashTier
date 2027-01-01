package io.clashtier.app.data

import io.clashtier.app.routing.MatchKind
import io.clashtier.app.routing.PolicyRule
import io.clashtier.app.routing.RouteTarget
import io.clashtier.app.routing.RoutingSettings
import java.util.Locale

/**
 * ZeroTier 的 64 位 ID（Network ID / World ID / Seed）在配置里统一用 16 位小写十六进制保存。
 * 兼容旧版把 Long 直接 toString() 存成十进制（含负数）的形式。
 */
object IdCodec {
    fun toHex(id: Long): String = String.format(Locale.US, "%016x", id)

    /** 解析 16 位十六进制（或带 0x 前缀）、以及旧版十进制（可带负号）字符串 */
    fun parse(text: String): Long? {
        val s = text.trim().lowercase().removePrefix("0x")
        if (s.isEmpty()) return null
        if (s.startsWith("-")) return s.toLongOrNull()
        if (s.length == 16 && s.all { it in '0'..'9' || it in 'a'..'f' }) {
            return s.toULongOrNull(16)?.toLong()
        }
        // 旧版保存的十进制正数（通常 18~19 位）
        s.toLongOrNull()?.let { return it }
        return s.toULongOrNull(16)?.toLong()
    }
}

/** 一个已保存的 ZeroTier 网络 */
data class ZtNetworkConfig(
    val networkId: Long,
    val name: String = "",
    val enabled: Boolean = true,
    /** libzt 不会自动应用 controller 下发的 DNS，这里由用户手动填写 */
    val dnsServers: List<String> = emptyList(),
    val dnsDomains: List<String> = emptyList(),
) {
    val hexId: String get() = IdCodec.toHex(networkId)
}

/** Moon（自定义根节点）配置 */
data class MoonConfig(val worldId: Long, val seed: Long, val name: String = "")

/**
 * WebDAV 云同步配置（1.0.4 起，1.0.5 加入自动同步）。
 * 连接信息（地址/用户名/密码）与同步密码只保存在本机 SharedPreferences，不随设置导出、也不上传到云端。
 * 同步内容与「导出设置」相同，上传前用 [syncPassword] 加密（见 SyncCrypto）。
 * 自动同步的版本号与内容指纹也仅保存在本机，用于多台客户端之间判断谁有新改动以及三方合并。
 */
data class WebDavConfig(
    /** 完整文件地址，例如 https://dav.example.com/dav/ClashTier/clashtier-sync.json */
    val url: String = "",
    val username: String = "",
    val password: String = "",
    /** 用户自行设定的同步数据加密密码；遗忘后云端旧文件无法解密，可重新设定再上传覆盖 */
    val syncPassword: String = "",
    /** 最近一次同步成功（上传、恢复或自动同步）的时间（毫秒） */
    val lastSyncAt: Long = 0L,
    /** 自动同步开关：开启后在 App 打开或 VPN 连接期间按间隔自动拉取/上传 */
    val autoSync: Boolean = false,
    /** 自动同步间隔（分钟），范围 [MIN_SYNC_INTERVAL_MINUTES]..[MAX_SYNC_INTERVAL_MINUTES] */
    val syncIntervalMinutes: Int = DEFAULT_SYNC_INTERVAL_MINUTES,
    /** 本机已同步到的云端文档版本号；0 表示尚未与云端建立基线 */
    val syncedRev: Int = 0,
    /** 最近一次同步成功时本机设置内容指纹（忽略 YAML 与订阅时间戳），用于判断本机是否有未同步改动 */
    val baseFingerprint: String = "",
    /** 最近一次同步成功时云端文档内容指纹，用于识别旧客户端/强制上传导致的版本号未变覆盖 */
    val remoteFingerprint: String = "",
    /** 最近一次自动同步尝试时间（毫秒）；失败也记录，避免频繁重试 */
    val lastAttemptAt: Long = 0L,
    /** 最近一次自动同步是否成功 */
    val lastSyncOk: Boolean = true,
    /** 最近一次自动同步/手动同步的结果说明（界面展示） */
    val lastSyncMessage: String = "",
) {
    companion object {
        const val MIN_SYNC_INTERVAL_MINUTES = 1
        const val MAX_SYNC_INTERVAL_MINUTES = 1440
        const val DEFAULT_SYNC_INTERVAL_MINUTES = 15

        fun normalizeInterval(minutes: Int): Int =
            minutes.coerceIn(MIN_SYNC_INTERVAL_MINUTES, MAX_SYNC_INTERVAL_MINUTES)
    }
}

/** 一个已保存的 Clash 配置（多配置切换与定时订阅更新的基本单元） */
data class ClashProfile(
    val id: String,
    val name: String,
    val url: String = "",
    val yaml: String = AppState.DEFAULT_PROFILE,
    /** 内容最近一次成功更新（拉取或编辑保存）的时间（毫秒） */
    val updatedAt: Long = 0L,
    /** 最近一次尝试拉取订阅的时间（成功或失败，毫秒）；0 表示从未拉取 */
    val fetchedAt: Long = 0L,
    /** 最近一次拉取失败原因（成功后清空） */
    val lastError: String = "",
)

data class AppState(
    val profiles: List<ClashProfile> = listOf(ClashProfile(id = DEFAULT_PROFILE_ID, name = "默认配置")),
    val activeProfileId: String = DEFAULT_PROFILE_ID,
    /** 自动更新间隔（分钟）；0 = 关闭。对填写了订阅地址的配置生效 */
    val autoUpdateMinutes: Int = 0,
    val ztNetworks: List<ZtNetworkConfig> = emptyList(),
    val moons: List<MoonConfig> = emptyList(),
    /** 是否使用自定义 PLANET（走 filesDir/planet.custom） */
    val useCustomPlanet: Boolean = false,
    val routing: RoutingSettings = RoutingSettings(),
    /**
     * 传给 mihomo 的 TUN 栈：system / gvisor / mixed。
     * Android 上 App 没有 CAP_NET_RAW，sing-tun 的 system / mixed 栈无法转发任何流量
     * （表现为"已连接"但 Clash 代理和 ZeroTier 全都不通），只有 gvisor 用户态栈可用。
     */
    val tunStack: String = "gvisor",
    /** Clash（TUN/mihomo）是否启用 IPv6：控制 TUN 的 v6 地址/路由/DNS 与 mihomo 的 ipv6 开关 */
    val clashIpv6: Boolean = true,
    /** ZeroTier（libzt/SOCKS 桥）是否允许 IPv6：关闭后拒绝所有 v6 目标、不上报 v6 地址 */
    val ztIpv6: Boolean = true,
    /**
     * 实验开关：ZeroTier 拨号链改由 mihomo 内置 zerotier 出站完成
     * （不再启动 libzt 节点 / SOCKS5 桥；每个网络独立出站与身份目录）。
     */
    val ztMihomo: Boolean = false,
    /** mihomo 日志级别：debug / info / warning / silent（UI 上的「关闭」对应 silent） */
    val logLevel: String = "info",
    /** 额外绕过 VPN 的包名（本 App 自身永远绕过） */
    val bypassPackages: List<String> = emptyList(),
    /** WebDAV 云同步的连接信息与同步密码（仅本地保存） */
    val webDav: WebDavConfig = WebDavConfig(),
) {
    /** 当前使用的配置；profiles 为空或 activeProfileId 失效时回退到第一个（或内置默认配置） */
    val activeProfile: ClashProfile
        get() = profiles.firstOrNull { it.id == activeProfileId }
            ?: profiles.firstOrNull()
            ?: ClashProfile(id = DEFAULT_PROFILE_ID, name = "默认配置")

    /** 兼容既有调用：当前配置的名称 / YAML */
    val profileName: String get() = activeProfile.name
    val profileYaml: String get() = activeProfile.yaml

    fun updateProfile(id: String, transform: (ClashProfile) -> ClashProfile): AppState =
        copy(profiles = profiles.map { if (it.id == id) transform(it) else it })

    fun updateActive(transform: (ClashProfile) -> ClashProfile): AppState =
        updateProfile(activeProfile.id, transform)

    fun addProfile(profile: ClashProfile, makeActive: Boolean = true): AppState = copy(
        profiles = profiles + profile,
        activeProfileId = if (makeActive) profile.id else activeProfileId,
    )

    /** 删除配置；只剩最后一个时不做改动。删掉当前配置时自动切到剩余的第一个 */
    fun removeProfile(id: String): AppState {
        if (profiles.size <= 1) return this
        val rest = profiles.filterNot { it.id == id }
        if (rest.isEmpty()) return this
        val newActive = if (activeProfileId == id || rest.none { it.id == activeProfileId }) rest.first().id else activeProfileId
        return copy(profiles = rest, activeProfileId = newActive)
    }

    companion object {
        const val DEFAULT_PROFILE_ID = "default"
        const val MAX_AUTO_UPDATE_MINUTES = 10080 // 7 天

        val DEFAULT_PROFILE = """
            mixed-port: 7890
            mode: rule
            log-level: info
            dns:
              enable: true
              enhanced-mode: fake-ip
              fake-ip-range: 198.18.0.1/16
              nameserver:
                - 223.5.5.5
                - 119.29.29.29
            proxies: []
            proxy-groups: []
            rules:
              - MATCH,DIRECT
        """.trimIndent()
    }
}

/** 供 UI 直接使用的解析结果摘要（由 ProfileComposer 产出） */
data class PolicyDraft(
    val kind: MatchKind = MatchKind.CIDR,
    val value: String = "",
    val target: RouteTarget = RouteTarget.ZERO_TIER,
    val clashTarget: String = "",
)

fun PolicyDraft.toPolicyRule(id: String): PolicyRule = PolicyRule(
    id = id,
    enabled = true,
    kind = kind,
    value = value.trim(),
    target = target,
    clashTarget = clashTarget.trim().ifBlank { null },
)
