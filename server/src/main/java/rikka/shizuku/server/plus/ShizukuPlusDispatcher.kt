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
import java.util.ArrayDeque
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
        synchronized(recentLogs) {
            if (recentLogs.size >= MAX_RECENT_LOGS) {
                recentLogs.removeFirst()
            }
            recentLogs.addLast(entry)
        }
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
                reply.writeNoException()
                reply.writeStrongBinder(if (customApiEnabled) virtualMachineManager.asBinder() else null)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getStorageProxy -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getStorageProxy")
                reply.writeNoException()
                reply.writeStrongBinder(if (customApiEnabled) storageProxy.asBinder() else null)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getAICorePlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getAICorePlus")
                reply.writeNoException()
                reply.writeStrongBinder(if (customApiEnabled) aiCorePlus.asBinder() else null)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getWindowManagerPlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getWindowManagerPlus")
                reply.writeNoException()
                reply.writeStrongBinder(if (customApiEnabled) windowManagerPlus.asBinder() else null)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getContinuityBridge -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getContinuityBridge")
                reply.writeNoException()
                reply.writeStrongBinder(if (customApiEnabled) continuityBridge.asBinder() else null)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_updatePlusFeatureEnabled -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceManagerPermission("updatePlusFeatureEnabled")
                val key = data.readString()
                val enabled = data.readInt() != 0
                if (!key.isNullOrEmpty()) {
                    plusFeatures[key] = enabled
                    if (key == KEY_CUSTOM_API_ENABLED) {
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
                reply.writeNoException()
                reply.writeStrongBinder(if (customApiEnabled) overlayManagerPlus.asBinder() else null)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getNetworkGovernorPlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getNetworkGovernorPlus")
                reply.writeNoException()
                reply.writeStrongBinder(if (customApiEnabled) networkGovernorPlus.asBinder() else null)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getActivityManagerPlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getActivityManagerPlus")
                reply.writeNoException()
                reply.writeStrongBinder(if (customApiEnabled) activityManagerPlus.asBinder() else null)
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
                handleElevateApp(pkg, Binder.getCallingUid())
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
                    key == KEY_CUSTOM_API_ENABLED -> customApiEnabled
                    else -> plusFeatures[key] ?: customApiEnabled
                }
                reply.writeNoException()
                reply.writeInt(if (enabled) 1 else 0)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_registerAIAutomationBridge -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("registerAIAutomationBridge")
                val binder = data.readStrongBinder()
                aiCorePlus.setAutomationBridge(IAIAutomationBridge.Stub.asInterface(binder))
                reply.writeNoException()
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getStatusBarGovernorPlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getStatusBarGovernorPlus")
                reply.writeNoException()
                reply.writeStrongBinder(if (customApiEnabled) statusBarGovernorPlus.asBinder() else null)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getPackageGovernorPlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getPackageGovernorPlus")
                reply.writeNoException()
                reply.writeStrongBinder(if (customApiEnabled) packageGovernorPlus.asBinder() else null)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getDisplayTunerPlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getDisplayTunerPlus")
                reply.writeNoException()
                reply.writeStrongBinder(if (customApiEnabled) displayTunerPlus.asBinder() else null)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getAppInspector -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getAppInspector")
                reply.writeNoException()
                reply.writeStrongBinder(if (customApiEnabled) appInspector.asBinder() else null)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getPrivilegedDataSource -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getPrivilegedDataSource")
                reply.writeNoException()
                reply.writeStrongBinder(if (customApiEnabled) privilegedDataSource.asBinder() else null)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getBackupRestorePlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getBackupRestorePlus")
                reply.writeNoException()
                reply.writeStrongBinder(if (customApiEnabled) backupRestorePlus.asBinder() else null)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getApkPatcher -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getApkPatcher")
                reply.writeNoException()
                reply.writeStrongBinder(if (customApiEnabled) apkPatcher.asBinder() else null)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getDeviceControlPlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getDeviceControlPlus")
                reply.writeNoException()
                reply.writeStrongBinder(if (customApiEnabled) deviceControlPlus.asBinder() else null)
                return true
            }

            ShizukuPlusConstants.TRANSACTION_getTaskManagerPlus -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                enforceCallingPermission("getTaskManagerPlus")
                reply.writeNoException()
                reply.writeStrongBinder(if (customApiEnabled) taskManagerPlus.asBinder() else null)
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
        private const val KEY_CUSTOM_API_ENABLED = "custom_api_enabled"
        private val ELEVATE_APP_OPS = listOf(
            "GET_USAGE_STATS",
            "SYSTEM_ALERT_WINDOW",
            "WRITE_SETTINGS",
            "MANAGE_EXTERNAL_STORAGE",
            "REQUEST_INSTALL_PACKAGES",
        )
    }
}
