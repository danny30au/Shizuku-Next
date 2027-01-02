package moe.shizuku.manager

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.annotation.IntDef
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
import moe.shizuku.manager.ktx.getPackageInfoCompat
import moe.shizuku.manager.receiver.BootCompleteReceiver
import moe.shizuku.manager.receiver.WatchdogAlarmReceiver
import moe.shizuku.manager.service.WatchdogService
import moe.shizuku.manager.utils.AppLocale
import moe.shizuku.manager.utils.EmptySharedPreferencesImpl
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.Token
import java.util.Locale

object ShizukuSettings {

    const val NAME = "settings"

    object Keys {
        const val KEY_START_ON_BOOT = "start_on_boot"
        const val KEY_ADB_WITHOUT_DEVELOPER_OPTIONS = "adb_without_developer_options"
        const val KEY_ADB_WITHOUT_DEVELOPER_OPTIONS_AFTER_START = "adb_without_developer_options_after_start"
        const val KEY_WATCHDOG = "watchdog"
        const val KEY_SERVER_RAN_SINCE_BOOT = "server_ran_since_boot"
        const val KEY_BOOT_COUNT = "boot_count"
        const val KEY_TCP_MODE = "tcp_mode"
        const val KEY_TCP_PORT = "tcp_port"
        const val KEY_AUTO_DISABLE_USB_DEBUGGING = "auto_disable_usb_debugging"
        const val KEY_AUTO_DISABLE_USB_DEBUGGING_AFTER_START = "auto_disable_usb_debugging_after_start"
        const val KEY_AUTO_DISABLE_WIRELESS_DEBUGGING = "auto_disable_wireless_debugging"
        const val KEY_AUTO_DISABLE_WIRELESS_DEBUGGING_AFTER_START = "auto_disable_wireless_debugging_after_start"

        /** Whether the ringer mode is kept at its pre-lock value while the keyguard is up. */
        const val KEY_RINGER_LOCK = "ringer_lock"

        /** The mode that watch is holding, or -1 when it is not holding one. */
        const val KEY_RINGER_LOCK_MODE = "ringer_lock_mode"
        const val KEY_LANGUAGE = "language"
        const val KEY_TRANSLATION = "translation"
        const val KEY_TRANSLATION_CONTRIBUTORS = "translation_contributors"
        const val KEY_LIGHT_THEME = "light_theme"
        const val KEY_NIGHT_MODE = "night_mode"
        const val KEY_BLACK_NIGHT_THEME = "black_night_theme"

        /** Black only the page behind the content, leaving cards and dialogs on dark grey. */
        const val KEY_AMOLED_BACKGROUND_ONLY = "amoled_background_only"

        /** The seed colour for the non-system palette, as #RRGGBB. */
        const val KEY_ACCENT_COLOR = "accent_color"

        /** The material-kolor palette style used with the accent colour. */
        const val KEY_PALETTE_STYLE = "palette_style"

        /** Stronger text and outline colours than the palette normally gives. */
        const val KEY_HIGH_CONTRAST = "high_contrast"

        const val KEY_USE_SYSTEM_COLOR = "use_system_color"

        /** Whether the floating navigation bar stays visible when a page scrolls. */
        const val KEY_ALWAYS_SHOW_NAVIGATION_BAR = "always_show_navigation_bar"

        /** Whether long lists show the floating button that returns them to the top. */
        const val KEY_SHOW_SCROLL_TO_TOP = "show_scroll_to_top"

        /** Whether quick tiles refuse changes while the device is locked. */
        const val KEY_SECURE_QUICK_TILES = "secure_quick_tiles"

        /** The modes the network mode tile steps through, as comma-separated enum names. */
        const val KEY_NETWORK_MODE_CYCLE = "network_mode_cycle"

        /** The SIM the network mode tile targets: 0 auto, 1 SIM 1, 2 SIM 2, 3 both. */
        const val KEY_NETWORK_MODE_TARGET_SIM = "network_mode_target_sim"

        /** Whether creating a grant has to be confirmed with device authentication. */
        const val KEY_REQUIRE_GRANT_AUTHENTICATION = "require_grant_authentication"
        const val KEY_UPDATE_MODE = "update_mode"

        /** The newest release a background check has already notified about. */
        const val KEY_LAST_NOTIFIED_UPDATE = "last_notified_update"
        const val KEY_HELP = "help"
        const val KEY_REPORT_BUG = "report_bug"
        const val KEY_LEGACY_PAIRING = "legacy_pairing"
        const val KEY_CATEGORY_ADVANCED = "category_advanced"
        const val KEY_MANUALLY_STOPPED = "manually_stopped"
        const val KEY_LAST_ADB_TRANSPORT = "last_adb_transport"

