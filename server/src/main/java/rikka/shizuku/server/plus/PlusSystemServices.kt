package rikka.shizuku.server.plus

import af.shizuku.server.IActivityManagerPlus
import af.shizuku.server.IDeviceControlPlus
import af.shizuku.server.IDisplayTunerPlus
import af.shizuku.server.INetworkGovernorPlus
import af.shizuku.server.IOverlayManagerPlus
import af.shizuku.server.IPackageGovernorPlus
import af.shizuku.server.IStatusBarGovernorPlus
import af.shizuku.server.ITaskManagerPlus
import af.shizuku.server.IWindowManagerPlus
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Binder
import android.os.Bundle
import rikka.hidden.compat.ActivityManagerApis
import rikka.shizuku.server.ServerConstants
import rikka.shizuku.server.util.Android17Compat
import rikka.shizuku.server.util.UserHandleCompat
import java.util.concurrent.ConcurrentHashMap

internal class ActivityManagerPlusService(
    private val enforceCaller: (String) -> Unit,
) : IActivityManagerPlus.Stub() {

    private fun callingUserId(): Int = UserHandleCompat.getUserId(Binder.getCallingUid())

    override fun deepForceStop(packageName: String?): Boolean {
        enforceCaller("ActivityManagerPlus.deepForceStop")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        val pkg = packageName!!
        val userId = callingUserId()
        runCatching { ActivityManagerApis.forceStopPackageNoThrow(pkg, userId) }
        return PlusShellUtil.exec("am", "force-stop", "--user", userId.toString(), pkg).isSuccess
    }

    override fun setAppStandbyBucket(packageName: String?, bucket: Int): Boolean {
        enforceCaller("ActivityManagerPlus.setAppStandbyBucket")
        if (!PlusShellUtil.isValidPackageName(packageName) || bucket < 0) return false
        val userId = callingUserId()
        return PlusShellUtil.exec(
            "am", "set-standby-bucket", "--user", userId.toString(), packageName!!, bucket.toString()
        ).isSuccess
    }

    override fun killAllBackgroundProcesses(): Boolean {
        enforceCaller("ActivityManagerPlus.killAllBackgroundProcesses")
        return PlusShellUtil.exec("am", "kill-all").isSuccess
    }

    override fun freezeApp(packageName: String?): Boolean {
        enforceCaller("ActivityManagerPlus.freezeApp")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        val userId = callingUserId()
        return PlusShellUtil.exec("pm", "disable-user", "--user", userId.toString(), packageName!!).isSuccess
    }

    override fun unfreezeApp(packageName: String?): Boolean {
        enforceCaller("ActivityManagerPlus.unfreezeApp")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        val userId = callingUserId()
        return PlusShellUtil.exec("pm", "enable", "--user", userId.toString(), packageName!!).isSuccess
    }

    override fun isAppFrozen(packageName: String?): Boolean {
        enforceCaller("ActivityManagerPlus.isAppFrozen")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        val info = runCatching {
            Android17Compat.getApplicationInfo(packageName!!, 0, callingUserId())
        }.getOrNull() ?: return false
        return !info.enabled
    }

    override fun setAppProcessLimit(limit: Int) {
        enforceCaller("ActivityManagerPlus.setAppProcessLimit")
        if (limit < -1 || limit > 128) return
        PlusShellUtil.exec("settings", "put", "global", "activity_manager_constants", "max_cached_processes=$limit")
    }

    override fun getRunningProcesses(): List<String> {
        enforceCaller("ActivityManagerPlus.getRunningProcesses")
        val res = PlusShellUtil.exec("ps", "-A", "-o", "NAME")
        if (!res.isSuccess) return emptyList()
        return res.stdout.lineSequence()
            .drop(1)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
    }

    override fun clearAppCache(packageName: String?): Boolean {
        enforceCaller("ActivityManagerPlus.clearAppCache")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        val userId = callingUserId()
        return PlusShellUtil.exec("pm", "trim-caches", "1024G").isSuccess ||
            PlusShellUtil.exec("cmd", "package", "clear", "--user", userId.toString(), "--cache-only", packageName!!).isSuccess
    }

    override fun clearAppData(packageName: String?): Boolean {
        enforceCaller("ActivityManagerPlus.clearAppData")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        val userId = callingUserId()
        return PlusShellUtil.exec("pm", "clear", "--user", userId.toString(), packageName!!).isSuccess
    }
}

