package moe.shizuku.manager.plus

import android.os.Parcel
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.utils.Logger.LOGGER
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuApiConstants
import rikka.shizuku.ShizukuPlusConstants

enum class PlusServiceCategory(val title: String) {
    SYSTEM_AND_DISPLAY("System & Display"),
    PACKAGES_AND_STORAGE("Packages & Storage"),
    DATA_AND_BRIDGES("Data & Bridges"),
}

data class PlusServiceItem(
    val key: String,
    val title: String,
    val summary: String,
    val category: PlusServiceCategory,
)

/**
 * Manager-side persistence and live IPC controller for Shizuku+ API feature flags and logs.
 *
 * Preferences are stored in [ShizukuSettings.getPreferences] and pushed to the running server
 * immediately on toggle and automatically whenever [moe.shizuku.manager.utils.ShizukuStateMachine]
 * transitions to RUNNING.
 */
object ShizukuPlusControl {

    private const val PREF_MASTER_ENABLED = "shizuku_plus_enabled"
    private const val PREF_FEATURE_PREFIX = "shizuku_plus_feature_"

    val services: List<PlusServiceItem> = listOf(
        // System & Display
        PlusServiceItem(
            key = ShizukuPlusConstants.FEATURE_ACTIVITY_MANAGER,
            title = "Activity Manager+",
            summary = "Force-stop apps, inspect processes, and manage memory limits",
            category = PlusServiceCategory.SYSTEM_AND_DISPLAY,
        ),
        PlusServiceItem(
            key = ShizukuPlusConstants.FEATURE_DEVICE_CONTROL,
            title = "Device Control+",
            summary = "Power actions, input injection, sensors, and system settings",
            category = PlusServiceCategory.SYSTEM_AND_DISPLAY,
        ),
        PlusServiceItem(
            key = ShizukuPlusConstants.FEATURE_DISPLAY_TUNER,
            title = "Display Tuner+",
            summary = "Resolution, density, refresh rate, and color overrides",
            category = PlusServiceCategory.SYSTEM_AND_DISPLAY,
        ),
        PlusServiceItem(
            key = ShizukuPlusConstants.FEATURE_WINDOW_MANAGER,
            title = "Window Manager+",
            summary = "Window metrics, rotation, screenshots, and display insets",
            category = PlusServiceCategory.SYSTEM_AND_DISPLAY,
        ),
        PlusServiceItem(
            key = ShizukuPlusConstants.FEATURE_STATUS_BAR_GOVERNOR,
            title = "Status Bar Governor+",
            summary = "Status bar icons, quick settings tiles, and panel controls",
            category = PlusServiceCategory.SYSTEM_AND_DISPLAY,
        ),
        PlusServiceItem(
            key = ShizukuPlusConstants.FEATURE_TASK_MANAGER,
            title = "Task Manager+",
            summary = "Recent tasks list, thumbnails, and task removal",
            category = PlusServiceCategory.SYSTEM_AND_DISPLAY,
        ),
        PlusServiceItem(
            key = ShizukuPlusConstants.FEATURE_NETWORK_GOVERNOR,
            title = "Network Governor+",
            summary = "Per-app firewall rules and network restriction toggles",
            category = PlusServiceCategory.SYSTEM_AND_DISPLAY,
        ),
        PlusServiceItem(
            key = ShizukuPlusConstants.FEATURE_OVERLAY_MANAGER,
            title = "Overlay Manager+",
            summary = "List, enable, disable, and reorder RRO theme overlays",
            category = PlusServiceCategory.SYSTEM_AND_DISPLAY,
        ),

        // Packages & Storage
        PlusServiceItem(
            key = ShizukuPlusConstants.FEATURE_PACKAGE_GOVERNOR,
            title = "Package Governor+",
            summary = "Freeze, hide, suspend packages, and manage runtime permissions",
            category = PlusServiceCategory.PACKAGES_AND_STORAGE,
        ),
        PlusServiceItem(
            key = ShizukuPlusConstants.FEATURE_APP_INSPECTOR,
            title = "App Inspector",
            summary = "Inspect exported providers, open files, and package internals",
            category = PlusServiceCategory.PACKAGES_AND_STORAGE,
        ),
        PlusServiceItem(
            key = ShizukuPlusConstants.FEATURE_STORAGE_PROXY,
            title = "Storage Proxy",
            summary = "Privileged file read, write, list, and copy across app storage",
            category = PlusServiceCategory.PACKAGES_AND_STORAGE,
        ),
        PlusServiceItem(
            key = ShizukuPlusConstants.FEATURE_BACKUP_RESTORE,
            title = "Backup & Restore+",
            summary = "Stream APKs, OBBs, settings dumps, and bmgr backup actions",
            category = PlusServiceCategory.PACKAGES_AND_STORAGE,
        ),
        PlusServiceItem(
            key = ShizukuPlusConstants.FEATURE_APK_PATCHER,
            title = "APK Patcher",
            summary = "Inspect split APKs and staged package patch installs",
            category = PlusServiceCategory.PACKAGES_AND_STORAGE,
        ),

        // Data & Bridges
        PlusServiceItem(
            key = ShizukuPlusConstants.FEATURE_PRIVILEGED_DATA_SOURCE,
            title = "Privileged Data Source",
            summary = "AppOps modes, clipboard, Wi-Fi list, and notification dumps",
            category = PlusServiceCategory.DATA_AND_BRIDGES,
        ),
        PlusServiceItem(
            key = ShizukuPlusConstants.FEATURE_AI_CORE,
            title = "AI Core+",
            summary = "Screen context, touch/swipe automation, and automation bridge",
            category = PlusServiceCategory.DATA_AND_BRIDGES,
        ),
        PlusServiceItem(
            key = ShizukuPlusConstants.FEATURE_CONTINUITY_BRIDGE,
            title = "Continuity Bridge",
            summary = "Cross-device handoff and session continuity hooks",
            category = PlusServiceCategory.DATA_AND_BRIDGES,
        ),
        PlusServiceItem(
            key = ShizukuPlusConstants.FEATURE_VIRTUAL_MACHINE_MANAGER,
            title = "Virtual Machine Manager",
            summary = "Inspect and manage Android virtualization framework VMs",
            category = PlusServiceCategory.DATA_AND_BRIDGES,
        ),
    )

