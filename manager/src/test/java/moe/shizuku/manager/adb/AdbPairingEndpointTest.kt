package moe.shizuku.manager.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AdbPairingEndpointTest {

    @Test
    fun `pairingCandidateHosts always tries loopback before a distinct LAN host`() {
        assertEquals(
            listOf("127.0.0.1", "192.168.1.42"),
            pairingCandidateHosts("192.168.1.42")
        )
        assertEquals(
            listOf("127.0.0.1", "192.168.1.42"),
            pairingCandidateHosts("  192.168.1.42  ")
        )
    }

    @Test
    fun `pairingCandidateHosts deduplicates loopback and blank inputs`() {
        assertEquals(listOf("127.0.0.1"), pairingCandidateHosts("127.0.0.1"))
        assertEquals(listOf("127.0.0.1"), pairingCandidateHosts("localhost"))
        assertEquals(listOf("127.0.0.1"), pairingCandidateHosts("LOCALHOST"))
        assertEquals(listOf("127.0.0.1"), pairingCandidateHosts(""))
        assertEquals(listOf("127.0.0.1"), pairingCandidateHosts("   "))
    }

    @Test
    fun `parseHostPortEndpoint extracts IPv4 and bracketed IPv6 endpoints`() {
        assertEquals("192.168.1.10" to 37123, parseHostPortEndpoint("192.168.1.10:37123"))
        assertEquals("192.168.1.10" to 41234, parseHostPortEndpoint("IP address & Port 192.168.1.10 : 41234"))
        assertEquals("fe80::1" to 38451, parseHostPortEndpoint("[fe80::1%wlan0]:38451"))
        assertEquals("fd00::abcd" to 39001, parseHostPortEndpoint("[fd00::abcd]:39001"))
    }

    @Test
    fun `parseHostPortEndpoint maps Android 17 dot-local mDNS hostnames to loopback`() {
        assertEquals("127.0.0.1" to 42195, parseHostPortEndpoint("Pixel-9.local:42195"))
        assertEquals("127.0.0.1" to 37890, parseHostPortEndpoint("adb-123456.LOCAL.:37890"))
        assertEquals("127.0.0.1" to 40001, parseHostPortEndpoint("Device address: my-phone.local:40001"))
    }

    @Test
    fun `parseHostPortEndpoint ignores clocks, bare hostnames, and out-of-range ports`() {
        assertNull(parseHostPortEndpoint("12:34"))
        assertNull(parseHostPortEndpoint("Pixel-9.local"))
        assertNull(parseHostPortEndpoint("Pixel-9.local:80"))
        assertNull(parseHostPortEndpoint("192.168.1.10:70000"))
        assertNull(parseHostPortEndpoint("Additional device addresses"))
    }
}
