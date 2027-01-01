package io.clashtier.app.data

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.Collections

/**
 * 用 JDK 自带 ServerSocket 起一个最小 HTTP/1.1 测试服务器（android.jar 环境没有 com.sun.net.httpserver），
 * 验证 WebDAV 的 Basic 认证、PUT/GET、409 后逐级 MKCOL 重试与错误映射。
 */
class WebDavClientTest {

    private lateinit var server: MiniDavServer
    private val methods: MutableList<String> get() = server.methods

    private fun url(): String = "http://127.0.0.1:${server.port}/dav/ClashTier/clashtier-sync.json"

    @Before
    fun setUp() {
        server = MiniDavServer()
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun putAndGetRoundTripWithBasicAuth() {
        server.allowParents()
        val payload = "{\"encrypted\":\"payload\"}".toByteArray()
        WebDavClient.put(url(), "alice", "secret", payload)
        assertArrayEquals(payload, server.stored)
        assertArrayEquals(payload, WebDavClient.get(url(), "alice", "secret"))
        assertTrue(methods.contains("PUT"))
        assertTrue(methods.contains("GET"))
    }

    @Test
    fun createsParentCollectionsAndRetriesPut() {
        val payload = "hello".toByteArray()
        WebDavClient.put(url(), "alice", "secret", payload)
        assertArrayEquals(payload, server.stored)
        assertTrue(server.collections.contains("/dav/"))
        assertTrue(server.collections.contains("/dav/ClashTier/"))
        assertTrue(methods.count { it == "MKCOL" } >= 2)
        assertTrue(methods.count { it == "PUT" } >= 2)
    }

    @Test
    fun authFailureIsMappedToClearMessage() {
        server.allowParents()
        val ex = assertThrows(WebDavException::class.java) {
            WebDavClient.put(url(), "alice", "wrong", "x".toByteArray())
        }
        assertTrue(ex.message.orEmpty().contains("认证失败"))
    }

    @Test
    fun getMissingFileAndDownloadAuthErrorAreMapped() {
        server.allowParents()
        val missing = assertThrows(WebDavException::class.java) {
            WebDavClient.get(url(), "alice", "secret")
        }
        assertTrue(missing.message.orEmpty().contains("还没有同步文件"))

        val denied = assertThrows(WebDavException::class.java) {
            WebDavClient.get(url(), "bob", "bad")
        }
        assertTrue(denied.message.orEmpty().contains("认证失败"))
    }

    @Test
    fun validateUrlChecksSchemeAndHost() {
        assertEquals("https://dav.example.com/a/b.json", WebDavClient.validateUrl(" https://dav.example.com/a/b.json "))
        assertThrows(WebDavException::class.java) { WebDavClient.validateUrl("") }
        assertThrows(WebDavException::class.java) { WebDavClient.validateUrl("ftp://example.com/x") }
        assertThrows(WebDavException::class.java) { WebDavClient.validateUrl("not a url") }
    }

    // ---------------------------------------------------------------- mini WebDAV server

    private class MiniDavServer : Closeable {
        val methods: MutableList<String> = Collections.synchronizedList(ArrayList())
        val collections: MutableSet<String> = Collections.synchronizedSet(HashSet())
        @Volatile var stored: ByteArray? = null
        private val expectedAuth = "Basic " + Base64.getEncoder().encodeToString("alice:secret".toByteArray())
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort
        private val thread = Thread { acceptLoop() }.apply { isDaemon = true; start() }

        fun allowParents() {
            collections.add("/dav/")
            collections.add("/dav/ClashTier/")
        }

        private fun acceptLoop() {
            while (!socket.isClosed) {
                try {
                    socket.accept().use { handle(it) }
                } catch (e: IOException) {
                    break
                }
            }
        }

        private fun handle(s: Socket) {
            val input = BufferedInputStream(s.getInputStream())
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore('?')
            methods.add(method)
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            val body = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(body, read, length - read)
                if (n < 0) break
                read += n
            }

            val out = s.getOutputStream()
            fun respond(code: Int, reason: String, data: ByteArray = ByteArray(0)) {
                val head = "HTTP/1.1 $code $reason\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n"
                out.write(head.toByteArray())
                if (data.isNotEmpty()) out.write(data)
                out.flush()
            }

            if (headers["authorization"] != expectedAuth) {
                respond(401, "Unauthorized")
                return
            }
            when (method) {
                "MKCOL" -> {
                    val normalized = if (path.endsWith("/")) path else "$path/"
                    val parent = normalized.dropLast(1).substringBeforeLast('/', "")
                    val parentDir = if (parent.isEmpty()) "/" else "$parent/"
                    if (parentDir != "/" && !collections.contains(parentDir)) {
                        respond(409, "Conflict")
                    } else {
                        collections.add(normalized)
                        respond(201, "Created")
                    }
                }
                "PUT" -> {
                    val parentDir = path.substringBeforeLast('/', "") + "/"
                    if (parentDir != "/" && !collections.contains(parentDir)) {
                        respond(409, "Conflict")
                    } else {
                        stored = body.copyOf(read)
                        respond(201, "Created")
                    }
                }
                "GET" -> {
                    val data = stored
                    if (data == null) respond(404, "Not Found")
                    else respond(200, "OK", data)
                }
                else -> respond(405, "Method Not Allowed")
            }
        }

        private fun readLine(input: InputStream): String? {
            val buf = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
                if (b == '\n'.code) {
                    val s = buf.toString("UTF-8")
                    return if (s.endsWith("\r")) s.dropLast(1) else s
                }
                buf.write(b)
            }
        }

        override fun close() {
            runCatching { socket.close() }
        }
    }
}
