package io.clashtier.app.data

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.Base64
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** WebDAV 操作失败（消息可直接展示给用户）；继承 IOException 便于统一按网络错误处理 */
open class WebDavException(message: String) : IOException(message)

/** 云端同步文件不存在（HTTP 404）：自动同步据此判断是否需要首次上传 */
class WebDavNotFoundException(message: String) : WebDavException(message)

/**
 * 最小 WebDAV 客户端（1.0.4）：只用到 PUT 上传、GET 下载，以及父目录缺失时按需 MKCOL 建目录。
 * 鉴权使用 HTTP Basic（预发送 Authorization 头，避免 401 二次握手）。
 * 同步文件是加密后的 JSON 信封，单文件很小；响应体上限 4 MB。
 */
object WebDavClient {
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 20_000
    private const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024

    /** 校验并规范化 WebDAV 地址；不合法时抛 [WebDavException] */
    fun validateUrl(raw: String): String {
        val url = raw.trim()
        if (url.isEmpty()) throw WebDavException("请先填写 WebDAV 地址")
        val parsed = try {
            URL(url)
        } catch (e: Exception) {
            throw WebDavException("WebDAV 地址格式无效：$url")
        }
        val proto = parsed.protocol?.lowercase()
        if (proto != "http" && proto != "https") {
            throw WebDavException("WebDAV 地址需以 http:// 或 https:// 开头")
        }
        if (parsed.host.isNullOrBlank()) throw WebDavException("WebDAV 地址缺少主机名：$url")
        return url
    }

    /** 上传（PUT）；父目录不存在时尝试逐级 MKCOL 后重试一次 */
    fun put(rawUrl: String, username: String, password: String, body: ByteArray) {
        val url = validateUrl(rawUrl)
        var code = send("PUT", url, username, password, body)
        if (code in 200..299) return
        if (code == 404 || code == 409) {
            ensureParents(url, username, password)
            code = send("PUT", url, username, password, body)
            if (code in 200..299) return
        }
        throw httpError(code, "上传")
    }