        /**
         * Whether this app's ADB key is paired with the device. There is no system flag to
         * read, so this is the result of the last pairing or wireless handshake, kept as a
         * record rather than asked of the platform.
         */
        const val KEY_ADB_PAIRED = "adb_paired"

        /**
         * The version of the accessibility service declaration last applied. An enabled
         * service keeps the declaration it was bound with, so a changed declaration is only
         * seen after the service is bound again.
         */
        const val KEY_ACCESSIBILITY_CONFIG_VERSION = "accessibility_config_version"

        /** The port a start last reached adbd on, whatever kind of port it was. */
        const val KEY_LAST_ADB_PORT = "last_adb_port"

        /** The boot the port above was recorded in: a wireless port is only good for that boot. */
        const val KEY_LAST_ADB_PORT_BOOT = "last_adb_port_boot"
        const val KEY_START_METHOD = "start_method"
        const val KEY_RUNNING_START_METHOD = "running_start_method"
        const val KEY_WAIT_FOR_WIFI = "wait_for_wifi"

        /** Whether a Root start with no root may fall back to an ADB start. */
        const val KEY_ADB_FALLBACK = "adb_fallback"
        const val KEY_FORCE_WIRELESS_DEBUGGING = "force_wireless_debugging"

        /** How many attempts the current no-network start has made, carried across workers. */
        const val KEY_FORCED_START_ATTEMPTS = "forced_start_attempts"
        const val KEY_LAST_VERIFIED_ADB_PORT = "last_verified_adb_port"

        /** The build fingerprint on which a local-only hotspot was seen to take the Wi-Fi client down. */
        const val KEY_HOTSPOT_DISPLACES_WIFI_BUILD = "hotspot_displaces_wifi_build"

        const val KEY_SYSTEM_START_METHOD = "system_start_method"

        /** Whether the start and stop intents have to carry the auth token. */
        const val KEY_REQUIRE_INTENT_TOKEN = "require_intent_token"

        /** Whether single-APK installs and uninstalls hand off directly to Android's default handlers. */
        const val KEY_USE_DEFAULT_PACKAGE_HANDLER = "use_default_package_handler"

        /** Whether split bundles (.apks/.apkm/.xapk) also open in the default installer when enabled. */
        const val KEY_USE_DEFAULT_HANDLER_FOR_SPLITS = "use_default_handler_for_splits"

        /** Whether the guided first-run setup has been completed or skipped. */
        const val KEY_SETUP_DONE = "setup_done"
    }

    object UpdateMode {
        const val OFF = 0
        const val STABLE = 1
        const val BETA = 2
    }

    const val ADB_TRANSPORT_UNKNOWN = 0
    // Started over wireless debugging (TLS)
    const val ADB_TRANSPORT_TLS = 1
    // Started over the classic adb TCP port (USB debugging)
    const val ADB_TRANSPORT_TCP = 2

    /**
     * Which method the "Start (system)" card uses to launch Shizuku under the
     * system UID: the built-in device exploit, or an external/custom launch.
     */
    const val SYSTEM_START_EXPLOIT = "exploit"
    const val SYSTEM_START_CUSTOM = "custom"

    private const val START_METHOD_UNRECORDED = -1

    @Volatile
    private var sPreferences: SharedPreferences? = null

    @JvmStatic
    fun getPreferences(): SharedPreferences = sPreferences!!

