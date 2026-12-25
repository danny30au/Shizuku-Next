package rikka.shizuku.server.plus

import af.shizuku.server.IAIAutomationBridge
import android.os.Binder
import android.os.Parcel
import android.os.RemoteException
import rikka.shizuku.ShizukuApiConstants
import rikka.shizuku.ShizukuPlusConstants
import rikka.shizuku.server.ServerConstants
import rikka.shizuku.server.util.Android17Compat
import rikka.shizuku.server.util.UserHandleCompat
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Handles all Shizuku+ wire transactions on [moe.shizuku.server.IShizukuService]:
 * - Explicit AIDL transactions 107..130 (Plus sub-service getters and control methods)
 * - Custom transactions 10002..10006 (isCustomApiEnabled, getDhizukuBinder,
 *   getServerPatchVersion, grantRuntimePermission, revokeRuntimePermission)
 */
class ShizukuPlusDispatcher(
    private val auth: AuthGate,
) {

    interface AuthGate {
        fun enforceCallingPermission(func: String)
        fun enforceManagerPermission(func: String)
        fun isManagerCaller(callingUid: Int): Boolean
    }

    private val enforceCallingPermission: (String) -> Unit = { auth.enforceCallingPermission(it) }
    private val enforceManagerPermission: (String) -> Unit = { auth.enforceManagerPermission(it) }
    private val isManagerCaller: (Int) -> Boolean = { auth.isManagerCaller(it) }

    private val plusFeatures = ConcurrentHashMap<String, Boolean>()
    private val plusSettings = ConcurrentHashMap<String, String>()
    private val recentLogs = ArrayDeque<String>()

    private val activityManagerPlus by lazy { ActivityManagerPlusService(enforceCallingPermission) }
    private val deviceControlPlus by lazy { DeviceControlPlusService(enforceCallingPermission) }
    private val displayTunerPlus by lazy { DisplayTunerPlusService(enforceCallingPermission) }
    private val networkGovernorPlus by lazy { NetworkGovernorPlusService(enforceCallingPermission) }
    private val overlayManagerPlus by lazy { OverlayManagerPlusService(enforceCallingPermission) }
    private val packageGovernorPlus by lazy { PackageGovernorPlusService(enforceCallingPermission) }
    private val statusBarGovernorPlus by lazy { StatusBarGovernorPlusService(enforceCallingPermission) }
    private val windowManagerPlus by lazy { WindowManagerPlusService(enforceCallingPermission) }
    private val taskManagerPlus by lazy { TaskManagerPlusService(enforceCallingPermission) }
    private val storageProxy by lazy { StorageProxyService(enforceCallingPermission) }
    private val appInspector by lazy { AppInspectorService(enforceCallingPermission) }
    private val backupRestorePlus by lazy { BackupRestorePlusService(enforceCallingPermission) }
    private val privilegedDataSource by lazy { PrivilegedDataSourceService(enforceCallingPermission) }
    private val aiCorePlus by lazy { AICorePlusService(enforceCallingPermission) }
    private val continuityBridge by lazy { ContinuityBridgeService(enforceCallingPermission) }
    private val virtualMachineManager by lazy { VirtualMachineManagerService(enforceCallingPermission) }
    private val apkPatcher by lazy { ApkPatcherService(enforceCallingPermission) }

    @Volatile
    private var customApiEnabled: Boolean = true

    fun recordLog(entry: String) {
        val stamp = synchronized(LOG_TIME_FORMAT) { LOG_TIME_FORMAT.format(Date()) }
        synchronized(recentLogs) {
            if (recentLogs.size >= MAX_RECENT_LOGS) {
                recentLogs.removeFirst()
            }
            recentLogs.addLast("$stamp $entry")
        }
    }

    private fun isServiceEnabled(featureKey: String): Boolean {
        return customApiEnabled && (plusFeatures[featureKey] ?: true)
    }

    private fun replySubService(reply: Parcel, featureKey: String, binderProvider: () -> android.os.IBinder) {
        val allowed = isServiceEnabled(featureKey)
        val callingUid = Binder.getCallingUid()
        if (!isManagerCaller(callingUid)) {
            recordLog("uid=$callingUid $featureKey -> ${if (allowed) "allowed" else "blocked"}")
        }
        reply.writeNoException()
        reply.writeStrongBinder(if (allowed) binderProvider() else null)
    }

    @Throws(RemoteException::class)
    fun onTransact(code: Int, data: Parcel, reply: Parcel, flags: Int): Boolean {
        when (code) {
            ShizukuPlusConstants.BINDER_TRANSACTION_isCustomApiEnabled -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                reply.writeNoException()
                reply.writeInt(if (customApiEnabled) 1 else 0)
                return true
            }

            ShizukuPlusConstants.BINDER_TRANSACTION_getDhizukuBinder -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getDhizukuBinder")
                reply.writeNoException()
                reply.writeStrongBinder(null)
                return true
            }

            ShizukuPlusConstants.BINDER_TRANSACTION_getServerPatchVersion -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                reply.writeNoException()
                reply.writeInt(ShizukuApiConstants.SERVER_PATCH_VERSION)
                return true
            }

            ShizukuPlusConstants.BINDER_TRANSACTION_grantRuntimePermission -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("grantRuntimePermission")
                val pkg = data.readString()
                val perm = data.readString()
                val userId = data.readInt()
                val ok = PlusShellUtil.isValidPackageName(pkg) &&
                    PlusShellUtil.isValidPermissionName(perm) &&
                    !ServerConstants.isApiPermission(perm) &&
                    Android17Compat.grantRuntimePermission(pkg!!, perm!!, userId)
                reply.writeNoException()
                reply.writeInt(if (ok) 1 else 0)
                return true
            }

            ShizukuPlusConstants.BINDER_TRANSACTION_revokeRuntimePermission -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("revokeRuntimePermission")
                val pkg = data.readString()
                val perm = data.readString()
                val userId = data.readInt()
                val ok = PlusShellUtil.isValidPackageName(pkg) &&
                    PlusShellUtil.isValidPermissionName(perm) &&
                    !ServerConstants.isApiPermission(perm) &&
                    Android17Compat.revokeRuntimePermission(pkg!!, perm!!, userId)
                reply.writeNoException()
                reply.writeInt(if (ok) 1 else 0)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getVirtualMachineManager -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getVirtualMachineManager")
                replySubService(reply, ShizukuPlusConstants.FEATURE_VIRTUAL_MACHINE_MANAGER) {
                    virtualMachineManager.asBinder()
                }
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getStorageProxy -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getStorageProxy")
                replySubService(reply, ShizukuPlusConstants.FEATURE_STORAGE_PROXY) {
                    storageProxy.asBinder()
                }
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getAICorePlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getAICorePlus")
                replySubService(reply, ShizukuPlusConstants.FEATURE_AI_CORE) {
                    aiCorePlus.asBinder()
                }
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getWindowManagerPlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getWindowManagerPlus")
                replySubService(reply, ShizukuPlusConstants.FEATURE_WINDOW_MANAGER) {
                    windowManagerPlus.asBinder()
                }
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getContinuityBridge -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getContinuityBridge")
                replySubService(reply, ShizukuPlusConstants.FEATURE_CONTINUITY_BRIDGE) {
                    continuityBridge.asBinder()
                }
                return true
            }

            ShizukuPlusConstants.TRANSACTION_updatePlusFeatureEnabled -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceManagerPermission("updatePlusFeatureEnabled")
                val key = data.readString()
                val enabled = data.readInt() != 0
                if (!key.isNullOrEmpty()) {
                    plusFeatures[key] = enabled
                    if (key == ShizukuPlusConstants.FEATURE_CUSTOM_API_ENABLED) {
                        customApiEnabled = enabled
                    }
                    recordLog("feature:$key=$enabled")
                }
                reply.writeNoException()
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getOverlayManagerPlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getOverlayManagerPlus")
                replySubService(reply, ShizukuPlusConstants.FEATURE_OVERLAY_MANAGER) {
                    overlayManagerPlus.asBinder()
                }
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getNetworkGovernorPlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getNetworkGovernorPlus")
                replySubService(reply, ShizukuPlusConstants.FEATURE_NETWORK_GOVERNOR) {
                    networkGovernorPlus.asBinder()
                }
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getActivityManagerPlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getActivityManagerPlus")
                replySubService(reply, ShizukuPlusConstants.FEATURE_ACTIVITY_MANAGER) {
                    activityManagerPlus.asBinder()
                }
                return true
            }

            ShizukuPlusConstants.TRANSACTION_setPlusSetting -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceManagerPermission("setPlusSetting")
                val key = data.readString()
                val value = data.readString()
                if (!key.isNullOrEmpty()) {
                    if (value == null) plusSettings.remove(key) else plusSettings[key] = value
                }
                reply.writeNoException()
                return true
            }

            ShizukuPlusConstants.TRANSACTION_elevateApp -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("elevateApp")
                val pkg = data.readString()
                if (customApiEnabled) {
                    handleElevateApp(pkg, Binder.getCallingUid())
                }
                reply.writeNoException()
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getRecentLogs -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getRecentLogs")
                val logs = if (isManagerCaller(Binder.getCallingUid())) {
                    synchronized(recentLogs) { ArrayList(recentLogs) }
                } else {
                    emptyList()
                }
                reply.writeNoException()
                reply.writeStringList(logs)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getPlusSetting -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getPlusSetting")
                val key = data.readString()
                val value = if (key != null) plusSettings[key] else null
                reply.writeNoException()
                reply.writeString(value)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_isPlusFeatureEnabled -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("isPlusFeatureEnabled")
                val key = data.readString()
                val enabled = when {
                    key == null -> false
                    key == ShizukuPlusConstants.FEATURE_CUSTOM_API_ENABLED -> customApiEnabled
                    else -> isServiceEnabled(key)
                }
                reply.writeNoException()
                reply.writeInt(if (enabled) 1 else 0)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_registerAIAutomationBridge -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("registerAIAutomationBridge")
                val binder = data.readStrongBinder()
                if (isServiceEnabled(ShizukuPlusConstants.FEATURE_AI_CORE)) {
                    aiCorePlus.setAutomationBridge(IAIAutomationBridge.Stub.asInterface(binder))
                }
                reply.writeNoException()
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getStatusBarGovernorPlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getStatusBarGovernorPlus")
                replySubService(reply, ShizukuPlusConstants.FEATURE_STATUS_BAR_GOVERNOR) {
                    statusBarGovernorPlus.asBinder()
                }
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getPackageGovernorPlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getPackageGovernorPlus")
                replySubService(reply, ShizukuPlusConstants.FEATURE_PACKAGE_GOVERNOR) {
                    packageGovernorPlus.asBinder()
                }
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getDisplayTunerPlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getDisplayTunerPlus")
                replySubService(reply, ShizukuPlusConstants.FEATURE_DISPLAY_TUNER) {
                    displayTunerPlus.asBinder()
                }
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getAppInspector -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getAppInspector")
                replySubService(reply, ShizukuPlusConstants.FEATURE_APP_INSPECTOR) {
                    appInspector.asBinder()
                }
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getPrivilegedDataSource -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getPrivilegedDataSource")
                replySubService(reply, ShizukuPlusConstants.FEATURE_PRIVILEGED_DATA_SOURCE) {
                    privilegedDataSource.asBinder()
                }
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getBackupRestorePlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getBackupRestorePlus")
                replySubService(reply, ShizukuPlusConstants.FEATURE_BACKUP_RESTORE) {
                    backupRestorePlus.asBinder()
                }
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getApkPatcher -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getApkPatcher")
                replySubService(reply, ShizukuPlusConstants.FEATURE_APK_PATCHER) {
                    apkPatcher.asBinder()
                }
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getDeviceControlPlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getDeviceControlPlus")
                replySubService(reply, ShizukuPlusConstants.FEATURE_DEVICE_CONTROL) {
                    deviceControlPlus.asBinder()
                }
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getTaskManagerPlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getTaskManagerPlus")
                replySubService(reply, ShizukuPlusConstants.FEATURE_TASK_MANAGER) {
                    taskManagerPlus.asBinder()
                }
                return true
            }

            else -> return false
        }
    }

    private fun handleElevateApp(packageName: String?, callingUid: Int) {
        if (!PlusShellUtil.isValidPackageName(packageName)) return
        val pkg = packageName!!
        // Non-manager callers may only elevate their own package.
        if (!isManagerCaller(callingUid)) {
            val callerPkgs = Android17Compat.getPackagesForUidNoThrow(callingUid)
            if (pkg !in callerPkgs) return
        }
        val userId = UserHandleCompat.getUserId(callingUid)
        for (op in ELEVATE_APP_OPS) {
            PlusShellUtil.exec("appops", "set", "--user", userId.toString(), pkg, op, "allow")
        }
        recordLog("elevateApp:$pkg")
    }

    companion object {
        private const val MAX_RECENT_LOGS = 200
        private val LOG_TIME_FORMAT = SimpleDateFormat("HH:mm:ss", Locale.US)
        private val ELEVATE_APP_OPS = listOf(
            "GET_USAGE_STATS",
            "SYSTEM_ALERT_WINDOW",
            "WRITE_SETTINGS",
            "MANAGE_EXTERNAL_STORAGE",
            "REQUEST_INSTALL_PACKAGES",
        )
    }
}
