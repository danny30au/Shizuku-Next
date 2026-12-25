package rikka.shizuku.server.plus

import af.shizuku.server.IAIAutomationBridge
import af.shizuku.server.IAICorePlus
import af.shizuku.server.IApkPatcher
import af.shizuku.server.IAppInspector
import af.shizuku.server.IBackupRestorePlus
import af.shizuku.server.IContinuityBridge
import af.shizuku.server.IPrivilegedDataSource
import af.shizuku.server.IStorageProxy
import af.shizuku.server.IVirtualMachineManager
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import rikka.hidden.compat.ActivityManagerApis
import rikka.shizuku.server.ServerConstants
import rikka.shizuku.server.util.Android17Compat
import rikka.shizuku.server.util.InstalledPackagesCompat
import rikka.shizuku.server.util.UserHandleCompat
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

internal class StorageProxyService(
    private val enforceCaller: (String) -> Unit,
) : IStorageProxy.Stub() {

    override fun openFile(path: String?, mode: Int): ParcelFileDescriptor? {
        enforceCaller("StorageProxy.openFile")
        if (!PlusShellUtil.isSafeAbsolutePath(path)) return null
        val file = File(path!!)
        return runCatching { ParcelFileDescriptor.open(file, mode) }.getOrNull()
    }

    override fun exists(path: String?): Boolean {
        enforceCaller("StorageProxy.exists")
        if (!PlusShellUtil.isSafeAbsolutePath(path)) return false
        return File(path!!).exists()
    }

    override fun listFiles(path: String?): List<String> {
        enforceCaller("StorageProxy.listFiles")
        if (!PlusShellUtil.isSafeAbsolutePath(path)) return emptyList()
        val dir = File(path!!)
        if (!dir.isDirectory) return emptyList()
        return dir.list()?.toList().orEmpty()
    }

    override fun delete(path: String?): Boolean {
        enforceCaller("StorageProxy.delete")
        if (!PlusShellUtil.isSafeAbsolutePath(path)) return false
        return File(path!!).deleteRecursively()
    }

    override fun getFileInfo(path: String?): Bundle? {
        enforceCaller("StorageProxy.getFileInfo")
        if (!PlusShellUtil.isSafeAbsolutePath(path)) return null
        val file = File(path!!)
        if (!file.exists()) return null
        return Bundle().apply {
            putString("name", file.name)
            putString("path", file.absolutePath)
            putBoolean("isDirectory", file.isDirectory)
            putBoolean("isFile", file.isFile)
            putLong("size", file.length())
            putLong("lastModified", file.lastModified())
            putBoolean("canRead", file.canRead())
            putBoolean("canWrite", file.canWrite())
        }
    }

    override fun mkdir(path: String?): Boolean {
        enforceCaller("StorageProxy.mkdir")
        if (!PlusShellUtil.isSafeAbsolutePath(path)) return false
        val dir = File(path!!)
        return dir.isDirectory || dir.mkdirs()
    }

    override fun copyFile(srcPath: String?, destPath: String?): Boolean {
        enforceCaller("StorageProxy.copyFile")
        if (!PlusShellUtil.isSafeAbsolutePath(srcPath) || !PlusShellUtil.isSafeAbsolutePath(destPath)) {
            return false
        }
        return runCatching {
            val src = File(srcPath!!)
            val dst = File(destPath!!)
            if (!src.isFile) return false
            dst.parentFile?.mkdirs()
            src.inputStream().use { input ->
                dst.outputStream().use { output -> input.copyTo(output) }
            }
            true
        }.getOrDefault(false)
    }

    override fun openContentUri(contentUri: String?): ParcelFileDescriptor? {
        enforceCaller("StorageProxy.openContentUri")
        if (contentUri.isNullOrBlank() || !contentUri.startsWith("content://")) return null
        return PlusShellUtil.execPipeOutput(listOf("content", "read", "--uri", contentUri))
    }

    override fun tarDirectory(dirPath: String?, packageContext: String?): ParcelFileDescriptor? {
        enforceCaller("StorageProxy.tarDirectory")
        if (!PlusShellUtil.isSafeAbsolutePath(dirPath)) return null
        val dir = File(dirPath!!)
        if (!dir.isDirectory) return null
        return PlusShellUtil.execPipeOutput(listOf("tar", "-cf", "-", "-C", dir.absolutePath, "."))
    }

    override fun restoreTarDirectory(
        destDirPath: String?,
        packageContext: String?,
        tarPfd: ParcelFileDescriptor?,
    ): Boolean {
        enforceCaller("StorageProxy.restoreTarDirectory")
        if (!PlusShellUtil.isSafeAbsolutePath(destDirPath) || tarPfd == null) {
            runCatching { tarPfd?.close() }
            return false
        }
        val dir = File(destDirPath!!)
        dir.mkdirs()
        return PlusShellUtil.execWithInputPfd(
            listOf("tar", "-xf", "-", "-C", dir.absolutePath), tarPfd
        ).isSuccess
    }
}

