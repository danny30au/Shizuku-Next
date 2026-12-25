package moe.shizuku.manager.service

import moe.shizuku.manager.ShizukuSettings

/**
 * Pure decision rules for reacting to Android 17/18 (ADB Wi-Fi 2.0) network transitions in
 * [WatchdogService].
 *
 * Starting in Android 17, `adbd`'s `AdbWifiNetworkMonitor` automatically disables Wireless
 * Debugging on untrusted networks (or offline) and re-enables it when the device returns to a
 * trusted Wi-Fi network. These rules keep the watchdog from burning its circuit breaker while
 * offline on Android 17+, and let it recover immediately once a trusted Wi-Fi network or wireless
 * debugging returns.
 */
internal object WatchdogNetworkPolicy {

    fun isWirelessStartMethod(@ShizukuSettings.StartMethod startMethod: Int): Boolean =
        startMethod == ShizukuSettings.StartMethod.WIRELESS ||
            startMethod == ShizukuSettings.StartMethod.WIRELESS_NO_NETWORK

    /**
     * Whether the 30-second blind recovery poll should wait instead of spending a restart attempt.
     *
     * On Android 17+ (`isAdbWifiOverhauled`), wireless debugging cannot stay up without Wi-Fi
     * (even via a local-only hotspot). Polling while offline burns through [StartCircuitBreaker]
     * and leaves the watchdog permanently given up; instead, the poll marks a pending restart and
     * lets the Wi-Fi / `adb_wifi_enabled` observers wake recovery immediately when Wi-Fi returns.
     */
    fun shouldSkipBlindPollWithoutWifi(
        @ShizukuSettings.StartMethod startMethod: Int,
        hasWifi: Boolean,
        isAdbWifiOverhauled: Boolean,
        hasClassicTcpPort: Boolean,
        isTelevision: Boolean
    ): Boolean = isAdbWifiOverhauled &&
        isWirelessStartMethod(startMethod) &&
        !hasWifi &&
        !hasClassicTcpPort &&
        !isTelevision

    /** Whether a newly available Wi-Fi network or `adb_wifi_enabled` flip should trigger recovery. */
    fun shouldReactToNetworkOrAdbWifiEvent(
        serverRunning: Boolean,
        manuallyStopped: Boolean,
        watchdogStartAllowed: Boolean,
        hidingHolding: Boolean,
        startInProgress: Boolean,
        @ShizukuSettings.StartMethod startMethod: Int
    ): Boolean = !serverRunning &&
        !manuallyStopped &&
        watchdogStartAllowed &&
        !hidingHolding &&
        !startInProgress &&
        isWirelessStartMethod(startMethod)

    /**
     * Whether an open [StartCircuitBreaker] should be cleared when network conditions change.
     *
     * An untrusted Wi-Fi network on Android 17/18 causes `adbd` to turn Wireless Debugging off,
     * which can open the breaker while the user is away from home. Joining a different Wi-Fi
     * network or observing `adb_wifi_enabled` flip back on indicates the environment changed, so
     * clearing the breaker lets automatic recovery resume without manual intervention.
     */
    fun shouldResetBreakerOnTrustedNetworkEvent(
        breakerOpen: Boolean,
        isAdbWifiOverhauled: Boolean,
        wifiNetworkChanged: Boolean,
        wirelessDebuggingJustEnabled: Boolean
    ): Boolean = breakerOpen &&
        ((isAdbWifiOverhauled && wifiNetworkChanged) || wirelessDebuggingJustEnabled)
}
