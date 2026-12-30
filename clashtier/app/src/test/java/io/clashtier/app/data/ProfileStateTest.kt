package io.clashtier.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileStateTest {
    private fun profile(id: String, name: String = id, url: String = "", fetchedAt: Long = 0L, yaml: String = "rules:\n  - MATCH,DIRECT") =
        ClashProfile(id = id, name = name, url = url, yaml = yaml, fetchedAt = fetchedAt)

    @Test
    fun defaultStateHasSingleActiveProfile() {
        val s = AppState()
        assertEquals(1, s.profiles.size)
        assertEquals(AppState.DEFAULT_PROFILE_ID, s.activeProfile.id)
        assertEquals("默认配置", s.profileName)
        assertEquals(AppState.DEFAULT_PROFILE, s.profileYaml)
    }

    @Test
    fun derivedProfileFieldsFollowActiveIdAndFallback() {
        val a = profile("a", "A", yaml = "a-yaml")
        val b = profile("b", "B", yaml = "b-yaml")
        val s = AppState(profiles = listOf(a, b), activeProfileId = "b")
        assertEquals("B", s.profileName)
        assertEquals("b-yaml", s.profileYaml)
        // activeProfileId 失效时回退到第一个配置
        val broken = s.copy(activeProfileId = "missing")
        assertEquals("A", broken.profileName)
        assertEquals("a-yaml", broken.profileYaml)
    }

    @Test
    fun addSwitchAndRemoveProfiles() {
        val s0 = AppState(profiles = listOf(profile("a", "A")), activeProfileId = "a")
        val s1 = s0.addProfile(profile("b", "B"))
        assertEquals(listOf("a", "b"), s1.profiles.map { it.id })
        assertEquals("b", s1.activeProfileId)
        // 不切换当前配置的新增
        val s2 = s1.addProfile(profile("c", "C"), makeActive = false)
        assertEquals("b", s2.activeProfileId)
        // 删除当前配置 → 自动切到剩余第一个
        val s3 = s2.removeProfile("b")
        assertEquals(listOf("a", "c"), s3.profiles.map { it.id })
        assertEquals("a", s3.activeProfileId)
        // 删除非当前配置不影响当前
        val s4 = s3.removeProfile("c")
        assertEquals("a", s4.activeProfileId)
        // 只剩一个时不允许删除
        val s5 = s4.removeProfile("a")
        assertEquals(s4, s5)
    }

    @Test
    fun updateActiveOnlyTouchesActiveProfile() {
        val s0 = AppState(
            profiles = listOf(profile("a", "A", yaml = "old"), profile("b", "B", yaml = "b")),
            activeProfileId = "a",
        )
        val s1 = s0.updateActive { it.copy(name = "A2", yaml = "new") }
        assertEquals("A2", s1.profiles[0].name)
        assertEquals("new", s1.profiles[0].yaml)
        assertEquals("B", s1.profiles[1].name)
        assertEquals("b", s1.profiles[1].yaml)
    }

    @Test
    fun isDueRespectsIntervalUrlAndSchedule() {
        val now = 1_000_000_000L
        val minute = 60_000L
        val p = profile("a", url = "https://example.com/sub", fetchedAt = now - 10 * minute)
        assertFalse(ProfileUpdater.isDue(p, 0, now)) // 关闭
        assertFalse(ProfileUpdater.isDue(p.copy(url = ""), 60, now)) // 无订阅地址
        assertTrue(ProfileUpdater.isDue(p.copy(fetchedAt = 0L), 60, now)) // 从未拉取
        assertTrue(ProfileUpdater.isDue(p.copy(fetchedAt = now + minute), 60, now)) // 时间回拨
        assertFalse(ProfileUpdater.isDue(p, 11, now)) // 10 分钟前拉过，间隔 11 分钟未到
        assertTrue(ProfileUpdater.isDue(p, 10, now)) // 恰好 10 分钟到期
        assertTrue(ProfileUpdater.isDue(p, 5, now)) // 超过 5 分钟间隔
    }

    @Test
    fun nextDueAtUsesOldestFetchedAt() {
        val now = System.currentTimeMillis()
        val s0 = AppState(autoUpdateMinutes = 0, profiles = listOf(profile("a", url = "u", fetchedAt = now)))
        assertEquals(0L, ProfileUpdater.nextDueAt(s0))
        val s1 = AppState(autoUpdateMinutes = 30, profiles = listOf(profile("a", url = "")))
        assertEquals(0L, ProfileUpdater.nextDueAt(s1))
        val s2 = AppState(
            autoUpdateMinutes = 30,
            profiles = listOf(
                profile("a", url = "u1", fetchedAt = now - 10 * 60_000L),
                profile("b", url = "u2", fetchedAt = now - 20 * 60_000L),
            ),
        )
        assertEquals(now - 20 * 60_000L + 30 * 60_000L, ProfileUpdater.nextDueAt(s2))
        val s3 = AppState(autoUpdateMinutes = 30, profiles = listOf(profile("a", url = "u", fetchedAt = 0L)))
        assertTrue(ProfileUpdater.nextDueAt(s3) <= System.currentTimeMillis())
    }
}