internal class DeviceControlPlusService(
    private val enforceCaller: (String) -> Unit,
) : IDeviceControlPlus.Stub() {

    override fun setAirplaneModeEnabled(enabled: Boolean): Boolean {
        enforceCaller("DeviceControlPlus.setAirplaneModeEnabled")
        val v = if (enabled) "enable" else "disable"
        if (PlusShellUtil.exec("cmd", "connectivity", "airplane-mode", v).isSuccess) return true
        return PlusShellUtil.exec("settings", "put", "global", "airplane_mode_on", if (enabled) "1" else "0").isSuccess
    }

    override fun setWifiEnabled(enabled: Boolean): Boolean {
        enforceCaller("DeviceControlPlus.setWifiEnabled")
        val state = if (enabled) "enabled" else "disabled"
        return PlusShellUtil.exec("cmd", "wifi", "set-wifi-enabled", state).isSuccess ||
            PlusShellUtil.exec("svc", "wifi", if (enabled) "enable" else "disable").isSuccess
    }

    override fun setBluetoothEnabled(enabled: Boolean): Boolean {
        enforceCaller("DeviceControlPlus.setBluetoothEnabled")
        return PlusShellUtil.exec("cmd", "bluetooth_manager", if (enabled) "enable" else "disable").isSuccess ||
            PlusShellUtil.exec("svc", "bluetooth", if (enabled) "enable" else "disable").isSuccess
    }

    override fun setMobileDataEnabled(enabled: Boolean): Boolean {
        enforceCaller("DeviceControlPlus.setMobileDataEnabled")
        return PlusShellUtil.exec("svc", "data", if (enabled) "enable" else "disable").isSuccess
    }

    override fun setNfcEnabled(enabled: Boolean): Boolean {
        enforceCaller("DeviceControlPlus.setNfcEnabled")
        return PlusShellUtil.exec("svc", "nfc", if (enabled) "enable" else "disable").isSuccess
    }

    override fun setUsbFunction(function: String?): Boolean {
        enforceCaller("DeviceControlPlus.setUsbFunction")
        if (!PlusShellUtil.isValidSimpleToken(function)) return false
        return PlusShellUtil.exec("svc", "usb", "setFunctions", function!!).isSuccess
    }

    override fun reboot(reason: String?): Boolean {
        enforceCaller("DeviceControlPlus.reboot")
        return if (reason.isNullOrEmpty()) {
            PlusShellUtil.exec("svc", "power", "reboot").isSuccess
        } else if (PlusShellUtil.isValidSimpleToken(reason)) {
            PlusShellUtil.exec("svc", "power", "reboot", reason).isSuccess
        } else {
            false
        }
    }

    override fun shutdown(): Boolean {
        enforceCaller("DeviceControlPlus.shutdown")
        return PlusShellUtil.exec("svc", "power", "shutdown").isSuccess
    }

    override fun setScreenBrightness(level: Int): Boolean {
        enforceCaller("DeviceControlPlus.setScreenBrightness")
        val clamped = level.coerceIn(0, 255)
        return PlusShellUtil.exec("settings", "put", "system", "screen_brightness", clamped.toString()).isSuccess
    }

    override fun setAutoBrightnessEnabled(enabled: Boolean): Boolean {
        enforceCaller("DeviceControlPlus.setAutoBrightnessEnabled")
        return PlusShellUtil.exec(
            "settings", "put", "system", "screen_brightness_mode", if (enabled) "1" else "0"
        ).isSuccess
    }

    override fun setScreenTimeout(ms: Int): Boolean {
        enforceCaller("DeviceControlPlus.setScreenTimeout")
        if (ms <= 0) return false
        return PlusShellUtil.exec("settings", "put", "system", "screen_off_timeout", ms.toString()).isSuccess
    }

    override fun setAutoRotateEnabled(enabled: Boolean): Boolean {
        enforceCaller("DeviceControlPlus.setAutoRotateEnabled")
        return PlusShellUtil.exec(
            "settings", "put", "system", "accelerometer_rotation", if (enabled) "1" else "0"
        ).isSuccess
    }

    override fun setStreamVolume(stream: Int, level: Int): Boolean {
        enforceCaller("DeviceControlPlus.setStreamVolume")
        if (stream < 0 || level < 0) return false
        return PlusShellUtil.exec(
            "cmd", "media_session", "volume", "--stream", stream.toString(), "--set", level.toString()
        ).isSuccess
    }

    override fun getStreamVolume(stream: Int): Int {
        enforceCaller("DeviceControlPlus.getStreamVolume")
        if (stream < 0) return -1
        val res = PlusShellUtil.exec("cmd", "media_session", "volume", "--stream", stream.toString(), "--get")
        if (!res.isSuccess) return -1
        val match = Regex("volume is (\\d+)").find(res.stdout)
        return match?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
    }

    override fun setFontScale(scale: Float): Boolean {
        enforceCaller("DeviceControlPlus.setFontScale")
        if (scale.isNaN() || scale < 0.5f || scale > 3.0f) return false
        return PlusShellUtil.exec("settings", "put", "system", "font_scale", scale.toString()).isSuccess
    }

    override fun setAnimationsEnabled(enabled: Boolean): Boolean {
        enforceCaller("DeviceControlPlus.setAnimationsEnabled")
        val v = if (enabled) "1.0" else "0.0"
        val a = PlusShellUtil.exec("settings", "put", "global", "window_animation_scale", v).isSuccess
        val b = PlusShellUtil.exec("settings", "put", "global", "transition_animation_scale", v).isSuccess
        val c = PlusShellUtil.exec("settings", "put", "global", "animator_duration_scale", v).isSuccess
        return a && b && c
    }

    override fun putSetting(namespace: String?, key: String?, value: String?): Boolean {
        enforceCaller("DeviceControlPlus.putSetting")
        if (!PlusShellUtil.isValidSettingNamespace(namespace) || !PlusShellUtil.isValidSettingKey(key)) {
            return false
        }
        return if (value == null) {
            PlusShellUtil.exec("settings", "delete", namespace!!, key!!).isSuccess
        } else {
            PlusShellUtil.exec("settings", "put", namespace!!, key!!, value).isSuccess
        }
    }

    override fun getSetting(namespace: String?, key: String?): String? {
        enforceCaller("DeviceControlPlus.getSetting")
        if (!PlusShellUtil.isValidSettingNamespace(namespace) || !PlusShellUtil.isValidSettingKey(key)) {
            return null
        }
        val res = PlusShellUtil.exec("settings", "get", namespace!!, key!!)
        if (!res.isSuccess) return null
        val trimmed = res.stdout.trim()
        return if (trimmed == "null") null else trimmed
    }
}

