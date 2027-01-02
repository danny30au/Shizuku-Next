package moe.shizuku.manager.manage

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.os.SystemClock
import java.lang.ref.SoftReference
import java.util.Collections
import moe.shizuku.manager.ktx.getPackageInfoCompat
import moe.shizuku.manager.ktx.queryIntentActivitiesCompat
import moe.shizuku.manager.utils.Diag
import moe.shizuku.manager.utils.ShizukuStateMachine
import moe.shizuku.manager.utils.ShizukuSystemApis
import moe.shizuku.manager.utils.UserHandleCompat
import moe.shizuku.manager.utils.runShellCommand

/**
 * Every installed package, asked of whichever side can answer.
 *
 * The app's own package manager is not a complete answer, and it fails quietly: from Android 11 a
 * package this app has not named in advance is invisible to it, so `getInstalledPackages` returns
 * a list that simply does not contain some of what is installed. On the device this was written
 * for that was 39 user-installed apps missing while every system package was present - a list
 * that looks fine and is wrong, on a screen whose whole job is to enumerate what is installed.
 *
 * The shell has no such filter, and this app is already holding one, so the list is asked for
 * there first. That is the same route the Apps tab takes for its own listing, and the same one
 * [ShizukuSystemApis] uses to reach `IPackageManager` at all.
 *
 * The local package manager is the fallback rather than the starting point: on a phone with no
 * Shizuku running there is nothing else, and a short list beats no list.
 */
/**
 * A package that is not installed, tagged with the user it is gone from.
 *
 * A removed package has no application record, so it has no uid to tell a work copy from the
 * owner's. The tag is what keys the row, filters its profile, and opens the right detail screen.
 */
class RemovedPackageInfo(val removedUser: Int) : PackageInfo()

object InstalledPackages {

    private const val TAG = "InstalledPackages"
    private const val CACHE_TTL_MS = 20_000L
    private const val MAX_CACHED_FLAGS = 2

    private class CachedPackages(
        val cachedAt: Long,
        private val strongList: List<PackageInfo>?,
        private val softList: SoftReference<List<PackageInfo>>?
    ) {
        fun get(): List<PackageInfo>? = strongList ?: softList?.get()
    }
    private data class CachedLaunchables(val cachedAt: Long, val keys: Set<String>)

    private val cacheLock = Any()
    private val shellFetchLock = Any()
    private val launchableFetchLock = Any()
    private val packagesCache = HashMap<Int, CachedPackages>(4)
    private var launchableCache: CachedLaunchables? = null
    private var launchableKeysCache: CachedLaunchables? = null