internal class AppInspectorService(
    private val enforceCaller: (String) -> Unit,
) : IAppInspector.Stub() {

    override fun backupViaSystemAgent(packageName: String?): ParcelFileDescriptor? {
        enforceCaller("AppInspector.backupViaSystemAgent")
        return null
    }

    override fun dumpHeap(pid: Int, destPath: String?): Boolean {
        enforceCaller("AppInspector.dumpHeap")
        if (pid <= 0 || !PlusShellUtil.isSafeAbsolutePath(destPath)) return false
        return PlusShellUtil.exec("am", "dumpheap", pid.toString(), destPath!!).isSuccess
    }

    override fun readLogcat(packageName: String?, maxLines: Int): String? {
        enforceCaller("AppInspector.readLogcat")
        val lines = maxLines.coerceIn(1, 2000)
        val cmd = mutableListOf("logcat", "-d", "-t", lines.toString())
        if (PlusShellUtil.isValidPackageName(packageName)) {
            val pidRes = PlusShellUtil.exec("pidof", packageName!!)
            val pid = pidRes.stdout.trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull()
            if (pid != null && pid > 0) {
                cmd.add("--pid=$pid")
            }
        }
        val res = PlusShellUtil.execList(cmd)
        return if (res.isSuccess) res.stdout else null
    }

    override fun getOpenFiles(pid: Int): List<String> {
        enforceCaller("AppInspector.getOpenFiles")
        if (pid <= 0) return emptyList()
        val fdDir = File("/proc/$pid/fd")
        val entries = fdDir.listFiles() ?: return emptyList()
        return entries.mapNotNull { runCatching { it.canonicalPath }.getOrNull() }
    }

    override fun getExportedProviders(packageName: String?): List<String> {
        enforceCaller("AppInspector.getExportedProviders")
        if (!PlusShellUtil.isValidPackageName(packageName)) return emptyList()
        val userId = UserHandleCompat.getUserId(Binder.getCallingUid())
        val pi = runCatching {
            Android17Compat.getPackageInfo(packageName!!, PackageManager.GET_PROVIDERS.toLong(), userId)
        }.getOrNull() ?: return emptyList()
        return pi.providers.orEmpty()
            .filter { it.exported && !it.authority.isNullOrEmpty() }
            .mapNotNull { it.authority }
    }

    override fun callContentProvider(uri: String?, method: String?, arg: String?): Bundle? {
        enforceCaller("AppInspector.callContentProvider")
        if (uri.isNullOrBlank() || !uri.startsWith("content://") || !PlusShellUtil.isValidSimpleToken(method)) {
            return null
        }
        val cmd = mutableListOf("content", "call", "--uri", uri, "--method", method!!)
        if (arg != null) {
            cmd.add("--arg")
            cmd.add(arg)
        }
        val res = PlusShellUtil.execList(cmd)
        if (!res.isSuccess) return null
        return Bundle().apply { putString("result", res.stdout.trim()) }
    }

    override fun queryContentProvider(uri: String?, projection: String?): List<Bundle> {
        enforceCaller("AppInspector.queryContentProvider")
        if (uri.isNullOrBlank() || !uri.startsWith("content://")) return emptyList()
        val cmd = mutableListOf("content", "query", "--uri", uri)
        if (!projection.isNullOrBlank() && PlusShellUtil.isValidSimpleToken(projection)) {
            cmd.add("--projection")
            cmd.add(projection)
        }
        val res = PlusShellUtil.execList(cmd)
        if (!res.isSuccess) return emptyList()
        return res.stdout.lineSequence()
            .filter { it.startsWith("Row:") }
            .take(500)
            .map { line -> Bundle().apply { putString("row", line) } }
            .toList()
    }

    override fun getDumpsys(serviceName: String?): String? {
        enforceCaller("AppInspector.getDumpsys")
        if (!PlusShellUtil.isValidSimpleToken(serviceName)) return null
        val res = PlusShellUtil.exec("dumpsys", serviceName!!)
        return if (res.isSuccess) res.stdout else null
    }

    override fun readProcFile(pid: Int, filename: String?): String? {
        enforceCaller("AppInspector.readProcFile")
        if (pid <= 0 || filename.isNullOrBlank() || filename.contains('/') || filename.contains("..")) {
            return null
        }
        val file = File("/proc/$pid/$filename")
        return runCatching {
            if (!file.isFile || !file.canRead()) return null
            file.readText()
        }.getOrNull()
    }

    override fun getRunningAppPids(): Bundle {
        enforceCaller("AppInspector.getRunningAppPids")
        val bundle = Bundle()
        val res = PlusShellUtil.exec("ps", "-A", "-o", "PID,NAME")
        if (!res.isSuccess) return bundle
        for (line in res.stdout.lineSequence().drop(1)) {
            val parts = line.trim().split(Regex("\\s+"), limit = 2)
            if (parts.size == 2) {
                val pid = parts[0].toIntOrNull() ?: continue
                val name = parts[1].trim()
                if (name.contains('.')) {
                    bundle.putInt(name, pid)
                }
            }
        }
        return bundle
    }
}