internal class DisplayTunerPlusService(
    private val enforceCaller: (String) -> Unit,
) : IDisplayTunerPlus.Stub() {

    override fun setDisplaySize(width: Int, height: Int): Boolean {
        enforceCaller("DisplayTunerPlus.setDisplaySize")
        if (width < 240 || height < 240 || width > 16384 || height > 16384) return false
        return PlusShellUtil.exec("wm", "size", "${width}x${height}").isSuccess
    }

    override fun resetDisplaySize(): Boolean {
        enforceCaller("DisplayTunerPlus.resetDisplaySize")
        return PlusShellUtil.exec("wm", "size", "reset").isSuccess
    }

    override fun setDisplayDensity(dpi: Int): Boolean {
        enforceCaller("DisplayTunerPlus.setDisplayDensity")
        if (dpi < 72 || dpi > 1600) return false
        return PlusShellUtil.exec("wm", "density", dpi.toString()).isSuccess
    }

    override fun resetDisplayDensity(): Boolean {
        enforceCaller("DisplayTunerPlus.resetDisplayDensity")
        return PlusShellUtil.exec("wm", "density", "reset").isSuccess
    }

    override fun getDisplaySize(): Bundle {
        enforceCaller("DisplayTunerPlus.getDisplaySize")
        val bundle = Bundle()
        val res = PlusShellUtil.exec("wm", "size")
        if (!res.isSuccess) return bundle
        val phys = Regex("Physical size:\\s*(\\d+)x(\\d+)").find(res.stdout)
        val over = Regex("Override size:\\s*(\\d+)x(\\d+)").find(res.stdout)
        phys?.let {
            bundle.putInt("physicalWidth", it.groupValues[1].toInt())
            bundle.putInt("physicalHeight", it.groupValues[2].toInt())
        }
        val active = over ?: phys
        active?.let {
            bundle.putInt("width", it.groupValues[1].toInt())
            bundle.putInt("height", it.groupValues[2].toInt())
        }
        over?.let {
            bundle.putInt("overrideWidth", it.groupValues[1].toInt())
            bundle.putInt("overrideHeight", it.groupValues[2].toInt())
        }
        return bundle
    }

    override fun getDisplayDensity(): Int {
        enforceCaller("DisplayTunerPlus.getDisplayDensity")
        val res = PlusShellUtil.exec("wm", "density")
        if (!res.isSuccess) return -1
        val over = Regex("Override density:\\s*(\\d+)").find(res.stdout)
        val phys = Regex("Physical density:\\s*(\\d+)").find(res.stdout)
        return (over ?: phys)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
    }

    override fun getPhysicalDensity(): Int {
        enforceCaller("DisplayTunerPlus.getPhysicalDensity")
        val res = PlusShellUtil.exec("wm", "density")
        if (!res.isSuccess) return -1
        return Regex("Physical density:\\s*(\\d+)").find(res.stdout)
            ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
    }
}

