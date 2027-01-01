package io.clashtier.app.data

import io.clashtier.app.routing.RoutingSettings
import java.security.MessageDigest
import java.util.Base64

/**
 * 多端同步的内容比较与三方合并（1.0.5）。
 *
 * 「同步内容」与导出设置相同（[SettingsTransfer.Backup]），这里把内容归一化后计算稳定指纹：
 *  - 忽略 Clash 配置的 updatedAt / fetchedAt / lastError（订阅拉取时间等易变字段，避免多端因时间戳不同
 *    反复判定为「有改动」）；
 *  - 忽略已关闭自定义 PLANET 时的 planet 字节；
 *  - YAML 本身不在导出/同步内容里。
 *
 * 冲突（本机与云端都有改动）时以本机上次同步成功时保存的基线做三方合并：按「Clash 配置」「自动更新间隔」
 * 「ZeroTier」「日志级别」「路由优先级」「分应用名单」分块判断——只有一边改了就采用改的那边，两边都改且
 * 结果不同则保留本机并在结果里记一条冲突说明（其它设备下一次拉取后即与本机一致）。
 *
 * 纯 Kotlin（无 Android 依赖），可在 JVM 单测直接运行。
 */
object SyncMerge {

    data class MergeResult(
        val backup: SettingsTransfer.Backup,
        /** 两边同时改动且内容不同的分块名称（已按「保留本机」处理） */
        val conflicts: List<String>,
    )

    /** 去掉易变字段，得到用于比较/合并的规范内容 */
    fun normalize(b: SettingsTransfer.Backup): SettingsTransfer.Backup {
        val zt = b.zt?.let { z ->
            z.copy(planetBytes = if (z.useCustomPlanet) z.planetBytes else null)
        }
        val apps = b.bypassPackages?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()
        return b.copy(
            profiles = b.profiles.map { it.copy(updatedAt = 0L, fetchedAt = 0L) },
            zt = zt,
            logLevel = b.logLevel?.let { SettingsStore.normalizeLogLevel(it) },
            bypassPackages = apps,
        )
    }

    /** 归一化内容的 SHA-256 指纹（十六进制），用于判断本机/云端是否有改动 */
    fun fingerprint(b: SettingsTransfer.Backup): String {
        val text = sectionKeys(normalize(b)).joinToString("")
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * 三方合并。[base] 为上次同步成功时的内容（本机基线），[local] 为本机当前内容，[remote] 为云端内容。
     * 返回合并后的完整内容与冲突分块列表。
     */
    fun merge(
        base: SettingsTransfer.Backup,
        local: SettingsTransfer.Backup,
        remote: SettingsTransfer.Backup,
    ): MergeResult {
        val b = normalize(base)
        val l = normalize(local)
        val r = normalize(remote)
        val conflicts = ArrayList<String>()

        val takeRemoteClash = pick(clashKey(l), clashKey(b), clashKey(r), "Clash 配置", conflicts)
        val takeRemoteAuto = pick(autoKey(l), autoKey(b), autoKey(r), "自动更新间隔", conflicts)
        val takeRemoteZt = pick(ztKey(l), ztKey(b), ztKey(r), "ZeroTier 配置", conflicts)
        val takeRemoteLog = pick(logKey(l), logKey(b), logKey(r), "日志级别", conflicts)
        val takeRemoteRouting = pick(routingKey(l), routingKey(b), routingKey(r), "路由优先级", conflicts)
        val takeRemoteApps = pick(appsKey(l), appsKey(b), appsKey(r), "分应用名单", conflicts)

        val clashSrc = if (takeRemoteClash) r else l
        val ztSrc = if (takeRemoteZt) r else l
        val appsSrc = if (takeRemoteApps) r else l

        val merged = SettingsTransfer.Backup(
            profiles = clashSrc.profiles,
            activeProfileId = clashSrc.activeProfileId,
            autoUpdateMinutes = if (takeRemoteAuto) r.autoUpdateMinutes else l.autoUpdateMinutes,
            zt = ztSrc.zt,
            logLevel = if (takeRemoteLog) r.logLevel else l.logLevel,
            routing = if (takeRemoteRouting) r.routing else l.routing,
            bypassPackages = appsSrc.bypassPackages,
        )
        return MergeResult(merged, conflicts)
    }

    // ---------------------------------------------------------------- 内部实现

    /** true = 采用云端分块；false = 保留本机分块 */
    private fun pick(
        localKey: String,
        baseKey: String,
        remoteKey: String,
        name: String,
        conflicts: MutableList<String>,
    ): Boolean = when {
        localKey == baseKey -> true
        remoteKey == baseKey -> false
        localKey == remoteKey -> true
        else -> {
            conflicts.add(name)
            false
        }
    }

    private fun sectionKeys(b: SettingsTransfer.Backup): List<String> = listOf(
        clashKey(b),
        autoKey(b),
        ztKey(b),
        logKey(b),
        routingKey(b),
        appsKey(b),
    )

    private fun clashKey(b: SettingsTransfer.Backup): String {
        val parts = ArrayList<String?>(b.profiles.size * 3 + 2)
        parts += "profiles"
        for (p in b.profiles) {
            parts += p.id
            parts += p.name
            parts += p.url
        }
        parts += "active"
        parts += b.activeProfileId
        return pack(parts)
    }

    private fun autoKey(b: SettingsTransfer.Backup): String =
        pack(listOf("auto", b.autoUpdateMinutes.toString()))

    private fun ztKey(b: SettingsTransfer.Backup): String {
        val z = b.zt ?: return pack(listOf("zt", "null"))
        val parts = ArrayList<String?>(16)
        parts += "zt"
        parts += z.useCustomPlanet.toString()
        parts += z.planetBytes?.let { Base64.getEncoder().encodeToString(it) }
        parts += "networks"
        for (n in z.networks) {
            parts += n.networkId.toString()
            parts += n.name
            parts += n.enabled.toString()
            parts += n.dnsServers.joinToString(",")
            parts += n.dnsDomains.joinToString(",")
        }
        parts += "moons"
        for (m in z.moons) {
            parts += m.worldId.toString()
            parts += m.seed.toString()
            parts += m.name
        }
        return pack(parts)
    }

    private fun logKey(b: SettingsTransfer.Backup): String = pack(listOf("log", b.logLevel))

    private fun routingKey(b: SettingsTransfer.Backup): String {
        val r: RoutingSettings? = b.routing
        if (r == null) return pack(listOf("routing", "null"))
        val parts = ArrayList<String?>(8 + r.policies.size * 7)
        parts += "routing"
        parts += r.defaultPriority.name
        parts += r.ztProxyName
        parts += "policies"
        for (p in r.policies) {
            parts += p.id
            parts += p.enabled.toString()
            parts += p.kind.name
            parts += p.value
            parts += p.target.name
            parts += p.clashTarget
            parts += p.note
        }
        return pack(parts)
    }

    private fun appsKey(b: SettingsTransfer.Backup): String {
        val apps = b.bypassPackages ?: return pack(listOf("apps", "null"))
        val parts = ArrayList<String?>(apps.size + 1)
        parts += "apps"
        parts += apps
        return pack(parts)
    }

    /** 长度前缀编码，避免字段内容里出现分隔符时产生歧义；null 与空串可区分 */
    private fun pack(parts: List<String?>): String = buildString {
        for (p in parts) {
            if (p == null) {
                append("-1")
            } else {
                append(p.length)
                append(':')
                append(p)
            }
            append('|')
        }
    }
}
