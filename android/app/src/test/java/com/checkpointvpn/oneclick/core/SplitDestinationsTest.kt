package com.checkpointvpn.oneclick.core

import org.junit.Assert.assertEquals
import org.junit.Test

class SplitDestinationsTest {
    @Test
    fun parsesCidrsIpsHostsAndComments() {
        val parsed = SplitDestinations.parse(
            """
            10.0.0.0/8
            192.168.1.1
            .Corp.Example
            rutube.ru

            # comment
            """.trimIndent()
        )
        assertEquals(listOf("10.0.0.0/8", "192.168.1.1/32"), parsed.cidrs)
        assertEquals(listOf("corp.example", "rutube.ru"), parsed.hosts)
    }

    @Test
    fun stripsLeadingWildcard() {
        val parsed = SplitDestinations.parse(
            """
            *.api5.cursor.sh
            *.authentication.cursor.sh
            api2.cursor.sh
            10.1.2.3
            # skip
            """.trimIndent()
        )
        assertEquals(listOf("10.1.2.3/32"), parsed.cidrs)
        assertEquals(
            listOf("api5.cursor.sh", "authentication.cursor.sh", "api2.cursor.sh"),
            parsed.hosts
        )
    }

    @Test
    fun resolvesAndDeduplicatesRoutes() {
        val resolved = SplitDestinations.resolveAddRoutes(
            "10.0.0.0/8\nintranet.example.com"
        ) { host ->
            if (host == "intranet.example.com") listOf("10.1.2.3", "10.1.2.3") else emptyList()
        }
        assertEquals(listOf("10.0.0.0/8", "10.1.2.3/32"), resolved)
    }
}
