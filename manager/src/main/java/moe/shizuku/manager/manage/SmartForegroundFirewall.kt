package moe.shizuku.manager.manage

import android.app.KeyguardManager
import android.content.Context
import android.content.SharedPreferences
import android.os.PowerManager
import android.os.SystemClock
import android.os.UserHandle
import android.os.UserManager
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import moe.shizuku.manager.ShizukuApplication
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ktx.isUserUnlockedCompat
import moe.shizuku.manager.utils.Diag
import moe.shizuku.manager.utils.ShizukuSystemApis
import moe.shizuku.manager.utils.UserHandleCompat
import moe.shizuku.manager.utils.runShellCommand
import rikka.shizuku.Shizuku

/**
 * Temporarily lifts the foreground app's deny rule. The saved block list is also the policy after
 * stopping the watch. Only the exact UID and chain that were verified blocked may be opened.
 */
object SmartForegroundFirewall {
    private const val APP_MODE_PREFIX = "firewall_app_mode_"
    private const val TOP_HEADER = "ACTIVITY MANAGER TOP-RESUMED (dumpsys activity top-resumed)"
    private const val MAX_SAMPLE_AGE_MS = 1000L
    private const val UID_CACHE_TTL_MS = 10_000L
    private const val PACKAGE_PREFIX = "packageName="
    private const val PROCESS_MARKER = " processName="
    private const val LAUNCHED_UID_PREFIX = "launchedFromUid="
    private const val USER_ID_MARKER = " userId="

    private class CachedUidEligibility(
        val key: String,
        val cachedAtMs: Long,
        val uid: Int?
    )

    @Volatile
    private var cachedUidEligibility: CachedUidEligibility? = null

    internal data class ForegroundApp(val userId: Int, val packageName: String)

    internal data class ExceptionRule(val key: String, val uid: Int, val chain: Int)

    enum class Pass { WATCHING, UNAVAILABLE, RESTORING }

