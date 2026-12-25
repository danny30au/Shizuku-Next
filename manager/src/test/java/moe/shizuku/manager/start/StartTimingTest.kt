package moe.shizuku.manager.start

import org.junit.Assert.assertEquals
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
}
