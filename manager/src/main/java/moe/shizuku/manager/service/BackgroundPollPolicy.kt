package moe.shizuku.manager.service

/**
 * Pure sleep/polling decisions for Shizuku Manager's long-lived background services.
 *
 * Centralizing these rules keeps each service's wake policy deterministic and directly unit-tested:
 * services park indefinitely on event channels ([WAIT_INDEFINITE]) whenever broadcasts, binder
 * death callbacks, or content observers are sufficient, and only fall back to timed polling when
 * an active foreground or recovery window actually needs it.
 */
object BackgroundPollPolicy {

    /** Park on the service's wake channel until an external event arrives (zero periodic wakeups). */
    const val WAIT_INDEFINITE = -1L

    /** Safety-net fallback poll while keyguard is up and screen is interactive. */
    const val RINGER_LOCKED_INTERACTIVE_FALLBACK_MS = 1_500L

    /** Retry interval when reverting the ringer mode failed (e.g. shell temporarily unavailable). */
    const val RINGER_RETRY_MS = 1_000L

    /** Active foreground-app poll while screen is on and rules are active. */
    const val HIDING_POLL_MS = 1_200L

    /** Slow check while hiding is paused with no other foreground rules (Force Dark / Rotation). */
    const val HIDING_PAUSED_IDLE_MS = 10_000L

    /** Slow safety check while screen is off and a signal/overlay is currently being held. */
    const val HIDING_SCREEN_OFF_HOLDING_MS = 15_000L

    /** Recovery retry interval while the server is down and eligible for automatic restart. */
    const val WATCHDOG_RECOVERY_POLL_MS = 30_000L

    /** Heartbeat interval for accessibility keep-alive while the screen is interactive. */
    const val ACCESSIBILITY_HEARTBEAT_MS = 60_000L

    /**
     * How long [RingerLockService] should wait before running another pass.
     *
     * `RINGER_MODE_CHANGED_ACTION` and screen/keyguard broadcasts wake the loop immediately, so
     * unlocked and screen-off-matched states need zero polling.
     */
    fun ringerLockWaitMs(
        locked: Boolean,
        interactive: Boolean,
        restoreFailed: Boolean
    ): Long {
        if (!locked) return WAIT_INDEFINITE
        if (restoreFailed) return RINGER_RETRY_MS
        if (!interactive) return WAIT_INDEFINITE
        return RINGER_LOCKED_INTERACTIVE_FALLBACK_MS
    }

    /**
     * How long [HidingWatchService] should wait before running another pass.
     *
     * While the screen is off and no delayed restore is counting down, no foreground app can be
     * opened by the user: if nothing is held, park until screen-on; if something is held, check
     * infrequently so a background self-close is still noticed without waking every 1.2 seconds.
     */
    fun hidingWatchWaitMs(
        interactive: Boolean,
        paused: Boolean,
        holdingSomething: Boolean,
        waitingToRestore: Boolean,
        hasOtherForegroundRules: Boolean
    ): Long {
        if (waitingToRestore) return HIDING_POLL_MS
        if (!interactive) {
            return if (holdingSomething) HIDING_SCREEN_OFF_HOLDING_MS else WAIT_INDEFINITE
        }
        if (paused && !hasOtherForegroundRules) return HIDING_PAUSED_IDLE_MS
        return HIDING_POLL_MS
    }

    /**
     * How long [WatchdogService]'s recovery loop should wait before polling for a dead server.
     *
     * Parks indefinitely whenever the server is healthy, manually stopped, not allowed to start,
     * cut off by the circuit breaker, or waiting for Wi-Fi on a wireless-only setup.
     */
    fun watchdogRecoveryWaitMs(
        serverRunning: Boolean,
        manuallyStopped: Boolean,
        watchdogStartAllowed: Boolean,
        breakerOpen: Boolean,
        skipBlindPollWithoutWifi: Boolean
    ): Long {
        if (serverRunning || manuallyStopped || !watchdogStartAllowed || breakerOpen || skipBlindPollWithoutWifi) {
            return WAIT_INDEFINITE
        }
        return WATCHDOG_RECOVERY_POLL_MS
    }

    /**
     * How long [moe.shizuku.manager.accessibility.AccessibilityKeepAliveService] should wait
     * between periodic checks.
     *
     * Its `ContentObserver` already reacts instantaneously to setting drops even while the screen
     * is off, so the periodic heartbeat only needs to run while the screen is interactive.
     */
    fun accessibilityHeartbeatWaitMs(interactive: Boolean): Long =
        if (interactive) ACCESSIBILITY_HEARTBEAT_MS else WAIT_INDEFINITE
}
