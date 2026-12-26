package moe.shizuku.manager.accessibility

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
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
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import moe.shizuku.manager.MainActivity
import moe.shizuku.manager.R
import moe.shizuku.manager.ktx.registerNotExportedReceiver
import moe.shizuku.manager.service.BackgroundPollPolicy
import moe.shizuku.manager.utils.createChannelCompat

/**
 * Keeps pinned accessibility services switched on.
 *
 * Android, and battery savers in particular, can drop a service out of the enabled list without
 * asking. A service that was locked is put back the next time this looks, which is why the
 * notification is ongoing: while it is up, the user can see that something is being held on.
 *
 * Three triggers rather than a poll alone. The content observer catches a change as it happens
 * (even while the screen is off), the screen-on broadcast catches the moment a service is most
 * likely to have been killed in the background, and the interactive minute heartbeat catches
 * changes that produce neither while parking completely when the screen is off. The check itself
 * is one preference read and one secure-settings read, and writes only when something is missing.
 */
class AccessibilityKeepAliveService : Service() {

    companion object {
        private const val TAG = "AccessibilityKeepAlive"
        private const val CHANNEL_ID = "accessibility"
        private const val NOTIFICATION_ID = 1453
        private const val MIN_GAP_MS = 3_000L

        /** Starts the daemon when there is something to keep on, and stops it when there is not. */
        fun refresh(context: Context) {
            val intent = Intent(context, AccessibilityKeepAliveService::class.java)
            if (!AccessibilityKeepAlive.isEnabled(context) ||
                AccessibilityKeepAlive.pinned(context).isEmpty()
            ) {
                runCatching { context.stopService(intent) }
                return
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { Log.w(TAG, "Could not start the accessibility keep-alive", it) }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, AccessibilityKeepAliveService::class.java)) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val heartbeatWake = Channel<Unit>(Channel.CONFLATED)
    private val powerManager by lazy { getSystemService(PowerManager::class.java) }
    private val notificationManager by lazy { getSystemService(NotificationManager::class.java) }
    private var heartbeat: Job? = null
    private val pendingCheck = AtomicReference<Job?>(null)
    private var observer: ContentObserver? = null
    private val lastCheck = AtomicLong(0L)

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON,
                Intent.ACTION_USER_PRESENT -> {
                    heartbeatWake.trySend(Unit)
                    schedule(1_500L)
                }
                Intent.ACTION_SCREEN_OFF -> {
                    heartbeatWake.trySend(Unit)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        channel()
        startAsForeground()

        val contentObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                schedule(500L)
            }
        }
        observer = contentObserver
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
            false,
            contentObserver
        )

        registerNotExportedReceiver(
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
        )

        schedule(0L)
        ensureHeartbeat()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureHeartbeat()
        heartbeatWake.trySend(Unit)
        return START_STICKY
    }

    override fun onDestroy() {
        observer?.let { runCatching { contentResolver.unregisterContentObserver(it) } }
        observer = null
        runCatching { unregisterReceiver(screenReceiver) }
        heartbeat?.cancel()
        scope.cancel()
        heartbeatWake.close()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureHeartbeat() {
        if (heartbeat?.isActive == true) return
        heartbeat = scope.launch {
            while (isActive) {
                val interactive = powerManager?.isInteractive != false
                val waitMs = BackgroundPollPolicy.accessibilityHeartbeatWaitMs(interactive)
                if (waitMs == BackgroundPollPolicy.WAIT_INDEFINITE) {
                    heartbeatWake.receive()
                    continue
                }
                val woken = withTimeoutOrNull(waitMs) { heartbeatWake.receive() } != null
                if (!woken) check()
            }
        }
    }

    private fun schedule(delayMs: Long) {
        val job = scope.launch {
            if (delayMs > 0) delay(delayMs)
            check()
        }
        pendingCheck.getAndSet(job)?.cancel()
    }

    private fun check() {
        // A restore writes the list, which notifies the observer, which would check again. Two
        // seconds apart is enough for that second look to see the list already repaired.
        val now = SystemClock.elapsedRealtime()
        while (true) {
            val prev = lastCheck.get()
            if (prev != 0L && now - prev < MIN_GAP_MS) return
            if (lastCheck.compareAndSet(prev, now)) break
        }

        val pinned = AccessibilityKeepAlive.pinned(this)
        if (!AccessibilityKeepAlive.isEnabled(this) || pinned.isEmpty()) {
            stopSelf()
            return
        }

        val restored = runCatching { AccessibilitySettings.restoreMissing(this, pinned) }
            .onFailure { Log.w(TAG, "Accessibility check failed", it) }
            .getOrDefault(false)
        if (restored) Log.i(TAG, "Restored a pinned accessibility service")
    }

    private fun channel() {
        notificationManager?.createChannelCompat(
            CHANNEL_ID,
            getString(R.string.accessibility_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
            showBadge = false
        )
    }

    private fun startAsForeground() {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentTitle(getString(R.string.accessibility_notification_title))
            .setContentText(getString(R.string.accessibility_notification_text))
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }
}
