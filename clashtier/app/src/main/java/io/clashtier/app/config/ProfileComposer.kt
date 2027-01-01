package io.clashtier.app.config

import io.clashtier.app.routing.ClashIpRule
import io.clashtier.app.routing.ClashRuleScanner
import io.clashtier.app.routing.Cidr
import io.clashtier.app.routing.PriorityResolver
import io.clashtier.app.routing.ResolvedPlan
import io.clashtier.app.routing.RouteTarget
import io.clashtier.app.routing.RoutingSettings
import io.clashtier.app.routing.ZeroTierCidrSource
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.representer.Representer

/**
 * 分析用户的 Clash 配置（订阅 YAML）并生成「注入参数（JSON）」，由 Go 侧（core/override.go）用
 * yaml.v3 的节点树对原始 YAML 做最小改写后交给 mihomo 装载——不再由 Kotlin 重新序列化整份配置，
 * 因此用户原始文件的注释、锚点、键顺序都会保留。
 *
 * 本类只负责「决定要注入什么」：
 *  1. 检查 ZT 代理名是否与现有 proxies/proxy-groups/providers 冲突，必要时改名；
 *  2. 用 [PriorityResolver] 计算需要前置到 rules 的规则与冲突报告；
 *  3. 计算 DNS 补丁（enable / nameserver / fake-ip / nameserver-policy / fake-ip-filter）；
 *  4. 输出 JSON：socks5 出站（含 udp=true）、规则、DNS、IPv6、日志级别、GEO 设置。
 *
 * 注：specJson 由本类手写序列化（不依赖 android.jar 的 org.json），以便在本地 JVM 单测里直接运行。
 */
object ProfileComposer {

    /** 每条 ZT 网络的 DNS 设置（用户手填优先，否则取 controller 下发） */
    data class ZtDns(
        val servers: List<String> = emptyList(),
        val domains: List<String> = emptyList(),
        /** 这份 DNS 属于哪个网络；多网络 + mihomo 内置后端时按网络生成不同的 `#代理名` */
        val networkId: Long? = null,
    )

    /** 实验后端：mihomo 内置 zerotier 出站的单网络参数（状态目录为各网络独立目录） */
    data class ZtMihomoNetwork(val networkId: Long, val stateDir: String)

    data class ZtMihomoOrbit(val world: String, val seed: String)

    data class ZtMihomoRequest(
        val planet: String = "",
        val orbit: List<ZtMihomoOrbit> = emptyList(),
        val networks: List<ZtMihomoNetwork> = emptyList(),
    )

    data class Request(
        val profileYaml: String,
        val ztSources: List<ZeroTierCidrSource>,
        val settings: RoutingSettings,
        val ztSocksPort: Int,
        val systemDns: List<String> = emptyList(),
        val ztDns: List<ZtDns> = emptyList(),
        val ipv6: Boolean = true,
        val logLevel: String = "info",
        /** 可选：强制设置 mihomo 的 find-process-mode；留空则自动判断（规则不用进程匹配时设为 off） */
        val findProcessMode: String = "",
        /** 非空时启用实验后端：每个网络一个 `type: zerotier` 出站，替代 socks5 桥 */
        val ztMihomo: ZtMihomoRequest? = null,
    )

    data class Response(
        val specJson: String,
        val plan: ResolvedPlan,
        val ztProxyName: String,
        val warnings: List<String>,
    )

    private val DEFAULT_NAMESERVERS = listOf("223.5.5.5", "119.29.29.29")
    private const val DEFAULT_FAKE_IP_RANGE = "198.18.0.1/16"