    fun isMasterEnabled(): Boolean {
        val prefs = ShizukuSettings.getPreferences() ?: return true
        return prefs.getBoolean(PREF_MASTER_ENABLED, true)
    }

    fun isFeatureEnabled(key: String): Boolean {
        val prefs = ShizukuSettings.getPreferences() ?: return true
        return prefs.getBoolean(PREF_FEATURE_PREFIX + key, true)
    }

    fun enabledServiceCount(): Int {
        return services.count { isFeatureEnabled(it.key) }
    }

    fun snapshotFeatureStates(): Map<String, Boolean> {
        return services.associate { it.key to isFeatureEnabled(it.key) }
    }

    fun setMasterEnabled(enabled: Boolean): Boolean {
        ShizukuSettings.getPreferences()?.edit()
            ?.putBoolean(PREF_MASTER_ENABLED, enabled)
            ?.apply()
        return pushFeatureToServer(ShizukuPlusConstants.FEATURE_CUSTOM_API_ENABLED, enabled)
    }

    fun setFeatureEnabled(key: String, enabled: Boolean): Boolean {
        ShizukuSettings.getPreferences()?.edit()
            ?.putBoolean(PREF_FEATURE_PREFIX + key, enabled)
            ?.apply()
        return pushFeatureToServer(key, enabled)
    }

    fun setAllFeaturesEnabled(enabled: Boolean): Boolean {
        val editor = ShizukuSettings.getPreferences()?.edit()
        for (service in services) {
            editor?.putBoolean(PREF_FEATURE_PREFIX + service.key, enabled)
        }
        editor?.apply()
        var allPushed = true
        for (service in services) {
            if (!pushFeatureToServer(service.key, enabled)) {
                allPushed = false
            }
        }
        return allPushed
    }

    /**
     * Pushes all persisted Shizuku+ toggles to the running server so state survives restarts.
     */
    fun syncToServer() {
        if (!Shizuku.pingBinder()) return
        pushFeatureToServer(ShizukuPlusConstants.FEATURE_CUSTOM_API_ENABLED, isMasterEnabled())
        for (service in services) {
            pushFeatureToServer(service.key, isFeatureEnabled(service.key))
        }
    }

    /**
     * Queries the live server for whether Shizuku+ API is active, or null if the server is offline.
     */
    fun queryServerPlusEnabled(): Boolean? {
        val binder = Shizuku.getBinder() ?: return null
        if (!binder.pingBinder()) return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(ShizukuApiConstants.BINDER_DESCRIPTOR)
            binder.transact(ShizukuPlusConstants.BINDER_TRANSACTION_isCustomApiEnabled, data, reply, 0)
            reply.readException()
            reply.readInt() != 0
        } catch (t: Throwable) {
            LOGGER.w(t, "queryServerPlusEnabled")
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /**
     * Reads recent Shizuku+ activity entries from the running server (newest first).
     */
    fun fetchRecentLogs(): List<String> {
        val binder = Shizuku.getBinder() ?: return emptyList()
        if (!binder.pingBinder()) return emptyList()
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(ShizukuApiConstants.BINDER_DESCRIPTOR)
            binder.transact(ShizukuPlusConstants.TRANSACTION_getRecentLogs, data, reply, 0)
            reply.readException()
            (reply.createStringArrayList() ?: emptyList()).asReversed()
        } catch (t: Throwable) {
            LOGGER.w(t, "fetchRecentLogs")
            emptyList()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun pushFeatureToServer(key: String, enabled: Boolean): Boolean {
        val binder = Shizuku.getBinder() ?: return false
        if (!binder.pingBinder()) return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(ShizukuApiConstants.BINDER_DESCRIPTOR)
            data.writeString(key)
            data.writeInt(if (enabled) 1 else 0)
            binder.transact(ShizukuPlusConstants.TRANSACTION_updatePlusFeatureEnabled, data, reply, 0)
            reply.readException()
            true
        } catch (t: Throwable) {
            LOGGER.w(t, "pushFeatureToServer($key=$enabled)")
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }
}