    private val appModePrefsLock = Any()
    private val cachedAppModes = ConcurrentHashMap<String, FirewallAppMode>()
    @Volatile
    private var cachedHybridHasForegroundOnly: Boolean? = null
    @Volatile
    private var listeningPrefs: SharedPreferences? = null
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when {
            key == null -> {
                cachedAppModes.clear()
                cachedHybridHasForegroundOnly = null
            }
            key.startsWith(APP_MODE_PREFIX) -> {
                cachedAppModes.remove(key.substring(APP_MODE_PREFIX.length))
                cachedHybridHasForegroundOnly = null
            }
            key == "firewall_blocked_packages" -> {
                cachedHybridHasForegroundOnly = null
            }
        }
    }

    private fun ensureListening(prefs: SharedPreferences) {
        if (listeningPrefs === prefs) return
        synchronized(appModePrefsLock) {
            if (listeningPrefs === prefs) return
            listeningPrefs?.unregisterOnSharedPreferenceChangeListener(prefListener)
            prefs.registerOnSharedPreferenceChangeListener(prefListener)
            listeningPrefs = prefs
            cachedAppModes.clear()
            cachedHybridHasForegroundOnly = null
        }
    }

    internal fun clearTransientCaches() {
        cachedAppModes.clear()
        cachedUidEligibility = null
    }

    fun appMode(key: String): FirewallAppMode {
        val prefs = ShizukuSettings.getPreferences()
        ensureListening(prefs)
        cachedAppModes[key]?.let { return it }
        val resolved = decodeAppMode(prefs.getString(APP_MODE_PREFIX + key, null))
        if (cachedAppModes.size > 512) cachedAppModes.clear()
        cachedAppModes[key] = resolved
        return resolved
    }

    internal fun decodeAppMode(saved: String?): FirewallAppMode = when (saved) {
        FirewallAppMode.FOREGROUND_ONLY.name -> FirewallAppMode.FOREGROUND_ONLY
        else -> FirewallAppMode.ALWAYS_BLOCK
    }

    fun setAppMode(context: Context, key: String, mode: FirewallAppMode): Boolean =
        synchronized(PackageTools.firewallBlockedLock) {
            if (mode == appMode(key)) return@synchronized true
            if (!restoreBlock(context, key)) return@synchronized false
            val edit = ShizukuSettings.getPreferences().edit()
            if (mode == FirewallAppMode.ALWAYS_BLOCK) {
                edit.remove(APP_MODE_PREFIX + key)
            } else {
                edit.putString(APP_MODE_PREFIX + key, mode.name)
            }
            edit.apply()
            cachedAppModes[key] = mode
            cachedHybridHasForegroundOnly = null
            cachedUidEligibility = null
            true
        }

    @Volatile
    private var cachedJournal: Set<ExceptionRule>? = null

    internal fun exceptionKey(
        policies: Map<String, FirewallAppMode>,
        foregroundKey: String?,
        unlocked: Boolean
    ): String? = foregroundKey?.takeIf { unlocked && policies[it] == FirewallAppMode.FOREGROUND_ONLY }

    private fun hasForegroundOnlyPolicy(context: Context, mode: FirewallMode): Boolean {
        val selected = PackageTools.rawFirewallBlocked()
        return when (mode) {
            FirewallMode.DEFAULT -> false
            FirewallMode.SMART_FOREGROUND -> selected.isNotEmpty()
            FirewallMode.HYBRID -> {
                if (selected.isEmpty()) return false
                val prefs = ShizukuSettings.getPreferences()
                ensureListening(prefs)
                cachedHybridHasForegroundOnly?.let { return it }
                val hasAny = selected.any { appMode(it) == FirewallAppMode.FOREGROUND_ONLY }
                cachedHybridHasForegroundOnly = hasAny
                hasAny
            }
        }
    }

    private fun foregroundOnlyWantedKey(
        context: Context,
        mode: FirewallMode,
        foregroundKey: String?,
        unlocked: Boolean
    ): String? {
        if (!unlocked || foregroundKey == null || mode == FirewallMode.DEFAULT) return null
        val selected = PackageTools.rawFirewallBlocked()
        if (foregroundKey !in selected) return null
        return when (mode) {
            FirewallMode.DEFAULT -> null
            FirewallMode.SMART_FOREGROUND -> foregroundKey
            FirewallMode.HYBRID -> foregroundKey.takeIf { appMode(it) == FirewallAppMode.FOREGROUND_ONLY }
        }
    }

    internal fun foregroundApp(output: String?): ForegroundApp? {
        if (output == null || !output.startsWith(TOP_HEADER)) return null
        val len = output.length
        val nl0 = output.indexOf('\n')
        if (nl0 < 0 || nl0 + 1 >= len) return null
        val line1Start = nl0 + 1
        val nl1 = output.indexOf('\n', line1Start)
        if (nl1 < 0 || nl1 + 1 >= len) return null
        val line1End = if (nl1 > line1Start && output[nl1 - 1] == '\r') nl1 - 1 else nl1
        val line2Start = nl1 + 1
        val nl2 = output.indexOf('\n', line2Start).let { if (it < 0) len else it }
        val line2End = if (nl2 > line2Start && output[nl2 - 1] == '\r') nl2 - 1 else nl2

        // Match `^packageName=([A-Za-z0-9_.]+) processName=\S+$` on line 1.
        if (line1End - line1Start <= PACKAGE_PREFIX.length ||
            !output.regionMatches(line1Start, PACKAGE_PREFIX, 0, PACKAGE_PREFIX.length)
        ) return null
        val pkgStart = line1Start + PACKAGE_PREFIX.length
        var i = pkgStart
        while (i < line1End) {
            val ch = output[i]
            val ok = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '.'
            if (!ok) break
            i++
        }
        val pkgEnd = i
        if (pkgEnd == pkgStart) return null
        if (line1End - pkgEnd <= PROCESS_MARKER.length ||
            !output.regionMatches(pkgEnd, PROCESS_MARKER, 0, PROCESS_MARKER.length)
        ) return null
        val procStart = pkgEnd + PROCESS_MARKER.length
        for (p in procStart until line1End) {
            if (output[p].isWhitespace()) return null
        }

        // Match `^launchedFromUid=-?\d+ .* userId=(\d+)$` on line 2.
        if (line2End - line2Start <= LAUNCHED_UID_PREFIX.length ||
            !output.regionMatches(line2Start, LAUNCHED_UID_PREFIX, 0, LAUNCHED_UID_PREFIX.length)
        ) {
            return null
        }
        var j = line2Start + LAUNCHED_UID_PREFIX.length
        if (j < line2End && output[j] == '-') j++
        val uidDigitsStart = j
        while (j < line2End && output[j] in '0'..'9') j++
        if (j == uidDigitsStart || j >= line2End || output[j] != ' ') return null
        val minUserMarkerPos = j + 1
        val maxUserMarkerPos = line2End - USER_ID_MARKER.length - 1
        if (maxUserMarkerPos < minUserMarkerPos) return null
        val userMarkerPos = output.lastIndexOf(USER_ID_MARKER, maxUserMarkerPos)
        if (userMarkerPos < minUserMarkerPos) return null
        val userDigitsStart = userMarkerPos + USER_ID_MARKER.length
        var userId = 0
        for (k in userDigitsStart until line2End) {
            val ch = output[k]
            if (ch !in '0'..'9') return null
            val digit = ch.code - '0'.code
            if (userId > (Int.MAX_VALUE - digit) / 10) return null
            userId = userId * 10 + digit
        }

        return ForegroundApp(userId, output.substring(pkgStart, pkgEnd))
    }

    private val keyguardManager by lazy {
        ShizukuApplication.application.getSystemService(KeyguardManager::class.java)
    }
    private val powerManager by lazy {
        ShizukuApplication.application.getSystemService(PowerManager::class.java)
    }
    private val userManager by lazy {
        ShizukuApplication.application.getSystemService(UserManager::class.java)
    }

    private fun unlockedScreen(context: Context): Boolean {
        val keyguard = keyguardManager ?: return false
        return powerManager?.isInteractive == true &&
            !keyguard.isKeyguardLocked && !keyguard.isDeviceLocked
    }

    @Suppress("DEPRECATION")
    private fun eligibleUid(context: Context, key: String): Int? {
        val users = userManager ?: return null
        val userId = FirewallKey.userIdOf(key)
        val now = SystemClock.elapsedRealtime()
        val cached = cachedUidEligibility
        val uid: Int? = if (cached != null && cached.key == key && now - cached.cachedAtMs < UID_CACHE_TTL_MS) {
            cached.uid
        } else {
            val info = ShizukuSystemApis.getPackageInfoAsShell(FirewallKey.packageOf(key), 0L, userId)
            // Android applies the exception to the whole UID. Never give a shared UID an exception.
            val resolved = if (info == null || info.sharedUserId != null) null else info.applicationInfo?.uid
            cachedUidEligibility = CachedUidEligibility(key, now, resolved)
            resolved
        }
        return uid?.takeIf {
            if (UserHandleCompat.getUserId(it) != userId) return@takeIf false
            // Primary user 0 is always present and cannot enter managed-profile quiet mode;
            // skip per-second UserManager Binder IPCs for user 0 while keeping full checks for profiles.
            if (userId == 0 && UserHandleCompat.myUserId() == 0) return@takeIf true
            val profile = UserHandle.getUserHandleForUid(it)
            profile in users.userProfiles &&
                runCatching { !users.isQuietModeEnabled(profile) }.getOrDefault(false)
        }
    }

    fun reconcile(context: Context, mode: FirewallMode, mayAllow: () -> Boolean): Pass {
        val chainOn = if (Shizuku.pingBinder()) FirewallApi.chainEnabled() else null
        val sampledAt = SystemClock.elapsedRealtime()
        val canSample = chainOn == true && mayAllow() && unlockedScreen(context) &&
            hasForegroundOnlyPolicy(context, mode)
        val app = if (canSample) {
            foregroundApp(runShellCommand("dumpsys -t 1 activity top-resumed"))
        } else {
            null
        }

        return synchronized(PackageTools.firewallBlockedLock) {
            val journal = journal(context)
            val previous = readCached(journal)
            fun sampleIsFresh() = SystemClock.elapsedRealtime() - sampledAt < MAX_SAMPLE_AGE_MS
            fun canOpen() = mayAllow() && unlockedScreen(context)
            fun foregroundStillValid() = canOpen() && sampleIsFresh()

            val foregroundKey = app?.takeIf { sampleIsFresh() }
                ?.let { FirewallKey.of(it.userId, it.packageName) }
            val wanted = foregroundOnlyWantedKey(context, mode, foregroundKey, chainOn == true && canOpen())
                ?.let { key ->
                    eligibleUid(context, key)?.let {
                        ExceptionRule(key, it, PackageTools.firewallChain(context, key))
                    }
                }
            val retained = if (wanted != null && wanted in previous) {
                if (previous.size == 1) previous else setOf(wanted)
            } else {
                emptySet()
            }
            if (!restoreRules(context, journal, previous, retained)) return@synchronized Pass.RESTORING

            if (chainOn == null || (canSample && app == null)) return@synchronized Pass.UNAVAILABLE
            if (wanted == null) return@synchronized Pass.WATCHING
            val blocked = FirewallApi.isBlocked(FirewallApi.blockedRule(wanted.uid, wanted.chain))
            if (retained.isNotEmpty() && (blocked == null || !foregroundStillValid())) {
                if (!restoreRules(context, journal, retained, emptySet())) {
                    return@synchronized Pass.RESTORING
                }
                return@synchronized if (blocked == null) Pass.UNAVAILABLE else Pass.WATCHING
            }
            when (blocked) {
                false -> return@synchronized Pass.WATCHING
                null -> return@synchronized Pass.UNAVAILABLE
                true -> Unit
            }

            // Write the recovery record before touching Android. A crash during either Binder
            // call leaves enough information to reapply the block on the next connection.
            val recorded = setOf(wanted)
            if (!write(journal, recorded)) return@synchronized Pass.UNAVAILABLE
            if (FirewallApi.chainEnabled() != true || !foregroundStillValid()) {
                return@synchronized if (write(journal, emptySet())) Pass.WATCHING else Pass.RESTORING
            }
            val opened = FirewallApi.setBlocked(wanted.uid, false, wanted.chain) &&
                FirewallApi.isBlocked(FirewallApi.blockedRule(wanted.uid, wanted.chain)) == false
            if (opened && foregroundStillValid()) return@synchronized Pass.WATCHING
            if (!restoreRules(context, journal, recorded, emptySet())) return@synchronized Pass.RESTORING
            if (opened) Pass.WATCHING else Pass.UNAVAILABLE
        }
    }

    /** True while a recorded exception may still be open, or when the record cannot be read. */
    fun hasOpenException(context: Context): Boolean =
        cachedJournal?.isNotEmpty() ?: synchronized(PackageTools.firewallBlockedLock) {
            try {
                readCached(journal(context)).isNotEmpty()
            } catch (e: IOException) {
                Diag.warn("Firewall", "Could not read the firewall recovery record", e)
                true
            }
        }

    /** Must be called under the firewall lock when invoked immediately before a static edit. */
    fun restoreBlock(context: Context, key: String? = null): Boolean =
        synchronized(PackageTools.firewallBlockedLock) {
            cachedUidEligibility = null
            if (!context.isUserUnlockedCompat()) return@synchronized true
            val journal = journal(context)
            try {
                val rules = readCached(journal)
                val keep = if (key == null) emptySet() else rules.filterTo(mutableSetOf()) { it.key != key }
                restoreRules(context, journal, rules, keep)
            } catch (e: IOException) {
                Diag.warn("Firewall", "Could not update the firewall recovery record", e)
                false
            }
        }

    private fun restoreRules(
        context: Context, journal: AtomicFile, recorded: Set<ExceptionRule>, keep: Set<ExceptionRule>
    ): Boolean {
        if (recorded.isEmpty() || recorded == keep) return true
        val pending = (recorded - keep).filterNotTo(mutableSetOf()) { restore(context, it) }
        val remaining = keep + pending
        return (remaining == recorded || write(journal, remaining)) && pending.isEmpty()
    }

    private fun restore(context: Context, rule: ExceptionRule): Boolean {
        if (rule.key in PackageTools.rawFirewallBlocked()) {
            val info = ShizukuSystemApis.queryPackageInfoAsShell(
                FirewallKey.packageOf(rule.key), 0L, FirewallKey.userIdOf(rule.key)
            ).getOrElse { return false }
            val uid = if (info == null) null else info.applicationInfo?.uid ?: return false
            if (uid == rule.uid) {
                val blocked = FirewallApi.isBlocked(FirewallApi.blockedRule(rule.uid, rule.chain))
                if (blocked != true && (!FirewallApi.setBlocked(rule.uid, true, rule.chain) ||
                        FirewallApi.isBlocked(FirewallApi.blockedRule(rule.uid, rule.chain)) != true)
                ) {
                    return false
                }
            }
        }
        return true
    }

    @Volatile
    private var cachedJournalDir: File? = null
    @Volatile
    private var cachedJournalFile: AtomicFile? = null

    private fun journal(context: Context): AtomicFile {
        val dir = context.noBackupFilesDir
        val existing = cachedJournalFile
        if (existing != null && cachedJournalDir == dir) return existing
        val created = AtomicFile(File(dir, "smart_foreground_firewall"))
        cachedJournalDir = dir
        cachedJournalFile = created
        return created
    }

    private fun readCached(journal: AtomicFile): Set<ExceptionRule> {
        cachedJournal?.let { return it }
        val loaded = readFromDisk(journal)
        cachedJournal = loaded
        return loaded
    }

    private fun readFromDisk(journal: AtomicFile): Set<ExceptionRule> {
        val fields = try {
            journal.openRead().bufferedReader().use { it.readLines() }
        } catch (_: FileNotFoundException) {
            return emptySet()
        }
        return try {
            decodeRules(fields)
        } catch (e: Throwable) {
            // A record written by an older build, or one torn by a crash, must not fail every
            // pass: the service would stay in "restoring" forever and never block anything.
            // It names no rule that can be trusted, so it is dropped.
            Diag.warn("Firewall", "Dropping a damaged recovery record", e)
            journal.delete()
            emptySet()
        }
    }

    // Keep reading multiple records so upgrades can restore exceptions from older Hybrid sessions.
    internal fun decodeRules(fields: List<String>): Set<ExceptionRule> {
        return fields.chunked(3).mapTo(mutableSetOf()) { record ->
            val key = record[0]
            val uid = record.getOrNull(1)?.toIntOrNull()
            val chain = record.getOrNull(2)?.toIntOrNull()
            if (key.isEmpty() || uid == null || uid < 0 ||
                (chain != FirewallApi.CHAIN && chain != FirewallApi.CHAIN_METERED)
            ) {
                throw IOException("Invalid firewall recovery record")
            }
            ExceptionRule(key, uid, chain)
        }
    }

    private fun write(journal: AtomicFile, rules: Set<ExceptionRule>): Boolean {
        cachedJournal = null
        if (rules.isEmpty()) {
            journal.delete()
            val verified = readFromDisk(journal)
            cachedJournal = verified
            return verified.isEmpty()
        }
        val stream = runCatching { journal.startWrite() }.getOrNull() ?: return false
        try {
            for (rule in rules) {
                stream.write("${rule.key}\n${rule.uid}\n${rule.chain}\n".toByteArray())
            }
            stream.fd.sync()
            journal.finishWrite(stream)
        } catch (_: IOException) {
            journal.failWrite(stream)
            return false
        }
        val verified = readFromDisk(journal)
        cachedJournal = verified
        return verified == rules
    }
}