    private fun pruneExpiredPackagesLocked(now: Long) {
        if (packagesCache.isEmpty()) return
        val it = packagesCache.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next().value
            if (now - entry.cachedAt > CACHE_TTL_MS || entry.get() == null) {
                it.remove()
            }
        }
    }

    fun invalidateCache() {
        synchronized(cacheLock) {
            packagesCache.clear()
            launchableCache = null
            launchableKeysCache = null
        }
    }

    /**
     * The installed packages matching [flags] for every Android user, from the shell when it is
     * up. This is the list every screen uses.
     *
     * A work profile is a second Android user, and its apps are not in the current user's list:
     * `getInstalledPackages` asked for [UserHandleCompat.myUserId] returned the owner's apps only,
     * which is why every list but the firewall showed no work apps. A work profile can also hold
     * the same package name as the owner, so the rows are keyed by the uid as well as the name.
     *
     * A shell that answers with nothing is treated as a shell that could not answer, not as a
     * device with nothing installed, which is why the fallback looks at both - the two are the
     * same answer from this side and only one of them is true. The fallback is this app's own
     * package manager, which can only see the current user, because there is nothing else to ask.
     */
    fun all(context: Context, flags: Int): List<PackageInfo> {
        val fromShell = shellAllUsers(flags)
        if (fromShell.isNotEmpty()) return fromShell

        Diag.info(TAG, "no shell to list the packages, asking this app's own")

        return runCatching { context.packageManager.getInstalledPackages(flags) }
            .onFailure { Diag.warn(TAG, "this app could not list the packages either") }
            .getOrDefault(emptyList())
    }

    /** Kept for the firewall, which asked for every user before the rest of the screens did. */
    fun allUsers(context: Context, flags: Int): List<PackageInfo> = all(context, flags)

    /** Every user's packages, deduplicated by the uid that tells two copies of an app apart. */
    private fun shellAllUsers(flags: Int): List<PackageInfo> {
        if (!ShizukuStateMachine.isRunning()) return emptyList()

        val now = SystemClock.elapsedRealtime()
        synchronized(cacheLock) {
            pruneExpiredPackagesLocked(now)
            val cached = packagesCache[flags]?.get()
            if (cached != null) {
                return cached
            }
        }

        synchronized(shellFetchLock) {
            val checkNow = SystemClock.elapsedRealtime()
            synchronized(cacheLock) {
                pruneExpiredPackagesLocked(checkNow)
                val cached = packagesCache[flags]?.get()
                if (cached != null) {
                    return cached
                }
            }

            val users = ShizukuSystemApis.getUsers()
            val multiUser = users.size > 1
            val seen = if (multiUser) HashSet<String>(512) else null
            val packages = ArrayList<PackageInfo>(256)
            for (user in users) {
                val raw = ShizukuSystemApis.getInstalledPackagesAsShell(flags.toLong(), user.id)
                packages.ensureCapacity(packages.size + raw.size)
                for (pi in raw) {
                    val uid = pi.applicationInfo?.uid
                    if (uid == null) {
                        // A package with no application record is one that was removed. It has no
                        // uid, so the user it was removed from is carried on the row instead.
                        val removed = RemovedPackageInfo(user.id)
                        removed.packageName = pi.packageName
                        removed.versionName = pi.versionName
                        removed.versionCode = pi.versionCode
                        removed.firstInstallTime = pi.firstInstallTime
                        removed.lastUpdateTime = pi.lastUpdateTime
                        if (seen == null || seen.add("${pi.packageName}#removed@${user.id}")) {
                            packages += removed
                        }
                        continue
                    }
                    if (seen == null || seen.add("${pi.packageName}#$uid")) {
                        packages += pi
                    }
                }
            }

            if (packages.isNotEmpty()) {
                val snapshot = Collections.unmodifiableList(packages)
                val cachedAt = SystemClock.elapsedRealtime()
                val entry = if (flags == 0) {
                    CachedPackages(cachedAt, snapshot, null)
                } else {
                    // Heavy flag queries (e.g. GET_ACTIVITIES) can retain tens of megabytes;
                    // keep them softly referenced so ART can reclaim them under memory pressure.
                    CachedPackages(cachedAt, null, SoftReference(snapshot))
                }
                synchronized(cacheLock) {
                    pruneExpiredPackagesLocked(cachedAt)
                    if (!packagesCache.containsKey(flags) && packagesCache.size >= MAX_CACHED_FLAGS) {
                        val oldestKey = packagesCache.minByOrNull { it.value.cachedAt }?.key
                        if (oldestKey != null) packagesCache.remove(oldestKey)
                    }
                    packagesCache[flags] = entry
                }
                return snapshot
            }
            return packages
        }
    }

    /**
     * One package, or null when neither side knows it.
     *
     * For the callers that already have a package name - the detail screens - and need its record
     * rather than the whole list.
     */
    fun one(
        context: Context,
        packageName: String,
        flags: Int,
        userId: Int = UserHandleCompat.myUserId()
    ): PackageInfo? {
        val fromShell = ShizukuSystemApis.getPackageInfoAsShell(
            packageName, flags.toLong(), userId
        )
        if (fromShell != null) return fromShell

        // The local package manager only knows the user this process runs as.
        if (userId != UserHandleCompat.myUserId()) return null
        return runCatching { context.packageManager.getPackageInfoCompat(packageName, flags.toLong()) }.getOrNull()
    }

    /**
     * The categories that count as something in the launcher.
     *
     * Leanback as well as the phone's own, because a television's list is empty without it and
     * this app runs there too.
     */
    private val LauncherCategories = listOf(
        Intent.CATEGORY_LAUNCHER,
        Intent.CATEGORY_LEANBACK_LAUNCHER
    )

    private fun queryLauncherPackagesViaBinder(
        userId: Int,
        targetPackage: String? = null
    ): List<String>? {
        val found = ArrayList<String>()
        var readAny = false
        for (category in LauncherCategories) {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(category)
            if (targetPackage != null) intent.setPackage(targetPackage)
            val resolved = ShizukuSystemApis.queryIntentActivitiesAsShellOrNull(intent, 0L, userId)
                ?: continue
            readAny = true
            for (ri in resolved) {
                val pkg = ri.activityInfo?.packageName ?: ri.resolvePackageName
                if (!pkg.isNullOrEmpty()) {
                    found += pkg
                }
            }
        }
        return if (readAny) found else null
    }

    private fun readLaunchablesForUser(userId: Int): List<String>? {
        queryLauncherPackagesViaBinder(userId)?.let { return it }

        val found = ArrayList<String>()
        var readAny = false
        for (category in LauncherCategories) {
            val command = "cmd package query-activities --brief" +
                " -a android.intent.action.MAIN -c $category --user $userId"
            val output = runShellCommand(command)
            if (output == null) {
                Diag.warn(TAG, "no launcher entries for user $userId from $category")
                continue
            }
            readAny = true
            for (line in output.lineSequence()) {
                val trimmed = line.trim()
                val slash = trimmed.indexOf('/')
                if (slash > 0) {
                    val pkg = trimmed.substring(0, slash)
                    if (pkg.isNotEmpty()) {
                        found += pkg
                    }
                }
            }
        }
        return if (readAny) found else null
    }

    /**
     * The packages with something in the launcher, or null when there is no shell to ask.
     */
    fun launchable(): Set<String>? {
        if (!ShizukuStateMachine.isRunning()) return null

        val now = SystemClock.elapsedRealtime()
        synchronized(cacheLock) {
            val cached = launchableCache
            if (cached != null && now - cached.cachedAt <= CACHE_TTL_MS) {
                return cached.keys
            }
        }

        synchronized(launchableFetchLock) {
            val checkNow = SystemClock.elapsedRealtime()
            synchronized(cacheLock) {
                val cached = launchableCache
                if (cached != null && checkNow - cached.cachedAt <= CACHE_TTL_MS) {
                    return cached.keys
                }
            }

            val pkgs = readLaunchablesForUser(UserHandleCompat.myUserId()) ?: return null
            val snapshot = Collections.unmodifiableSet(pkgs.toHashSet())
            synchronized(cacheLock) {
                launchableCache = CachedLaunchables(SystemClock.elapsedRealtime(), snapshot)
            }
            return snapshot
        }
    }

    /**
     * The launcher entries of every user, keyed the way a stored mode is keyed.
     */
    fun launchableKeys(): Set<String>? {
        if (!ShizukuStateMachine.isRunning()) return null

        val now = SystemClock.elapsedRealtime()
        synchronized(cacheLock) {
            val cached = launchableKeysCache
            if (cached != null && now - cached.cachedAt <= CACHE_TTL_MS) {
                return cached.keys
            }
        }

        synchronized(launchableFetchLock) {
            val checkNow = SystemClock.elapsedRealtime()
            var myUserCached: Set<String>? = null
            synchronized(cacheLock) {
                val cached = launchableKeysCache
                if (cached != null && checkNow - cached.cachedAt <= CACHE_TTL_MS) {
                    return cached.keys
                }
                val own = launchableCache
                if (own != null && checkNow - own.cachedAt <= CACHE_TTL_MS) {
                    myUserCached = own.keys
                }
            }

            val myUserId = UserHandleCompat.myUserId()
            val users = ShizukuSystemApis.getUsers()
            // Fast path: single-user device whose primary-user launchables are already warm.
            if (users.size == 1 && users[0].id == myUserId && myUserCached != null) {
                val snapshot = myUserCached!!
                synchronized(cacheLock) {
                    launchableKeysCache = CachedLaunchables(SystemClock.elapsedRealtime(), snapshot)
                }
                return snapshot
            }

            val found = HashSet<String>(128)
            var myUserSet: HashSet<String>? = null
            var readAny = false
            for (user in users) {
                if (user.id == myUserId && myUserCached != null) {
                    readAny = true
                    found.addAll(myUserCached!!)
                    continue
                }
                val pkgs = readLaunchablesForUser(user.id) ?: continue
                readAny = true
                if (user.id == myUserId) {
                    val ownSet = HashSet<String>(pkgs.size)
                    for (pkg in pkgs) {
                        ownSet.add(pkg)
                        found.add(pkg)
                    }
                    myUserSet = ownSet
                } else {
                    for (pkg in pkgs) {
                        found.add(FirewallKey.of(user.id, pkg))
                    }
                }
            }

            if (!readAny) return null
            val snapshot = Collections.unmodifiableSet(found)
            val ownSnapshot = myUserSet?.let { Collections.unmodifiableSet(it) }
            val cachedAt = SystemClock.elapsedRealtime()
            synchronized(cacheLock) {
                launchableKeysCache = CachedLaunchables(cachedAt, snapshot)
                if (ownSnapshot != null) {
                    launchableCache = CachedLaunchables(cachedAt, ownSnapshot)
                }
            }
            return snapshot
        }
    }

    /**
     * Checks whether a single ([userId], [packageName]) has a launcher activity without scanning
     * every user when the full cache is not already warm.
     */
    fun hasLauncher(context: Context, packageName: String, userId: Int): Boolean {
        val now = SystemClock.elapsedRealtime()
        synchronized(cacheLock) {
            val cached = launchableKeysCache
            if (cached != null && now - cached.cachedAt <= CACHE_TTL_MS) {
                return FirewallKey.of(userId, packageName) in cached.keys
            }
        }

        if (ShizukuStateMachine.isRunning()) {
            queryLauncherPackagesViaBinder(userId, targetPackage = packageName)?.let { matches ->
                return matches.isNotEmpty()
            }
            launchableKeys()?.let { keys ->
                return FirewallKey.of(userId, packageName) in keys
            }
        }

        if (userId != UserHandleCompat.myUserId()) return false
        val pm = context.packageManager
        return runCatching {
            pm.getLaunchIntentForPackage(packageName) != null ||
                pm.queryIntentActivitiesCompat(
                    Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
                        .setPackage(packageName)
                ).isNotEmpty()
        }.getOrDefault(false)
    }

    /**
     * The apps of [apps] with nothing in the launcher, keyed the way a stored mode is keyed.
     *
     * Asked of the shell where it can be, and one package at a time only when it cannot.
     */
    fun launcherless(context: Context, apps: List<PackageInfo>): Set<String> {
        val launchable = launchableKeys()
        if (launchable != null) {
            val result = HashSet<String>()
            for (app in apps) {
                val key = app.firewallKey()
                if (key !in launchable) result.add(key)
            }
            return result
        }

        val pm = context.packageManager
        val localLaunchable = HashSet<String>(128)
        val localCategories = arrayOf(
            Intent.CATEGORY_LAUNCHER,
            Intent.CATEGORY_INFO,
            Intent.CATEGORY_LEANBACK_LAUNCHER
        )
        var queried = false
        for (category in localCategories) {
            val resolved = runCatching {
                pm.queryIntentActivitiesCompat(Intent(Intent.ACTION_MAIN).addCategory(category))
            }.getOrNull() ?: continue
            queried = true
            for (ri in resolved) {
                val pkg = ri.activityInfo?.packageName ?: ri.resolvePackageName
                if (!pkg.isNullOrEmpty()) localLaunchable.add(pkg)
            }
        }
        if (!queried) return emptySet()

        val result = HashSet<String>()
        for (pi in apps) {
            if (pi.packageName !in localLaunchable) {
                result.add(pi.firewallKey())
            }
        }
        return result
    }
}
