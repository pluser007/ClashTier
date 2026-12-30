package io.clashtier.app.routing

import java.math.BigInteger

/**
 * 与 Android 无关的 CIDR 值对象（IPv4 / IPv6 通用）。
 *
 * 所有运算（contains / overlaps / subtract / collapse）与 `tools/reference_check.py`
 * 中的参考实现一一对应，并共用同一组测试向量。
 */
class Cidr private constructor(
    /** 4 或 6 */
    val family: Int,
    /** 主机位已清零的网络地址 */
    val network: BigInteger,
    /** 前缀长度 */
    val prefix: Int,
) : Comparable<Cidr> {

    val bits: Int get() = if (family == 4) 32 else 128

    /** 规范文本形式，如 `10.147.0.0/16`、`fd00:1::/32` */
    val text: String by lazy(LazyThreadSafetyMode.NONE) { render() }

    fun contains(other: Cidr): Boolean =
        family == other.family && other.prefix >= prefix &&
            other.network.shiftRight(bits - prefix).shiftLeft(bits - prefix) == network

    fun overlaps(other: Cidr): Boolean =
        family == other.family && (contains(other) || other.contains(this))

    /** 两个前缀段必然存在包含关系，交集即更具体的那个 */
    fun intersect(other: Cidr): Cidr? = when {
        !overlaps(other) -> null
        other.prefix >= prefix -> other
        else -> this
    }

    /**
     * 返回 `this − ex` 的一组互不相交的 CIDR（即从 this 中挖掉 ex）。
     * 结果按"从窄到宽"的顺序给出，与参考实现一致。
     */
    fun subtract(ex: Cidr): List<Cidr> {
        if (family != ex.family || !overlaps(ex)) return listOf(this)
        if (ex.contains(this)) return emptyList()

        val out = ArrayList<Cidr>(ex.prefix - prefix)
        var node: Cidr = this
        while (node.prefix < ex.prefix) {
            val bit = node.bits - 1 - node.prefix
            val exBit = ex.network.testBit(bit)
            val flip = BigInteger.ONE.shiftLeft(bit)
            // 不含 ex 的那一半
            val sibling = Cidr(node.family, if (exBit) node.network else node.network.or(flip), node.prefix + 1)
            out.add(sibling)
            node = Cidr(node.family, if (exBit) node.network.or(flip) else node.network, node.prefix + 1)
        }
        return out
    }

    override fun compareTo(other: Cidr): Int {
        if (family != other.family) return family.compareTo(other.family)
        if (prefix != other.prefix) return prefix.compareTo(other.prefix)
        return network.compareTo(other.network)
    }

    override fun equals(other: Any?): Boolean =
        other is Cidr && other.family == family && other.prefix == prefix && other.network == network

    override fun hashCode(): Int = (family * 31 + prefix) * 31 + network.hashCode()

    override fun toString(): String = text

    private fun render(): String {
        if (family == 4) {
            val v = network.toLong()
            return "${(v shr 24) and 0xFF}.${(v shr 16) and 0xFF}.${(v shr 8) and 0xFF}.${v and 0xFF}/$prefix"
        }
        val groups = IntArray(8) { i -> network.shiftRight((7 - i) * 16).toInt() and 0xFFFF }
        // 找出最长（且长度 >= 2）的连续 0 段做 :: 压缩（RFC 5952）
        var bestStart = -1
        var bestLen = 0
        var i = 0
        while (i < 8) {
            if (groups[i] == 0) {
                var j = i
                while (j < 8 && groups[j] == 0) j++
                if (j - i > bestLen) {
                    bestLen = j - i
                    bestStart = i
                }
                i = j
            } else {
                i++
            }
        }
        if (bestLen < 2) {
            bestStart = -1
            bestLen = 0
        }
        val sb = StringBuilder()
        var k = 0
        while (k < 8) {
            if (k == bestStart) {
                sb.append("::")
                k += bestLen
                continue
            }
            if (sb.isNotEmpty() && !sb.endsWith(":")) sb.append(':')
            sb.append(Integer.toHexString(groups[k]))
            k++
        }
        return "$sb/$prefix"
    }

    companion object {
        @JvmStatic
        fun of(family: Int, network: BigInteger, prefix: Int): Cidr {
            require(family == 4 || family == 6) { "bad family: $family" }
            val bits = if (family == 4) 32 else 128
            require(prefix in 0..bits) { "bad prefix: $prefix" }
            val masked = network.shiftRight(bits - prefix).shiftLeft(bits - prefix)
            return Cidr(family, masked, prefix)
        }

        @JvmStatic
        fun parseOrNull(text: String): Cidr? = try {
            parse(text)
        } catch (e: IllegalArgumentException) {
            null
        }

        @JvmStatic
        fun parse(text: String): Cidr {
            val s = text.trim()
            require(s.isNotEmpty()) { "empty cidr" }
            val slash = s.indexOf('/')
            val addrPart = if (slash >= 0) s.substring(0, slash) else s
            val value: BigInteger
            val bits: Int
            if (addrPart.contains(':')) {
                value = parseV6(addrPart)
                bits = 128
            } else {
                value = parseV4(addrPart)
                bits = 32
            }
            val prefix = if (slash >= 0) s.substring(slash + 1).trim().toIntOrNull() ?: throw IllegalArgumentException("bad prefix: $text") else bits
            require(prefix in 0..bits) { "prefix out of range: $text" }
            val family = if (bits == 32) 4 else 6
            return of(family, value, prefix)
        }

        private fun parseV4(s: String): BigInteger {
            val parts = s.split('.')
            require(parts.size == 4) { "bad ipv4: $s" }
            var v = 0L
            for (p in parts) {
                require(p.isNotEmpty() && p.length <= 3 && p.all { it in '0'..'9' }) { "bad ipv4: $s" }
                val n = p.toInt()
                require(n in 0..255) { "bad ipv4: $s" }
                v = (v shl 8) or n.toLong()
            }
            return BigInteger.valueOf(v)
        }

        private fun parseV6(input: String): BigInteger {
            require(input.isNotEmpty() && !input.contains('%')) { "bad ipv6: $input" }
            val dc = input.indexOf("::")
            val head: List<Int>
            val tail: List<Int>
            if (dc >= 0) {
                require(input.indexOf("::", dc + 1) < 0) { "multiple :: in $input" }
                head = parseV6Groups(input.substring(0, dc), input)
                tail = parseV6Groups(input.substring(dc + 2), input)
                require(head.size + tail.size <= 7) { "too many groups: $input" }
            } else {
                head = parseV6Groups(input, input)
                tail = emptyList()
                require(head.size == 8) { "need 8 groups: $input" }
            }
            val groups = ArrayList<Int>(8)
            groups.addAll(head)
            repeat(8 - head.size - tail.size) { groups.add(0) }
            groups.addAll(tail)
            var v = BigInteger.ZERO
            for (g in groups) {
                v = v.shiftLeft(16).or(BigInteger.valueOf(g.toLong()))
            }
            return v
        }

        private fun parseV6Groups(part: String, whole: String): List<Int> {
            if (part.isEmpty()) return emptyList()
            val pieces = part.split(':')
            val out = ArrayList<Int>()
            for ((idx, p) in pieces.withIndex()) {
                if (p.contains('.')) {
                    require(idx == pieces.size - 1) { "embedded ipv4 must be last: $whole" }
                    val v4 = parseV4(p).toInt()
                    out.add((v4 ushr 16) and 0xFFFF)
                    out.add(v4 and 0xFFFF)
                } else {
                    require(p.isNotEmpty() && p.length <= 4) { "bad ipv6 group in $whole" }
                    val g = p.toIntOrNull(16) ?: throw IllegalArgumentException("bad ipv6 group: $whole")
                    out.add(g)
                }
            }
            return out
        }
    }
}