internal class BackupRestorePlusService(
    private val enforceCaller: (String) -> Unit,
) : IBackupRestorePlus.Stub() {

    private fun callingUserId(): Int = UserHandleCompat.getUserId(Binder.getCallingUid())

    override fun listInstalledPackages(includeSystem: Boolean): List<Bundle> {
        enforceCaller("BackupRestorePlus.listInstalledPackages")
        val userId = callingUserId()
        val pkgs = InstalledPackagesCompat.getInstalledPackagesNoThrow(0, userId)
        val out = ArrayList<Bundle>(pkgs.size)
        for (pi in pkgs) {
            val ai = pi.applicationInfo ?: continue
            val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (!includeSystem && isSystem) continue
            out.add(Bundle().apply {
                putString("packageName", pi.packageName)
                putString("versionName", pi.versionName ?: "")
                @Suppress("DEPRECATION")
                putLong("versionCode", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else pi.versionCode.toLong())
                putBoolean("isSystem", isSystem)
                putBoolean("enabled", ai.enabled)
                putString("sourceDir", ai.sourceDir ?: "")
            })
        }
        return out
    }

    override fun getApkPaths(packageName: String?): List<String> {
        enforceCaller("BackupRestorePlus.getApkPaths")
        if (!PlusShellUtil.isValidPackageName(packageName)) return emptyList()
        val info = runCatching {
            Android17Compat.getApplicationInfo(packageName!!, 0, callingUserId())
        }.getOrNull() ?: return emptyList()
        val paths = ArrayList<String>()
        info.sourceDir?.let { paths.add(it) }
        info.splitSourceDirs?.let { paths.addAll(it) }
        return paths
    }

    override fun streamApk(packageName: String?): ParcelFileDescriptor? {
        enforceCaller("BackupRestorePlus.streamApk")
        val path = getApkPaths(packageName).firstOrNull() ?: return null
        return PlusShellUtil.openFileReadOnly(File(path))
    }

    override fun getAppDataSize(packageName: String?): Bundle {
        enforceCaller("BackupRestorePlus.getAppDataSize")
        val bundle = Bundle()
        if (!PlusShellUtil.isValidPackageName(packageName)) return bundle
        val info = runCatching {
            Android17Compat.getApplicationInfo(packageName!!, 0, callingUserId())
        }.getOrNull() ?: return bundle
        val apkSize = info.sourceDir?.let { File(it).length() } ?: 0L
        bundle.putLong("apkBytes", apkSize)
        return bundle
    }

    override fun forceStop(packageName: String?): Boolean {
        enforceCaller("BackupRestorePlus.forceStop")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        val userId = callingUserId()
        runCatching { ActivityManagerApis.forceStopPackageNoThrow(packageName!!, userId) }
        return PlusShellUtil.exec("am", "force-stop", "--user", userId.toString(), packageName!!).isSuccess
    }

    override fun clearAppData(packageName: String?): Boolean {
        enforceCaller("BackupRestorePlus.clearAppData")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        return PlusShellUtil.exec("pm", "clear", "--user", callingUserId().toString(), packageName!!).isSuccess
    }

    override fun backupAppData(
        packageName: String?,
        includeApk: Boolean,
        includeShared: Boolean,
    ): ParcelFileDescriptor? {
        enforceCaller("BackupRestorePlus.backupAppData")
        return null
    }

    override fun restoreAppData(backupStream: ParcelFileDescriptor?): Boolean {
        enforceCaller("BackupRestorePlus.restoreAppData")
        runCatching { backupStream?.close() }
        return false
    }

    override fun backupExternalData(packageName: String?): ParcelFileDescriptor? {
        enforceCaller("BackupRestorePlus.backupExternalData")
        if (!PlusShellUtil.isValidPackageName(packageName)) return null
        val dir = File("/storage/emulated/${callingUserId()}/Android/data/$packageName")
        if (!dir.isDirectory) return null
        return PlusShellUtil.execPipeOutput(listOf("tar", "-cf", "-", "-C", dir.absolutePath, "."))
    }

    override fun restoreExternalData(packageName: String?, tarStream: ParcelFileDescriptor?): Boolean {
        enforceCaller("BackupRestorePlus.restoreExternalData")
        if (!PlusShellUtil.isValidPackageName(packageName) || tarStream == null) {
            runCatching { tarStream?.close() }
            return false
        }
        val dir = File("/storage/emulated/${callingUserId()}/Android/data/$packageName")
        dir.mkdirs()
        return PlusShellUtil.execWithInputPfd(listOf("tar", "-xf", "-", "-C", dir.absolutePath), tarStream).isSuccess
    }

    override fun createInstallSession(packageName: String?): Int {
        enforceCaller("BackupRestorePlus.createInstallSession")
        val cmd = mutableListOf("pm", "install-create", "--user", callingUserId().toString(), "-r")
        if (PlusShellUtil.isValidPackageName(packageName)) {
            cmd.add("-p")
            cmd.add(packageName!!)
        }
        val res = PlusShellUtil.execList(cmd)
        if (!res.isSuccess) return -1
        return Regex("\\[(\\d+)]").find(res.stdout)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
    }

    override fun writeApkToSession(
        sessionId: Int,
        splitName: String?,
        apkData: ParcelFileDescriptor?,
    ): Boolean {
        enforceCaller("BackupRestorePlus.writeApkToSession")
        if (sessionId <= 0 || !PlusShellUtil.isValidSimpleToken(splitName) || apkData == null) {
            runCatching { apkData?.close() }
            return false
        }
        val statSize = runCatching { apkData.statSize }.getOrDefault(-1L)
        val cmd = if (statSize > 0L) {
            listOf("pm", "install-write", "-S", statSize.toString(), sessionId.toString(), splitName!!, "-")
        } else {
            listOf("pm", "install-write", sessionId.toString(), splitName!!, "-")
        }
        return PlusShellUtil.execWithInputPfd(cmd, apkData).isSuccess
    }

    override fun commitInstallSession(sessionId: Int): Boolean {
        enforceCaller("BackupRestorePlus.commitInstallSession")
        if (sessionId <= 0) return false
        return PlusShellUtil.exec("pm", "install-commit", sessionId.toString(), timeoutMs = 60_000L).isSuccess
    }

    override fun abandonInstallSession(sessionId: Int) {
        enforceCaller("BackupRestorePlus.abandonInstallSession")
        if (sessionId <= 0) return
        PlusShellUtil.exec("pm", "install-abandon", sessionId.toString())
    }

    override fun getPermissionState(packageName: String?): List<Bundle> {
        enforceCaller("BackupRestorePlus.getPermissionState")
        if (!PlusShellUtil.isValidPackageName(packageName)) return emptyList()
        val pi = runCatching {
            Android17Compat.getPackageInfo(packageName!!, PackageManager.GET_PERMISSIONS.toLong(), callingUserId())
        }.getOrNull() ?: return emptyList()
        val perms = pi.requestedPermissions ?: return emptyList()
        val flags = pi.requestedPermissionsFlags ?: return emptyList()
        val count = minOf(perms.size, flags.size)
        val out = ArrayList<Bundle>(count)
        for (i in 0 until count) {
            out.add(Bundle().apply {
                putString("permission", perms[i])
                putBoolean("granted", (flags[i] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0)
            })
        }
        return out
    }

    override fun restorePermissions(packageName: String?, permissions: List<Bundle>?): Int {
        enforceCaller("BackupRestorePlus.restorePermissions")
        if (!PlusShellUtil.isValidPackageName(packageName) || permissions.isNullOrEmpty()) return 0
        val userId = callingUserId()
        var restored = 0
        for (entry in permissions) {
            val perm = entry.getString("permission") ?: continue
            if (!PlusShellUtil.isValidPermissionName(perm) || ServerConstants.isApiPermission(perm)) continue
            val granted = entry.getBoolean("granted", false)
            val ok = if (granted) {
                Android17Compat.grantRuntimePermission(packageName!!, perm, userId)
            } else {
                Android17Compat.revokeRuntimePermission(packageName!!, perm, userId)
            }
            if (ok) restored++
        }
        return restored
    }

    override fun isBackupEnabled(): Boolean {
        enforceCaller("BackupRestorePlus.isBackupEnabled")
        val res = PlusShellUtil.exec("bmgr", "enabled")
        return res.isSuccess && res.stdout.contains("currently enabled", ignoreCase = true)
    }

    override fun requestBmgrBackup(packageName: String?): Boolean {
        enforceCaller("BackupRestorePlus.requestBmgrBackup")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        return PlusShellUtil.exec("bmgr", "backupnow", packageName!!, timeoutMs = 60_000L).isSuccess
    }

    override fun listBmgrBackupSets(): List<Bundle> {
        enforceCaller("BackupRestorePlus.listBmgrBackupSets")
        val res = PlusShellUtil.exec("bmgr", "list", "sets")
        if (!res.isSuccess) return emptyList()
        return res.stdout.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { line -> Bundle().apply { putString("entry", line) } }
            .toList()
    }

    override fun getActiveBackupTransport(): String? {
        enforceCaller("BackupRestorePlus.getActiveBackupTransport")
        val res = PlusShellUtil.exec("bmgr", "list", "transports")
        if (!res.isSuccess) return null
        return res.stdout.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("*") }
            ?.removePrefix("*")
            ?.trim()
    }

    override fun dumpSettings(namespace: String?): Bundle {
        enforceCaller("BackupRestorePlus.dumpSettings")
        val bundle = Bundle()
        if (!PlusShellUtil.isValidSettingNamespace(namespace)) return bundle
        val res = PlusShellUtil.exec("settings", "list", namespace!!)
        if (!res.isSuccess) return bundle
        for (line in res.stdout.lineSequence()) {
            val eq = line.indexOf('=')
            if (eq > 0) {
                bundle.putString(line.substring(0, eq), line.substring(eq + 1))
            }
        }
        return bundle
    }

    override fun restoreSettings(namespace: String?, settings: Bundle?): Int {
        enforceCaller("BackupRestorePlus.restoreSettings")
        if (!PlusShellUtil.isValidSettingNamespace(namespace) || settings == null) return 0
        var count = 0
        for (key in settings.keySet()) {
            if (!PlusShellUtil.isValidSettingKey(key)) continue
            val value = settings.getString(key) ?: continue
            if (PlusShellUtil.exec("settings", "put", namespace!!, key, value).isSuccess) {
                count++
            }
        }
        return count
    }

    override fun backupObbData(packageName: String?): ParcelFileDescriptor? {
        enforceCaller("BackupRestorePlus.backupObbData")
        if (!PlusShellUtil.isValidPackageName(packageName)) return null
        val dir = File("/storage/emulated/${callingUserId()}/Android/obb/$packageName")
        if (!dir.isDirectory) return null
        return PlusShellUtil.execPipeOutput(listOf("tar", "-cf", "-", "-C", dir.absolutePath, "."))
    }

    override fun restoreObbData(packageName: String?, tarStream: ParcelFileDescriptor?): Boolean {
        enforceCaller("BackupRestorePlus.restoreObbData")
        if (!PlusShellUtil.isValidPackageName(packageName) || tarStream == null) {
            runCatching { tarStream?.close() }
            return false
        }
        val dir = File("/storage/emulated/${callingUserId()}/Android/obb/$packageName")
        dir.mkdirs()
        return PlusShellUtil.execWithInputPfd(listOf("tar", "-xf", "-", "-C", dir.absolutePath), tarStream).isSuccess
    }

    override fun getPackageMetadata(packageName: String?): Bundle? {
        enforceCaller("BackupRestorePlus.getPackageMetadata")
        if (!PlusShellUtil.isValidPackageName(packageName)) return null
        val pi = runCatching {
            Android17Compat.getPackageInfo(packageName!!, 0, callingUserId())
        }.getOrNull() ?: return null
        val ai = pi.applicationInfo
        return Bundle().apply {
            putString("packageName", pi.packageName)
            putString("versionName", pi.versionName ?: "")
            @Suppress("DEPRECATION")
            putLong("versionCode", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else pi.versionCode.toLong())
            putLong("firstInstallTime", pi.firstInstallTime)
            putLong("lastUpdateTime", pi.lastUpdateTime)
            if (ai != null) {
                putInt("uid", ai.uid)
                putInt("targetSdkVersion", ai.targetSdkVersion)
                putBoolean("enabled", ai.enabled)
                putString("sourceDir", ai.sourceDir ?: "")
                putString("dataDir", ai.dataDir ?: "")
            }
        }
    }

    override fun listApkSplits(packageName: String?): List<Bundle> {
        enforceCaller("BackupRestorePlus.listApkSplits")
        return getApkPaths(packageName).map { path ->
            val f = File(path)
            Bundle().apply {
                putString("name", f.name)
                putString("path", path)
                putLong("size", f.length())
            }
        }
    }

    override fun streamApkSplit(packageName: String?, fileName: String?): ParcelFileDescriptor? {
        enforceCaller("BackupRestorePlus.streamApkSplit")
        if (fileName.isNullOrBlank() || fileName.contains('/') || fileName.contains("..")) return null
        val match = getApkPaths(packageName).firstOrNull { File(it).name == fileName } ?: return null
        return PlusShellUtil.openFileReadOnly(File(match))
    }

    override fun freezeApp(packageName: String?): Boolean {
        enforceCaller("BackupRestorePlus.freezeApp")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        return PlusShellUtil.exec("pm", "disable-user", "--user", callingUserId().toString(), packageName!!).isSuccess
    }

    override fun unfreezeApp(packageName: String?): Boolean {
        enforceCaller("BackupRestorePlus.unfreezeApp")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        return PlusShellUtil.exec("pm", "enable", "--user", callingUserId().toString(), packageName!!).isSuccess
    }

    override fun isAppFrozen(packageName: String?): Boolean {
        enforceCaller("BackupRestorePlus.isAppFrozen")
        if (!PlusShellUtil.isValidPackageName(packageName)) return false
        val info = runCatching {
            Android17Compat.getApplicationInfo(packageName!!, 0, callingUserId())
        }.getOrNull() ?: return false
        return !info.enabled
    }

    override fun insertSmsMessages(messages: List<Bundle>?): Int {
        enforceCaller("BackupRestorePlus.insertSmsMessages")
        return 0
    }

    override fun revokeRuntimePermission(packageName: String?, permission: String?): Boolean {
        enforceCaller("BackupRestorePlus.revokeRuntimePermission")
        if (!PlusShellUtil.isValidPackageName(packageName) || !PlusShellUtil.isValidPermissionName(permission)) {
            return false
        }
        if (ServerConstants.isApiPermission(permission)) return false
        return Android17Compat.revokeRuntimePermission(packageName!!, permission!!, callingUserId())
    }

    override fun grantRuntimePermission(packageName: String?, permission: String?): Boolean {
        enforceCaller("BackupRestorePlus.grantRuntimePermission")
        if (!PlusShellUtil.isValidPackageName(packageName) || !PlusShellUtil.isValidPermissionName(permission)) {
            return false
        }
        if (ServerConstants.isApiPermission(permission)) return false
        return Android17Compat.grantRuntimePermission(packageName!!, permission!!, callingUserId())
    }
}

