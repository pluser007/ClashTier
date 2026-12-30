package io.clashtier.app.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 与 tools/reference_check.py 中 V1–V8 测试向量逐字对应。
 * 若修改了解析算法，请同步修改参考实现并重新运行 `python3 tools/reference_check.py`。
 */
class PriorityResolverTest {

    private fun zt(vararg cidrs: String) = cidrs.map { ZeroTierCidrSource(0x8056c2e21c000001UL.toLong(), Cidr.parse(it)) }

    private fun scan(vararg rules: String) = ClashRuleScanner.scan(rules.toList())

    private val ztDefault = RoutingSettings(defaultPriority = RouteTarget.ZERO_TIER)
    private val clashDefault = RoutingSettings(defaultPriority = RouteTarget.CLASH)

    @Test fun v1_defaultZtWinsOverlap() {
        val r = PriorityResolver.resolve(
            zt("10.147.0.0/16", "172.22.0.0/16", "10.147.5.0/24"),
            scan("IP-CIDR,10.147.1.0/24,ProxyA,no-resolve", "DOMAIN-SUFFIX,google.com,ProxyA"),
            ztDefault,
        )
        assertEquals(listOf("10.147.0.0/16", "172.22.0.0/16"), r.ztAutoCidrs.map { it.text })
        assertEquals(listOf("IP-CIDR,10.147.0.0/16,ZT", "IP-CIDR,172.22.0.0/16,ZT"), r.rules)
        assertEquals(1, r.conflicts.size)
        val c = r.conflicts[0]
        assertEquals("10.147.1.0/24", c.overlap.text)
        assertEquals("ProxyA", c.clashRule.target)
        assertEquals(RouteTarget.ZERO_TIER, c.winner)
    }

    @Test fun v2_defaultClashWinsOverlap() {
        val r = PriorityResolver.resolve(
            zt("10.147.0.0/16", "172.22.0.0/16"),
            scan("IP-CIDR,10.147.1.0/24,ProxyA,no-resolve"),
            clashDefault,
        )
        assertEquals(1, r.conflicts.size)
        assertEquals(RouteTarget.CLASH, r.conflicts[0].winner)
        assertEquals(
            listOf(
                "IP-CIDR,172.22.0.0/16,ZT", "IP-CIDR,10.147.128.0/17,ZT",
                "IP-CIDR,10.147.64.0/18,ZT", "IP-CIDR,10.147.32.0/19,ZT",
                "IP-CIDR,10.147.16.0/20,ZT", "IP-CIDR,10.147.8.0/21,ZT",
                "IP-CIDR,10.147.4.0/22,ZT", "IP-CIDR,10.147.2.0/23,ZT",
                "IP-CIDR,10.147.0.0/24,ZT",
            ),
            r.rules,
        )
    }

    @Test fun v3_manualPolicyOverridesDefault() {
        val r = PriorityResolver.resolve(
            zt("10.147.0.0/16", "10.200.0.0/16"),
            scan("IP-CIDR,10.200.1.0/24,ProxyX"),
            RoutingSettings(
                defaultPriority = RouteTarget.ZERO_TIER,
                policies = listOf(
                    PolicyRule("p1", kind = MatchKind.CIDR, value = "10.147.0.0/16", target = RouteTarget.CLASH),
                    PolicyRule("p2", kind = MatchKind.CIDR, value = "192.168.50.0/24", target = RouteTarget.ZERO_TIER),
                ),
            ),
        )
        assertEquals(1, r.conflicts.size)
        assertEquals(RouteTarget.ZERO_TIER, r.conflicts[0].winner)
        assertEquals(
            listOf("IP-CIDR,192.168.50.0/24,ZT", "IP-CIDR,10.200.0.0/16,ZT"),
            r.rules,
        )
        assertTrue(r.warnings.isEmpty())
    }

