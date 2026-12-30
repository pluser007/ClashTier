package io.clashtier.app.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 与 tools/reference_check.py 的 Cidr 用例一一对应 */
class CidrTest {

    @Test fun parseAndCanonicalText() {
        assertEquals("10.147.0.0/16", Cidr.parse("10.147.3.9/16").text)
        assertEquals("10.0.0.0/8", Cidr.of(4, Cidr.parse("10.1.2.3").network, 8).text)
        assertEquals("fd00:dead:beef::/48", Cidr.parse("fd00:dead:beef::1/48").text)
        assertEquals("2001:db8::/32", Cidr.parse("2001:0DB8:0000:0000:0000:0000:0000:0001/32").text)
        assertEquals("::/0", Cidr.parse("::/0").text)
        assertEquals("0.0.0.0/0", Cidr.parse("0.0.0.0/0").text)
        assertNull(Cidr.parseOrNull("not-an-ip/24"))
        assertNull(Cidr.parseOrNull("10.0.0.0/33"))
        assertNull(Cidr.parseOrNull("2001:db8:::1/64"))
    }

    @Test fun containsAndOverlaps() {
        val zt = Cidr.parse("10.147.0.0/16")
        assertTrue(zt.contains(Cidr.parse("10.147.1.0/24")))
        assertTrue(zt.contains(Cidr.parse("10.147.3.9/32")))
        assertFalse(zt.contains(Cidr.parse("10.148.0.0/16")))
        assertTrue(zt.overlaps(Cidr.parse("10.147.1.0/24")))
        assertFalse(zt.overlaps(Cidr.parse("10.148.0.0/16")))
        assertEquals("10.147.1.0/24", zt.intersect(Cidr.parse("10.147.1.0/24"))?.text)
        assertNull(zt.intersect(Cidr.parse("10.148.0.0/16")))
        assertTrue(Cidr.parse("fd00::/8").overlaps(Cidr.parse("fd00:dead::/32")))
    }

    @Test fun subtractIpv4() {
        assertEquals(
            listOf(
                "10.147.128.0/17", "10.147.64.0/18", "10.147.32.0/19", "10.147.16.0/20",
                "10.147.8.0/21", "10.147.4.0/22", "10.147.2.0/23", "10.147.0.0/24",
            ),
            Cidr.parse("10.147.0.0/16").subtract(Cidr.parse("10.147.1.0/24")).map { it.text },
        )
        assertTrue(Cidr.parse("10.0.0.0/8").subtract(Cidr.parse("10.0.0.0/8")).isEmpty())
        assertEquals(listOf("10.0.0.0/8"), Cidr.parse("10.0.0.0/8").subtract(Cidr.parse("11.0.0.0/8")).map { it.text })
    }

    @Test fun subtractIpv6() {
        assertEquals(
            listOf(
                "fd00:8000::/17", "fd00:4000::/18", "fd00:2000::/19", "fd00:1000::/20",
                "fd00:800::/21", "fd00:400::/22", "fd00:200::/23", "fd00:100::/24",
                "fd00:80::/25", "fd00:40::/26", "fd00:20::/27", "fd00:10::/28",
                "fd00:8::/29", "fd00:4::/30", "fd00:2::/31", "fd00::/32",
            ),
            Cidr.parse("fd00::/16").subtract(Cidr.parse("fd00:1::/32")).map { it.text },
        )
    }

    @Test fun collapseDedupesAndDropsCovered() {
        val out = PriorityResolver.collapse(
            listOf(
                Cidr.parse("10.147.5.0/24"),
                Cidr.parse("172.22.0.0/16"),
                Cidr.parse("10.147.0.0/16"),
                Cidr.parse("10.147.0.0/16"),
            )
        ).map { it.text }
        assertEquals(listOf("10.147.0.0/16", "172.22.0.0/16"), out)
    }
}
