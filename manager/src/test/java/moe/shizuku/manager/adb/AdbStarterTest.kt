package moe.shizuku.manager.adb

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicInteger

/**
 * The decision in front of closing the classic ADB port, plus startup probing and timing helpers.
 *
 * Closing it is `usb:` on adbd, not a change to a port, so it can take away the session the phone
 * is currently being debugged over. Which of those states the phone is in is checked here rather
 * than on a device, because the failure it prevents is one nobody sees until their connection
 * drops.
 */
class AdbStarterTest {

    @Test
    fun `wireless debugging in the way is answered before anything is tried`() {
        assertEquals(
            AdbStarter.CloseOutcome.WIRELESS_IN_USE,
            AdbStarter.closeBlocker(wirelessDebugging = true, usbDebugging = true)
        )
    }

    @Test
    fun `the mode in use outranks the toggle that is off`() {
        // Both are true on a phone with wireless debugging on and USB debugging off, and the one
        // that would be dropped is the one worth saying first.
        assertEquals(
            AdbStarter.CloseOutcome.WIRELESS_IN_USE,
            AdbStarter.closeBlocker(wirelessDebugging = true, usbDebugging = false)
        )
    }

    @Test
    fun `usb debugging off is its own answer rather than a failure`() {
        // The command is only accepted as USB debugging, and this app no longer turns that toggle
        // on to issue it: the answer names the toggle instead, and nothing is attempted.
        assertEquals(
            AdbStarter.CloseOutcome.USB_DEBUGGING_OFF,
            AdbStarter.closeBlocker(wirelessDebugging = false, usbDebugging = false)
        )
    }

    @Test
    fun `nothing in the way leaves the port closable`() {
        assertNull(AdbStarter.closeBlocker(wirelessDebugging = false, usbDebugging = true))
    }

    // -- whether a port is really there -----------------------------------------------------------

    @Test
    fun `a port something is listening on is reported as listening`() = runBlocking {
        // A real socket, because that is the whole point of the check: the port number a start
        // reads out of `service.adb.tcp.port` says nothing on its own.
        ServerSocket(0).use { server ->
            assertTrue(AdbStarter.isPortListening(server.localPort))
        }
    }

    @Test
    fun `a port the daemon has left behind is not listening`() = runBlocking {
        // Bound and then released, which is the state issue #71 was: the number is still in the
        // setting and nothing is behind it, so a start has to look elsewhere.
        val port = ServerSocket(0).use { it.localPort }

        assertFalse(AdbStarter.isPortListening(port))
    }

    @Test
    fun `a port that is not a number at all is not listening`() = runBlocking {
        assertFalse(AdbStarter.isPortListening(0))
        assertFalse(AdbStarter.isPortListening(-1))
        assertFalse(AdbStarter.isPortListening(65536))
    }

    // -- parallel candidate probing ---------------------------------------------------------------

    @Test
    fun `firstListeningFromProbe preserves priority order even when a later port answers faster`() = runBlocking {
        val result = AdbStarter.firstListeningFromProbe(listOf(5555, 37000, 37001)) { port ->
            when (port) {
                5555 -> {
                    delay(40)
                    true
                }
                37000 -> true
                else -> false
            }
        }
        assertEquals(5555, result)
    }

    @Test
    fun `firstListeningFromProbe skips invalid and duplicate ports`() = runBlocking {
        val calls = AtomicInteger(0)
        val result = AdbStarter.firstListeningFromProbe(listOf(-1, 0, 70000, 5555, 5555, 37000)) { port ->
            calls.incrementAndGet()
            port == 37000
        }
        assertEquals(37000, result)
        assertEquals(2, calls.get())
    }

    @Test
    fun `firstListeningFromProbe returns null when no valid candidate listens`() = runBlocking {
        assertNull(AdbStarter.firstListeningFromProbe(listOf(0, -5)) { true })
        assertNull(AdbStarter.firstListeningFromProbe(listOf(5555, 37000)) { false })
    }

    @Test
    fun `firstListeningFromProbe runs multiple probes concurrently`() = runBlocking {
        val firstStarted = CompletableDeferred<Unit>()
        val secondStarted = CompletableDeferred<Unit>()
        val result = AdbStarter.firstListeningFromProbe(listOf(5555, 37000)) { port ->
            if (port == 5555) {
                firstStarted.complete(Unit)
                secondStarted.await()
                false
            } else {
                secondStarted.complete(Unit)
                firstStarted.await()
                true
            }
        }
        assertEquals(37000, result)
    }