    @Test fun v4_domainPoliciesAndClashTarget() {
        val r = PriorityResolver.resolve(
            zt("10.147.0.0/16"),
            scan("IP-CIDR,10.147.0.0/16,ProxyA"),
            RoutingSettings(
                defaultPriority = RouteTarget.CLASH,
                policies = listOf(
                    PolicyRule("p1", kind = MatchKind.DOMAIN_SUFFIX, value = "+.corp.internal", target = RouteTarget.ZERO_TIER),
                    PolicyRule("p2", kind = MatchKind.DOMAIN, value = "git.corp.internal", target = RouteTarget.CLASH, clashTarget = "ProxyB"),
                    PolicyRule("p3", kind = MatchKind.CIDR, value = "10.147.2.0/24", target = RouteTarget.CLASH, clashTarget = "ProxyB"),
                ),
            ),
        )
        assertEquals(listOf(RouteTarget.CLASH), r.conflicts.map { it.winner })
        assertEquals(
            listOf(
                "DOMAIN-SUFFIX,corp.internal,ZT",
                "DOMAIN,git.corp.internal,ProxyB",
                "IP-CIDR,10.147.2.0/24,ProxyB",
            ),
            r.rules,
        )
        assertTrue(r.ztAutoCidrs.isEmpty())
    }

    @Test fun v5_manualZtBeatsDefaultClash() {
        val r = PriorityResolver.resolve(
            zt("10.147.0.0/16"),
            scan("IP-CIDR,10.147.0.0/16,ProxyA"),
            RoutingSettings(
                defaultPriority = RouteTarget.CLASH,
                policies = listOf(PolicyRule("p1", kind = MatchKind.CIDR, value = "10.147.0.0/16", target = RouteTarget.ZERO_TIER)),
            ),
        )
        assertEquals(listOf(RouteTarget.ZERO_TIER), r.conflicts.map { it.winner })
        assertEquals(listOf("IP-CIDR,10.147.0.0/16,ZT"), r.rules)
    }

    @Test fun v6_defaultRouteIgnored() {
        val r = PriorityResolver.resolve(zt("0.0.0.0/0", "10.9.0.0/16"), emptyList(), ztDefault)
        assertEquals(listOf("IP-CIDR,10.9.0.0/16,ZT"), r.rules)
        assertEquals(1, r.warnings.size)
    }

    @Test fun v7_ipv6() {
        val r = PriorityResolver.resolve(
            zt("fd00:1::/32", "fd00:2::/32"),
            scan("IP-CIDR6,fd00:1:2::/48,ProxyV6"),
            clashDefault,
        )
        assertEquals(
            listOf(
                "IP-CIDR6,fd00:2::/32,ZT",
                "IP-CIDR6,fd00:1:8000::/33,ZT", "IP-CIDR6,fd00:1:4000::/34,ZT",
                "IP-CIDR6,fd00:1:2000::/35,ZT", "IP-CIDR6,fd00:1:1000::/36,ZT",
                "IP-CIDR6,fd00:1:800::/37,ZT", "IP-CIDR6,fd00:1:400::/38,ZT",
                "IP-CIDR6,fd00:1:200::/39,ZT", "IP-CIDR6,fd00:1:100::/40,ZT",
                "IP-CIDR6,fd00:1:80::/41,ZT", "IP-CIDR6,fd00:1:40::/42,ZT",
                "IP-CIDR6,fd00:1:20::/43,ZT", "IP-CIDR6,fd00:1:10::/44,ZT",
                "IP-CIDR6,fd00:1:8::/45,ZT", "IP-CIDR6,fd00:1:4::/46,ZT",
                "IP-CIDR6,fd00:1::/47,ZT", "IP-CIDR6,fd00:1:3::/48,ZT",
            ),
            r.rules,
        )
    }

    @Test fun v8_manualZtRuleNotDuplicated() {
        val r = PriorityResolver.resolve(
            zt("10.0.0.0/8"),
            scan("IP-CIDR,10.1.0.0/16,ProxyA"),
            RoutingSettings(
                defaultPriority = RouteTarget.CLASH,
                policies = listOf(PolicyRule("p1", kind = MatchKind.CIDR, value = "10.1.0.0/16", target = RouteTarget.ZERO_TIER)),
            ),
        )
        assertEquals(listOf(RouteTarget.ZERO_TIER), r.conflicts.map { it.winner })
        assertEquals("IP-CIDR,10.1.0.0/16,ZT", r.rules[0])
        assertTrue(r.rules.drop(1).none { it == "IP-CIDR,10.1.0.0/16,ZT" })
        assertEquals(9, r.rules.size)
    }
}
