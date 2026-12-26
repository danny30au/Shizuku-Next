package moe.shizuku.manager.service

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import moe.shizuku.manager.AppConstants
import moe.shizuku.manager.MainActivity
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ktx.isUserUnlockedCompat
import moe.shizuku.manager.manage.RingerLock
import moe.shizuku.manager.utils.Diag
import moe.shizuku.manager.utils.createChannelCompat

/**
 * Holds the ringer mode while the keyguard is up.
 *
 * A foreground service, because the watch has to outlive the screen going off and react
 * immediately whenever the ringer mode changes while locked. The notification is the price of
 * that, and the way to the switch that stops it.
 *
 * Event-driven via [AudioManager.RINGER_MODE_CHANGED_ACTION] and screen/keyguard broadcasts:
 * while unlocked or locked with the screen off and the mode already matching, the loop parks on
 * a conflated channel with zero periodic wakeups.
 *
 * The mode to hold is the last one seen before the keyguard came up. It is written down, so a
 * process the platform kills while locked comes back holding the same one rather than whatever
 * was set in the meantime.
 */
class RingerLockService : Service() {

    companion object {
        private const val TAG = AppConstants.TAG
        private const val CHANNEL_ID = "ringer_lock"
        private const val NOTIFICATION_ID = 1457

        /** Backoff after an unexpected error before checking state again. */
        private const val ERROR_BACKOFF_MS = 1_500L

        private val running = AtomicBoolean(false)

        fun isRunning(): Boolean = running.get()

        /** Starts the watch when the feature is on, or stops it and clears the held mode. */
        fun refresh(context: Context) {
            val intent = Intent(context, RingerLockService::class.java)
            if (!RingerLock.hasWorkToDo()) {
                ShizukuSettings.setRingerLockMode(RingerLock.NO_MODE)
                runCatching { context.stopService(intent) }
                return
            }
            if (!context.isUserUnlockedCompat()) return

            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { Diag.warn(TAG, "could not start the sound lock", it) }
        }

        /**
         * Starts the watch after a boot or an unlock, when it was armed before either.
         *
         * Not before the first unlock: the service is not direct-boot aware, and its watch has
         * nothing to do until the keyguard can be read.
         */
        fun startIfEnabled(context: Context, reason: String) {
            if (!RingerLock.hasWorkToDo() || !context.isUserUnlockedCompat()) return
            Diag.info(TAG, "starting the sound lock: $reason")
            refresh(context)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val powerManager by lazy { getSystemService(PowerManager::class.java) }
    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private val keyguardManager by lazy { getSystemService(KeyguardManager::class.java) }
    private val notificationManager by lazy { getSystemService(NotificationManager::class.java) }
    private val openIntent by lazy {
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
    private var watching: Job? = null

    /** The mode the notification currently describes, so it is not posted on every pass. */
    @Volatile
    private var shownMode = RingerLock.NO_MODE

    private val eventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            wake.trySend(Unit)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running.set(true)
        channel()

        // Posted before the first pass: a foreground service without its notification is one the
        // platform is free to kill.
        val notification = notification(RingerLock.NO_MODE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        ContextCompat.registerReceiver(
            this,
            eventReceiver,
            IntentFilter().apply {
                addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        watching = scope.launch { watch() }
    }

    /**
     * Sticky, because a process the platform reclaims must come back to a lock that is still up.
     * The mode to hold is in preferences, so the restarted watch enforces the same one.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        wake.trySend(Unit)
        return START_STICKY
    }

    override fun onDestroy() {
        running.set(false)
        runCatching { unregisterReceiver(eventReceiver) }
        scope.cancel()
        wake.close()
        super.onDestroy()
    }

    private suspend fun watch() {
        var held = ShizukuSettings.getRingerLockMode()
        var lastUnlocked = currentRingerMode()

        while (scope.isActive) {
            try {
                if (!RingerLock.hasWorkToDo()) {
                    ShizukuSettings.setRingerLockMode(RingerLock.NO_MODE)
                    stopSelf()
                    return
                }

                val locked = keyguardManager?.isKeyguardLocked == true
                val current = currentRingerMode()
                val interactive = isInteractive()

                if (!locked) {
                    lastUnlocked = current
                    if (held != RingerLock.NO_MODE) {
                        ShizukuSettings.setRingerLockMode(RingerLock.NO_MODE)
                        held = RingerLock.NO_MODE
                    }
                    notify(RingerLock.NO_MODE)
                    awaitNextPass(
                        BackgroundPollPolicy.ringerLockWaitMs(
                            locked = false,
                            interactive = interactive,
                            restoreFailed = false
                        )
                    )
                    continue
                }

                if (held == RingerLock.NO_MODE) {
                    // The mode saved at the lock, or the last one seen before it if the watch was
                    // started while the keyguard was already up.
                    held = ShizukuSettings.getRingerLockMode()
                        .takeIf { it != RingerLock.NO_MODE }
                        ?: lastUnlocked
                    ShizukuSettings.setRingerLockMode(held)
                }

                var restoreFailed = false
                if (current != RingerLock.NO_MODE && current != held) {
                    Diag.info(
                        TAG,
                        "ringer mode changed to ${RingerLock.modeName(current)} while locked; " +
                            "putting it back to ${RingerLock.modeName(held)}"
                    )
                    if (!RingerLock.setMode(held)) {
                        restoreFailed = true
                        Diag.warn(TAG, "could not put the ringer mode back; trying again")
                    }
                }

                notify(held)
                awaitNextPass(
                    BackgroundPollPolicy.ringerLockWaitMs(
                        locked = true,
                        interactive = interactive,
                        restoreFailed = restoreFailed
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Diag.warn(TAG, "sound lock pass failed", e)
                delay(ERROR_BACKOFF_MS)
            }
        }
    }

    private fun currentRingerMode(): Int =
        audioManager?.ringerMode ?: RingerLock.NO_MODE

    private fun isInteractive(): Boolean =
        powerManager?.isInteractive != false

    private suspend fun awaitNextPass(waitMs: Long) {
        if (waitMs == BackgroundPollPolicy.WAIT_INDEFINITE) {
            wake.receive()
        } else {
            withTimeoutOrNull(waitMs) { wake.receive() }
        }
    }

    private fun channel() {
        notificationManager?.createChannelCompat(
            CHANNEL_ID,
            getString(R.string.ringer_lock_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
            showBadge = false
        )
    }

    private fun notify(mode: Int) {
        if (mode == shownMode) return
        shownMode = mode
        runCatching {
            notificationManager?.notify(NOTIFICATION_ID, notification(mode))
        }
    }

    private fun notification(mode: Int): Notification {
        val text = if (mode == RingerLock.NO_MODE) {
            getString(R.string.ringer_lock_notification_watching)
        } else {
            getString(R.string.ringer_lock_notification_text, modeLabel(mode))
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentTitle(getString(R.string.ringer_lock_notification_title))
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun modeLabel(mode: Int): String = getString(
        when (mode) {
            android.media.AudioManager.RINGER_MODE_NORMAL -> R.string.ringer_lock_mode_normal
            android.media.AudioManager.RINGER_MODE_VIBRATE -> R.string.ringer_lock_mode_vibrate
            else -> R.string.ringer_lock_mode_silent
        }
    )
}
