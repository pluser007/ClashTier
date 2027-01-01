package io.clashtier.app.data

import io.clashtier.app.routing.MatchKind
import io.clashtier.app.routing.PolicyRule
import io.clashtier.app.routing.RouteTarget
import io.clashtier.app.routing.RoutingSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncMergeTest {

    /** 首字节必须为 0x01（World type = planet），用末尾字节区分不同 PLANET 内容 */
    private fun planet(tag: Byte = 0x01): ByteArray = ByteArray(128) { 0x01 }.also {
        it[127] = tag
    }

    private fun baseState(): AppState = AppState(
        profiles = listOf(
            ClashProfile(id = "a", name = "配置A", url = "https://example.com/a", updatedAt = 100L, fetchedAt = 200L),
            ClashProfile(id = "b", name = "配置B", url = "", updatedAt = 300L),
        ),
        activeProfileId = "a",
        autoUpdateMinutes = 0,
        ztNetworks = listOf(ZtNetworkConfig(IdCodec.parse("8056c2e21c000001")!!, "家里")),
        moons = emptyList(),
        useCustomPlanet = false,
        logLevel = "info",
        routing = RoutingSettings(
            defaultPriority = RouteTarget.ZERO_TIER,
            policies = listOf(
                PolicyRule(id = "p1", enabled = true, kind = MatchKind.CIDR, value = "10.9.0.0/24", target = RouteTarget.CLASH),
            ),
            ztProxyName = "ZT",
        ),
        bypassPackages = listOf("com.example.a"),
    )

    private fun backup(state: AppState, planetBytes: ByteArray? = null): SettingsTransfer.Backup =
        SettingsTransfer.decode(SettingsTransfer.encode(state, planetBytes, 0L))

    @Test
    fun fingerprintIgnoresVolatileTimestampsAndPlanetWhenDisabled() {
        val a = backup(baseState())
        val changedTimes = baseState().copy(
            profiles = baseState().profiles.map { it.copy(updatedAt = 9999L, fetchedAt = 8888L) },
        )
        assertEquals(SyncMerge.fingerprint(a), SyncMerge.fingerprint(backup(changedTimes)))

        // 未开启自定义 PLANET 时 planet 字节不参与指纹
        val withPlanetIgnored = baseState().copy(useCustomPlanet = false)
        assertEquals(
            SyncMerge.fingerprint(backup(withPlanetIgnored, planet())),
            SyncMerge.fingerprint(backup(withPlanetIgnored, null)),
        )
    }

    @Test
    fun fingerprintChangesWhenSyncedSettingsChange() {
        val base = backup(baseState())
        val baseFp = SyncMerge.fingerprint(base)
        assertNotEquals(baseFp, SyncMerge.fingerprint(backup(baseState().copy(logLevel = "debug"))))
        assertNotEquals(baseFp, SyncMerge.fingerprint(backup(baseState().copy(bypassPackages = emptyList()))))
        assertNotEquals(baseFp, SyncMerge.fingerprint(backup(baseState().copy(autoUpdateMinutes = 30))))
        assertNotEquals(
            baseFp,
            SyncMerge.fingerprint(backup(baseState().copy(activeProfileId = "b"))),
        )
        val custom = baseState().copy(useCustomPlanet = true)
        assertNotEquals(
            SyncMerge.fingerprint(backup(custom, planet(0x01))),
            SyncMerge.fingerprint(backup(custom, planet(0x02))),
        )
    }

    @Test
    fun mergeCombinesNonOverlappingChangesFromBothSides() {
        val base = backup(baseState())
        val localState = baseState().copy(
            logLevel = "debug",
            ztNetworks = listOf(ZtNetworkConfig(IdCodec.parse("8056c2e21c000002")!!, "公司")),
        )
        val remoteState = baseState().copy(
            bypassPackages = listOf("com.example.x", "com.example.y"),
            routing = RoutingSettings(
                defaultPriority = RouteTarget.CLASH,
                policies = listOf(
                    PolicyRule(id = "p2", enabled = false, kind = MatchKind.DOMAIN, value = "a.test", target = RouteTarget.ZERO_TIER),
                ),
                ztProxyName = "ZT2",
            ),
        )
        val local = backup(localState)
        val remote = backup(remoteState)
        val merged = SyncMerge.merge(base, local, remote)
        assertTrue(merged.conflicts.isEmpty())

        // 本地改了日志级别与 ZeroTier，云端改了应用名单与路由 → 合并后两边改动都在
        assertEquals("debug", merged.backup.logLevel)
        assertEquals(listOf("8056c2e21c000002"), merged.backup.zt?.networks?.map { it.hexId })
        assertEquals(listOf("com.example.x", "com.example.y"), merged.backup.bypassPackages)
        assertEquals("ZT2", merged.backup.routing?.ztProxyName)
        assertEquals(RouteTarget.CLASH, merged.backup.routing?.defaultPriority)
        // Clash 配置两边都没改 → 保持基线
        assertEquals(listOf("a", "b"), merged.backup.profiles.map { it.id })
        assertEquals("a", merged.backup.activeProfileId)
    }

    @Test
    fun mergeKeepsLocalAndReportsConflictWhenSameSectionDiffers() {
        val base = backup(baseState())
        val local = backup(
            baseState().copy(
                routing = RoutingSettings(
                    defaultPriority = RouteTarget.CLASH,
                    policies = emptyList(),
                    ztProxyName = "ZT-LOCAL",
                )
            )
        )
        val remote = backup(
            baseState().copy(
                routing = RoutingSettings(
                    defaultPriority = RouteTarget.ZERO_TIER,
                    policies = emptyList(),
                    ztProxyName = "ZT-REMOTE",
                )
            )
        )
        val merged = SyncMerge.merge(base, local, remote)
        assertEquals(listOf("路由优先级"), merged.conflicts)
        assertEquals("ZT-LOCAL", merged.backup.routing?.ztProxyName)
        assertEquals(RouteTarget.CLASH, merged.backup.routing?.defaultPriority)
    }

    @Test
    fun mergeTreatsSameChangeOnBothSidesAsNoConflict() {
        val base = backup(baseState())
        val changed = baseState().copy(logLevel = "warning")
        val merged = SyncMerge.merge(base, backup(changed), backup(changed))
        assertTrue(merged.conflicts.isEmpty())
        assertEquals("warning", merged.backup.logLevel)
        assertEquals(SyncMerge.fingerprint(backup(changed)), SyncMerge.fingerprint(merged.backup))
    }

    @Test
    fun mergeCarriesCustomPlanetFromChangedSide() {
        val base = backup(baseState().copy(useCustomPlanet = false))
        val localPlanet = planet(0x01)
        val local = backup(baseState().copy(useCustomPlanet = true), localPlanet)
        val remote = backup(baseState().copy(bypassPackages = listOf("com.example.z")))
        val merged = SyncMerge.merge(base, local, remote)
        assertTrue(merged.conflicts.isEmpty())
        assertEquals(true, merged.backup.zt?.useCustomPlanet)
        assertTrue(localPlanet.contentEquals(merged.backup.zt?.planetBytes))
        assertEquals(listOf("com.example.z"), merged.backup.bypassPackages)
    }

    @Test
    fun mergeIgnoresTimestampOnlyProfileDifference() {
        val base = backup(baseState())
        val local = backup(
            baseState().copy(profiles = baseState().profiles.map { it.copy(updatedAt = 777L, fetchedAt = 888L) })
        )
        val remote = backup(baseState().copy(logLevel = "debug"))
        val merged = SyncMerge.merge(base, local, remote)
        assertTrue(merged.conflicts.isEmpty())
        assertEquals("debug", merged.backup.logLevel)
        // local 与 base 只差易变时间戳 → 视为未改动，采用云端 Clash 配置块
        assertEquals(backup(baseState().copy(logLevel = "debug")).profiles.map { it.id }, merged.backup.profiles.map { it.id })
        assertFalse(merged.backup.profiles.any { it.fetchedAt == 888L })
    }

    // ---------------------------------------------------------------- 同步调度判定

    @Test
    fun decideCoversAllSyncCases() {
        assertEquals(SettingsSync.Action.PULL, SettingsSync.decide(false, localChanged = true, remoteChanged = false))
        assertEquals(SettingsSync.Action.NOOP, SettingsSync.decide(true, localChanged = false, remoteChanged = false))
        assertEquals(SettingsSync.Action.PUSH, SettingsSync.decide(true, localChanged = true, remoteChanged = false))
        assertEquals(SettingsSync.Action.PULL, SettingsSync.decide(true, localChanged = false, remoteChanged = true))
        assertEquals(SettingsSync.Action.MERGE, SettingsSync.decide(true, localChanged = true, remoteChanged = true))
    }

    @Test
    fun intervalDueAndNextDueAt() {
        val now = 10_000_000L
        assertTrue(SettingsSync.isDue(0L, 15, now))
        assertTrue(SettingsSync.isDue(now + 1, 15, now)) // 时间回拨视为到期
        val last = now - 14 * 60_000L
        assertFalse(SettingsSync.isDue(last, 15, now))
        assertTrue(SettingsSync.isDue(now - 15 * 60_000L, 15, now))
        // 间隔越界自动归一到 1..1440
        assertEquals(1, WebDavConfig.normalizeInterval(0))
        assertEquals(1440, WebDavConfig.normalizeInterval(99999))

        val disabled = AppState(webDav = WebDavConfig(url = "https://dav.example.com/a.json", syncPassword = "pw", autoSync = false))
        assertEquals(0L, SettingsSync.nextDueAt(disabled))
        val enabled = disabled.copy(
            webDav = disabled.webDav.copy(autoSync = true, syncIntervalMinutes = 10, lastAttemptAt = now)
        )
        assertEquals(now + 10 * 60_000L, SettingsSync.nextDueAt(enabled))
        val never = enabled.copy(webDav = enabled.webDav.copy(lastAttemptAt = 0L))
        assertEquals(0L, SettingsSync.nextDueAt(never))
    }

    @Test
    fun encodeWithSyncMetaRoundTripsAndDecodeIgnoresIt() {
        val json = SettingsTransfer.encode(
            baseState(),
            null,
            1234L,
            linkedMapOf("rev" to 7, "updatedAt" to 1234L, "device" to "dev1", "deviceName" to "Phone"),
        )
        val meta = SettingsTransfer.readSyncMeta(json)
        assertEquals(7, (meta?.get("rev") as Number).toInt())
        assertEquals("dev1", meta?.get("device"))
        assertEquals("Phone", meta?.get("deviceName"))
        // sync 段不影响正常设置解析
        val b = SettingsTransfer.decode(json)
        assertEquals(2, b.profiles.size)
        // 导出文件（无 syncMeta）不带该段
        val exported = SettingsTransfer.encode(baseState(), null, 1234L)
        assertFalse(exported.contains("\"sync\""))
        assertEquals(null, SettingsTransfer.readSyncMeta(exported))
    }
}