internal class PrivilegedDataSourceService(
    private val enforceCaller: (String) -> Unit,
) : IPrivilegedDataSource.Stub() {

    override fun screenshotAsPfd(): ParcelFileDescriptor? {
        enforceCaller("PrivilegedDataSource.screenshotAsPfd")
        return PlusShellUtil.execPipeOutput(listOf("screencap", "-p"))
    }

    override fun injectTap(x: Int, y: Int): Boolean {
        enforceCaller("PrivilegedDataSource.injectTap")
        return PlusShellUtil.exec("input", "tap", x.toString(), y.toString()).isSuccess
    }

    override fun injectText(text: String?): Boolean {
        enforceCaller("PrivilegedDataSource.injectText")
        if (text == null) return false
        val escaped = text.replace(" ", "%s")
        return PlusShellUtil.exec("input", "text", escaped).isSuccess
    }

    override fun injectSwipe(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Int): Boolean {
        enforceCaller("PrivilegedDataSource.injectSwipe")
        return PlusShellUtil.exec(
            "input", "swipe",
            startX.toString(), startY.toString(),
            endX.toString(), endY.toString(),
            durationMs.coerceIn(1, 30_000).toString()
        ).isSuccess
    }

    override fun injectKeyEvent(keyCode: Int): Boolean {
        enforceCaller("PrivilegedDataSource.injectKeyEvent")
        return PlusShellUtil.exec("input", "keyevent", keyCode.toString()).isSuccess
    }

    override fun getSmsMessages(folder: String?, maxCount: Int): List<Bundle> {
        enforceCaller("PrivilegedDataSource.getSmsMessages")
        return emptyList()
    }

    override fun sendSms(recipient: String?, body: String?): Boolean {
        enforceCaller("PrivilegedDataSource.sendSms")
        return false
    }

    override fun getContacts(maxCount: Int): List<Bundle> {
        enforceCaller("PrivilegedDataSource.getContacts")
        return emptyList()
    }

    override fun getCallLog(maxCount: Int): List<Bundle> {
        enforceCaller("PrivilegedDataSource.getCallLog")
        return emptyList()
    }

    override fun getPhoneInfo(): Bundle {
        enforceCaller("PrivilegedDataSource.getPhoneInfo")
        return Bundle().apply {
            putString("model", Build.MODEL)
            putString("manufacturer", Build.MANUFACTURER)
            putString("brand", Build.BRAND)
            putString("device", Build.DEVICE)
            putString("release", Build.VERSION.RELEASE)
            putInt("sdkInt", Build.VERSION.SDK_INT)
        }
    }

    override fun getCalendarEvents(maxCount: Int): List<Bundle> {
        enforceCaller("PrivilegedDataSource.getCalendarEvents")
        return emptyList()
    }

    override fun getAccounts(): List<Bundle> {
        enforceCaller("PrivilegedDataSource.getAccounts")
        return emptyList()
    }

    override fun getLastKnownLocation(): Bundle? {
        enforceCaller("PrivilegedDataSource.getLastKnownLocation")
        return null
    }

    override fun setAppOpsMode(packageName: String?, op: String?, mode: String?): Boolean {
        enforceCaller("PrivilegedDataSource.setAppOpsMode")
        if (!PlusShellUtil.isValidPackageName(packageName) ||
            !PlusShellUtil.isValidSimpleToken(op) ||
            !PlusShellUtil.isValidSimpleToken(mode)
        ) {
            return false
        }
        val userId = UserHandleCompat.getUserId(Binder.getCallingUid())
        return PlusShellUtil.exec("appops", "set", "--user", userId.toString(), packageName!!, op!!, mode!!).isSuccess
    }

    override fun getAppOpsMode(packageName: String?, op: String?): String? {
        enforceCaller("PrivilegedDataSource.getAppOpsMode")
        if (!PlusShellUtil.isValidPackageName(packageName) || !PlusShellUtil.isValidSimpleToken(op)) {
            return null
        }
        val userId = UserHandleCompat.getUserId(Binder.getCallingUid())
        val res = PlusShellUtil.exec("appops", "get", "--user", userId.toString(), packageName!!, op!!)
        return if (res.isSuccess) res.stdout.trim() else null
    }

    override fun dismissKeyguard(): Boolean {
        enforceCaller("PrivilegedDataSource.dismissKeyguard")
        return PlusShellUtil.exec("wm", "dismiss-keyguard").isSuccess
    }

    override fun getSavedWifiNetworks(): List<Bundle> {
        enforceCaller("PrivilegedDataSource.getSavedWifiNetworks")
        val res = PlusShellUtil.exec("cmd", "wifi", "list-networks")
        if (!res.isSuccess) return emptyList()
        return res.stdout.lineSequence()
            .drop(1)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { line -> Bundle().apply { putString("network", line) } }
            .toList()
    }

    override fun getClipboard(): String? {
        enforceCaller("PrivilegedDataSource.getClipboard")
        val res = PlusShellUtil.exec("cmd", "clipboard", "get-text")
        return if (res.isSuccess) res.stdout else null
    }

    override fun setClipboard(text: String?): Boolean {
        enforceCaller("PrivilegedDataSource.setClipboard")
        if (text == null) return false
        return PlusShellUtil.exec("cmd", "clipboard", "set-text", text).isSuccess
    }

    override fun getNotifications(): String? {
        enforceCaller("PrivilegedDataSource.getNotifications")
        val res = PlusShellUtil.exec("dumpsys", "notification", "--noredact")
        return if (res.isSuccess) res.stdout else null
    }
}