    private fun getSettingsStorageContext(context: Context): Context {
        val storageContext = context.createDeviceProtectedStorageContext()
        return object : ContextWrapper(storageContext) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                return try {
                    super.getSharedPreferences(name, mode)
                } catch (_: IllegalStateException) {
                    // SharedPreferences in credential encrypted storage are not available until after user is unlocked
                    EmptySharedPreferencesImpl()
                }
            }
        }
    }

    @JvmStatic
    fun initialize(context: Context) {
        if (sPreferences == null) {
            sPreferences = getSettingsStorageContext(context)
                .getSharedPreferences(NAME, Context.MODE_PRIVATE)
        }
    }

    /**
     * Whether the guided setup has already been seen, one way or the other.
     *
     * Skipping it counts as seen: a setup that comes back is a setup that nags. What skipping
     * leaves undone still shows on the home screen, so nothing is lost by not asking again.
     *
     * Installs that predate the setup must not meet it on their first launch after updating,
     * so the first read decides for them. A genuinely new install is the one where the package's
     * update time still equals its install time: every update moves the former and leaves the
     * latter alone.
     */
    @JvmStatic
    fun isSetupDone(context: Context): Boolean {
        val prefs = getPreferences()
        if (prefs.contains(Keys.KEY_SETUP_DONE)) {
            return prefs.getBoolean(Keys.KEY_SETUP_DONE, true)
        }

        val freshInstall = try {
            val info = context.packageManager.getPackageInfoCompat(context.packageName)
            // A minute of slack, for a package manager that stamps the two fields in two calls.
            info.lastUpdateTime - info.firstInstallTime < 60_000L
        } catch (_: PackageManager.NameNotFoundException) {
            true
        }

        prefs.edit { putBoolean(Keys.KEY_SETUP_DONE, !freshInstall) }
        return !freshInstall
    }

    @JvmStatic
    fun setSetupDone() {
        getPreferences().edit { putBoolean(Keys.KEY_SETUP_DONE, true) }
    }

    /**
     * Which method a start uses. This is what the Start button, start on boot,
     * the watchdog and the start intents all follow, so "start" behaves the same
     * everywhere instead of guessing from whichever method happened to work last.
     */
    @IntDef(
        StartMethod.WIRELESS,
        StartMethod.USB,
        StartMethod.SYSTEM,
        StartMethod.ROOT,
        StartMethod.WIRELESS_NO_NETWORK,
    )
    @Retention(AnnotationRetention.SOURCE)
    annotation class StartMethod {
        companion object {
            const val WIRELESS = 0
            const val USB = 1
            const val SYSTEM = 2
            const val ROOT = 3

            /**
             * Wireless debugging with the no-network experiment pinned on for this attempt.
             * Older builds also saved it as a distinct method, offered only while the experiment
             * was enabled. That kept two settings from disagreeing, but turning on the experiment
             * could replace an unrelated default. Keep the pin for queued work and derive it from
             * the wireless option for new requests, leaving ordinary wireless fallback available.
             */
            const val WIRELESS_NO_NETWORK = 4
        }
    }

    @StartMethod
    @JvmStatic
    @Synchronized
    fun getStartMethod(): Int {
        val prefs = getPreferences()
        if (prefs.contains(Keys.KEY_START_METHOD)) {
            val stored = prefs.getInt(Keys.KEY_START_METHOD, StartMethod.WIRELESS)
            var method = if (stored == StartMethod.WIRELESS_NO_NETWORK) StartMethod.WIRELESS else stored
            // Wireless debugging is Android 11 and newer. A setting carried over from a newer
            // device, or stored before this check existed, would otherwise send every start to
            // a method this Android version cannot run. Android never becomes older, so the
            // stored choice can be moved to USB for good.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && method == StartMethod.WIRELESS) {
                method = StartMethod.USB
            }
            if (method != stored) {
                prefs.edit {
                    putInt(Keys.KEY_START_METHOD, method)
                    if (method == StartMethod.WIRELESS && !prefs.contains(Keys.KEY_FORCE_WIRELESS_DEBUGGING)) {
                        putBoolean(Keys.KEY_FORCE_WIRELESS_DEBUGGING, true)
                    }
                }
            }
            return method
        }

        // Nothing chosen yet, on a phone that has just been set up: follow how the server was
        // last launched, which is what this did before there was a setting at all.
        //
        // Written down here, on the first read, rather than worked out again on every read. The
        // last launch is an observation, and a wireless start made as the root fallback is an
        // observation too: reading it afresh meant that one fallback rewrote the method that was
        // never meant to be touched, so root coming back changed nothing and the app and the
        // watchdog kept starting over wireless. Frozen, the choice survives what a start does.
        @StartMethod
        val method = when {
            getLastLaunchMode() == LaunchMethod.ROOT -> StartMethod.ROOT
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> StartMethod.WIRELESS
            else -> StartMethod.USB
        }
        prefs.edit { putInt(Keys.KEY_START_METHOD, method) }
        return method
    }

    @JvmStatic
    @Synchronized
    fun setStartMethod(@StartMethod method: Int) {
        getPreferences().edit { putInt(Keys.KEY_START_METHOD, method) }
    }

    /**
     * How the server that is running now was started. Kept separately from
     * [getStartMethod] (which is what the next start will use), so the UI can show both
     * and they can't be mistaken for each other. [START_METHOD_UNRECORDED] means no
     * start of ours launched it e.g. it was started by another tool.
     */
    @JvmStatic
    fun getRunningStartMethod(): Int =
        getPreferences().getInt(Keys.KEY_RUNNING_START_METHOD, START_METHOD_UNRECORDED)

    @JvmStatic
    fun setRunningStartMethod(@StartMethod method: Int) {
        getPreferences().edit { putInt(Keys.KEY_RUNNING_START_METHOD, method) }
    }

    @IntDef(
        LaunchMethod.UNKNOWN,
        LaunchMethod.ROOT,
        LaunchMethod.ADB,
    )
    @Retention(AnnotationRetention.SOURCE)
    annotation class LaunchMethod {
        companion object {
            const val UNKNOWN = -1
            const val ROOT = 0
            const val ADB = 1
        }
    }

    /** Which method was observed to work last informational (status card, transport). */
    @LaunchMethod
    @JvmStatic
    fun getLastLaunchMode(): Int =
        getPreferences().getInt("mode", LaunchMethod.UNKNOWN)

    @JvmStatic
    fun setLastLaunchMode(@LaunchMethod method: Int) {
        getPreferences().edit { putInt("mode", method) }
    }

    @JvmStatic
    fun getAutoDisableUsbDebugging(): Boolean =
        getPreferences().getBoolean(Keys.KEY_AUTO_DISABLE_USB_DEBUGGING, false)

    /** Whether USB debugging is also switched off after Shizuku starts. */
    @JvmStatic
    fun getAutoDisableUsbDebuggingAfterStart(): Boolean =
        getPreferences().getBoolean(Keys.KEY_AUTO_DISABLE_USB_DEBUGGING_AFTER_START, false)

    /**
     * Wireless debugging is left on by default that is what lets Shizuku restart with
     * no Wi-Fi and USB debugging off so turning it off when stopping is opt-in.
     */
    @JvmStatic
    fun getAutoDisableWirelessDebugging(): Boolean =
        getPreferences().getBoolean(Keys.KEY_AUTO_DISABLE_WIRELESS_DEBUGGING, false)

    /** Whether wireless debugging is also switched off after Shizuku starts. */
    @JvmStatic
    fun getAutoDisableWirelessDebuggingAfterStart(): Boolean =
        getPreferences().getBoolean(Keys.KEY_AUTO_DISABLE_WIRELESS_DEBUGGING_AFTER_START, false)

    /** Whether the ringer mode is kept at its pre-lock value while the keyguard is up. */
    @JvmStatic
    fun getRingerLock(): Boolean =
        getPreferences().getBoolean(Keys.KEY_RINGER_LOCK, false)

    @JvmStatic
    fun setRingerLock(enable: Boolean) {
        getPreferences().edit { putBoolean(Keys.KEY_RINGER_LOCK, enable) }
    }

    /** The ringer mode the watch is holding, or -1 when it is not holding one. */
    @JvmStatic
    fun getRingerLockMode(): Int =
        getPreferences().getInt(Keys.KEY_RINGER_LOCK_MODE, -1)

    @JvmStatic
    fun setRingerLockMode(mode: Int) {
        getPreferences().edit { putInt(Keys.KEY_RINGER_LOCK_MODE, mode) }
    }

    /** The newest release a background check has already offered in a notification. */
    @JvmStatic
    fun getLastNotifiedUpdate(): String =
        getPreferences().getString(Keys.KEY_LAST_NOTIFIED_UPDATE, "") ?: ""

    @JvmStatic
    fun setLastNotifiedUpdate(version: String?) {
        getPreferences().edit { putString(Keys.KEY_LAST_NOTIFIED_UPDATE, version) }
    }

    /**
     * Whether the start and stop intents have to carry the auth token.
     *
     * On by default, because with it off any app on the device can start and stop Shizuku,
     * and the token is what keeps that to the apps the token was given to. Off is for people
     * who drive several devices from one Tasker or MacroDroid task: the token is generated per
     * install, so the same task has to be edited for every phone, and the automation intents
     * for the watchdog are already token-free, which makes the inconsistency the harder thing
     * to explain. It is the user's risk to take, and the screen that turns it off says so.
     */
    @JvmStatic
    fun getRequireIntentToken(): Boolean =
        getPreferences().getBoolean(Keys.KEY_REQUIRE_INTENT_TOKEN, true)

    @JvmStatic
    fun setRequireIntentToken(require: Boolean) {
        getPreferences().edit { putBoolean(Keys.KEY_REQUIRE_INTENT_TOKEN, require) }
    }

    @JvmStatic
    @Synchronized
    fun getAuthToken(): String {
        val authToken = getPreferences().getString("auth_token", null)
        return if (authToken.isNullOrEmpty()) generateAuthToken() else authToken
    }

    @JvmStatic
    @Synchronized
    fun generateAuthToken(): String {
        val token = Token.generateToken()
        getPreferences().edit { putString("auth_token", token) }
        return token
    }

    /**
     * Whether the user asked for a start after a reboot.
     *
     * This is the stored setting, not the state of [BootCompleteReceiver]: the receiver is
     * shared with "ADB without Developer options", so reading the component back made the
     * setting unable to turn itself on - the write asked whether it was already enabled.
     */
    @JvmStatic
    fun getStartOnBoot(context: Context?): Boolean =
        getPreferences().getBoolean(Keys.KEY_START_ON_BOOT, false)

    @JvmStatic
    fun setStartOnBoot(context: Context, enable: Boolean) {
        getPreferences().edit { putBoolean(Keys.KEY_START_ON_BOOT, enable) }
        updateBootReceiver(context)
    }

    /**
     * Keep ADB on while Developer options is off, so Shizuku can still start there.
     *
     * The boot receiver is what puts the ADB settings back after a reboot, which is why it
     * is enabled for this as well as for start on boot: without it the first reboot would
     * undo the whole point of the setting.
     */
    @JvmStatic
    fun getAdbWithoutDeveloperOptions(): Boolean =
        getPreferences().getBoolean(Keys.KEY_ADB_WITHOUT_DEVELOPER_OPTIONS, false)

    /** Whether Developer options is hidden again after Shizuku starts. */
    @JvmStatic
    fun getAdbWithoutDeveloperOptionsAfterStart(): Boolean =
        getPreferences().getBoolean(Keys.KEY_ADB_WITHOUT_DEVELOPER_OPTIONS_AFTER_START, false)

    @JvmStatic
    fun setAdbWithoutDeveloperOptions(context: Context, enable: Boolean) {
        getPreferences().edit { putBoolean(Keys.KEY_ADB_WITHOUT_DEVELOPER_OPTIONS, enable) }
        updateBootReceiver(context)
    }

    /**
     * The receiver is needed by either setting, so it follows both of them. This also runs on
     * every app start: installs written while the setting read the component back have the
     * preference on but the receiver still disabled, and this puts them right again.
     */
    @JvmStatic
    fun updateBootReceiver(context: Context) {
        val needed = getStartOnBoot(context) || getAdbWithoutDeveloperOptions()
        val desiredState = if (needed) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        val pm = context.packageManager
        val bootCompleteReceiver = ComponentName(context.packageName, BootCompleteReceiver::class.java.name)
        if (pm.getComponentEnabledSetting(bootCompleteReceiver) == desiredState) {
            return
        }
        pm.setComponentEnabledSetting(
            bootCompleteReceiver,
            desiredState,
            PackageManager.DONT_KILL_APP
        )
    }

    @JvmStatic
    fun getWatchdog(): Boolean =
        getPreferences().getBoolean(Keys.KEY_WATCHDOG, false)

    @JvmStatic
    fun isWatchdogRunning(): Boolean = WatchdogService.isRunning()

    /**
     * True while the last stop was requested by the user (as opposed to a crash or
     * the system killing the server). Suppresses the watchdog's proactive
     * "server is dead, restart it" check. Cleared whenever a start is requested
     * from any entry point and whenever the server is confirmed RUNNING.
     */
    @JvmStatic
    fun getManuallyStopped(): Boolean =
        getPreferences().getBoolean(Keys.KEY_MANUALLY_STOPPED, false)

    @JvmStatic
    fun setManuallyStopped(stopped: Boolean) {
        getPreferences().edit { putBoolean(Keys.KEY_MANUALLY_STOPPED, stopped) }
    }

    /**
     * Whether the server has run since the device last booted.
     *
     * This is what lets the watchdog tell a server that died from one that was never started:
     * with start on boot off, a reboot leaves it down on purpose, and that is not an outage to
     * recover from. Set true by a start request or a confirmed RUNNING state, and cleared when a
     * new boot is noticed.
     */
    @JvmStatic
    fun getServerRanSinceBoot(): Boolean =
        getPreferences().getBoolean(Keys.KEY_SERVER_RAN_SINCE_BOOT, false)

    @JvmStatic
    fun setServerRanSinceBoot(ran: Boolean) {
        getPreferences().edit { putBoolean(Keys.KEY_SERVER_RAN_SINCE_BOOT, ran) }
    }

    /**
     * Whether the watchdog may start the server right now.
     *
     * Two ways to say yes: the user asked for a start at boot, or the server has run in this boot
     * and is therefore a server worth keeping alive. With both off, the watchdog watches and waits.
     */
    @JvmStatic
    fun isWatchdogStartAllowed(): Boolean =
        getPreferences().getBoolean(Keys.KEY_START_ON_BOOT, false) || getServerRanSinceBoot()

    /**
     * Forgets the server's run state when the device has rebooted since the last read.
     *
     * BOOT_COUNT is the platform's own count, so this does not depend on a clock that can move,
     * and it works even when the boot receiver is disabled because both settings that need it
     * are off: the app is still started at boot by WorkManager, and this runs there.
     */
    @JvmStatic
    fun noteBootIfNeeded(context: Context) {
        val bootCount = Settings.Global.getInt(
            context.contentResolver, Settings.Global.BOOT_COUNT, -1
        )
        if (bootCount <= 0) return

        val stored = getPreferences().getInt(Keys.KEY_BOOT_COUNT, -1)
        if (bootCount == stored) return

        getPreferences().edit {
            putInt(Keys.KEY_BOOT_COUNT, bootCount)
            putBoolean(Keys.KEY_SERVER_RAN_SINCE_BOOT, false)
        }
    }

    @JvmStatic
    fun getLastAdbTransport(): Int =
        getPreferences().getInt(Keys.KEY_LAST_ADB_TRANSPORT, ADB_TRANSPORT_UNKNOWN)

    @JvmStatic
    fun setLastAdbTransport(transport: Int) {
        getPreferences().edit { putInt(Keys.KEY_LAST_ADB_TRANSPORT, transport) }
    }

    /**
     * Whether the device trusts this app's ADB key.
     *
     * Asked as a record, because the platform publishes none: a pairing is a key the device
     * accepted once and keeps, and the only proof is a handshake that uses it. The record is
     * written when a pairing or a wireless handshake succeeds, and cleared when a handshake says
     * the key is not trusted. An install from before the record existed answers with the last
     * transport: a start over wireless debugging was that handshake, so it is proof the key was
     * trusted then.
     */
    @JvmStatic
    fun getAdbPaired(): Boolean {
        val prefs = getPreferences()
        return if (prefs.contains(Keys.KEY_ADB_PAIRED)) {
            prefs.getBoolean(Keys.KEY_ADB_PAIRED, false)
        } else {
            getLastAdbTransport() == ADB_TRANSPORT_TLS
        }
    }

    @JvmStatic
    fun setAdbPaired(paired: Boolean) {
        getPreferences().edit { putBoolean(Keys.KEY_ADB_PAIRED, paired) }
    }

    @JvmStatic
    fun getAccessibilityConfigVersion(): Int =
        getPreferences().getInt(Keys.KEY_ACCESSIBILITY_CONFIG_VERSION, 0)

    @JvmStatic
    fun setAccessibilityConfigVersion(version: Int) {
        getPreferences().edit { putInt(Keys.KEY_ACCESSIBILITY_CONFIG_VERSION, version) }
    }

    /**
     * The port the last start reached adbd on, or -1 when no start has recorded one.
     *
     * Worth remembering because a wireless debugging port is random per boot: without it the only
     * way back to adbd is the mDNS search, which is what made a wireless start take fifteen seconds
     * where the rest of the app was instant. It is a hint rather than a fact - the port is probed
     * before it is used, and a stale one fails at the handshake.
     */
    @JvmStatic
    fun getLastAdbPort(): Int =
        getPreferences().getInt(Keys.KEY_LAST_ADB_PORT, -1)

    @JvmStatic
    fun setLastAdbPort(port: Int) {
        getPreferences().edit { putInt(Keys.KEY_LAST_ADB_PORT, port) }
    }

    /**
     * The platform's boot count at the time [getLastAdbPort] was recorded, or -1 when it
     * was not (a port saved by a version before this existed, or a platform without the count).
     */
    @JvmStatic
    fun getLastAdbPortBoot(): Int =
        getPreferences().getInt(Keys.KEY_LAST_ADB_PORT_BOOT, -1)

    @JvmStatic
    fun setLastAdbPortBoot(bootCount: Int) {
        getPreferences().edit { putInt(Keys.KEY_LAST_ADB_PORT_BOOT, bootCount) }
    }

    /**
     * When enabled, unattended background restarts wait for an unmetered Wi-Fi
     * connection before attempting discovery. User-initiated starts never wait.
     */
    @JvmStatic
    fun getWaitForWifi(): Boolean =
        getPreferences().getBoolean(Keys.KEY_WAIT_FOR_WIFI, true)

    @JvmStatic
    fun setWaitForWifi(enable: Boolean) {
        getPreferences().edit { putBoolean(Keys.KEY_WAIT_FOR_WIFI, enable) }
    }

    /**
     * Whether a Root start with no root shell may fall back to wireless or USB debugging.
     *
     * Off by default: choosing Root then means root or a clear failure, rather than a start over
     * ADB that switches the debugging settings on. The setting stays Root either way, so root
     * coming back needs no re-pick.
     */
    @JvmStatic
    fun getAdbFallback(): Boolean =
        getPreferences().getBoolean(Keys.KEY_ADB_FALLBACK, false)

    @JvmStatic
    fun setAdbFallback(enable: Boolean) {
        getPreferences().edit { putBoolean(Keys.KEY_ADB_FALLBACK, enable) }
    }

    /**
     * Keep wireless debugging on without a Wi-Fi network by asking for it over and over,
     * the way the Settings toggle cannot be asked while offline.
     *
     * Off by default, and deliberately so: what makes it work is a platform bug, so it can
     * stop working after a system update, and it asks for a state a managed device would
     * normally refuse to grant. Nothing relies on it, so a start that cannot use it simply
     * behaves as it did before.
     */
    @JvmStatic
    fun startsWithoutWifi(@StartMethod method: Int): Boolean =
        method == StartMethod.WIRELESS_NO_NETWORK ||
            (method == StartMethod.WIRELESS && getForceWirelessDebugging())

    @JvmStatic
    fun getForceWirelessDebugging(): Boolean =
        getPreferences().getBoolean(Keys.KEY_FORCE_WIRELESS_DEBUGGING, false)

    @JvmStatic
    fun setForceWirelessDebugging(enable: Boolean) {
        getPreferences().edit { putBoolean(Keys.KEY_FORCE_WIRELESS_DEBUGGING, enable) }
    }

    /**
     * How many attempts the current no-network start has made, carried across workers.
     *
     * WorkManager's own retry count is not always visible to the new worker, so the attempt number
     * is kept here as well. A new start resets it; a retry reads the value the previous attempt
     * saved.
     */
    @JvmStatic
    fun getForcedStartAttempts(): Int =
        getPreferences().getInt(Keys.KEY_FORCED_START_ATTEMPTS, 0)

    @JvmStatic
    fun setForcedStartAttempts(attempts: Int) {
        getPreferences().edit { putInt(Keys.KEY_FORCED_START_ATTEMPTS, attempts) }
    }

    /** Historical hint only. Old persist_adb_port flags never authorize a write. */
    @JvmStatic
    fun getLastVerifiedAdbPort(): Int =
        getPreferences().getInt(Keys.KEY_LAST_VERIFIED_ADB_PORT, -1)

    @JvmStatic
    fun setLastVerifiedAdbPort(port: Int) {
        getPreferences().edit { putInt(Keys.KEY_LAST_VERIFIED_ADB_PORT, port) }
    }

    /**
     * The build fingerprint on which a local-only hotspot was seen to take the Wi-Fi client down,
     * or null. A platform can say its radio does both and still not do it; what was seen wins.
     */
    @JvmStatic
    fun getHotspotDisplacesWifiBuild(): String? =
        getPreferences().getString(Keys.KEY_HOTSPOT_DISPLACES_WIFI_BUILD, null)

    @JvmStatic
    fun setHotspotDisplacesWifiBuild(fingerprint: String?) {
        getPreferences().edit { putString(Keys.KEY_HOTSPOT_DISPLACES_WIFI_BUILD, fingerprint) }
    }

    @JvmStatic
    fun getSystemStartMethod(): String =
        getPreferences().getString(Keys.KEY_SYSTEM_START_METHOD, SYSTEM_START_CUSTOM) ?: SYSTEM_START_CUSTOM

    @JvmStatic
    fun setSystemStartMethod(method: String?) {
        getPreferences().edit { putString(Keys.KEY_SYSTEM_START_METHOD, method) }
    }

    @JvmStatic
    fun setWatchdog(context: Context, enable: Boolean) {
        if (enable) {
            WatchdogService.start(context)
        } else {
            WatchdogService.stop(context)
        }
        getPreferences().edit { putBoolean(Keys.KEY_WATCHDOG, enable) }
        // After the preference, not before: the alarm's own schedule() reads that preference to
        // decide whether it should exist at all. Cancelling on the way off is the half that
        // matters - a backstop left armed would start the watchdog again after the user had
        // switched it off, which is the one thing it must never do.
        if (enable) {
            WatchdogAlarmReceiver.schedule(context)
        } else {
            WatchdogAlarmReceiver.cancel(context)
        }
    }

    @JvmStatic
    fun getTcpMode(): Boolean =
        getPreferences().getBoolean(Keys.KEY_TCP_MODE, true)

    @JvmStatic
    fun setTcpMode(enable: Boolean) {
        getPreferences().edit { putBoolean(Keys.KEY_TCP_MODE, enable) }
    }

    @JvmStatic
    fun getTcpPort(): Int =
        getPreferences().getString(Keys.KEY_TCP_PORT, "5555")?.toIntOrNull() ?: 5555

    @JvmStatic
    fun setTcpPort(port: Int?) {
        getPreferences().edit {
            if (port != null) {
                putString(Keys.KEY_TCP_PORT, port.toString())
            } else {
                remove(Keys.KEY_TCP_PORT)
            }
        }
    }

    @JvmStatic
    fun getLegacyPairing(): Boolean =
        getPreferences().getBoolean(Keys.KEY_LEGACY_PAIRING, false)

    @AppCompatDelegate.NightMode
    @JvmStatic
    fun getNightMode(): Int {
        val defValue = if (EnvironmentUtils.isWatch()) {
            AppCompatDelegate.MODE_NIGHT_YES
        } else {
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        return getPreferences().getInt(Keys.KEY_NIGHT_MODE, defValue)
    }

    /**
     * Whether the floating navigation bar stays visible while a page scrolls.
     *
     * Keep the full-size bar visible unless the user requests a compact bar while scrolling.
     */
    @JvmStatic
    fun getAlwaysShowNavigationBar(): Boolean =
        getPreferences().getBoolean(Keys.KEY_ALWAYS_SHOW_NAVIGATION_BAR, true)

    @JvmStatic
    fun setAlwaysShowNavigationBar(enable: Boolean) {
        getPreferences().edit { putBoolean(Keys.KEY_ALWAYS_SHOW_NAVIGATION_BAR, enable) }
    }

    /**
     * Whether long lists show the floating button that returns them to the top.
     *
     * On by default, so existing installs keep the button after updating.
     */
    @JvmStatic
    fun getShowScrollToTop(): Boolean =
        getPreferences().getBoolean(Keys.KEY_SHOW_SCROLL_TO_TOP, true)

    @JvmStatic
    fun setShowScrollToTop(enable: Boolean) {
        getPreferences().edit { putBoolean(Keys.KEY_SHOW_SCROLL_TO_TOP, enable) }
    }

    /**
     * Whether quick tiles refuse changes while the keyguard is up.
     *
     * Off by default, so an existing phone behaves the same after updating. The tiles still
     * read and show their state while locked; only the change is held back until the phone is
     * unlocked.
     */
    @JvmStatic
    fun getSecureQuickTiles(): Boolean =
        getPreferences().getBoolean(Keys.KEY_SECURE_QUICK_TILES, false)

    @JvmStatic
    fun setSecureQuickTiles(enable: Boolean) {
        getPreferences().edit { putBoolean(Keys.KEY_SECURE_QUICK_TILES, enable) }
    }

    /**
     * Whether creating a grant has to be confirmed with the device's authentication.
     *
     * Off by default, so an existing phone behaves the same after updating. Revoking never asks.
     */
    @JvmStatic
    fun getRequireGrantAuthentication(): Boolean =
        getPreferences().getBoolean(Keys.KEY_REQUIRE_GRANT_AUTHENTICATION, false)

    @JvmStatic
    fun setRequireGrantAuthentication(enable: Boolean) {
        getPreferences().edit { putBoolean(Keys.KEY_REQUIRE_GRANT_AUTHENTICATION, enable) }
    }

    @JvmStatic
    fun getUseDefaultPackageHandler(): Boolean =
        getPreferences().getBoolean(Keys.KEY_USE_DEFAULT_PACKAGE_HANDLER, false)

    @JvmStatic
    fun setUseDefaultPackageHandler(enable: Boolean) {
        getPreferences().edit { putBoolean(Keys.KEY_USE_DEFAULT_PACKAGE_HANDLER, enable) }
    }

    @JvmStatic
    fun getUseDefaultHandlerForSplits(): Boolean =
        getPreferences().getBoolean(Keys.KEY_USE_DEFAULT_HANDLER_FOR_SPLITS, false)

    @JvmStatic
    fun setUseDefaultHandlerForSplits(enable: Boolean) {
        getPreferences().edit { putBoolean(Keys.KEY_USE_DEFAULT_HANDLER_FOR_SPLITS, enable) }
    }

    /**
     * The language the user chose, as a BCP 47 tag, or [AppLocale.SYSTEM] to follow the device.
     *
     * What is stored is the tag and not a `Locale`, because the tag is what the framework per-app
     * locale takes on Android 13+, and because a tag is still meaningful for a language this build
     * has no resources for.
     */
    @JvmStatic
    fun getLanguageTag(): String {
        val tag = getPreferences().getString(Keys.KEY_LANGUAGE, null)
        return if (tag.isNullOrEmpty()) AppLocale.SYSTEM else tag
    }

    @JvmStatic
    fun setLanguageTag(tag: String?) {
        getPreferences().edit { putString(Keys.KEY_LANGUAGE, tag) }
    }

    @JvmStatic
    fun getLocale(): Locale {
        val tag = getLanguageTag()
        return if (tag == AppLocale.SYSTEM) Locale.getDefault() else Locale.forLanguageTag(tag)
    }

    @JvmStatic
    fun getUpdateMode(): Int =
        getPreferences().getInt(Keys.KEY_UPDATE_MODE, UpdateMode.STABLE)

    /** The stored network mode tile cycle, as comma-separated mode names. */
    @JvmStatic
    fun getNetworkModeCycle(): String =
        getPreferences().getString(Keys.KEY_NETWORK_MODE_CYCLE, "PREFERRED_5G,PREFERRED_4G")
            ?: "PREFERRED_5G,PREFERRED_4G"

    @JvmStatic
    fun setNetworkModeCycle(value: String?) {
        getPreferences().edit { putString(Keys.KEY_NETWORK_MODE_CYCLE, value) }
    }

    /** The stored network mode target SIM value. */
    @JvmStatic
    fun getNetworkModeTargetSim(): Int =
        getPreferences().getInt(Keys.KEY_NETWORK_MODE_TARGET_SIM, 0)

    @JvmStatic
    fun setNetworkModeTargetSim(value: Int) {
        getPreferences().edit { putInt(Keys.KEY_NETWORK_MODE_TARGET_SIM, value) }
    }
}