    fun compose(req: Request): Response {
        // ztSocksPort == 0 且未启用 ztMihomo：当前没有启用任何 ZeroTier 网络，只使用 Clash（不注入 ZT 出站/规则）
        val clashOnly = req.ztMihomo == null && req.ztSocksPort == 0
        require(req.ztMihomo != null || req.ztSocksPort == 0 || req.ztSocksPort in 1..65535) {
            "invalid ztSocksPort: ${req.ztSocksPort}"
        }
        val warnings = ArrayList<String>()
        val root = loadRoot(req.profileYaml)

        // ---- 1. 确定不冲突的 ZT 代理名（mihomo 后端为每个网络分配一个出站名）----
        val usedNames = HashSet<String>()
        for (p in root["proxies"].asList()) {
            (p as? Map<*, *>)?.get("name")?.let { usedNames.add(it.toString()) }
        }
        for (g in root["proxy-groups"].asList()) {
            (g as? Map<*, *>)?.get("name")?.let { usedNames.add(it.toString()) }
        }
        (root["proxy-providers"] as? Map<*, *>)?.keys?.forEach { usedNames.add(it.toString()) }

        val mihomo = req.ztMihomo
        val netNames = LinkedHashMap<Long, String>()
        var ztProxyName: String
        if (mihomo != null) {
            val base = req.settings.ztProxyName
            val first = uniqueName(base, usedNames)
            if (first != base) warnings.add("代理名 `$base` 与现有配置冲突，已改用 `$first`")
            ztProxyName = first
            mihomo.networks.forEachIndexed { i, net ->
                val preferred = if (i == 0) first else uniqueName("$first-${i + 1}", usedNames)
                val chosen = uniqueName(preferred, usedNames)
                usedNames.add(chosen)
                netNames[net.networkId] = chosen
            }
        } else if (!clashOnly) {
            ztProxyName = uniqueName(req.settings.ztProxyName, usedNames)
            if (ztProxyName != req.settings.ztProxyName) {
                warnings.add("代理名 `${req.settings.ztProxyName}` 与现有配置冲突，已改用 `$ztProxyName`")
            }
        } else {
            ztProxyName = req.settings.ztProxyName
        }
        var settings = req.settings.copy(ztProxyName = ztProxyName)
        if (clashOnly) {
            val ztPolicies = settings.policies.count { it.enabled && it.target == RouteTarget.ZERO_TIER }
            if (ztPolicies > 0) {
                warnings.add("未配置 ZeroTier 网络，已忽略 $ztPolicies 条走 ZeroTier 的手动策略")
                settings = settings.copy(policies = settings.policies.filter { it.target != RouteTarget.ZERO_TIER })
            }
        }

        // ---- 2. 扫描冲突 + 解析优先级 ----
        val existingRules = root["rules"].asList().mapNotNull { it?.toString() }
        val clashRules: List<ClashIpRule> = ClashRuleScanner.scan(existingRules)
        val plan = PriorityResolver.resolve(req.ztSources, clashRules, settings)
        warnings.addAll(plan.warnings)
        // mihomo 内置后端：每个网络是独立出站，把规则目标改写成资源所属网络对应的代理名
        val effectivePlan = rewriteZtTargets(plan, req, netNames, ztProxyName, warnings)

        // ---- 3. 原配置缺少 MATCH 规则时追加 MATCH,DIRECT ----
        val hasMatch = (effectivePlan.rules + existingRules).any { it.trim().uppercase().startsWith("MATCH") }
        if (!hasMatch) warnings.add("原配置缺少 MATCH 规则，已追加 MATCH,DIRECT")

        // ---- 4. DNS 补丁 ----
        val dnsSpec = buildDnsSpec(root, req, ztProxyName, netNames, warnings)

        // ---- 5. 组装注入参数 ----
        val spec = LinkedHashMap<String, Any?>()
        spec["ztProxyName"] = ztProxyName
        if (!clashOnly) {
            // 两种后端都必须显式打开 UDP：mihomo 规则匹配时对 UDP 会跳过 SupportUDP=false 的出站（继续匹配下一条，
            // 通常落到 DIRECT），libzt+socks5 与 mihomo 内置 zerotier 出站都依赖 udp: true 才会接 UDP 流量。
            spec["ztSocksUdp"] = true
        }
        if (mihomo != null) {
            val zt = LinkedHashMap<String, Any?>()
            if (mihomo.planet.isNotBlank()) zt["planet"] = mihomo.planet
            if (mihomo.orbit.isNotEmpty()) {
                zt["orbit"] = mihomo.orbit.map { linkedMapOf("world" to it.world, "seed" to it.seed) }
            }
            zt["networks"] = mihomo.networks.map { net ->
                linkedMapOf(
                    "network" to String.format(java.util.Locale.US, "%016x", net.networkId),
                    "proxyName" to (netNames[net.networkId] ?: ztProxyName),
                    "stateDir" to net.stateDir,
                )
            }
            spec["ztMihomo"] = zt
        } else if (req.ztSocksPort > 0) {
            spec["ztSocksPort"] = req.ztSocksPort
        }
        spec["prependRules"] = effectivePlan.rules
        spec["appendMatchDirect"] = !hasMatch
        if (dnsSpec.isNotEmpty()) spec["dns"] = dnsSpec
        spec["ipv6"] = req.ipv6
        spec["logLevel"] = req.logLevel
        spec["geoAutoUpdate"] = true
        spec["geoUpdateInterval"] = 168
        // 7. 裁剪/省电：规则里没有 PROCESS-NAME / PROCESS-PATH 时，关闭 mihomo 的进程匹配
        // （find-process-mode: off），免掉每条新连接都要查一遍进程的算力与电量开销
        val fpMode = req.findProcessMode.ifBlank {
            val usesProcess = (effectivePlan.rules + existingRules).any { r ->
                val kind = r.trim().substringBefore(',').trim().uppercase()
                kind == "PROCESS-NAME" || kind == "PROCESS-PATH"
            }
            if (usesProcess) "" else "off"
        }
        if (fpMode.isNotBlank()) spec["findProcessMode"] = fpMode

        return Response(
            specJson = toJson(spec),
            plan = effectivePlan,
            ztProxyName = ztProxyName,
            warnings = warnings,
        )
    }

