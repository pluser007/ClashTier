package io.clashtier.app.util

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import io.clashtier.app.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 应用侧日志：同时写 logcat 与内部文件 `files/clashtier/app.log`（供「日志选项 → 导出日志」使用）。
 * 只记录 VPN 生命周期/重载/错误等关键事件，不记录每条连接。
 */
object AppLog {
    private const val MAX_INTERNAL_BYTES = 1_000_000L

    @Volatile
    private var dir: File? = null

    /** 在 Activity / Service 启动时调用一次即可（重复调用无副作用） */
    fun attach(ctx: Context) {
        if (dir == null) dir = File(ctx.applicationContext.filesDir, "clashtier")
    }

    fun file(): File? = dir?.let { File(it, LogFiles.APP_LOG_NAME) }

    fun i(tag: String, msg: String) {
        Log.i(tag, msg)
        write("I", tag, msg, null)
    }

    fun w(tag: String, msg: String, t: Throwable? = null) {
        Log.w(tag, msg, t)
        write("W", tag, msg, t)
    }

    fun e(tag: String, msg: String, t: Throwable? = null) {
        Log.e(tag, msg, t)
        write("E", tag, msg, t)
    }

    private fun write(level: String, tag: String, msg: String, t: Throwable?) {
        val f = file() ?: return
        val ts = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val line = buildString {
            append(ts).append(' ').append(level).append('/').append(tag).append(": ").append(msg)
            if (t != null) append('\n').append(Log.getStackTraceString(t))
            append('\n')
        }
        runCatching {
            synchronized(this) {
                f.parentFile?.mkdirs()
                trimIfTooLarge(f)
                f.appendText(line)
            }
        }
    }

    /** 超过上限时丢掉前一半（对齐到换行，避免截断 UTF-8 字符） */
    private fun trimIfTooLarge(f: File) {
        if (f.length() <= MAX_INTERNAL_BYTES) return
        val bytes = f.readBytes()
        var cut = bytes.size / 2
        while (cut < bytes.size && bytes[cut] != '\n'.code.toByte()) cut++
        if (cut < bytes.size) cut++
        f.writeBytes(bytes.copyOfRange(cut, bytes.size))
    }
}

/**
 * 内部日志文件管理与导出：
 *  - 内部记录：`files/clashtier/app.log`（应用事件）与 `files/clashtier/clash/mihomo.log`（mihomo 内核）；
 *  - 导出：合并成单个 txt 写入 `手机存储/Download/ClashTier/ClashTier-log-yyyyMMdd-HHmmss.txt`
 *    （Android 10+ 走 MediaStore，无需存储权限；Android 8/9 需 WRITE_EXTERNAL_STORAGE）；
 *  - 清空：只把内部两个文件截断为 0 字节，已导出的文件不受影响。
 */
object LogFiles {
    const val APP_LOG_NAME = "app.log"
    const val CORE_LOG_NAME = "mihomo.log"
    const val EXPORT_REL_DIR = "ClashTier"
    private const val MAX_EXPORT_BYTES = 2 * 1024 * 1024

    fun appLog(ctx: Context): File =
        File(File(ctx.applicationContext.filesDir, "clashtier"), APP_LOG_NAME)

    fun coreLog(ctx: Context): File =
        File(File(ctx.applicationContext.filesDir, "clashtier"), "clash/$CORE_LOG_NAME")

    fun buildExportContent(ctx: Context, now: Long = System.currentTimeMillis()): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder()
        sb.append("ClashTier 日志导出\n")
        sb.append("导出时间: ").append(fmt.format(Date(now))).append('\n')
        sb.append("版本: ").append(BuildConfig.VERSION_NAME).append(" (").append(BuildConfig.VERSION_CODE).append(")\n")
        sb.append("设备: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append(" · Android ").append(Build.VERSION.RELEASE)
            .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n\n")
        sb.append("========== 应用日志 (").append(APP_LOG_NAME).append(") ==========\n")
        sb.append(readTail(appLog(ctx))).append('\n')
        sb.append("========== mihomo 内核日志 (").append(CORE_LOG_NAME).append(") ==========\n")
        sb.append(readTail(coreLog(ctx))).append('\n')
        return sb.toString()
    }

    private fun readTail(f: File): String {
        if (!f.isFile || f.length() == 0L) return "(暂无记录)"
        return runCatching {
            val bytes = f.readBytes()
            if (bytes.size <= MAX_EXPORT_BYTES) {
                String(bytes, Charsets.UTF_8)
            } else {
                var start = bytes.size - MAX_EXPORT_BYTES
                while (start < bytes.size && bytes[start] != '\n'.code.toByte()) start++
                "…（超过 2 MB，仅保留末尾部分）\n" + String(bytes, start, bytes.size - start, Charsets.UTF_8)
            }
        }.getOrElse { "(读取失败: ${it.message})" }
    }

    /** 导出日志；返回展示用路径（如 `下载/ClashTier/ClashTier-log-20261230-151230.txt`） */
    fun export(ctx: Context): Result<String> {
        val now = System.currentTimeMillis()
        val content = buildExportContent(ctx, now)
        val name = "ClashTier-log-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(now)) + ".txt"
        return runCatching { writeDownload(ctx, name, content, "text/plain") }
    }

    /** 写入 `手机存储/下载/ClashTier/<name>`，返回展示用路径 `下载/ClashTier/<name>`（日志与设置导出共用） */
    fun writeDownload(ctx: Context, name: String, content: String, mime: String = "text/plain"): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            writeViaMediaStore(ctx, name, content, mime)
        } else {
            writeLegacyDownload(name, content)
        }
        return "下载/$EXPORT_REL_DIR/$name"
    }

    private fun writeViaMediaStore(ctx: Context, name: String, content: String, mime: String) {
        val resolver = ctx.applicationContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/$EXPORT_REL_DIR")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("无法在 下载/$EXPORT_REL_DIR 创建文件")
        try {
            resolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
                ?: error("无法写入导出文件")
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    @Suppress("DEPRECATION")
    private fun writeLegacyDownload(name: String, content: String) {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), EXPORT_REL_DIR)
        if (!dir.isDirectory && !dir.mkdirs()) error("无法创建目录 ${dir.absolutePath}")
        File(dir, name).writeBytes(content.toByteArray(Charsets.UTF_8))
    }

    /** 只清空内部日志记录（app.log / mihomo.log）；已导出的文件不动 */
    fun clearInternal(ctx: Context) {
        for (f in listOf(appLog(ctx), coreLog(ctx))) {
            runCatching { if (f.exists()) FileOutputStream(f, false).use { } }
        }
    }

    fun sizeOf(f: File): Long = if (f.isFile) f.length() else 0L

    fun formatSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.2f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes 字节"
    }
}
