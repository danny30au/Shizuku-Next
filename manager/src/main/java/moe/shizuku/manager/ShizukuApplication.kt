package moe.shizuku.manager

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import com.topjohnwu.superuser.Shell
import moe.shizuku.manager.files.PrivilegedFiles
import moe.shizuku.manager.ktx.logd
import moe.shizuku.manager.ktx.isUserUnlockedCompat
import moe.shizuku.manager.manage.Activities
import moe.shizuku.manager.manage.InstalledPackages
import moe.shizuku.manager.manage.LabSwitch
import moe.shizuku.manager.manage.Logcat
import moe.shizuku.manager.manage.PackageTools
import moe.shizuku.manager.manage.PrivateDns
import moe.shizuku.manager.manage.SmartForegroundFirewall
import moe.shizuku.manager.manage.SwitchIcon
import moe.shizuku.manager.module.ModuleCatalog
import moe.shizuku.manager.receiver.UserUnlockedStarter
import moe.shizuku.manager.receiver.WatchdogAlarmReceiver
import moe.shizuku.manager.service.HidingWatchService
import moe.shizuku.manager.service.NetworkModeTileIcon
import moe.shizuku.manager.service.RingerLockService
import moe.shizuku.manager.service.WatchdogService
import moe.shizuku.manager.ui.component.ContributorAvatars
import moe.shizuku.manager.ui.component.clearAppIconCache
import moe.shizuku.manager.ui.screen.clearCatalogAvatarCache
import moe.shizuku.manager.ui.screen.clearModuleBannerCache
import moe.shizuku.manager.ui.screen.clearRepoBannerCache
import moe.shizuku.manager.utils.AppLocale
import moe.shizuku.manager.utils.BootTimeline
import moe.shizuku.manager.utils.Diag
import moe.shizuku.manager.utils.MemoryTrimPolicy
import moe.shizuku.manager.utils.SharedHttpClient
import moe.shizuku.manager.utils.ShizukuStateMachine
import moe.shizuku.manager.utils.ShizukuSystemApis
import moe.shizuku.manager.utils.UpdateHelper
import moe.shizuku.manager.worker.UpdateCheckWorker
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.shizuku.Shizuku
import kotlin.concurrent.thread

class ShizukuApplication : Application() {

    companion object {

        @Volatile
        var hiddenApiBypassError: Throwable? = null
            private set

        init {
            logd("ShizukuApplication", "init")

            Shell.setDefaultBuilder(Shell.Builder.create().setFlags(Shell.FLAG_REDIRECT_STDERR))
            if (Build.VERSION.SDK_INT >= 28) {
                hiddenApiBypassError = runCatching {
                    HiddenApiBypass.setHiddenApiExemptions("")
                }.exceptionOrNull()
                hiddenApiBypassError?.let {
                    Log.w(
                        "ShizukuApplication",
                        "HiddenApiBypass initialization failed on API ${Build.VERSION.SDK_INT}",
                        it
                    )
                }
            }
            // libadb.so (which statically links BoringSSL for SPAKE2+ pairing) is loaded lazily by
            // AdbPairingClient so headless service wakes and root-only devices do not map it.
        }

        fun isHiddenApiBypassActive(): Boolean =
            Build.VERSION.SDK_INT < 28 || hiddenApiBypassError == null

        lateinit var application: ShizukuApplication
            private set

        lateinit var appContext: Context
            private set

    }

    private var startedActivities = 0

    private val uiVisibilityCallbacks = object : ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

        override fun onActivityStarted(activity: Activity) {
            startedActivities += 1
        }

        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit

