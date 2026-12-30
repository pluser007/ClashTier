package io.clashtier.app.routing

/** 一条规则的流向目标 */
enum class RouteTarget { ZERO_TIER, CLASH }

/** 用户自定义策略的匹配方式 */
enum class MatchKind { CIDR, DOMAIN, DOMAIN_SUFFIX }

/**
 * 用户自定义的网络访问策略（按列表顺序即为优先级）。
 *
 * - [target] = ZERO_TIER：命中后交给 ZeroTier SOCKS 出口
 * - [target] = CLASH：
 *   - [kind] = CIDR 且 [clashTarget] 为空 → "从 ZT 网段中剔除，交给 Clash 原有规则决定"
 *   - 指定了 [clashTarget] → 额外注入一条指向该 Clash 策略（代理/策略组名）的规则
 */
data class PolicyRule(
    val id: String,
    val enabled: Boolean = true,
    val kind: MatchKind,
    val value: String,
    val target: RouteTarget,
    val clashTarget: String? = null,
    val note: String = "",
)

/** ZeroTier 网络贡献的网段（来自分配地址的前缀）。 */
data class ZeroTierCidrSource(val networkId: Long, val cidr: Cidr)

/** 从用户 Clash 配置里扫描出来的 IP 规则。 */
data class ClashIpRule(val cidr: Cidr, val target: String, val raw: String)

/** ZT 网段与 Clash IP 规则发生重叠时的一条冲突记录（供 UI 展示）。 */
data class RuleConflict(
    val overlap: Cidr,
    val clashRule: ClashIpRule,
    val winner: RouteTarget,
    val fromManualPolicy: Boolean,
)

enum class InjectedKind { MANUAL_CIDR, MANUAL_DOMAIN, AUTO_ZT }

data class InjectedRule(val text: String, val kind: InjectedKind, val reason: String)

data class ResolvedPlan(
    val ztAutoCidrs: List<Cidr>,
    val conflicts: List<RuleConflict>,
    val injected: List<InjectedRule>,
    val warnings: List<String>,
) {
    val rules: List<String> get() = injected.map { it.text }
}

/** 用户在"优先级"页面可调的全局设置。 */
data class RoutingSettings(
    /** 发生重叠且没有手动规则时的默认胜者 */
    val defaultPriority: RouteTarget = RouteTarget.ZERO_TIER,
    val policies: List<PolicyRule> = emptyList(),
    /** 注入到 mihomo 配置中的 ZT 出站代理名（如与用户配置重名会自动改名） */
    val ztProxyName: String = DEFAULT_ZT_PROXY_NAME,
) {
    companion object {
        const val DEFAULT_ZT_PROXY_NAME = "ZT"
    }
}
