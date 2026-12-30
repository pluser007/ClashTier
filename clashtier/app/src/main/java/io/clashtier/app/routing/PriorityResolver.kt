package io.clashtier.app.routing

/**
 * 路由优先级解析器（纯 Kotlin，无 Android 依赖，可在 JVM 单测中运行）。
 *
 * 输入：启用的 ZeroTier 网段、用户 Clash 配置中的 IP 规则、用户策略。
 * 输出：注入到 mihomo `rules` 最前面的一组规则，以及冲突报告。
 *
 * 语义：
 *  1. ZeroTier 自动网段 = ZeroTier 分配网段 −（Clash 胜出的重叠段 ∪ 手动"走 Clash"段 ∪ 手动"走 ZT"段）。
 *     这样被判定走 Clash 的区域完全交还给用户原有的 Clash 规则，不需要伪造"直通"动作。
 *  2. 手动策略规则的顺序即优先级，全部排在自动规则之前。
 *  3. 自动规则不带 `no-resolve`，因此 fake-ip 模式下由 ZT DNS 解析出的内网域名也能命中 IP 规则。
 *
 * 算法与 `tools/reference_check.py` 严格一致，修改其中一边请同步另一边并更新测试向量。
 */
object PriorityResolver {

    fun resolve(
        ztSources: List<ZeroTierCidrSource>,
        clashRules: List<ClashIpRule>,
        settings: RoutingSettings,
    ): ResolvedPlan {
        val warnings = ArrayList<String>()

        // ---- 1. ZeroTier 网段规范化 ----
        val ztRaw = ztSources.map { it.cidr }
        for (c in ztRaw) {
            if (c.prefix == 0) warnings.add("忽略默认路由 ${c.text}（不能把全部流量送进 ZeroTier）")
        }
        val zt = collapse(ztRaw.filter { it.prefix > 0 })

        // ---- 2. 手动策略 ----
        val pols = settings.policies.filter { it.enabled }
        val manualZt = ArrayList<Cidr>()
        val manualClash = ArrayList<Cidr>()
        for (p in pols) {
            if (p.kind != MatchKind.CIDR) continue
            val c = Cidr.parseOrNull(p.value)
            when {
                c == null -> warnings.add("无效 CIDR 策略: ${p.value}")
                p.target == RouteTarget.ZERO_TIER -> manualZt.add(c)
                else -> manualClash.add(c)
            }
        }

        // ---- 3. 自动冲突判定 ----
        val conflicts = ArrayList<RuleConflict>()
        val clashWin = ArrayList<Cidr>()
        for (z in zt) {
            for (cr in clashRules) {
                if (!z.overlaps(cr.cidr)) continue
                val inter = z.intersect(cr.cidr) ?: continue
                var winner = settings.defaultPriority
                var fromManual = false
                for (p in pols) {
                    if (p.kind != MatchKind.CIDR) continue
                    val pc = Cidr.parseOrNull(p.value) ?: continue
                    if (pc.overlaps(inter)) {
                        winner = p.target
                        fromManual = true
                        break
                    }
                }
                conflicts.add(RuleConflict(inter, cr, winner, fromManual))
                if (winner == RouteTarget.CLASH) clashWin.add(cr.cidr)
            }
        }

        // ---- 4. ZT 自动网段 = ZT 网段 − 扣除集 ----
        val subtractSet = collapse(clashWin + manualClash + manualZt)
        val ztAuto = ArrayList<Cidr>()
        for (z in zt) {
            var pieces: List<Cidr> = listOf(z)
            for (s in subtractSet) {
                val next = ArrayList<Cidr>()
                for (pc in pieces) next.addAll(pc.subtract(s))
                pieces = next
                if (pieces.isEmpty()) break
            }
            ztAuto.addAll(pieces)
        }
        val ztAutoSorted = collapse(ztAuto)

        // ---- 5. 生成注入规则 ----
        val injected = ArrayList<InjectedRule>()
        for (p in pols) {
            if (p.kind == MatchKind.CIDR) {
                val c = Cidr.parseOrNull(p.value) ?: continue
                val kind = cidrRuleKind(c)
                when {
                    p.target == RouteTarget.ZERO_TIER ->
                        injected.add(InjectedRule("$kind,${c.text},${settings.ztProxyName}", InjectedKind.MANUAL_CIDR, p.note.ifBlank { "手动策略" }))
                    !p.clashTarget.isNullOrBlank() ->
                        injected.add(InjectedRule("$kind,${c.text},${p.clashTarget}", InjectedKind.MANUAL_CIDR, p.note.ifBlank { "手动策略" }))
                    // 否则：只做“从 ZT 网段中剔除”，交给用户原本的 Clash 规则
                }
            } else {
                val dom = ClashRuleScanner.normalizeDomain(p.value)
                if (dom.isEmpty()) continue
                val type = if (p.kind == MatchKind.DOMAIN_SUFFIX) "DOMAIN-SUFFIX" else "DOMAIN"
                when {
                    p.target == RouteTarget.ZERO_TIER ->
                        injected.add(InjectedRule("$type,$dom,${settings.ztProxyName}", InjectedKind.MANUAL_DOMAIN, p.note.ifBlank { "手动策略" }))
                    !p.clashTarget.isNullOrBlank() ->
                        injected.add(InjectedRule("$type,$dom,${p.clashTarget}", InjectedKind.MANUAL_DOMAIN, p.note.ifBlank { "手动策略" }))
                    else -> warnings.add("策略 $type,$dom 选择走 Clash 但未指定 clashTarget，无法生成规则")
                }
            }
        }
        for (c in ztAutoSorted) {
            injected.add(
                InjectedRule(
                    "${cidrRuleKind(c)},${c.text},${settings.ztProxyName}",
                    InjectedKind.AUTO_ZT,
                    "ZeroTier 网段",
                )
            )
        }

        return ResolvedPlan(
            ztAutoCidrs = ztAutoSorted,
            conflicts = conflicts,
            injected = injected,
            warnings = warnings,
        )
    }

    /** 去重并去掉被更宽前缀覆盖的项；输出顺序稳定：v4 先于 v6，前缀短者先。 */
    fun collapse(cidrs: List<Cidr>): List<Cidr> {
        val sorted = cidrs.sortedWith(
            compareBy<Cidr> { it.family }
                .thenBy { it.prefix }
                .thenBy { it.network }
        )
        val out = ArrayList<Cidr>()
        outer@ for (c in sorted) {
            for (k in out) {
                if (k.contains(c)) continue@outer
            }
            out.add(c)
        }
        return out
    }

    private fun cidrRuleKind(c: Cidr): String = if (c.family == 4) "IP-CIDR" else "IP-CIDR6"
}
