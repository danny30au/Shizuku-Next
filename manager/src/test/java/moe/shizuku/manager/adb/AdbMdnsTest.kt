package moe.shizuku.manager.adb

import java.net.BindException
import java.net.SocketException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbMdnsTest {

    @Test
    fun `normalizeHostAddress strips IPv6 zone suffixes`() {
        assertEquals("fe80::1", normalizeHostAddress("fe80::1%wlan0"))
        assertEquals("192.168.1.42", normalizeHostAddress("192.168.1.42"))
    }

    @Test
    fun `findMatchingLocalHost prefers local IPv4 over local IPv6`() {
        val local = setOf("192.168.1.42", "fe80::1")
        val candidates = listOf("fe80::1%wlan0", "192.168.1.42")
        assertEquals("192.168.1.42", findMatchingLocalHost(candidates, local))
    }

    @Test
    fun `findMatchingLocalHost falls back to local IPv6 when no IPv4 matches`() {
        val local = setOf("fe80::1", "10.0.0.5")
        val candidates = listOf("192.168.1.99", "fe80::1%wlan0")
        assertEquals("fe80::1", findMatchingLocalHost(candidates, local))
    }

    @Test
    fun `findMatchingLocalHost ignores remote peers and empty inputs`() {
        val local = setOf("192.168.1.42")
        assertNull(findMatchingLocalHost(listOf("192.168.1.99", "10.0.0.2"), local))
        assertNull(findMatchingLocalHost(emptyList(), local))
        assertNull(findMatchingLocalHost(listOf("192.168.1.42"), emptySet()))
    }

    @Test
    fun `isPortInUseBindException accepts EADDRINUSE and rejects EADDRNOTAVAIL or permission errors`() {
        assertTrue(isPortInUseBindException(BindException("bind failed: EADDRINUSE (Address already in use)")))
        assertTrue(isPortInUseBindException(BindException()))
        assertFalse(isPortInUseBindException(BindException("bind failed: EADDRNOTAVAIL (Cannot assign requested address)")))
        assertFalse(isPortInUseBindException(SocketException("bind failed: EACCES (Permission denied)")))
        assertFalse(isPortInUseBindException(SecurityException("Local network access denied")))
    }
}