internal class AICorePlusService(
    private val enforceCaller: (String) -> Unit,
) : IAICorePlus.Stub() {

    @Volatile
    private var bridge: IAIAutomationBridge? = null

    fun setAutomationBridge(automationBridge: IAIAutomationBridge?) {
        bridge = automationBridge
    }

    override fun getPixelColor(x: Int, y: Int): Int {
        enforceCaller("AICorePlus.getPixelColor")
        return runCatching { bridge?.getPixelColor(x, y) }.getOrNull() ?: 0
    }

    override fun scheduleNPULoad(taskData: Bundle?): Bundle {
        enforceCaller("AICorePlus.scheduleNPULoad")
        return Bundle().apply { putBoolean("scheduled", false) }
    }

    override fun captureLayer(layerId: Int): Bitmap? {
        enforceCaller("AICorePlus.captureLayer")
        return runCatching { bridge?.captureLayer(layerId) }.getOrNull()
    }

    override fun getSystemContext(): Bundle {
        enforceCaller("AICorePlus.getSystemContext")
        return Bundle().apply {
            putInt("sdkInt", Build.VERSION.SDK_INT)
            putString("model", Build.MODEL)
            putInt("serverUid", Process.myUid())
            putInt("serverPid", Process.myPid())
        }
    }

    override fun simulateTouch(x: Float, y: Float): Boolean {
        enforceCaller("AICorePlus.simulateTouch")
        val handled = runCatching { bridge?.simulateTouch(x, y) }.getOrNull()
        if (handled == true) return true
        return PlusShellUtil.exec("input", "tap", x.toInt().toString(), y.toInt().toString()).isSuccess
    }

    override fun simulateSwipe(x1: Float, y1: Float, x2: Float, y2: Float, duration: Int): Boolean {
        enforceCaller("AICorePlus.simulateSwipe")
        val handled = runCatching { bridge?.simulateSwipe(x1, y1, x2, y2, duration) }.getOrNull()
        if (handled == true) return true
        return PlusShellUtil.exec(
            "input", "swipe",
            x1.toInt().toString(), y1.toInt().toString(),
            x2.toInt().toString(), y2.toInt().toString(),
            duration.coerceIn(1, 30_000).toString()
        ).isSuccess
    }

    override fun simulateText(text: String?): Boolean {
        enforceCaller("AICorePlus.simulateText")
        if (text == null) return false
        val handled = runCatching { bridge?.simulateText(text) }.getOrNull()
        if (handled == true) return true
        return PlusShellUtil.exec("input", "text", text.replace(" ", "%s")).isSuccess
    }

    override fun getWindowHierarchy(): String? {
        enforceCaller("AICorePlus.getWindowHierarchy")
        val fromBridge = runCatching { bridge?.windowHierarchy }.getOrNull()
        if (!fromBridge.isNullOrEmpty()) return fromBridge
        val res = PlusShellUtil.exec("uiautomator", "dump", "/dev/tty")
        return if (res.isSuccess) res.stdout else null
    }

    override fun getServerStats(): Bundle {
        enforceCaller("AICorePlus.getServerStats")
        val rt = Runtime.getRuntime()
        return Bundle().apply {
            putInt("pid", Process.myPid())
            putInt("uid", Process.myUid())
            putLong("totalMemory", rt.totalMemory())
            putLong("freeMemory", rt.freeMemory())
            putLong("maxMemory", rt.maxMemory())
        }
    }
}