    /**
     * 把 `PriorityResolver` 生成的 ZT 规则目标从单一基础名改写为各网络对应的出站名。
     * 单网络（改后名字相同）时原样返回；IP 规则按 CIDR 归属网络匹配，域名规则归到第一个网络。
     */
    private fun rewriteZtTargets(
        plan: ResolvedPlan,
        req: Request,
        netNames: Map<Long, String>,
        baseZtName: String,
        warnings: MutableList<String>,
    ): ResolvedPlan {
        if (req.ztMihomo == null || netNames.isEmpty()) return plan
        val firstId = netNames.keys.first()
        val sourcesByNet = req.ztSources.groupBy({ it.networkId }, { it.cidr })
        var fallbackWarned = false
        val injected = plan.injected.map { ir ->
            val parts = ir.text.split(',')
            if (parts.size < 3 || parts[2].trim() != baseZtName) return@map ir
            val kind = parts[0].trim().uppercase()
            val value = parts[1].trim()
            val netId: Long = if (kind.startsWith("IP-CIDR")) {
                val c = Cidr.parseOrNull(value)
                val matched = if (c == null) null else sourcesByNet.entries.firstOrNull { (_, list) -> list.any { it.contains(c) } }?.key
                if (matched == null) {
                    if (!fallbackWarned && netNames.size > 1) {
                        warnings.add("规则 $value 无法确定归属网络，已交给第一个 ZeroTier 出站")
                        fallbackWarned = true
                    }
                    firstId
                } else matched
            } else {
                if (netNames.size > 1) {
                    warnings.add("域名规则 $kind,$value 交给第一个 ZeroTier 出站")
                }
                firstId
            }
            val name = netNames[netId] ?: netNames[firstId] ?: baseZtName
            if (name == baseZtName) ir
            else ir.copy(text = (listOf(parts[0], parts[1], name) + parts.drop(3)).joinToString(","))
        }
        return plan.copy(injected = injected)
    }