        override fun onActivityStopped(activity: Activity) {
            startedActivities = (startedActivities - 1).coerceAtLeast(0)
            if (MemoryTrimPolicy.shouldEvictUiCachesWhenBackgrounded(
                    startedActivities = startedActivities,
                    changingConfigurations = activity.isChangingConfigurations
                )
            ) {
                evictUiBitmapCaches()
            }
        }

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    private fun init(context: Context) {
        ShizukuSettings.initialize(context)
        // The first line of the boot timeline: what woke this process, and whether the user had
        // unlocked by then. A start cannot begin before this line, so how late it is is how late
        // everything after it is.
        Diag.info(
            "ShizukuApplication",
            "Process started, ${BootTimeline.sinceBoot()}, user unlocked: ${context.isUserUnlockedCompat()}"
        )
        hiddenApiBypassError?.let {
            Diag.warn(
                "ShizukuApplication",
                "HiddenApiBypass unavailable on API ${Build.VERSION.SDK_INT}; continuing without hidden-API exemptions",
                it
            )
        }
        // A reboot starts the server's run over: with start on boot off it is down on purpose,
        // and the watchdog must not read that as a crash. The app is started at boot by
        // WorkManager even when the boot receiver is disabled, so this is where it is noticed.
        ShizukuSettings.noteBootIfNeeded(context)
        // The chosen language, which lives in two places depending on the release: the framework
        // per-app locale from Android 13, and LocaleDelegate - what the activities wrap their
        // context with - below it. AppLocale knows which is which.
        AppLocale.initialize(this)
        AppCompatDelegate.setDefaultNightMode(ShizukuSettings.getNightMode())

        // Not before the first unlock: the watchdog is not direct-boot aware, so a process that woke
        // earlier cannot see the service (the platform answers "not found" and the call used to be
        // counted as a start). UserUnlockedStarter starts it at the unlock instead.
        if (ShizukuSettings.getWatchdog() && context.isUserUnlockedCompat()) WatchdogService.start(context)
        // A process that woke before the first unlock has no WorkManager to start with, so the
        // boot start is made at the unlock and not left for BOOT_COMPLETED to find.
        UserUnlockedStarter.registerIfLocked(context)
        // Re-armed on every startup as well as at boot, because an update replaces the app and
        // takes its alarms with it: without this a phone that updates while the watchdog is on
        // would lose the backstop until its next reboot, which is exactly the kind of window the
        // backstop exists to close. Safe to call when the watchdog is off - it checks.
        WatchdogAlarmReceiver.schedule(context)

        // The background update check looks for a release and offers it in a notification.
        // WorkManager needs the unlock, so a process that woke earlier leaves it to the next
        // ordinary start; the periodic request itself survives if it was scheduled already.
        if (context.isUserUnlockedCompat()) UpdateCheckWorker.schedule(context)

        // Hiding and force dark are both rules about the app in front, and the same watch holds
        // both. A process that died while either was armed starts it again rather than leaving the
        // device with nothing holding what it set: a setting left hidden, or the force-dark
        // switches left on for a phone that is not showing the app they were meant for. Off the
        // main thread, because it asks the shell, and the platform may refuse a foreground service
        // started from the background - which is what the start it does is for. A process woken
        // before the first unlock cannot start it yet; UserUnlockedStarter does it at the unlock.
        HidingWatchService.startIfArmed(context, "process start")
        // The sound lock has no keyguard change to listen to either, so the same process start,
        // unlock and boot paths that bring the hiding watch back bring it back too.
        RingerLockService.startIfEnabled(context, "process start")

        // This widget reads Binder availability even when the manager UI was never opened.
        val refreshAutostartWidget = {
            runCatching { LabSwitch.notifyChanged(context, LabSwitch.AUTOSTART) }
                .onFailure { Diag.warn("ShizukuApplication", "Could not refresh the autostart widget", it) }
        }
        Shizuku.addBinderDeadListener { refreshAutostartWidget() }
        Shizuku.addBinderReceivedListener { refreshAutostartWidget() }

        ShizukuStateMachine.addListener { state ->
            InstalledPackages.invalidateCache()
            if (state != ShizukuStateMachine.State.RUNNING) {
                ShizukuSystemApis.invalidateUsersCache()
            }
        }
        val packageReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                InstalledPackages.invalidateCache()
            }
        }
        val packageFilter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        runCatching {
            ContextCompat.registerReceiver(
                context,
                packageReceiver,
                packageFilter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }

        // Consolidate non-blocking cold-start housekeeping onto a single background worker:
        // external storage FUSE mkdirs, PackageManager boot-receiver sync, initial widget refresh,
        // and restoring any pending assistant swap left behind by an abrupt process kill.
        thread(name = "shizuku-app-init") {
            // The starter writes its own log into this app's external directories when a device
            // exploit runs it, and they are only created on first use: create both now, so the
            // paths exist before anything tries to write to them. The media directory matters
            // most, since that is the one another app's process is allowed to write.
            runCatching { getExternalFilesDir(null)?.mkdirs() }
            runCatching { getExternalMediaDirs()?.firstOrNull()?.mkdirs() }
            // The preference is the source of truth, so re-apply it to the boot receiver here:
            // installs from before this read the component back and can be stuck disabled with
            // start on boot switched on.
            runCatching { ShizukuSettings.updateBootReceiver(context) }
            refreshAutostartWidget()
            Activities.restorePending()
        }
    }

    /**
     * Writes an uncaught exception into the app's own log before the process dies.
     *
     * A crash otherwise reaches only logcat, which a TV without a computer attached cannot read -
     * and a crash in this process is also what makes Android switch the pairing accessibility
     * service back off the moment it is turned on, with nothing on screen to say why. The first
     * frames go into the line, because the class and message alone rarely say where it was.
     * The platform's own handler still runs afterwards, so the crash is reported as before.
     */
    private fun recordCrashes() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val frames = generateSequence(error) { it.cause }
                    .take(3)
                    .joinToString(" | caused by ") { cause ->
                        "${cause.javaClass.name}: ${cause.message} at " +
                            cause.stackTrace.take(6).joinToString(" < ")
                    }
                Diag.error("Crash", "Uncaught on ${thread.name}: $frames")
            }
            previous?.uncaughtException(thread, error)
        }
    }

    override fun onCreate() {
        super.onCreate()
        application = this
        appContext = applicationContext
        recordCrashes()
        registerActivityLifecycleCallbacks(uiVisibilityCallbacks)
        init(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (MemoryTrimPolicy.shouldEvictUiCachesOnTrim(level, Build.VERSION.SDK_INT)) {
            evictUiBitmapCaches()
        }
    }

    @Suppress("DEPRECATION")
    override fun onLowMemory() {
        super.onLowMemory()
        evictUiBitmapCaches()
    }

    private fun evictUiBitmapCaches() {
        clearAppIconCache()
        ContributorAvatars.clearCache()
        clearModuleBannerCache()
        clearRepoBannerCache()
        clearCatalogAvatarCache()
        ModuleCatalog.clearReleaseCache()
        UpdateHelper.clearCache()
        PrivateDns.clearCache()
        SwitchIcon.clearCache()
        NetworkModeTileIcon.clearCache()
        Logcat.clearIdleBuffer()
        InstalledPackages.invalidateCache()
        PackageTools.clearPermissionMetaCache()
        SmartForegroundFirewall.clearTransientCaches()
        ShizukuSystemApis.invalidateUsersCache()
        SharedHttpClient.evictIdleConnections()
        if (PrivilegedFiles.isBound()) {
            thread(name = "privileged-files-close") { PrivilegedFiles.closeIfIdle() }
        }
    }

}