internal class NetworkGovernorPlusService(
    private val enforceCaller: (String) -> Unit,
) : INetworkGovernorPlus.Stub() {

    private val restrictedPackages = ConcurrentHashMap.newKeySet<String>()

    override fun setPrivateDns(mode: String?, hostname: String?): Boolean {
        enforceCaller("NetworkGovernorPlus.setPrivateDns")
        val validModes = setOf("off", "opportunistic", "hostname")
        if (mode == null || mode !in validModes) return false
        if (mode == "hostname" && !PlusShellUtil.isValidSimpleToken(hostname)) return false
        val okMode = PlusShellUtil.exec("settings", "put", "global", "private_dns_mode", mode).isSuccess
        if (!okMode) return false
        if (mode == "hostname" && !hostname.isNullOrEmpty()) {
            return PlusShellUtil.exec("settings", "put", "global", "private_dns_specifier", hostname).isSuccess
        }
        return true
    }

    override fun restrictAppNetwork(packageName: String?, restricted: Boolean): Boolean {
        enforceCaller("NetworkGovernorPlus.restrictAppNetwork")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        val pkg = packageName!!
        val userId = UserHandleCompat.getUserId(Binder.getCallingUid())
        val info = runCatching { Android17Compat.getApplicationInfo(pkg, 0, userId) }.getOrNull() ?: return false
        val op = if (restricted) "add" else "remove"
        val ok = PlusShellUtil.exec("cmd", "netpolicy", op, "restrict-background-blacklist", info.uid.toString()).isSuccess
        if (ok) {
            if (restricted) restrictedPackages.add(pkg) else restrictedPackages.remove(pkg)
        }
        return ok
    }

    override fun isAppNetworkRestricted(packageName: String?): Boolean {
        enforceCaller("NetworkGovernorPlus.isAppNetworkRestricted")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        val pkg = packageName!!
        val userId = UserHandleCompat.getUserId(Binder.getCallingUid())
        val info = runCatching { Android17Compat.getApplicationInfo(pkg, 0, userId) }.getOrNull()
            ?: return pkg in restrictedPackages
        val res = PlusShellUtil.exec("cmd", "netpolicy", "list", "restrict-background-blacklist")
        if (!res.isSuccess) return pkg in restrictedPackages
        return res.stdout.split(Regex("\\s+")).contains(info.uid.toString())
    }
}