internal class ContinuityBridgeService(
    private val enforceCaller: (String) -> Unit,
) : IContinuityBridge.Stub() {

    private val listeners = CopyOnWriteArrayList<IBinder>()

    override fun syncData(targetDeviceId: String?, key: String?, data: Bundle?): Boolean {
        enforceCaller("ContinuityBridge.syncData")
        return false
    }

    override fun registerContinuityListener(listener: IBinder?) {
        enforceCaller("ContinuityBridge.registerContinuityListener")
        if (listener != null && listener !in listeners) {
            listeners.add(listener)
        }
    }

    override fun listEligibleDevices(): List<String> {
        enforceCaller("ContinuityBridge.listEligibleDevices")
        return emptyList()
    }

    override fun requestHandoff(targetDeviceId: String?, taskState: Bundle?): Boolean {
        enforceCaller("ContinuityBridge.requestHandoff")
        return false
    }
}

internal class VirtualMachineManagerService(
    private val enforceCaller: (String) -> Unit,
) : IVirtualMachineManager.Stub() {

    override fun create(name: String?, config: Bundle?): Boolean {
        enforceCaller("VirtualMachineManager.create")
        return false
    }

    override fun start(name: String?): Boolean {
        enforceCaller("VirtualMachineManager.start")
        return false
    }

    override fun stop(name: String?): Boolean {
        enforceCaller("VirtualMachineManager.stop")
        return false
    }

    override fun delete(name: String?): Boolean {
        enforceCaller("VirtualMachineManager.delete")
        return false
    }

    override fun getStatus(name: String?): String {
        enforceCaller("VirtualMachineManager.getStatus")
        return "UNAVAILABLE"
    }

    override fun list(): List<String> {
        enforceCaller("VirtualMachineManager.list")
        return emptyList()
    }
}

