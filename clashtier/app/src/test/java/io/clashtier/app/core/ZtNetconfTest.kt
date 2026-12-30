package io.clashtier.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class ZtNetconfTest {

    private fun inet4(ip: String, prefix: Int): ByteArray {
        val parts = ip.split('.').map { it.toInt() }
        return byteArrayOf(
            0x04,
            parts[0].toByte(), parts[1].toByte(), parts[2].toByte(), parts[3].toByte(),
            (prefix shr 8).toByte(), (prefix and 0xFF).toByte(),
        )
    }

    private fun inet6(ip: String, prefix: Int): ByteArray {
        val addr = java.net.InetAddress.getByName(ip).address
        val out = ByteArrayOutputStream()
        out.write(0x06)
        out.write(addr)
        out.write(prefix shr 8)
        out.write(prefix and 0xFF)
        return out.toByteArray()
    }

    private fun route(target: ByteArray, via: ByteArray, flags: Int, metric: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(target)
        out.write(via)
        out.write((flags shr 8) and 0xFF)
        out.write(flags and 0xFF)
        out.write((metric shr 8) and 0xFF)
        out.write(metric and 0xFF)
        return out.toByteArray()
    }

    private fun dns(domain: String, vararg servers: ByteArray): ByteArray {
        val field = ByteArray(128)
        val d = domain.toByteArray(Charsets.ISO_8859_1)
        System.arraycopy(d, 0, field, 0, minOf(d.size, 127))
        val out = ByteArrayOutputStream()
        out.write(field)
        for (i in 0 until 4) {
            if (i < servers.size) out.write(servers[i]) else out.write(0x00)
        }
        return out.toByteArray()
    }

    /** ZeroTier 字典转义：0x00 / CR / LF / '\\' / '=' 前加 '\\' */
    private fun escape(bytes: ByteArray): String {
        val sb = StringBuilder()
        for (b in bytes) {
            when (val c = b.toInt() and 0xFF) {
                0 -> sb.append("\\0")
                10 -> sb.append("\\n")
                13 -> sb.append("\\r")
                '\\'.code -> sb.append("\\\\")
                '='.code -> sb.append("\\=")
                else -> sb.append(c.toChar())
            }
        }
        return sb.toString()
    }

    @Test
    fun parsesDictionaryEscapes() {
        val dict = ZtNetconf.parseDictionary("A=hello\\0world\nB=x\\=y\\\\z\nC=line1\\nline2\r\n")
        assertEquals("hello\u0000world", String(dict["A"]!!, Charsets.ISO_8859_1))
        assertEquals("x=y\\z", String(dict["B"]!!, Charsets.ISO_8859_1))
        assertEquals("line1\nline2\r", String(dict["C"]!!, Charsets.ISO_8859_1))
    }

    @Test
    fun parsesRoutesAndDnsFromNetconf() {
        val rt = ByteArrayOutputStream().apply {
            write(route(inet4("10.147.0.0", 16), byteArrayOf(0x00), 0, 0))
            write(route(inet4("192.168.50.0", 24), inet4("10.147.0.1", 32), 0, 100))
            write(route(inet6("fd00:1::", 64), byteArrayOf(0x00), 0, 0))
        }.toByteArray()
        val dnsBytes = dns("corp.internal", inet4("10.147.0.1", 32), byteArrayOf(0x00), inet4("10.147.0.2", 32))

        val text = buildString {
            append("nwid=8056c2e21c000001\n")
            append("RT=").append(escape(rt)).append('\n')
            append("DNS=").append(escape(dnsBytes)).append('\n')
            append("OR=0\n")
        }
        val conf = ZtNetconf.parseText(text)

        assertEquals(
            listOf("10.147.0.0/16", "192.168.50.0/24", "fd00:1::/64"),
            conf.routes.map { it.text },
        )
        assertEquals(listOf("corp.internal"), conf.dnsDomains)
        assertEquals(listOf("10.147.0.1", "10.147.0.2"), conf.dnsServers)
    }

    @Test
    fun parsesAssignedAddressesFromNetconf() {
        val ipBytes = ByteArrayOutputStream().apply {
            write(inet4("10.147.17.5", 16))
            write(inet6("fd00:1::5", 64))
        }.toByteArray()
        val conf = ZtNetconf.parseText("nwid=8056c2e21c000001\nI=" + escape(ipBytes) + "\n")
        // 网段（主机位清零）用于生成注入规则
        assertEquals(listOf("10.147.0.0/16", "fd00:1::/64"), conf.assigned.map { it.text })
        // 展示保留主机位，与 libzt 的 addr=ip/prefix 一致
        assertEquals(listOf("10.147.17.5/16", "fd00:1::5/64"), conf.assignedText)
    }

    @Test
    fun emptyOrGarbageTextYieldsEmptyConfig() {
        val conf = ZtNetconf.parseText("")
        assertTrue(conf.routes.isEmpty() && conf.dnsServers.isEmpty() && conf.dnsDomains.isEmpty())

        // 长度不足/数据截断不应抛异常
        val broken = ZtNetconf.parseText("RT=bad\nDNS=\\0\\0\n")
        assertTrue(broken.routes.isEmpty())
        assertTrue(broken.dnsServers.isEmpty())
    }
}