    /**
     * 计算 DNS 补丁：只包含「相对原配置需要改动」的字段。Go 侧按字段覆盖/追加。
     */
    private fun buildDnsSpec(
        root: Map<String, Any?>,
        req: Request,
        ztProxyName: String,
        netNames: Map<Long, String>,
        warnings: MutableList<String>,
    ): LinkedHashMap<String, Any?> {
        val dnsRaw = root["dns"] as? Map<*, *>
        val out = LinkedHashMap<String, Any?>()

        // enable：原配置没有 dns / dns 没有 enable 时才写入
        if (dnsRaw == null || dnsRaw["enable"] == null) out["enable"] = true

        val ns = (dnsRaw?.get("nameserver") as? List<*>)?.mapNotNull { it?.toString() }?.toMutableList() ?: ArrayList()
        var nsChanged = false
        if (ns.isEmpty()) {
            ns.addAll(req.systemDns.filter { it.isNotBlank() })
            ns.addAll(DEFAULT_NAMESERVERS.take(1))
            nsChanged = true
        }

        val fakeIp: Boolean
        val mode = dnsRaw?.get("enhanced-mode") as? String
        if (dnsRaw == null || mode == null) {
            out["setFakeIp"] = true
            out["fakeIpRange"] = DEFAULT_FAKE_IP_RANGE
            fakeIp = true
        } else {
            fakeIp = mode.equals("fake-ip", ignoreCase = true)
        }

        val oldPolicy = dnsRaw?.get("nameserver-policy") as? Map<*, *>
        val policyOut = LinkedHashMap<String, List<String>>()
        val fakeFilter = (dnsRaw?.get("fake-ip-filter") as? List<*>)?.mapNotNull { it?.toString() }?.toMutableList()
            ?: ArrayList()
        var fakeFilterChanged = false

        for (cfg in req.ztDns) {
            val formatted = ArrayList<String>()
            for (server in cfg.servers) {
                val cidr = Cidr.parseOrNull(server.trim())
                if (cidr == null) {
                    warnings.add("忽略无效的 ZT DNS 地址: $server")
                    continue
                }
                val host = if (cidr.family == 6) "[${cidr.text.substringBefore('/')}]" else cidr.text.substringBefore('/')
                // 走 ZT 出站的 TCP CONNECT，要求 DNS 服务器支持 TCP
                val proxyName = cfg.networkId?.let { netNames[it] }?.takeIf { it.isNotBlank() } ?: ztProxyName
                formatted.add("tcp://$host#$proxyName")
            }
            if (formatted.isEmpty()) continue

            val domains = cfg.domains.map { ClashRuleScanner.normalizeDomain(it) }.filter { it.isNotEmpty() }.distinct()
            if (domains.isEmpty()) {
                // 没写域名：只能把这些 DNS 追加到全局 nameserver（放在用户原有 DNS 之后）
                ns.addAll(formatted)
                nsChanged = true
                continue
            }
            for (d in domains) {
                val key = "+.$d"
                val old = (oldPolicy?.get(key) as? List<*>)?.mapNotNull { it?.toString() } ?: emptyList()
                policyOut[key] = (old + formatted).distinct()
                if (fakeIp && key !in fakeFilter) {
                    fakeFilter.add(key)
                    fakeFilterChanged = true
                }
            }
        }

        if (nsChanged) out["nameserver"] = ns
        if (policyOut.isNotEmpty()) out["policy"] = policyOut
        if (fakeIp && fakeFilterChanged) out["fakeIpFilter"] = fakeFilter
        return out
    }

    private fun uniqueName(preferred: String, used: Set<String>): String {
        val base = preferred.ifBlank { RoutingSettings.DEFAULT_ZT_PROXY_NAME }
        if (base !in used) return base
        var i = 1
        while ("$base-$i" in used) i++
        return "$base-$i"
    }

    // ------------------------------------------------------------------ 最小 JSON 序列化

    private fun toJson(v: Any?): String = when (v) {
        null -> "null"
        is String -> quote(v)
        is Boolean -> if (v) "true" else "false"
        is Number -> v.toString()
        is Map<*, *> -> v.entries.joinToString(",", "{", "}") { (k, value) -> quote(k.toString()) + ":" + toJson(value) }
        is Collection<*> -> v.joinToString(",", "[", "]") { toJson(it) }
        is Array<*> -> v.joinToString(",", "[", "]") { toJson(it) }
        else -> quote(v.toString())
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
                else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    // ------------------------------------------------------------------ YAML（只读分析）

    @Suppress("UNCHECKED_CAST")
    private fun loadRoot(text: String): Map<String, Any?> {
        if (text.isBlank()) throw IllegalArgumentException("Clash 配置为空")
        val loader = LoaderOptions().apply {
            isAllowDuplicateKeys = true
            codePointLimit = 32 * 1024 * 1024
            maxAliasesForCollections = 256
        }
        val loaded = Yaml(SafeConstructor(loader), Representer(DumperOptions()), DumperOptions(), loader)
            .load<Any?>(text) ?: throw IllegalArgumentException("Clash 配置为空")
        require(loaded is Map<*, *>) { "Clash 配置顶层必须是 YAML 映射" }
        return toMutableMap(loaded)
    }

    @Suppress("UNCHECKED_CAST")
    private fun toMutableMap(m: Map<*, *>): MutableMap<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for ((k, v) in m) out[k.toString()] = v
        return out
    }

    private fun Any?.asList(): List<*> = this as? List<*> ?: emptyList<Any?>()
}
