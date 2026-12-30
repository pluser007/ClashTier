package io.clashtier.app.core

import io.clashtier.app.routing.Cidr
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger

/**
 * 解析 libzt 的 `networks.d/<16hex>.conf`（ZeroTier Dictionary 文本，值里是转义后的二进制），
 * 取出 controller 下发的 **managed routes 前缀** 与 **DNS（域名 + 服务器）**，省去用户手填。
 *
 * 文件由 ZeroTier 序列化写入：`key=value` 行，value 中的 0x00/CR/LF/'\\'/'=' 以 '\\' 转义。
 *  - `RT` = 若干条 route：InetAddress(target) + InetAddress(via) + uint16 flags + uint16 metric
 *  - `DNS` = char domain[128] + 4 个 InetAddress（空位为单字节 0x00）
 *  - InetAddress 序列化：0x00=空；0x04=4 字节 IPv4 + 2 字节前缀(BE)；0x06=16 字节 IPv6 + 2 字节前缀(BE)
 *
 * 解析失败/文件不存在时返回空对象（best effort，不影响连接）。
 */
data class ZtNetconf(
    val routes: List<Cidr> = emptyList(),
    val dnsServers: List<String> = emptyList(),
    val dnsDomains: List<String> = emptyList(),
    /** controller 分配/授权的地址前缀（字典键 `I`，主机位已清零，用于生成规则/网段）；展示请用 [assignedText] */
    val assigned: List<Cidr> = emptyList(),
    /** 与 [assigned] 一一对应的原始地址文本（保留主机位，如 `10.147.0.5/16`），仅用于界面显示 */
    val assignedText: List<String> = emptyList(),
) {
    companion object {
        fun read(ztHome: File, hexNetId: String): ZtNetconf = runCatching {
            val f = File(File(ztHome, "networks.d"), "$hexNetId.conf")
            if (!f.isFile || f.length() <= 0 || f.length() > 4 * 1024 * 1024) return@runCatching ZtNetconf()
            parseText(f.readText(Charsets.ISO_8859_1))
        }.getOrDefault(ZtNetconf())

        fun parseText(text: String): ZtNetconf {
            val dict = parseDictionary(text)
            val routes = dict["RT"]?.let { parseRoutes(it) } ?: emptyList()
            val assignedText = (dict["I"] ?: dict["ip"])?.let { parseAssignedText(it) } ?: emptyList()
            val assigned = assignedText.mapNotNull { Cidr.parseOrNull(it) }
            val dns = dict["DNS"]?.let { parseDns(it) }
            val domain = dns?.first ?: ""
            val servers = dns?.second ?: emptyList()
            val domains = if (domain.isNotBlank()) listOf(domain) else emptyList()
            return ZtNetconf(
                routes = routes,
                dnsServers = servers,
                dnsDomains = domains,
                assigned = assigned,
                assignedText = assignedText,
            )
        }

        /**
         * 字典键 `I`：连续的 InetAddress(addr + 前缀)；只保留前缀 > 0 且地址合法的项。
         * 返回保留主机位的原始文本（`10.147.0.5/16`），与 libzt 的 `addr=ip/prefix` 一致。
         */
        internal fun parseAssignedText(b: ByteArray): List<String> {
            val out = ArrayList<String>()
            var p = 0
            var guard = 0
            while (p < b.size && guard++ < 1024) {
                val a = readInet(b, p) ?: break
                p = a.third
                val ip = a.first
                if (ip.isBlank() || a.second <= 0) continue
                val text = "$ip/${a.second}"
                if (Cidr.parseOrNull(text) == null || text in out) continue
                out.add(text)
            }
            return out
        }

        internal fun parseAssigned(b: ByteArray): List<Cidr> =
            parseAssignedText(b).mapNotNull { Cidr.parseOrNull(it) }

        internal fun parseDictionary(text: String): Map<String, ByteArray> {
            val out = LinkedHashMap<String, ByteArray>()
            var i = 0
            val n = text.length
            while (i < n) {
                val eq = text.indexOf('=', i)
                if (eq <= i) break
                val key = text.substring(i, eq)
                var j = eq + 1
                val bos = ByteArrayOutputStream()
                while (j < n) {
                    val c = text[j]
                    if (c == '\\' && j + 1 < n) {
                        val nx = text[j + 1]
                        bos.write(
                            when (nx) {
                                '0' -> 0
                                'n' -> 10
                                'r' -> 13
                                else -> nx.code and 0xFF
                            }
                        )
                        j += 2
                    } else if (c == '\n') {
                        j++
                        break
                    } else {
                        bos.write(c.code and 0xFF)
                        j++
                    }
                }
                out[key] = bos.toByteArray()
                i = j
            }
            return out
        }

        /** 返回 (点分地址或空, 前缀位数, 下一个位置) */
        private fun readInet(b: ByteArray, start: Int): Triple<String, Int, Int>? {
            if (start < 0 || start >= b.size) return null
            var p = start
            val type = b[p++].toInt() and 0xFF
            return when (type) {
                0x00 -> Triple("", 0, p)
                0x04 -> {
                    if (p + 6 > b.size) return null
                    val addr = ByteArray(4)
                    System.arraycopy(b, p, addr, 0, 4)
                    p += 4
                    val ip = Cidr.of(4, BigInteger(1, addr), 32).text.substringBefore('/')
                    val prefix = ((b[p].toInt() and 0xFF) shl 8) or (b[p + 1].toInt() and 0xFF)
                    p += 2
                    Triple(ip, prefix, p)
                }
                0x06 -> {
                    if (p + 18 > b.size) return null
                    val addr = ByteArray(16)
                    System.arraycopy(b, p, addr, 0, 16)
                    p += 16
                    // Cidr 的文本渲染按 RFC 5952 压缩 `::`，比 Java 的完整 8 组展开更适合展示
                    val ip = Cidr.of(6, BigInteger(1, addr), 128).text.substringBefore('/')
                    val prefix = ((b[p].toInt() and 0xFF) shl 8) or (b[p + 1].toInt() and 0xFF)
                    p += 2
                    Triple(ip, prefix, p)
                }
                else -> null
            }
        }

        internal fun parseRoutes(b: ByteArray): List<Cidr> {
            val out = ArrayList<Cidr>()
            var p = 0
            var guard = 0
            while (p < b.size && guard++ < 1024) {
                val target = readInet(b, p) ?: break
                p = target.third
                val via = readInet(b, p) ?: break
                p = via.third
                if (p + 4 > b.size) break
                p += 4 // flags + metric
                val ip = target.first
                val prefix = target.second
                if (ip.isNotEmpty() && prefix > 0) {
                    Cidr.parseOrNull("$ip/$prefix")?.let { if (it !in out) out.add(it) }
                }
            }
            return out
        }

        internal fun parseDns(b: ByteArray): Pair<String, List<String>> {
            if (b.size < 128) return "" to emptyList()
            var end = 0
            while (end < 128 && b[end].toInt() != 0) end++
            val domain = String(b, 0, end, Charsets.US_ASCII).trim()
            val servers = ArrayList<String>()
            var p = 128
            for (i in 0 until 4) {
                if (p >= b.size) break
                if ((b[p].toInt() and 0xFF) == 0x00) {
                    p += 1
                    continue
                }
                val r = readInet(b, p) ?: break
                p = r.third
                if (r.first.isNotEmpty() && r.first !in servers) servers.add(r.first)
            }
            return domain to servers
        }
    }
}
