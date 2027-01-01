package io.clashtier.app.config

import io.clashtier.app.routing.Cidr
import io.clashtier.app.routing.RouteTarget
import io.clashtier.app.routing.RoutingSettings
import io.clashtier.app.routing.ZeroTierCidrSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.yaml.snakeyaml.Yaml

class ProfileComposerTest {

    private val profile = """
        # 顶部注释应当保留（由 Go 侧 yaml.v3 注入时保留）
        mixed-port: 7890
        allow-lan: true
        mode: rule
        log-level: info
        external-controller: 127.0.0.1:9090
        dns:
          enable: true
          enhanced-mode: fake-ip
          fake-ip-range: 198.18.0.1/16
          nameserver:
            - 223.5.5.5
          nameserver-policy:
            "+.google.com": 8.8.8.8
        proxies:
          - name: ProxyA
            type: ss
            server: 1.2.3.4
            port: 8388
            cipher: aes-128-gcm
            password: x
        proxy-groups:
          - name: PROXY
            type: select
            proxies:
              - ProxyA
        rules:
          - DOMAIN-SUFFIX,google.com,PROXY
          - IP-CIDR,10.147.1.0/24,ProxyA,no-resolve
          - MATCH,PROXY
    """.trimIndent()

    /** specJson 是标准 JSON，同时也是合法 YAML；用 SnakeYAML 解析避免依赖 android.jar 的 org.json */
    @Suppress("UNCHECKED_CAST")
    private fun parse(json: String): Map<String, Any?> = Yaml().load<Map<String, Any?>>(json)!!

    @Test
    fun composeEmitsInjectionSpecForProxyRulesDnsAndLog() {
        val res = ProfileComposer.compose(
            ProfileComposer.Request(
                profileYaml = profile,
                ztSources = listOf(ZeroTierCidrSource(0x8056c2e21c000001UL.toLong(), Cidr.parse("10.147.0.0/16"))),
                settings = RoutingSettings(defaultPriority = RouteTarget.CLASH),
                ztSocksPort = 10808,
                systemDns = listOf("192.168.1.1"),
                ztDns = listOf(ProfileComposer.ZtDns(servers = listOf("10.147.0.1"), domains = listOf("corp.internal"))),
                ipv6 = false,
                logLevel = "warning",
            )
        )
        assertEquals("ZT", res.ztProxyName)
        // 10.147.0.0/16 去掉 10.147.1.0/24 后应拆成 8 段，全部排在最前
        assertEquals(8, res.plan.ztAutoCidrs.size)
        assertEquals("IP-CIDR,10.147.128.0/17,ZT", res.plan.rules.first())
        assertTrue(res.plan.rules.none { it.startsWith("IP-CIDR,10.147.1.0/24") })

        val spec = parse(res.specJson)
        assertEquals("ZT", spec["ztProxyName"])
        assertEquals(10808, (spec["ztSocksPort"] as Number).toInt())
        assertEquals(true, spec["ztSocksUdp"])
        assertEquals(res.plan.rules, (spec["prependRules"] as List<*>).map { it.toString() })
        assertEquals(false, spec["appendMatchDirect"])
        assertEquals(false, spec["ipv6"])
        assertEquals("warning", spec["logLevel"])
        assertEquals(true, spec["geoAutoUpdate"])
        assertEquals(168, (spec["geoUpdateInterval"] as Number).toInt())
        // 规则里没有 PROCESS-NAME：自动关闭进程匹配以省电
        assertEquals("off", spec["findProcessMode"])

        // DNS 补丁：只带需要改的字段（原配置已有 enable/nameserver/fake-ip，不重复下发）
        val dns = spec["dns"] as Map<*, *>
        assertFalse(dns.containsKey("enable"))
        assertFalse(dns.containsKey("nameserver"))
        assertFalse(dns.containsKey("setFakeIp"))
        val policy = dns["policy"] as Map<*, *>
        assertEquals(listOf("tcp://10.147.0.1#ZT"), policy["+.corp.internal"])
        assertEquals(listOf("+.corp.internal"), dns["fakeIpFilter"])
    }

    @Test
    fun proxyNameCollisionIsResolved() {
        val yamlWithZt = profile.replaceFirst("name: ProxyA", "name: ZT")
        val res = ProfileComposer.compose(
            ProfileComposer.Request(
                profileYaml = yamlWithZt,
                ztSources = listOf(ZeroTierCidrSource(1L, Cidr.parse("10.147.0.0/16"))),
                settings = RoutingSettings(),
                ztSocksPort = 20000,
            )
        )
        assertEquals("ZT-1", res.ztProxyName)
        assertTrue(res.plan.rules.all { it.endsWith(",ZT-1") })
        assertNotNull(res.specJson)
        assertTrue(res.warnings.any { it.contains("ZT-1") })
    }

    @Test
    fun missingDnsSectionIsCreated() {
        val minimal = """
            proxies:
              - name: P
                type: ss
                server: 1.1.1.1
                port: 443
                cipher: aes-128-gcm
                password: x
            rules:
              - DOMAIN-SUFFIX,a.com,P
        """.trimIndent()
        val res = ProfileComposer.compose(
            ProfileComposer.Request(
                profileYaml = minimal,
                ztSources = emptyList(),
                settings = RoutingSettings(),
                ztSocksPort = 12345,
                systemDns = listOf("192.168.1.1"),
            )
        )
        val spec = parse(res.specJson)
        val dns = spec["dns"] as Map<*, *>
        assertEquals(true, dns["enable"])
        assertEquals(true, dns["setFakeIp"])
        assertEquals("198.18.0.1/16", dns["fakeIpRange"])
        assertEquals(listOf("192.168.1.1", "223.5.5.5"), (dns["nameserver"] as List<*>).map { it.toString() })
        assertEquals(true, spec["appendMatchDirect"])
        assertTrue(res.warnings.any { it.contains("MATCH") })
    }

