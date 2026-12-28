package moe.shizuku.manager.start

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartTimingTest {

    @Test
    fun `tcpReadbackDelayMs ramps quickly and caps at 200ms`() {
        assertEquals(50L, AdbStartRun.tcpReadbackDelayMs(-1))
        assertEquals(50L, AdbStartRun.tcpReadbackDelayMs(0))
        assertEquals(100L, AdbStartRun.tcpReadbackDelayMs(1))
        assertEquals(150L, AdbStartRun.tcpReadbackDelayMs(2))
        assertEquals(200L, AdbStartRun.tcpReadbackDelayMs(3))
        assertEquals(200L, AdbStartRun.tcpReadbackDelayMs(10))
    }

    @Test
    fun `shouldSkipInitialProbe skips only on first pass of a freshly verified wireless port`() {
        assertTrue(AdbStartRun.shouldSkipInitialProbe(wireless = true, startPortVerified = true, searches = 0))
        assertFalse(AdbStartRun.shouldSkipInitialProbe(wireless = true, startPortVerified = false, searches = 0))
        assertFalse(AdbStartRun.shouldSkipInitialProbe(wireless = true, startPortVerified = true, searches = 1))
        assertFalse(AdbStartRun.shouldSkipInitialProbe(wireless = false, startPortVerified = true, searches = 0))
    }
}