    // -- adaptive startup backoffs ----------------------------------------------------------------

    @Test
    fun `portPollDelayMs ramps quickly and caps at 250ms`() {
        assertEquals(50L, AdbStarter.portPollDelayMs(-1))
        assertEquals(50L, AdbStarter.portPollDelayMs(0))
        assertEquals(100L, AdbStarter.portPollDelayMs(1))
        assertEquals(150L, AdbStarter.portPollDelayMs(2))
        assertEquals(200L, AdbStarter.portPollDelayMs(3))
        assertEquals(250L, AdbStarter.portPollDelayMs(4))
        assertEquals(250L, AdbStarter.portPollDelayMs(10))
    }

    @Test
    fun `connectRetryDelayMs escalates faster than linear 1s steps`() {
        assertEquals(150L, AdbStarter.connectRetryDelayMs(1))
        assertEquals(300L, AdbStarter.connectRetryDelayMs(2))
        assertEquals(600L, AdbStarter.connectRetryDelayMs(3))
        assertEquals(1_000L, AdbStarter.connectRetryDelayMs(4))
        assertEquals(1_000L, AdbStarter.connectRetryDelayMs(10))
    }

    @Test
    fun `tlsPropertyPollDelayMs checks fast at first then settles to 1s`() {
        assertEquals(100L, WirelessPortHunt.tlsPropertyPollDelayMs(0))
        assertEquals(100L, WirelessPortHunt.tlsPropertyPollDelayMs(1))
        assertEquals(200L, WirelessPortHunt.tlsPropertyPollDelayMs(2))
        assertEquals(400L, WirelessPortHunt.tlsPropertyPollDelayMs(3))
        assertEquals(500L, WirelessPortHunt.tlsPropertyPollDelayMs(4))
        assertEquals(1_000L, WirelessPortHunt.tlsPropertyPollDelayMs(5))
        assertEquals(1_000L, WirelessPortHunt.tlsPropertyPollDelayMs(20))
    }

    @Test
    fun `AdbRoot retryDelayMs ramps from 100ms to 300ms`() {
        assertEquals(100L, AdbRoot.retryDelayMs(-1))
        assertEquals(100L, AdbRoot.retryDelayMs(0))
        assertEquals(200L, AdbRoot.retryDelayMs(1))
        assertEquals(300L, AdbRoot.retryDelayMs(2))
        assertEquals(300L, AdbRoot.retryDelayMs(9))
    }

    // -- combined pidof output parsing ------------------------------------------------------------

    @Test
    fun `parseStartedPids handles normal, multi-pid, partial, and empty output`() {
        assertEquals(1234 to 567, AdbStarter.parseStartedPids("1234\n---\n567\n"))
        assertEquals(1234 to 567, AdbStarter.parseStartedPids("1234 9999\n---\n567 888\n"))
        assertEquals(0 to 567, AdbStarter.parseStartedPids("\n---\n567\n"))
        assertEquals(1234 to 0, AdbStarter.parseStartedPids("1234\n---\n"))
        assertEquals(0 to 0, AdbStarter.parseStartedPids(null))
        assertEquals(0 to 0, AdbStarter.parseStartedPids(""))
        assertEquals(0 to 0, AdbStarter.parseStartedPids("not a pid\n---\n-42 0\n"))
    }

    // -- early starter close when binder arrives --------------------------------------------------

    @Test
    fun `shouldIgnoreEarlyClose only ignores IOException after binder arrived early`() {
        assertTrue(AdbStarter.shouldIgnoreEarlyClose(true, SocketException("Socket closed")))
        assertTrue(AdbStarter.shouldIgnoreEarlyClose(true, EOFException()))
        assertFalse(AdbStarter.shouldIgnoreEarlyClose(false, SocketException("Socket closed")))
        assertFalse(AdbStarter.shouldIgnoreEarlyClose(true, CancellationException("cancelled")))
        assertFalse(AdbStarter.shouldIgnoreEarlyClose(true, IllegalStateException("protocol")))
    }
}