internal class OverlayManagerPlusService(
    private val enforceCaller: (String) -> Unit,
) : IOverlayManagerPlus.Stub() {

    override fun setOverlayEnabled(packageName: String?, enabled: Boolean): Boolean {
        enforceCaller("OverlayManagerPlus.setOverlayEnabled")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        val cmd = if (enabled) "enable" else "disable"
        return PlusShellUtil.exec("cmd", "overlay", cmd, packageName!!).isSuccess
    }

    override fun setHighestPriority(packageName: String?): Boolean {
        enforceCaller("OverlayManagerPlus.setHighestPriority")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        return PlusShellUtil.exec("cmd", "overlay", "set-priority", packageName!!, "highest").isSuccess
    }

    override fun getAllOverlays(): List<String> {
        enforceCaller("OverlayManagerPlus.getAllOverlays")
        val res = PlusShellUtil.exec("cmd", "overlay", "list")
        if (!res.isSuccess) return emptyList()
        return res.stdout.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("[") && it.length > 4 }
            .map { it.substringAfter("]").trim() }
            .filter { it.isNotEmpty() }
            .toList()
    }

    override fun injectResourceOverlay(
        targetPackage: String?,
        resourceName: String?,
        type: Int,
        value: String?,
    ): Boolean {
        enforceCaller("OverlayManagerPlus.injectResourceOverlay")
        if (!PlusShellUtil.isValidPackageName(targetPackage) ||
            !PlusShellUtil.isValidSimpleToken(resourceName) || value == null
        ) {
            return false
        }
        return PlusShellUtil.exec(
            "cmd", "overlay", "fabricate",
            "--target", targetPackage!!,
            "--name", resourceName!!,
            resourceName, type.toString(), value
        ).isSuccess
    }

    override fun prepareShadowMount(callingPackage: String?, partition: String?): Boolean {
        enforceCaller("OverlayManagerPlus.prepareShadowMount")
        return false
    }

    override fun setActiveThemePackage(packageName: String?): Boolean {
        enforceCaller("OverlayManagerPlus.setActiveThemePackage")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        return PlusShellUtil.exec("cmd", "overlay", "enable-exclusive", "--category", packageName!!).isSuccess
    }
}

