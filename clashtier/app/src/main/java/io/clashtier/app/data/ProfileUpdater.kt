package io.clashtier.app.data

import android.content.Context
import io.clashtier.app.util.AppLog
import java.net.HttpURLConnection
import java.net.URL

/** 订阅拉取（阻塞调用，需要在 IO 线程执行） */
object ProfileFetcher {
    fun fetch(url: String): Result<String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 15000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "ClashTier/1.0 (mihomo)")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                Result.failure(IllegalStateException("HTTP $code ${conn.responseMessage.orEmpty()}".trim()))
            } else {
                val text = conn.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
                if (text.isBlank()) Result.failure(IllegalStateException("响应为空（0 字节或只有空白）"))
                else Result.success(text)
            }
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            conn?.disconnect()
        }
    }

    fun describeError(t: Throwable): String = when (t) {
        is java.net.UnknownHostException -> "无法解析域名 ${t.message.orEmpty()}".trim()
        is java.net.SocketTimeoutException -> "连接/读取超时"
        is javax.net.ssl.SSLException -> "TLS/证书错误：${t.message ?: t.javaClass.simpleName}"
        is java.net.ConnectException -> "无法连接服务器：${t.message.orEmpty()}".trim()
        is java.net.MalformedURLException -> "链接格式无效"
        else -> t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
    }
}

/**
 * 多配置的订阅自动更新。
 *
 * 调度：`tick()` 由两处周期调用（VPN 前台服务每 20s、App 界面每 20s）——对填写了订阅地址、
 * 且距上次拉取 ≥ `autoUpdateMinutes` 分钟的配置重新拉取。更新写入 SharedPreferences 后，
 * VpnService 的配置监听会唤醒热重载；若更新的不是当前配置，只更新存储不触发重载。
 * 连接断开且 App 未打开时不拉取（无常驻后台任务）。
 */
object ProfileUpdater {
    private const val TAG = "ProfileUpdater"

    data class Report(
        val updated: List<String> = emptyList(),
        val failed: List<Pair<String, String>> = emptyList(),
        /** true 表示本次没有到期的配置（间隔为 0、没有订阅、或都没到期） */
        val skipped: Boolean = false,
        /** true 表示没有任何填写了订阅地址的配置 */
        val noSubscriptions: Boolean = false,
    )

    internal fun isDue(p: ClashProfile, intervalMinutes: Int, now: Long): Boolean {
        if (intervalMinutes <= 0) return false
        if (p.url.isBlank()) return false
        if (p.fetchedAt <= 0L || p.fetchedAt > now) return true
        return now - p.fetchedAt >= intervalMinutes * 60_000L
    }

    /** 定时检查：只更新到期的配置；未开启/无订阅/都没到期时直接返回 skipped */
    @Synchronized
    fun tick(ctx: Context, now: Long = System.currentTimeMillis()): Report {
        val store = SettingsStore(ctx)
        val state = store.load()
        val interval = state.autoUpdateMinutes
        if (interval <= 0) return Report(skipped = true)
        val due = state.profiles.filter { isDue(it, interval, now) }
        if (due.isEmpty()) {
            val hasUrl = state.profiles.any { it.url.isNotBlank() }
            return Report(skipped = true, noSubscriptions = !hasUrl)
        }
        return runUpdate(store, due, now, auto = true)
    }

    /** 手动"立即更新全部订阅"：忽略间隔，更新所有有订阅地址的配置 */
    @Synchronized
    fun updateAll(ctx: Context, now: Long = System.currentTimeMillis()): Report {
        val store = SettingsStore(ctx)
        val state = store.load()
        val targets = state.profiles.filter { it.url.isNotBlank() }
        if (targets.isEmpty()) return Report(noSubscriptions = true)
        return runUpdate(store, targets, now, auto = false)
    }

    private fun runUpdate(
        store: SettingsStore,
        targets: List<ClashProfile>,
        now: Long,
        auto: Boolean,
    ): Report {
        val updated = ArrayList<String>()
        val failed = ArrayList<Pair<String, String>>()
        for (t in targets) {
            // 每次拉取前重新读取，避免覆盖期间用户对其他配置的改动
            var state = store.load()
            val current = state.profiles.firstOrNull { it.id == t.id } ?: continue
            val url = current.url.trim()
            if (url.isEmpty()) continue
            ProfileFetcher.fetch(url).fold(
                onSuccess = { body ->
                    state = state.updateProfile(current.id) {
                        it.copy(yaml = body, updatedAt = now, fetchedAt = now, lastError = "")
                    }
                    store.save(state)
                    updated.add(current.name)
                    AppLog.i(
                        TAG,
                        (if (auto) "定时更新成功" else "手动更新成功") +
                            ": ${current.name} (${body.toByteArray(Charsets.UTF_8).size} 字节)",
                    )
                },
                onFailure = { e ->
                    val reason = ProfileFetcher.describeError(e)
                    state = state.updateProfile(current.id) { it.copy(fetchedAt = now, lastError = reason) }
                    store.save(state)
                    failed.add(current.name to reason)
                    AppLog.w(
                        TAG,
                        (if (auto) "定时更新失败" else "手动更新失败") + ": ${current.name}: $reason",
                    )
                },
            )
        }
        return Report(updated = updated, failed = failed, skipped = false)
    }

    /** 预计的下一次自动更新检查时间（毫秒）；未开启 / 无订阅时返回 0 */
    fun nextDueAt(state: AppState): Long {
        val interval = state.autoUpdateMinutes
        if (interval <= 0) return 0L
        val withUrl = state.profiles.filter { it.url.isNotBlank() }
        if (withUrl.isEmpty()) return 0L
        if (withUrl.any { it.fetchedAt <= 0L }) return System.currentTimeMillis()
        val oldest = withUrl.minOf { it.fetchedAt }
        return oldest + interval * 60_000L
    }
}
