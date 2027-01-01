package moe.shizuku.manager.authorization

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import moe.shizuku.manager.BuildConfig
import moe.shizuku.manager.Manifest
import moe.shizuku.manager.utils.Logger.Companion.LOGGER
import moe.shizuku.manager.utils.ShizukuSystemApis
import rikka.shizuku.server.ServerConstants
import rikka.parcelablelist.ParcelableListSlice
import rikka.shizuku.Shizuku
import java.util.*
import java.util.concurrent.CopyOnWriteArraySet

/** One process that attached to the Shizuku service. */
data class ClientProcessInfo(
    val uid: Int,
    val pid: Int,
    val packageName: String,
    val apiVersion: Int,
    val allowed: Boolean
)

object AuthorizationManager {

    private const val FLAG_ALLOWED = 1 shl 1
    private const val FLAG_DENIED = 1 shl 2
    private const val MASK_PERMISSION = FLAG_ALLOWED or FLAG_DENIED

    private val observerListeners = CopyOnWriteArraySet<(Int) -> Unit>()
    private val observerLock = Any()
    @Volatile
    private var observerRegistered = false
    @Volatile
    private var binderHooksInstalled = false

    private val localObserverBinder: Binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == ServerConstants.MANAGER_OBSERVER_TRANSACTION_ON_CHANGED) {
                val events = data.readInt()
                for (listener in observerListeners) {
                    runCatching { listener(events) }
                }
                return true
            }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private fun ensureBinderHooksInstalled() {
        if (binderHooksInstalled) return
        synchronized(observerLock) {
            if (binderHooksInstalled) return
            binderHooksInstalled = true
            Shizuku.addBinderDeadListener {
                observerRegistered = false
            }
            Shizuku.addBinderReceivedListenerSticky {
                if (observerListeners.isNotEmpty()) {
                    ensureObserverRegistered()
                }
            }
        }
    }

    private fun ensureObserverRegistered() {
        val binder = Shizuku.getBinder() ?: return
        synchronized(observerLock) {
            if (observerRegistered || observerListeners.isEmpty()) return
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken("moe.shizuku.server.IShizukuService")
                data.writeStrongBinder(localObserverBinder)
                val handled = binder.transact(
                    ServerConstants.BINDER_TRANSACTION_registerManagerObserver, data, reply, 0
                )
                if (handled && reply.dataSize() > 0) {
                    reply.readException()
                    observerRegistered = reply.readInt() == 1
                }
            } catch (e: Throwable) {
                LOGGER.w(e, "registerManagerObserver")
            } finally {
                reply.recycle()
                data.recycle()
            }
        }
    }

    private fun unregisterObserverIfIdle() {
        synchronized(observerLock) {
            if (!observerRegistered || observerListeners.isNotEmpty()) return
            observerRegistered = false
            val binder = Shizuku.getBinder() ?: return
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken("moe.shizuku.server.IShizukuService")
                data.writeStrongBinder(localObserverBinder)
                binder.transact(
                    ServerConstants.BINDER_TRANSACTION_unregisterManagerObserver, data, reply, IBinder.FLAG_ONEWAY
                )
            } catch (_: Throwable) {
            } finally {
                reply.recycle()
                data.recycle()
            }
        }
    }

    fun addObserver(listener: (Int) -> Unit) {
        ensureBinderHooksInstalled()
        observerListeners.add(listener)
        ensureObserverRegistered()
    }

    fun removeObserver(listener: (Int) -> Unit) {
        observerListeners.remove(listener)
        if (observerListeners.isEmpty()) {
            unregisterObserverIfIdle()
        }
    }

    private fun getApplications(userId: Int): List<PackageInfo> {
        val binder = Shizuku.getBinder() ?: throw IllegalStateException("Binder is not received")
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken("moe.shizuku.server.IShizukuService")
            data.writeInt(userId)
            try {
                binder.transact(ServerConstants.BINDER_TRANSACTION_getApplications, data, reply, 0)
            } catch (e: Throwable) {
                throw RuntimeException(e)
            }
            reply.readException()
            @Suppress("UNCHECKED_CAST")
            (ParcelableListSlice.CREATOR.createFromParcel(reply) as ParcelableListSlice<PackageInfo>).list.orEmpty()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    fun getPackages(exclude: List<String> = emptyList<String>()): List<PackageInfo> {
        val packages: MutableList<PackageInfo> = ArrayList()
        if (Shizuku.isPreV11() || (Shizuku.getVersion() == 11 && Shizuku.getServerPatchVersion() < 3)) {
            val allPackages: MutableList<PackageInfo> = ArrayList()
            for (user in ShizukuSystemApis.getUsers(useCache = false)) {
                try {
                    allPackages.addAll(ShizukuSystemApis.getInstalledPackages((PackageManager.GET_META_DATA or PackageManager.GET_PERMISSIONS).toLong(), user.id))
                } catch (e: Throwable) {
                    LOGGER.w(e, "getInstalledPackages")
                }
            }
            for (pi in allPackages) {
                if (pi.packageName in exclude) continue
                if (pi.applicationInfo?.metaData?.getBoolean("moe.shizuku.client.V3_SUPPORT") != true) continue
                if (pi.requestedPermissions?.contains(Manifest.permission.API_V23) != true) continue

                packages.add(pi)
            }
        } else {
            val apps = getApplications(-1)
            when (exclude.size) {
                0 -> return apps
                1 -> {
                    val excludedPkg = exclude[0]
                    val filtered = ArrayList<PackageInfo>(apps.size)
                    for (pi in apps) {
                        if (pi.packageName != excludedPkg) filtered.add(pi)
                    }
                    return filtered
                }
                else -> {
                    val excluded = exclude.toHashSet()
                    val filtered = ArrayList<PackageInfo>(apps.size)
                    for (pi in apps) {
                        if (pi.packageName !in excluded) filtered.add(pi)
                    }
                    return filtered
                }
            }
        }
        return packages
    }

    /**
     * The processes of [uids] that are attached to the service right now.
     *
     * This is the list behind the expandable rows in the Apps screen. It is not a list of
     * every process the app has running, and it does not persist anything.
     */
    fun getClientProcesses(uids: IntArray): List<ClientProcessInfo> {
        if (uids.isEmpty()) return emptyList()
        val binder = Shizuku.getBinder() ?: return emptyList()

        getClientProcessesCompact(binder, uids)?.let { return it }

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken("moe.shizuku.server.IShizukuService")
            data.writeInt(uids.size)
            data.writeIntArray(uids)
            binder.transact(
                ServerConstants.BINDER_TRANSACTION_getClientProcesses, data, reply, 0
            )
            reply.readException()
            @Suppress("UNCHECKED_CAST")
            val slice = ParcelableListSlice.CREATOR.createFromParcel(reply) as ParcelableListSlice<Bundle>
            val list = slice.list.orEmpty()
            val out = ArrayList<ClientProcessInfo>(list.size)
            for (bundle in list) {
                val pid = bundle.getInt(ServerConstants.KEY_CLIENT_PROCESS_PID, 0)
                if (pid <= 0) continue
                out.add(
                    ClientProcessInfo(
                        uid = bundle.getInt(ServerConstants.KEY_CLIENT_PROCESS_UID, 0),
                        pid = pid,
                        packageName = bundle.getString(ServerConstants.KEY_CLIENT_PROCESS_PACKAGE) ?: "",
                        apiVersion = bundle.getInt(ServerConstants.KEY_CLIENT_PROCESS_API_VERSION, 0),
                        allowed = bundle.getBoolean(ServerConstants.KEY_CLIENT_PROCESS_ALLOWED, false)
                    )
                )
            }
            out
        } catch (e: Throwable) {
            LOGGER.w(e, "getClientProcesses")
            emptyList()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun getClientProcessesCompact(binder: android.os.IBinder, uids: IntArray): List<ClientProcessInfo>? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken("moe.shizuku.server.IShizukuService")
            data.writeInt(uids.size)
            data.writeIntArray(uids)
            val handled = binder.transact(
                ServerConstants.BINDER_TRANSACTION_getClientProcessesCompact, data, reply, 0
            )
            if (!handled || reply.dataSize() == 0) {
                return null
            }
            reply.readException()
            val count = reply.readInt()
            if (count <= 0) {
                return emptyList()
            }
            val result = ArrayList<ClientProcessInfo>(count.coerceAtMost(256))
            for (i in 0 until count) {
                val uid = reply.readInt()
                val pid = reply.readInt()
                val pkg = reply.readString() ?: ""
                val apiVersion = reply.readInt()
                val allowed = reply.readInt() != 0
                if (pid > 0) {
                    result.add(ClientProcessInfo(uid, pid, pkg, apiVersion, allowed))
                }
            }
            result
        } catch (e: Throwable) {
            LOGGER.w(e, "getClientProcessesCompact")
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /** Stops one attached client process. The app itself is not force-stopped. */
    fun stopClientProcess(uid: Int, pid: Int): Boolean {
        if (pid <= 0) return false
        val binder = Shizuku.getBinder() ?: return false

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken("moe.shizuku.server.IShizukuService")
            data.writeInt(uid)
            data.writeInt(pid)
            binder.transact(
                ServerConstants.BINDER_TRANSACTION_stopClientProcess, data, reply, 0
            )
            reply.readException()
            reply.readInt() == 1
        } catch (e: Throwable) {
            LOGGER.w(e, "stopClientProcess")
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    /**
     * Batch-resolves which packages in [packages] currently hold Shizuku permission using a single
     * server transaction on supported servers, falling back to per-UID queries on legacy servers.
     */
    fun grantedKeys(packages: List<PackageInfo>, rowKey: (PackageInfo) -> String): Set<String> {
        if (packages.isEmpty()) return emptySet()
        if (!Shizuku.isPreV11()) {
            val binder = Shizuku.getBinder()
            if (binder != null) {
                val uids = IntArray(packages.size)
                for (i in packages.indices) {
                    uids[i] = packages[i].applicationInfo?.uid ?: -1
                }
                val flags = getFlagsForUids(binder, uids)
                if (flags != null && flags.size == packages.size) {
                    val out = HashSet<String>(packages.size)
                    for (i in packages.indices) {
                        if ((flags[i] and FLAG_ALLOWED) == FLAG_ALLOWED) {
                            out.add(rowKey(packages[i]))
                        }
                    }
                    return out
                }
            }
        }
        val out = HashSet<String>(packages.size)
        for (pi in packages) {
            val uid = pi.applicationInfo?.uid ?: continue
            if (runCatching { granted(pi.packageName, uid) }.getOrDefault(false)) {
                out.add(rowKey(pi))
            }
        }
        return out
    }

    private fun getFlagsForUids(binder: android.os.IBinder, uids: IntArray): IntArray? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken("moe.shizuku.server.IShizukuService")
            data.writeInt(MASK_PERMISSION)
            data.writeInt(uids.size)
            data.writeIntArray(uids)
            val handled = binder.transact(
                ServerConstants.BINDER_TRANSACTION_getFlagsForUids, data, reply, 0
            )
            if (!handled || reply.dataSize() == 0) {
                return null
            }
            reply.readException()
            reply.createIntArray()
        } catch (e: Throwable) {
            LOGGER.w(e, "getFlagsForUids")
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    fun granted(packageName: String, uid: Int): Boolean {
        return if (Shizuku.isPreV11()) {
            ShizukuSystemApis.checkPermission(Manifest.permission.API_V23, packageName, uid / 100000) == PackageManager.PERMISSION_GRANTED
        } else {
            (Shizuku.getFlagsForUid(uid, MASK_PERMISSION) and FLAG_ALLOWED) == FLAG_ALLOWED
        }
    }

    fun grant(packageName: String, uid: Int) {
        // Before Shizuku 11 the change goes through a helper that does nothing when the server is
        // not running. The history records a change only when it was actually made, so a grant
        // that never reached the system leaves no line. The newer path throws on failure.
        val ran = if (Shizuku.isPreV11()) {
            ShizukuSystemApis.grantRuntimePermission(packageName, Manifest.permission.API_V23, uid / 100000)
        } else {
            Shizuku.updateFlagsForUid(uid, MASK_PERMISSION, FLAG_ALLOWED)
            true
        }
        if (ran) PermissionHistoryLog.record(uid, packageName, PermissionAction.GRANTED)
    }

    fun revoke(packageName: String, uid: Int) {
        val ran = if (Shizuku.isPreV11()) {
            ShizukuSystemApis.revokeRuntimePermission(packageName, Manifest.permission.API_V23, uid / 100000)
        } else {
            Shizuku.updateFlagsForUid(uid, MASK_PERMISSION, 0)
            true
        }
        if (ran) PermissionHistoryLog.record(uid, packageName, PermissionAction.REVOKED)
    }
}
