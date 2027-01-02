package moe.shizuku.manager.utils

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.util.Log
import androidx.core.net.toUri
import androidx.activity.result.ActivityResultLauncher
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import android.os.PowerManager
import android.provider.Settings
import com.topjohnwu.superuser.Shell
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.R
import moe.shizuku.manager.start.isDeveloperOptionsEnabled
import android.widget.Toast
import rikka.shizuku.Shizuku

private const val TAG = "SettingsHelper"

object SettingsHelper {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun launchOrHighlightWirelessDebugging(context: Context) {
        // Wireless debugging lives under Developer options, which our "ADB without Developer
        // options" setting can hide: launching anyway would open nothing at all, so say
        // what has to change instead.
        if (!context.isDeveloperOptionsEnabled()) {
            Toast.makeText(
                context,
                context.getString(R.string.toast_developer_options_required),
                Toast.LENGTH_LONG
            ).show()
            return
        }

        // Read through the helper: the raw setting is redacted on Android 17.
        if (EnvironmentUtils.isAdbEnabled()) {
            SettingsPage.Developer.WirelessDebugging.launch(context)
        } else SettingsPage.Developer.HighlightWirelessDebugging.launch(context)
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun requestIgnoreBatteryOptimizations(context: Context, launcher: ActivityResultLauncher<Intent>? = null) {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            setData("package:${context.packageName}".toUri())
        }
        if (launcher != null) {
            launcher.launch(intent)
        } else {
            if (context.findActivity() == null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    /**
     * Whitelists this app for battery optimization directly through Shizuku (or
     * root) rather than only opening the system dialog. Falls back to the dialog
     * when neither is available or every command fails.
     */
    fun requestIgnoreBatteryOptimizationsPrivileged(
        context: Context,
        launcher: ActivityResultLauncher<Intent>? = null,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        val appContext = context.applicationContext
        val launchScope = context.findLifecycleOwner()?.lifecycleScope ?: scope
        val contextRef = WeakReference(context)
        val launcherRef = launcher?.let(::WeakReference)
        launchScope.launch {
            val granted = tryGrantBatteryExemption(appContext)
            val host = contextRef.get()
            val hostActivity = host?.findActivity()
            if (hostActivity != null && (hostActivity.isFinishing || hostActivity.isDestroyed)) {
                return@launch
            }
            when {
                granted -> onComplete?.invoke(true)
                // Let the provided launcher deliver the dialog result.
                launcherRef != null -> {
                    val activeLauncher = launcherRef.get() ?: return@launch
                    requestIgnoreBatteryOptimizations(host ?: appContext, activeLauncher)
                }
                else -> {
                    requestIgnoreBatteryOptimizations(host ?: appContext)
                    onComplete?.invoke(false)
                }
            }
        }
    }

    private fun Context.findLifecycleOwner(): LifecycleOwner? {
        var current: Context? = this
        while (current != null) {
            if (current is LifecycleOwner) return current
            current = (current as? ContextWrapper)?.baseContext
        }
        return null
    }

    private fun Context.findActivity(): Activity? {
        var current: Context? = this
        while (current != null) {
            if (current is Activity) return current
            current = (current as? ContextWrapper)?.baseContext
        }
        return null
    }

    internal suspend fun tryGrantBatteryExemption(context: Context): Boolean {
        val appContext = context.applicationContext
        val pkg = appContext.packageName
        val cmds = listOf(
            "cmd deviceidle whitelist +$pkg",
            "dumpsys deviceidle whitelist +$pkg",
            "cmd appops set $pkg RUN_IN_BACKGROUND allow",
            "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow",
            "cmd appops set $pkg REQUEST_IGNORE_BATTERY_OPTIMIZATIONS allow",
            "cmd appops set $pkg AUTO_START allow"
        )

        return withContext(Dispatchers.IO) {
            var success = false

            if (Shizuku.pingBinder()) {
                try {
                    for (cmd in cmds) {
                        ensureActive()
                        runShellCommand(cmd)
                    }
                    success = isIgnoringBatteryOptimizations(appContext)
                } catch (e: Throwable) {
                    ensureActive()
                    Log.w(TAG, "Privileged battery whitelist via Shizuku failed", e)
                }
            }

            if (!success && Shell.isAppGrantedRoot() == true) {
                try {
                    for (cmd in cmds) {
                        ensureActive()
                        Shell.cmd(cmd).exec()
                    }
                    success = isIgnoringBatteryOptimizations(appContext)
                } catch (e: Throwable) {
                    ensureActive()
                    Log.w(TAG, "Privileged battery whitelist via root failed", e)
                }
            }
            success
        }
    }
}