internal class ApkPatcherService(
    private val enforceCaller: (String) -> Unit,
) : IApkPatcher.Stub() {

    override fun prepareTempDebug(packageName: String?): Boolean {
        enforceCaller("ApkPatcher.prepareTempDebug")
        return false
    }

    override fun streamDataDir(packageName: String?): ParcelFileDescriptor? {
        enforceCaller("ApkPatcher.streamDataDir")
        return null
    }

    override fun restoreDataDir(packageName: String?, tarStream: ParcelFileDescriptor?): Boolean {
        enforceCaller("ApkPatcher.restoreDataDir")
        runCatching { tarStream?.close() }
        return false
    }

    override fun restoreOriginal(packageName: String?): Boolean {
        enforceCaller("ApkPatcher.restoreOriginal")
        return false
    }

    override fun streamOriginalApk(packageName: String?): ParcelFileDescriptor? {
        enforceCaller("ApkPatcher.streamOriginalApk")
        if (!PlusShellUtil.isValidPackageName(packageName)) return null
        val userId = UserHandleCompat.getUserId(Binder.getCallingUid())
        val info = runCatching { Android17Compat.getApplicationInfo(packageName!!, 0, userId) }.getOrNull()
            ?: return null
        val path = info.sourceDir ?: return null
        return PlusShellUtil.openFileReadOnly(File(path))
    }

    override fun isTempDebugging(packageName: String?): Boolean {
        enforceCaller("ApkPatcher.isTempDebugging")
        return false
    }

    override fun cleanupAllTempDebug() {
        enforceCaller("ApkPatcher.cleanupAllTempDebug")
    }
}
