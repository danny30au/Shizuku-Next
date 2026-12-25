package moe.shizuku.manager.service

import moe.shizuku.manager.ShizukuSettings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchdogNetworkPolicyTest {

    @Test
    fun `Android 17+ skips blind wireless poll while offline without classic port`() {
        assertTrue(
            WatchdogNetworkPolicy.shouldSkipBlindPollWithoutWifi(
                startMethod = ShizukuSettings.StartMethod.WIRELESS,
                hasWifi = false,
                isAdbWifiOverhauled = true,
                hasClassicTcpPort = false,
                isTelevision = false
            )
        )
        assertTrue(
            WatchdogNetworkPolicy.shouldSkipBlindPollWithoutWifi(
                startMethod = ShizukuSettings.StartMethod.WIRELESS_NO_NETWORK,
                hasWifi = false,
                isAdbWifiOverhauled = true,
                hasClassicTcpPort = false,
                isTelevision = false
            )
        )
    }

    @Test
    fun `blind poll still runs when Wi-Fi is up, classic port exists, TV, non-wireless, or pre-Android 17`() {
        assertFalse(
            WatchdogNetworkPolicy.shouldSkipBlindPollWithoutWifi(
                startMethod = ShizukuSettings.StartMethod.WIRELESS,
                hasWifi = true,
                isAdbWifiOverhauled = true,
                hasClassicTcpPort = false,
                isTelevision = false
            )
        )
        assertFalse(
            WatchdogNetworkPolicy.shouldSkipBlindPollWithoutWifi(
                startMethod = ShizukuSettings.StartMethod.WIRELESS,
                hasWifi = false,
                isAdbWifiOverhauled = true,
                hasClassicTcpPort = true,
                isTelevision = false
            )
        )
        assertFalse(
            WatchdogNetworkPolicy.shouldSkipBlindPollWithoutWifi(
                startMethod = ShizukuSettings.StartMethod.WIRELESS,
                hasWifi = false,
                isAdbWifiOverhauled = true,
                hasClassicTcpPort = false,
                isTelevision = true
            )
        )
        assertFalse(
            WatchdogNetworkPolicy.shouldSkipBlindPollWithoutWifi(
                startMethod = ShizukuSettings.StartMethod.ROOT,
                hasWifi = false,
                isAdbWifiOverhauled = true,
                hasClassicTcpPort = false,
                isTelevision = false
            )
        )
        assertFalse(
            WatchdogNetworkPolicy.shouldSkipBlindPollWithoutWifi(
                startMethod = ShizukuSettings.StartMethod.WIRELESS,
                hasWifi = false,
                isAdbWifiOverhauled = false,
                hasClassicTcpPort = false,
                isTelevision = false
            )
        )
    }

    @Test
    fun `trusted-network recovery reacts only when wireless server is unexpectedly down`() {
        assertTrue(
            WatchdogNetworkPolicy.shouldReactToNetworkOrAdbWifiEvent(
                serverRunning = false,
                manuallyStopped = false,
                watchdogStartAllowed = true,
                hidingHolding = false,
                startInProgress = false,
                startMethod = ShizukuSettings.StartMethod.WIRELESS
            )
        )
        assertFalse(
            WatchdogNetworkPolicy.shouldReactToNetworkOrAdbWifiEvent(
                serverRunning = true,
                manuallyStopped = false,
                watchdogStartAllowed = true,
                hidingHolding = false,
                startInProgress = false,
                startMethod = ShizukuSettings.StartMethod.WIRELESS
            )
        )
        assertFalse(
            WatchdogNetworkPolicy.shouldReactToNetworkOrAdbWifiEvent(
                serverRunning = false,
                manuallyStopped = true,
                watchdogStartAllowed = true,
                hidingHolding = false,
                startInProgress = false,
                startMethod = ShizukuSettings.StartMethod.WIRELESS
            )
        )
        assertFalse(
            WatchdogNetworkPolicy.shouldReactToNetworkOrAdbWifiEvent(
                serverRunning = false,
                manuallyStopped = false,
                watchdogStartAllowed = true,
                hidingHolding = true,
                startInProgress = false,
                startMethod = ShizukuSettings.StartMethod.WIRELESS
            )
        )
        assertFalse(
            WatchdogNetworkPolicy.shouldReactToNetworkOrAdbWifiEvent(
                serverRunning = false,
                manuallyStopped = false,
                watchdogStartAllowed = true,
                hidingHolding = false,
                startInProgress = false,
                startMethod = ShizukuSettings.StartMethod.ROOT
            )
        )
    }

    @Test
    fun `open breaker resets on Android 17+ Wi-Fi change or wireless debugging turning on`() {
        assertTrue(
            WatchdogNetworkPolicy.shouldResetBreakerOnTrustedNetworkEvent(
                breakerOpen = true,
                isAdbWifiOverhauled = true,
                wifiNetworkChanged = true,
                wirelessDebuggingJustEnabled = false
            )
        )
        assertTrue(
            WatchdogNetworkPolicy.shouldResetBreakerOnTrustedNetworkEvent(
                breakerOpen = true,
                isAdbWifiOverhauled = false,
                wifiNetworkChanged = false,
                wirelessDebuggingJustEnabled = true
            )
        )
        assertFalse(
            WatchdogNetworkPolicy.shouldResetBreakerOnTrustedNetworkEvent(
                breakerOpen = true,
                isAdbWifiOverhauled = true,
                wifiNetworkChanged = false,
                wirelessDebuggingJustEnabled = false
            )
        )
        assertFalse(
            WatchdogNetworkPolicy.shouldResetBreakerOnTrustedNetworkEvent(
                breakerOpen = false,
                isAdbWifiOverhauled = true,
                wifiNetworkChanged = true,
                wirelessDebuggingJustEnabled = true
            )
        )
    }
}