internal class PackageGovernorPlusService(
    private val enforceCaller: (String) -> Unit,
) : IPackageGovernorPlus.Stub() {

    private fun callingUserId(): Int = UserHandleCompat.getUserId(Binder.getCallingUid())

    override fun grantPermission(packageName: String?, permission: String?): Boolean {
        enforceCaller("PackageGovernorPlus.grantPermission")
        if (!PlusShellUtil.isValidPackageName(packageName) || !PlusShellUtil.isValidPermissionName(permission)) {
            return false
        }
        if (ServerConstants.isApiPermission(permission)) return false
        val userId = callingUserId()
        return Android17Compat.grantRuntimePermission(packageName!!, permission!!, userId) ||
            PlusShellUtil.exec("pm", "grant", "--user", userId.toString(), packageName, permission).isSuccess
    }

    override fun revokePermission(packageName: String?, permission: String?): Boolean {
        enforceCaller("PackageGovernorPlus.revokePermission")
        if (!PlusShellUtil.isValidPackageName(packageName) || !PlusShellUtil.isValidPermissionName(permission)) {
            return false
        }
        if (ServerConstants.isApiPermission(permission)) return false
        val userId = callingUserId()
        return Android17Compat.revokeRuntimePermission(packageName!!, permission!!, userId) ||
            PlusShellUtil.exec("pm", "revoke", "--user", userId.toString(), packageName, permission).isSuccess
    }

    override fun getGrantedPermissions(packageName: String?): List<String> {
        enforceCaller("PackageGovernorPlus.getGrantedPermissions")
        if (!PlusShellUtil.isValidPackageName(packageName)) return emptyList()
        val pi = runCatching {
            Android17Compat.getPackageInfo(packageName!!, PackageManager.GET_PERMISSIONS.toLong(), callingUserId())
        }.getOrNull() ?: return emptyList()
        val perms = pi.requestedPermissions ?: return emptyList()
        val flags = pi.requestedPermissionsFlags ?: return emptyList()
        val out = ArrayList<String>()
        val count = minOf(perms.size, flags.size)
        for (i in 0 until count) {
            if ((flags[i] and android.content.pm.PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0) {
                out.add(perms[i])
            }
        }
        return out
    }

    override fun uninstallForUser(packageName: String?): Boolean {
        enforceCaller("PackageGovernorPlus.uninstallForUser")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        val userId = callingUserId()
        return PlusShellUtil.exec("pm", "uninstall", "--user", userId.toString(), packageName!!).isSuccess
    }

    override fun restoreSystemApp(packageName: String?): Boolean {
        enforceCaller("PackageGovernorPlus.restoreSystemApp")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        val userId = callingUserId()
        return PlusShellUtil.exec("pm", "install-existing", "--user", userId.toString(), packageName!!).isSuccess
    }

    override fun suspendApp(packageName: String?): Boolean {
        enforceCaller("PackageGovernorPlus.suspendApp")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        val userId = callingUserId()
        return PlusShellUtil.exec("pm", "suspend", "--user", userId.toString(), packageName!!).isSuccess
    }

    override fun unsuspendApp(packageName: String?): Boolean {
        enforceCaller("PackageGovernorPlus.unsuspendApp")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        val userId = callingUserId()
        return PlusShellUtil.exec("pm", "unsuspend", "--user", userId.toString(), packageName!!).isSuccess
    }

    override fun isAppSuspended(packageName: String?): Boolean {
        enforceCaller("PackageGovernorPlus.isAppSuspended")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        val info = runCatching {
            Android17Compat.getApplicationInfo(packageName!!, 0, callingUserId())
        }.getOrNull() ?: return false
        return (info.flags and ApplicationInfo.FLAG_SUSPENDED) != 0
    }

    override fun installApk(apkPath: String?): Boolean {
        enforceCaller("PackageGovernorPlus.installApk")
        if (!PlusShellUtil.isSafeAbsolutePath(apkPath)) return false
        return PlusShellUtil.exec("pm", "install", "-r", apkPath!!, timeoutMs = 60_000L).isSuccess
    }

    override fun isAppDebuggable(packageName: String?): Boolean {
        enforceCaller("PackageGovernorPlus.isAppDebuggable")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        val info = runCatching {
            Android17Compat.getApplicationInfo(packageName!!, 0, callingUserId())
        }.getOrNull() ?: return false
        return (info.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    override fun isBackupAllowed(packageName: String?): Boolean {
        enforceCaller("PackageGovernorPlus.isBackupAllowed")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        val info = runCatching {
            Android17Compat.getApplicationInfo(packageName!!, 0, callingUserId())
        }.getOrNull() ?: return false
        return (info.flags and ApplicationInfo.FLAG_ALLOW_BACKUP) != 0
    }

    override fun getAppDataDir(packageName: String?): String? {
        enforceCaller("PackageGovernorPlus.getAppDataDir")
        if (!PlusShellUtil.isValidPackageName(packageName)) return null
        val info = runCatching {
            Android17Compat.getApplicationInfo(packageName!!, 0, callingUserId())
        }.getOrNull() ?: return null
        return info.dataDir
    }
}

internal class StatusBarGovernorPlusService(
    private val enforceCaller: (String) -> Unit,
) : IStatusBarGovernorPlus.Stub() {

    override fun disableExpansion(): Boolean {
        enforceCaller("StatusBarGovernorPlus.disableExpansion")
        return PlusShellUtil.exec("cmd", "statusbar", "disable-for-setup", "true").isSuccess
    }

    override fun enableExpansion(): Boolean {
        enforceCaller("StatusBarGovernorPlus.enableExpansion")
        return PlusShellUtil.exec("cmd", "statusbar", "disable-for-setup", "false").isSuccess
    }

    override fun clickTile(component: String?): Boolean {
        enforceCaller("StatusBarGovernorPlus.clickTile")
        if (!PlusShellUtil.isValidComponent(component)) return false
        return PlusShellUtil.exec("cmd", "statusbar", "click-tile", component!!).isSuccess
    }

    override fun getCurrentTiles(): String? {
        enforceCaller("StatusBarGovernorPlus.getCurrentTiles")
        val res = PlusShellUtil.exec("settings", "get", "secure", "sysui_qs_tiles")
        if (!res.isSuccess) return null
        val v = res.stdout.trim()
        return if (v == "null") null else v
    }

    override fun setTiles(tileList: String?): Boolean {
        enforceCaller("StatusBarGovernorPlus.setTiles")
        if (tileList == null) return false
        return PlusShellUtil.exec("settings", "put", "secure", "sysui_qs_tiles", tileList).isSuccess
    }

    override fun collapse(): Boolean {
        enforceCaller("StatusBarGovernorPlus.collapse")
        return PlusShellUtil.exec("cmd", "statusbar", "collapse").isSuccess
    }

    override fun expandSettings(): Boolean {
        enforceCaller("StatusBarGovernorPlus.expandSettings")
        return PlusShellUtil.exec("cmd", "statusbar", "expand-settings").isSuccess
    }

    override fun addTile(tileSpec: String?): Boolean {
        enforceCaller("StatusBarGovernorPlus.addTile")
        if (tileSpec.isNullOrBlank()) return false
        val current = getCurrentTiles().orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()
        if (tileSpec in current) return true
        current.add(tileSpec)
        return setTiles(current.joinToString(","))
    }

    override fun removeTile(tileSpec: String?): Boolean {
        enforceCaller("StatusBarGovernorPlus.removeTile")
        if (tileSpec.isNullOrBlank()) return false
        val current = getCurrentTiles().orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != tileSpec }
        return setTiles(current.joinToString(","))
    }

    override fun moveTileToPosition(tileSpec: String?, position: Int): Boolean {
        enforceCaller("StatusBarGovernorPlus.moveTileToPosition")
        if (tileSpec.isNullOrBlank() || position < 0) return false
        val current = getCurrentTiles().orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()
        current.remove(tileSpec)
        val idx = position.coerceIn(0, current.size)
        current.add(idx, tileSpec)
        return setTiles(current.joinToString(","))
    }
}

internal class WindowManagerPlusService(
    private val enforceCaller: (String) -> Unit,
) : IWindowManagerPlus.Stub() {

    override fun forceResizable(packageName: String?, enabled: Boolean) {
        enforceCaller("WindowManagerPlus.forceResizable")
        PlusShellUtil.exec("settings", "put", "global", "force_resizable_activities", if (enabled) "1" else "0")
    }

    override fun pinToRegion(taskId: Int, region: Rect?) {
        enforceCaller("WindowManagerPlus.pinToRegion")
        if (taskId <= 0 || region == null) return
        PlusShellUtil.exec(
            "am", "task", "resize", taskId.toString(),
            region.left.toString(), region.top.toString(),
            region.right.toString(), region.bottom.toString()
        )
    }

    override fun setAsBubble(taskId: Int, enabled: Boolean) {
        enforceCaller("WindowManagerPlus.setAsBubble")
        PlusShellUtil.exec("settings", "put", "secure", "notification_bubbles", if (enabled) "1" else "0")
    }

    override fun configureBubbleBar(settings: Bundle?) {
        enforceCaller("WindowManagerPlus.configureBubbleBar")
        if (settings == null) return
        if (settings.containsKey("enabled")) {
            val v = if (settings.getBoolean("enabled")) "1" else "0"
            PlusShellUtil.exec("settings", "put", "secure", "notification_bubbles", v)
        }
    }

    override fun setAlwaysOnTop(taskId: Int, enabled: Boolean) {
        enforceCaller("WindowManagerPlus.setAlwaysOnTop")
        if (taskId <= 0) return
        PlusShellUtil.exec("am", "task", "lock", if (enabled) taskId.toString() else "stop")
    }

    override fun setImmersiveMode(enabled: Boolean) {
        enforceCaller("WindowManagerPlus.setImmersiveMode")
        val value = if (enabled) "immersive.full=*" else "null"
        PlusShellUtil.exec("settings", "put", "global", "policy_control", value)
    }

    override fun setDexHighRefreshRate(enabled: Boolean) {
        enforceCaller("WindowManagerPlus.setDexHighRefreshRate")
        val hz = if (enabled) "120.0" else "60.0"
        PlusShellUtil.exec("settings", "put", "system", "peak_refresh_rate", hz)
    }

    override fun getVisibleWindows(): Bundle {
        enforceCaller("WindowManagerPlus.getVisibleWindows")
        val bundle = Bundle()
        val res = PlusShellUtil.exec("dumpsys", "window", "visible-apps")
        if (res.isSuccess) {
            bundle.putString("dump", res.stdout)
        }
        return bundle
    }
}

internal class TaskManagerPlusService(
    private val enforceCaller: (String) -> Unit,
) : ITaskManagerPlus.Stub() {

    override fun getRecentTasks(maxNum: Int, flags: Int): Bundle {
        enforceCaller("TaskManagerPlus.getRecentTasks")
        val bundle = Bundle()
        val limit = maxNum.coerceIn(1, 100)
        val res = PlusShellUtil.exec("dumpsys", "activity", "recents")
        if (!res.isSuccess) return bundle
        val ids = ArrayList<Int>()
        val components = ArrayList<String>()
        val regex = Regex("#(\\d+):\\s+Task\\{[^}]*#(\\d+)\\s+type=\\S+\\s+A=\\d+:([^\\s}]+)")
        for (match in regex.findAll(res.stdout)) {
            val taskId = match.groupValues[2].toIntOrNull() ?: continue
            val comp = match.groupValues[3]
            ids.add(taskId)
            components.add(comp)
            if (ids.size >= limit) break
        }
        bundle.putIntArray("taskIds", ids.toIntArray())
        bundle.putStringArrayList("components", components)
        return bundle
    }

    override fun getTaskThumbnail(taskId: Int): Bundle? {
        enforceCaller("TaskManagerPlus.getTaskThumbnail")
        return null
    }

    override fun startTaskFromRecents(taskId: Int, options: Bundle?): Boolean {
        enforceCaller("TaskManagerPlus.startTaskFromRecents")
        if (taskId <= 0) return false
        return PlusShellUtil.exec("am", "task", "focus", taskId.toString()).isSuccess
    }

    override fun removeTask(taskId: Int): Boolean {
        enforceCaller("TaskManagerPlus.removeTask")
        if (taskId <= 0) return false
        return PlusShellUtil.exec("am", "stack", "remove", taskId.toString()).isSuccess
    }
}
