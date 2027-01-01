package io.clashtier.app.data

import io.clashtier.app.routing.MatchKind
import io.clashtier.app.routing.PolicyRule
import io.clashtier.app.routing.RouteTarget
import io.clashtier.app.routing.RoutingSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsTransferTest {

    private fun state(): AppState = AppState(
        profiles = listOf(
            ClashProfile(id = "a", name = "配置A", url = "https://example.com/a", yaml = "SECRET-YAML-A", updatedAt = 111L, fetchedAt = 222L),
            ClashProfile(id = "b", name = "配置B", url = "", yaml = "SECRET-YAML-B", updatedAt = 333L),
        ),
        activeProfileId = "b",
        autoUpdateMinutes = 45,
        ztNetworks = listOf(
            ZtNetworkConfig(
                networkId = IdCodec.parse("8056c2e21c000001")!!,
                name = "家里",
                enabled = true,
                dnsServers = listOf("10.147.0.1"),
                dnsDomains = listOf("corp.internal"),
            ),
            ZtNetworkConfig(networkId = IdCodec.parse("8056c2e21c000002")!!, name = "公司", enabled = false),
        ),
        moons = listOf(MoonConfig(IdCodec.parse("deadbeefdeadbeef")!!, IdCodec.parse("1234567890")!!, "m1")),
        useCustomPlanet = true,
        routing = RoutingSettings(
            defaultPriority = RouteTarget.CLASH,
            policies = listOf(
                PolicyRule(
                    id = "p1", enabled = true, kind = MatchKind.CIDR, value = "10.9.0.0/24",
                    target = RouteTarget.CLASH, clashTarget = "PROXY", note = "备注",
                ),
                PolicyRule(id = "p2", enabled = false, kind = MatchKind.DOMAIN, value = "a.test", target = RouteTarget.ZERO_TIER),
            ),
            ztProxyName = "MyZT",
        ),
        logLevel = "debug",
        bypassPackages = listOf("com.example.a", "com.example.b", "com.example.a"),
    )

    private fun planet(): ByteArray = ByteArray(128).also { it[0] = 0x01 }

    @Test
    fun encodeExcludesYamlAndRoundTripsMetadata() {
        val json = SettingsTransfer.encode(state(), planet(), now = 1000L)
        assertFalse(json.contains("SECRET-YAML"))
        assertTrue(json.contains("配置A"))
        assertTrue(json.contains("https://example.com/a"))

        val b = SettingsTransfer.decode(json)
        assertEquals(listOf("a", "b"), b.profiles.map { it.id })
        assertEquals(listOf("配置A", "配置B"), b.profiles.map { it.name })
        assertEquals("https://example.com/a", b.profiles[0].url)
        assertEquals(111L, b.profiles[0].updatedAt)
        assertEquals(222L, b.profiles[0].fetchedAt)
        assertEquals(333L, b.profiles[1].updatedAt)
        assertEquals("b", b.activeProfileId)
        assertEquals(45, b.autoUpdateMinutes)
        assertEquals("debug", b.logLevel)
    }

    @Test
    fun applyKeepsLocalYamlAndUsesDefaultForNewProfiles() {
        val current = AppState(
            profiles = listOf(
                ClashProfile(id = "a", name = "配置A", yaml = "LOCAL-YAML-A", updatedAt = 1L),
            ),
            activeProfileId = "a",
        )
        val backup = SettingsTransfer.Backup(
            profiles = listOf(
                SettingsTransfer.BackupProfile("a", "配置A改名", "https://e/a", 100L, 200L),
                SettingsTransfer.BackupProfile("c", "新配置", "https://e/c", 300L, 0L),
            ),
            activeProfileId = "c",
            autoUpdateMinutes = 60,
        )
        val out = SettingsTransfer.apply(current, backup, localPlanetAvailable = false)
        assertEquals(listOf("a", "c"), out.profiles.map { it.id })
        // 同 id：保留本地 YAML，其余元数据用导入值
        assertEquals("LOCAL-YAML-A", out.profiles[0].yaml)
        assertEquals("配置A改名", out.profiles[0].name)
        assertEquals("https://e/a", out.profiles[0].url)
        assertEquals(100L, out.profiles[0].updatedAt)
        assertEquals(200L, out.profiles[0].fetchedAt)
        // 新配置：内置默认 YAML
        assertEquals(AppState.DEFAULT_PROFILE, out.profiles[1].yaml)
        assertEquals("c", out.activeProfileId)
        assertEquals(60, out.autoUpdateMinutes)
        // 备份未包含的块：保持原值
        assertEquals(current.logLevel, out.logLevel)
        assertEquals(current.routing, out.routing)
    }

    @Test
    fun fullRoundTripRestoresZerotierLogAndRouting() {
        val original = state()
        val json = SettingsTransfer.encode(original, planet(), now = 2000L)
        val backup = SettingsTransfer.decode(json)
        val out = SettingsTransfer.apply(AppState(), backup, localPlanetAvailable = false)

        assertEquals(2, out.ztNetworks.size)
        assertEquals(original.ztNetworks[0].hexId, out.ztNetworks[0].hexId)
        assertEquals(listOf("10.147.0.1"), out.ztNetworks[0].dnsServers)
        assertEquals(listOf("corp.internal"), out.ztNetworks[0].dnsDomains)
        assertFalse(out.ztNetworks[1].enabled)
        assertEquals(original.moons, out.moons)
        assertTrue(out.useCustomPlanet)
        assertNotNull(backup.zt?.planetBytes)
        assertEquals(0x01, backup.zt!!.planetBytes!![0].toInt())
        assertEquals("debug", out.logLevel)
        assertEquals(RouteTarget.CLASH, out.routing.defaultPriority)
        assertEquals("MyZT", out.routing.ztProxyName)
        assertEquals(2, out.routing.policies.size)
        assertEquals("PROXY", out.routing.policies[0].clashTarget)
        assertEquals("备注", out.routing.policies[0].note)
        assertNull(out.routing.policies[1].clashTarget)
        assertFalse(out.routing.policies[1].enabled)
        // 分应用名单去重后原样恢复
        assertEquals(listOf("com.example.a", "com.example.b"), out.bypassPackages)
    }

    @Test
    fun missingAppsSectionKeepsLocalBypassList() {
        val current = AppState(bypassPackages = listOf("com.local.keep"))
        // 旧版设置文件（没有 apps 段）
        val legacy = """{"format":"clashtier-settings","version":1,"clash":{"profiles":[{"id":"a","name":"A"}]}}"""
        val backup = SettingsTransfer.decode(legacy)
        assertNull(backup.bypassPackages)
        val out = SettingsTransfer.apply(current, backup, localPlanetAvailable = false)
        assertEquals(listOf("com.local.keep"), out.bypassPackages)

        // 明确导出空名单 = 所有应用，导入后清空本地名单；新增包名按导出内容替换
        val emptyBackup = SettingsTransfer.decode(
            SettingsTransfer.encode(AppState(profiles = current.profiles), planetBytes = null, now = 3000L)
        )
        assertEquals(emptyList<String>(), emptyBackup.bypassPackages)
        assertEquals(emptyList<String>(), SettingsTransfer.apply(current, emptyBackup, localPlanetAvailable = false).bypassPackages)

        val replaced = SettingsTransfer.decode(
            SettingsTransfer.encode(AppState(profiles = current.profiles, bypassPackages = listOf("com.new.app")), planetBytes = null, now = 3001L)
        )
        assertEquals(listOf("com.new.app"), SettingsTransfer.apply(current, replaced, localPlanetAvailable = false).bypassPackages)
    }

    @Test
    fun customPlanetRequiresFileOrLocalCopy() {
        val backup = SettingsTransfer.Backup(
            profiles = listOf(SettingsTransfer.BackupProfile("a", "A", "", 0L, 0L)),
            activeProfileId = "a",
            autoUpdateMinutes = 0,
            zt = SettingsTransfer.BackupZt(emptyList(), emptyList(), useCustomPlanet = true, planetBytes = null),
        )
        val noLocal = SettingsTransfer.apply(AppState(), backup, localPlanetAvailable = false)
        assertFalse(noLocal.useCustomPlanet)
        val withLocal = SettingsTransfer.apply(AppState(), backup, localPlanetAvailable = true)
        assertTrue(withLocal.useCustomPlanet)
    }

    @Test
    fun rejectsForeignOrInvalidFiles() {
        val invalid = listOf(
            "",
            "{}",
            "{not json",
            "{\"format\":\"other\",\"version\":1}",
            "{\"format\":\"clashtier-settings\",\"version\":1}",
            "{\"format\":\"clashtier-settings\",\"version\":99,\"clash\":{\"profiles\":[]}}",
            "{\"format\":\"clashtier-settings\",\"version\":1,\"clash\":{\"profiles\":[]}}",
            "{\"format\":\"clashtier-settings\",\"version\":1,\"clash\":{\"profiles\":[{\"id\":\"a\",\"name\":\"A\"}]},\"zerotier\":{\"useCustomPlanet\":true,\"planetBase64\":\"AAAA\"}}",
        )
        for (text in invalid) {
            val failed = runCatching { SettingsTransfer.decode(text) }.isFailure
            assertTrue("should reject: $text", failed)
        }
    }
}
