package io.clashtier.app.routing

/** 从 Clash 规则的字符串列表里提取 IP-CIDR / IP-CIDR6 规则，用于重叠检测。 */
object ClashRuleScanner {

    fun scan(rules: List<String>): List<ClashIpRule> {
        val out = ArrayList<ClashIpRule>()
        for (raw in rules) {
            val parts = raw.split(',').map { it.trim() }
            if (parts.size < 3) continue
            val type = parts[0].uppercase()
            if (type == "MATCH") break // MATCH 之后不会再有规则生效
            if (type != "IP-CIDR" && type != "IP-CIDR6") continue
            val cidr = Cidr.parseOrNull(parts[1]) ?: continue
            out.add(ClashIpRule(cidr, parts[2], raw))
        }
        return out
    }

    /** 把 `+.a.b`、`*.a.b`、`.a.b`、`A.B.` 统一成 `a.b` */
    fun normalizeDomain(raw: String): String {
        var v = raw.trim().lowercase().trimEnd('.')
        for (p in listOf("+.", "*.", ".")) {
            if (v.startsWith(p)) {
                v = v.substring(p.length)
                break
            }
        }
        return v
    }
}
