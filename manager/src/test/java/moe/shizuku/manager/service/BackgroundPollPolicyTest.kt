package moe.shizuku.manager.service

import org.junit.Assert.assertEquals
import org.junit.Test

class BackgroundPollPolicyTest {

    @Test
    fun `ringer lock parks indefinitely while unlocked`() {
        assertEquals(
            BackgroundPollPolicy.WAIT_INDEFINITE,
            BackgroundPollPolicy.ringerLockWaitMs(
                locked = false,
                interactive = true,
                restoreFailed = false
            )
        )
        assertEquals(
            BackgroundPollPolicy.WAIT_INDEFINITE,
            BackgroundPollPolicy.ringerLockWaitMs(
                locked = false,
                interactive = false,
                restoreFailed = true
            )
        )
    }

    @Test
    fun `ringer lock parks indefinitely when locked with screen off and matched`() {
        assertEquals(
            BackgroundPollPolicy.WAIT_INDEFINITE,
            BackgroundPollPolicy.ringerLockWaitMs(
                locked = true,
                interactive = false,
                restoreFailed = false
            )
        )
    }

    @Test
    fun `ringer lock retries on failed restore even with screen off`() {
        assertEquals(
            BackgroundPollPolicy.RINGER_RETRY_MS,
            BackgroundPollPolicy.ringerLockWaitMs(
                locked = true,
                interactive = false,
                restoreFailed = true
            )
        )
        assertEquals(
            BackgroundPollPolicy.RINGER_RETRY_MS,
            BackgroundPollPolicy.ringerLockWaitMs(
                locked = true,
                interactive = true,
                restoreFailed = true
            )
        )
    }

    @Test
    fun `ringer lock uses fallback interval only when locked and screen is on`() {
        assertEquals(
            BackgroundPollPolicy.RINGER_LOCKED_INTERACTIVE_FALLBACK_MS,
            BackgroundPollPolicy.ringerLockWaitMs(
                locked = true,
                interactive = true,
                restoreFailed = false
            )
        )
    }

    @Test
    fun `hiding watch parks indefinitely while screen is off and nothing is held or restoring`() {
        assertEquals(
            BackgroundPollPolicy.WAIT_INDEFINITE,
            BackgroundPollPolicy.hidingWatchWaitMs(
                interactive = false,
                paused = false,
                holdingSomething = false,
                waitingToRestore = false,
                hasOtherForegroundRules = true
            )
        )
        assertEquals(
            BackgroundPollPolicy.WAIT_INDEFINITE,
            BackgroundPollPolicy.hidingWatchWaitMs(
                interactive = false,
                paused = true,
                holdingSomething = false,
                waitingToRestore = false,
                hasOtherForegroundRules = false
            )
        )
    }

    @Test
    fun `hiding watch polls slowly when screen is off while holding and stays fast for delayed restore`() {
        assertEquals(
            BackgroundPollPolicy.HIDING_SCREEN_OFF_HOLDING_MS,
            BackgroundPollPolicy.hidingWatchWaitMs(
                interactive = false,
                paused = false,
                holdingSomething = true,
                waitingToRestore = false,
                hasOtherForegroundRules = false
            )
        )
        assertEquals(
            BackgroundPollPolicy.HIDING_POLL_MS,
            BackgroundPollPolicy.hidingWatchWaitMs(
                interactive = false,
                paused = false,
                holdingSomething = true,
                waitingToRestore = true,
                hasOtherForegroundRules = false
            )
        )
    }

    @Test
    fun `hiding watch slows down when paused with no other foreground rules`() {
        assertEquals(
            BackgroundPollPolicy.HIDING_PAUSED_IDLE_MS,
            BackgroundPollPolicy.hidingWatchWaitMs(
                interactive = true,
                paused = true,
                holdingSomething = false,
                waitingToRestore = false,
                hasOtherForegroundRules = false
            )
        )
        assertEquals(
            BackgroundPollPolicy.HIDING_POLL_MS,
            BackgroundPollPolicy.hidingWatchWaitMs(
                interactive = true,
                paused = true,
                holdingSomething = false,
                waitingToRestore = false,
                hasOtherForegroundRules = true
            )
        )
        assertEquals(
            BackgroundPollPolicy.HIDING_POLL_MS,
            BackgroundPollPolicy.hidingWatchWaitMs(
                interactive = true,
                paused = false,
                holdingSomething = false,
                waitingToRestore = false,
                hasOtherForegroundRules = false
            )
        )
    }

    @Test
    fun `watchdog recovery loop parks whenever server is healthy or ineligible for recovery`() {
        assertEquals(
            BackgroundPollPolicy.WAIT_INDEFINITE,
            BackgroundPollPolicy.watchdogRecoveryWaitMs(
                serverRunning = true,
                manuallyStopped = false,
                watchdogStartAllowed = true,
                breakerOpen = false,
                skipBlindPollWithoutWifi = false
            )
        )
        assertEquals(
            BackgroundPollPolicy.WAIT_INDEFINITE,
            BackgroundPollPolicy.watchdogRecoveryWaitMs(
                serverRunning = false,
                manuallyStopped = true,
                watchdogStartAllowed = true,
                breakerOpen = false,
                skipBlindPollWithoutWifi = false
            )
        )
        assertEquals(
            BackgroundPollPolicy.WAIT_INDEFINITE,
            BackgroundPollPolicy.watchdogRecoveryWaitMs(
                serverRunning = false,
                manuallyStopped = false,
                watchdogStartAllowed = false,
                breakerOpen = false,
                skipBlindPollWithoutWifi = false
            )
        )
        assertEquals(
            BackgroundPollPolicy.WAIT_INDEFINITE,
            BackgroundPollPolicy.watchdogRecoveryWaitMs(
                serverRunning = false,
                manuallyStopped = false,
                watchdogStartAllowed = true,
                breakerOpen = true,
                skipBlindPollWithoutWifi = false
            )
        )
        assertEquals(
            BackgroundPollPolicy.WAIT_INDEFINITE,
            BackgroundPollPolicy.watchdogRecoveryWaitMs(
                serverRunning = false,
                manuallyStopped = false,
                watchdogStartAllowed = true,
                breakerOpen = false,
                skipBlindPollWithoutWifi = true
            )
        )
    }

    @Test
    fun `watchdog recovery loop polls only while actively recovering a down server`() {
        assertEquals(
            BackgroundPollPolicy.WATCHDOG_RECOVERY_POLL_MS,
            BackgroundPollPolicy.watchdogRecoveryWaitMs(
                serverRunning = false,
                manuallyStopped = false,
                watchdogStartAllowed = true,
                breakerOpen = false,
                skipBlindPollWithoutWifi = false
            )
        )
    }

    @Test
    fun `accessibility heartbeat pauses while screen is off and runs while interactive`() {
        assertEquals(
            BackgroundPollPolicy.WAIT_INDEFINITE,
            BackgroundPollPolicy.accessibilityHeartbeatWaitMs(interactive = false)
        )
        assertEquals(
            BackgroundPollPolicy.ACCESSIBILITY_HEARTBEAT_MS,
            BackgroundPollPolicy.accessibilityHeartbeatWaitMs(interactive = true)
        )
    }
}