    /** 下载（GET）；返回响应体字节 */
    fun get(rawUrl: String, username: String, password: String): ByteArray {
        val url = validateUrl(rawUrl)
        var conn: HttpURLConnection? = null
        try {
            conn = open("GET", url, username, password, null)
            val code = conn.responseCode
            if (code == 404) throw WebDavNotFoundException("云端还没有同步文件（HTTP 404），请先上传")
            if (code !in 200..299) throw httpError(code, "下载")
            val out = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_RESPONSE_BYTES) throw WebDavException("云端同步文件过大（上限 4 MB）")
                }
            }
            return out.toByteArray()
        } catch (e: WebDavException) {
            throw e
        } catch (t: Throwable) {
            throw WebDavException("网络错误：" + ProfileFetcher.describeError(t))
        } finally {
            conn?.disconnect()
        }
    }

    /** 逐级创建文件所在目录；已存在/服务器不支持等情况容忍，最终以重试 PUT 的结果为准 */
    private fun ensureParents(fileUrl: String, username: String, password: String) {
        val u = URL(fileUrl)
        val segments = (u.path ?: "").split('/').filter { it.isNotEmpty() }
        if (segments.size <= 1) return
        val authority = u.authority ?: return
        var prefix = ""
        for (seg in segments.dropLast(1)) {
            prefix += "/$seg"
            val dirUrl = "${u.protocol}://$authority$prefix/"
            val code = runCatching { mkcol(dirUrl, username, password) }.getOrNull() ?: continue
            if (code == 401) throw httpError(401, "创建目录")
            if (code == 403) throw WebDavException("WebDAV 拒绝创建目录（403）：权限不足（$prefix）")
            // 2xx=已创建，405=已存在，其它（如 301/409/501）忽略，交给 PUT 重试决定
        }
    }

    /**
     * 发送 MKCOL 请求（仅创建目录，无请求体）。
     * 标准 HttpURLConnection 在部分运行时禁止自定义方法名（JDK 只允许 GET/POST/...），
     * 因此直接用 Socket / SSLSocket 发一行 MKCOL，只读取响应状态行。
     */
    private fun mkcol(dirUrl: String, username: String, password: String): Int {
        val u = URL(dirUrl)
        val isHttps = u.protocol.equals("https", ignoreCase = true)
        val port = if (u.port > 0) u.port else if (isHttps) 443 else 80
        val defaultPort = if (isHttps) 443 else 80
        val plain = Socket()
        plain.connect(InetSocketAddress(u.host, port), CONNECT_TIMEOUT_MS)
        plain.soTimeout = READ_TIMEOUT_MS
        val socket: Socket = if (isHttps) {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            (factory.createSocket(plain, u.host, port, true) as SSLSocket).apply {
                sslParameters = sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                startHandshake()
            }
        } else {
            plain
        }
        try {
            val path = (u.file ?: "/").substringBefore('?').ifEmpty { "/" }
            val hostHeader = if (port == defaultPort) u.host else "${u.host}:$port"
            val req = buildString {
                append("MKCOL ").append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("User-Agent: ClashTier/1.0 (webdav-sync)\r\n")
                if (username.isNotEmpty() || password.isNotEmpty()) {
                    val token = Base64.getEncoder().encodeToString("$username:$password".toByteArray(Charsets.UTF_8))
                    append("Authorization: Basic ").append(token).append("\r\n")
                }
                append("Content-Length: 0\r\n")
                append("Connection: close\r\n\r\n")
            }
            socket.getOutputStream().apply {
                write(req.toByteArray(Charsets.UTF_8))
                flush()
            }
            val input = socket.getInputStream()
            val line = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) break
                if (b == '\n'.code) break
                line.write(b)
            }
            val status = line.toString("ISO-8859-1").trim()
            val parts = status.split(' ')
            if (parts.size < 2 || !parts[0].startsWith("HTTP/")) {
                throw WebDavException("WebDAV 创建目录失败：响应格式无效")
            }
            return parts[1].toIntOrNull() ?: throw WebDavException("WebDAV 创建目录失败：响应状态无效")
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun send(method: String, url: String, username: String, password: String, body: ByteArray?): Int {
        var conn: HttpURLConnection? = null
        try {
            conn = open(method, url, username, password, body)
            if (body != null) conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            // 读完响应体，避免复用连接时残留数据（也兼容部分服务器要求读完错误流）
            runCatching {
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                stream?.use { it.readBytes() }
            }
            return code
        } catch (e: WebDavException) {
            throw e
        } catch (t: Throwable) {
            throw WebDavException("网络错误：" + ProfileFetcher.describeError(t))
        } finally {
            conn?.disconnect()
        }
    }

    private fun open(
        method: String,
        url: String,
        username: String,
        password: String,
        body: ByteArray?,
    ): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.instanceFollowRedirects = true
        conn.useCaches = false
        conn.setRequestProperty("User-Agent", "ClashTier/1.0 (webdav-sync)")
        if (username.isNotEmpty() || password.isNotEmpty()) {
            val token = Base64.getEncoder().encodeToString("$username:$password".toByteArray(Charsets.UTF_8))
            conn.setRequestProperty("Authorization", "Basic $token")
        }
        if (body != null) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            conn.setFixedLengthStreamingMode(body.size)
        }
        return conn
    }

    private fun httpError(code: Int, action: String): WebDavException = WebDavException(
        when (code) {
            401 -> "WebDAV 认证失败（401）：请检查用户名和密码"
            403 -> "WebDAV 拒绝访问（403）：权限不足"
            404 -> "WebDAV 地址不存在（404）：请检查地址"
            405 -> "WebDAV 不支持该操作（405）"
            409 -> "WebDAV 目录不存在（409）：请检查地址或服务器是否支持 WebDAV"
            507 -> "WebDAV 存储空间不足（507）"
            else -> "WebDAV $action 失败（HTTP $code）"
        }
    )
}