    @Test
    fun processRulesKeepProcessMatchingEnabled() {
        val yaml = profile.replaceFirst(
            "- DOMAIN-SUFFIX,google.com,PROXY",
            "- PROCESS-NAME,com.example.app,PROXY\n  - DOMAIN-SUFFIX,google.com,PROXY",
        )
        val res = ProfileComposer.compose(
            ProfileComposer.Request(
                profileYaml = yaml,
                ztSources = emptyList(),
                settings = RoutingSettings(),
                ztSocksPort = 12346,
            )
        )
        val spec = parse(res.specJson)
        assertNull(spec["findProcessMode"])
    }

    @Test
    fun mihomoBackendEmitsZeroTierOutboundsAndPerNetworkRules() {
        val net1 = 0x8056c2e21c000001UL.toLong()
        val net2 = 0x8056c2e21c000002UL.toLong()
        val res = ProfileComposer.compose(
            ProfileComposer.Request(
                profileYaml = profile,
                ztSources = listOf(
                    ZeroTierCidrSource(net1, Cidr.parse("10.147.0.0/16")),
                    ZeroTierCidrSource(net2, Cidr.parse("10.148.0.0/16")),
                ),
                settings = RoutingSettings(defaultPriority = RouteTarget.CLASH),
                ztSocksPort = 0, // mihomo 后端不需要 SOCKS 桥端口
                ztDns = listOf(ProfileComposer.ZtDns(listOf("10.148.0.1"), listOf("corp.internal"), net2)),
                ztMihomo = ProfileComposer.ZtMihomoRequest(
                    planet = "/data/planet.custom",
                    orbit = listOf(ProfileComposer.ZtMihomoOrbit("deadbeefdeadbeef", "0123456789")),
                    networks = listOf(
                        ProfileComposer.ZtMihomoNetwork(net1, "/data/zt-mihomo/8056c2e21c000001"),
                        ProfileComposer.ZtMihomoNetwork(net2, "/data/zt-mihomo/8056c2e21c000002"),
                    ),
                ),
            )
        )
        val spec = parse(res.specJson)
        assertNull(spec["ztSocksPort"])
        // 1.0.6：mihomo 后端也必须携带 ztSocksUdp=true，否则 zerotier 出站会写成 udp: false，
        // mihomo 对 UDP 会跳过该出站（Moonlight UDP 47999 等全部落到 DIRECT）
        assertEquals(true, spec["ztSocksUdp"])
        val zt = spec["ztMihomo"] as Map<*, *>
        assertEquals("/data/planet.custom", zt["planet"])
        val orbit = zt["orbit"] as List<*>
        assertEquals(1, orbit.size)
        assertEquals("deadbeefdeadbeef", (orbit[0] as Map<*, *>)["world"])
        val nets = zt["networks"] as List<*>
        assertEquals(2, nets.size)
        assertEquals("ZT", (nets[0] as Map<*, *>)["proxyName"])
        assertEquals("ZT-2", (nets[1] as Map<*, *>)["proxyName"])
        assertEquals("8056c2e21c000001", (nets[0] as Map<*, *>)["network"])
        assertEquals("/data/zt-mihomo/8056c2e21c000002", (nets[1] as Map<*, *>)["stateDir"])

        // 规则按网段归属改写成不同出站名（原 profile 里 10.147.1.0/24 与 10.147.0.0/16 冲突且默认 Clash 胜出，这里只关心 10.148 走 ZT-2）
        assertTrue(res.plan.rules.any { it == "IP-CIDR,10.148.0.0/16,ZT-2" })
        assertTrue(res.plan.rules.none { it.endsWith(",ZT-2") && it.contains("10.147.") })

        // DNS 按网络走对应的出站
        val dns = spec["dns"] as Map<*, *>
        val policy = dns["policy"] as Map<*, *>
        assertEquals(listOf("tcp://10.148.0.1#ZT-2"), policy["+.corp.internal"])
    }

    @Test
    fun explicitFindProcessModeOverridesAuto() {
        val res = ProfileComposer.compose(
            ProfileComposer.Request(
                profileYaml = profile,
                ztSources = emptyList(),
                settings = RoutingSettings(),
                ztSocksPort = 12347,
                findProcessMode = "strict",
            )
        )
        assertEquals("strict", parse(res.specJson)["findProcessMode"])
    }

    @Test
    fun clashOnlyModeOmitsZeroTierOutboundRulesAndDns() {
        val settings = RoutingSettings(
            policies = listOf(
                io.clashtier.app.routing.PolicyRule(
                    id = "p1", kind = io.clashtier.app.routing.MatchKind.CIDR,
                    value = "10.147.0.0/16", target = RouteTarget.ZERO_TIER,
                ),
            ),
        )
        val res = ProfileComposer.compose(
            ProfileComposer.Request(
                profileYaml = profile,
                ztSources = emptyList(),
                settings = settings,
                ztSocksPort = 0,
            )
        )
        assertEquals(emptyList<String>(), res.plan.rules)
        assertTrue(res.warnings.any { it.contains("未配置 ZeroTier 网络") })
        val spec = parse(res.specJson)
        assertNull(spec["ztSocksPort"])
        assertNull(spec["ztMihomo"])
        assertEquals(emptyList<String>(), spec["prependRules"])
    }
}
