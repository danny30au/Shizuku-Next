package moe.shizuku.manager.manage

import android.content.SharedPreferences
import android.os.Build
import androidx.annotation.StringRes
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.utils.ShizukuStateMachine
import moe.shizuku.manager.utils.runShellCommand

/** What an app's rotation should do while it is in front. */
enum class RotationMode(
    @StringRes val labelRes: Int,
    @StringRes val noteRes: Int,
    /** Portrait and Landscape take over the display; Auto only sets the compat override. */
    val forced: Boolean = false,
    /** Surface rotation used for the two forced modes. */
    val rotation: Int = -1
) {
    OFF(
        R.string.rotation_mode_off,
        R.string.rotation_mode_off_note
    ),
    AUTO(
        R.string.rotation_mode_auto,
        R.string.rotation_mode_auto_note
    ),
    PORTRAIT(
        R.string.rotation_mode_portrait,
        R.string.rotation_mode_portrait_note,
        forced = true,
        rotation = 0
    ),
    LANDSCAPE(
        R.string.rotation_mode_landscape,
        R.string.rotation_mode_landscape_note,
        forced = true,
        rotation = 1
    );

    companion object {
        fun from(value: String?): RotationMode =
            entries.firstOrNull { it.name == value } ?: OFF
    }
}

/**
 * Per-app rotation, with a compat change for Auto and a temporary display lock for the two
 * forced modes.
 *
 * Auto is the change from issue #210: `OVERRIDE_ANY_ORIENTATION_TO_USER`. It only works where
 * the platform applies that override, and an app targeting Android 16 can keep requesting its
 * own orientation, which is exactly what the 1.1.1.1 app does. Portrait and Landscape therefore
 * do the thing AppRotate does: `wm fixed-to-user-rotation enabled` plus a locked
 * `user_rotation`, restored when the app leaves. The display is shared, so the lock only lasts
 * while the named app is in front; the watcher applies and restores it.
 *
 * Everything written here is read back. The compat state comes from `dumpsys platform_compat`,
 * and the display mode comes from `wm` and `settings`, so a command that was accepted but not
 * applied does not leave a row claiming it worked.
 */
object RotationOverride {

    private const val CHANGE = "OVERRIDE_ANY_ORIENTATION_TO_USER"
    private const val PREF_MODES = "rotation_modes"
    private const val PREF_ENABLED = "rotation_enabled"
    private const val PREF_BASE = "rotation_base"
    private const val PREF_APPLIED = "rotation_applied"
    private const val FIELD = "\u001f"

    private data class DisplayState(
        val autoRotate: String?,
        val userRotation: String?,
        val fixedToUser: String?,
        val userRotationMode: String?
    )

    /** The forced mode currently holding the display, if any. */
    data class Applied(val packageName: String, val userId: Int, val mode: RotationMode)

    private val cacheLock = Any()
    @Volatile
    private var cachedModes: Map<String, RotationMode>? = null
    @Volatile
    private var cachedHasForceWork = false
    @Volatile
    private var cachedEnabled: Boolean? = null
    @Volatile
    private var cachedBaseLoaded = false
    @Volatile
    private var cachedBase: DisplayState? = null
    @Volatile
    private var cachedAppliedLoaded = false
    @Volatile
    private var cachedApplied: Applied? = null
    @Volatile
    private var listeningPrefs: SharedPreferences? = null
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            null -> {
                cachedModes = null
                cachedEnabled = null
                cachedBaseLoaded = false
                cachedAppliedLoaded = false
            }
            PREF_MODES -> cachedModes = null
            PREF_ENABLED -> cachedEnabled = null
            PREF_BASE -> cachedBaseLoaded = false
            PREF_APPLIED -> cachedAppliedLoaded = false
        }
    }

    private fun prefs() = ShizukuSettings.getPreferences()

    private fun ensureListening(preferences: SharedPreferences) {
        if (listeningPrefs === preferences) return
        synchronized(cacheLock) {
            if (listeningPrefs === preferences) return
            listeningPrefs?.unregisterOnSharedPreferenceChangeListener(prefListener)
            preferences.registerOnSharedPreferenceChangeListener(prefListener)
            listeningPrefs = preferences
            cachedModes = null
            cachedEnabled = null
            cachedBaseLoaded = false
            cachedAppliedLoaded = false
        }
    }

    /** The forced display lock arrived with Android 16's rotation behaviour. */
    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= 36

    /**
     * Whether the per-app rules are being applied. The modes stay saved while this is off, so
     * switching it back on restores the list exactly as it was.
     */
    fun isEnabled(): Boolean {
        val preferences = prefs()
        ensureListening(preferences)
        cachedEnabled?.let { return it }
        val enabled = preferences.getBoolean(PREF_ENABLED, true)
        cachedEnabled = enabled
        return enabled
    }

    /**
     * Every app with a mode other than Off, keyed the way an app is keyed everywhere else: the
     * bare package for the user holding the phone, and user:package for a work profile copy.
     */
    fun modes(): Map<String, RotationMode> {
        val preferences = prefs()
        ensureListening(preferences)
        cachedModes?.let { return it }
        val parsed = preferences.getStringSet(PREF_MODES, emptySet()).orEmpty()
            .mapNotNull { entry ->
                val key = entry.substringBefore('=')
                val mode = RotationMode.from(entry.substringAfter('=', ""))
                key.takeIf { it.isNotEmpty() && mode != RotationMode.OFF }?.let { it to mode }
            }
            .toMap()
        cachedHasForceWork = parsed.values.any { it.forced }
        cachedModes = parsed
        return parsed
    }

    fun modeFor(userId: Int, packageName: String): RotationMode =
        modes()[FirewallKey.of(userId, packageName)] ?: RotationMode.OFF

    fun hasWorkToDo(): Boolean = isEnabled() && modes().isNotEmpty()

    fun hasForceWork(): Boolean {
        if (!isEnabled()) return false
        modes()
        return cachedHasForceWork
    }

    /**
     * Turns the whole feature on or off.
     *
     * Off restores any display lock and removes the compat override from the Auto apps. On puts
     * the override back; the watch applies the forced modes on its next pass. The saved modes are
     * never touched, which is what lets the switch be flipped back without rebuilding the list.
     */
    fun setEnabled(enabled: Boolean): Boolean {
        if (!isSupported() || !ShizukuStateMachine.isRunning()) return false

        val modes = modes()
        if (enabled) {
            // The flag is saved only after every compat change took: saved first, a switch that
            // reported on while an app kept the default rotation would not be turned off by the
            // restore path, because that path starts by asking whether the feature is on.
            var ok = true
            for ((key, mode) in modes) {
                if (mode == RotationMode.AUTO && !setCompat(FirewallKey.packageOf(key), true)) {
                    ok = false
                }
            }
            if (!ok) {
                // Put back the compat changes that did take, so a failed enable leaves no
                // app with an override the switch does not know about.
                modes.forEach { (key, mode) ->
                    if (mode == RotationMode.AUTO) setCompat(FirewallKey.packageOf(key), false)
                }
                return false
            }
            prefs().edit().putBoolean(PREF_ENABLED, true).apply()
            cachedEnabled = true
            return true
        }

        prefs().edit().putBoolean(PREF_ENABLED, false).apply()
        cachedEnabled = false
        restore()
        var ok = true
        for ((key, mode) in modes) {
            if (mode == RotationMode.AUTO && !setCompat(FirewallKey.packageOf(key), false)) {
                ok = false
            }
        }
        return ok
    }

    /**
     * Saves one app's mode and applies the compat half.
     *
     * Forced modes deliberately leave the compat change alone: it does not affect an app that
     * targets Android 16, and the display lock is what makes those modes work. Auto is the one
     * mode that depends on the compat change, so it is the one that fails if the change cannot
     * be enabled.
     */
    fun setMode(userId: Int, packageName: String, mode: RotationMode): Boolean {
        if (!isSupported() || !isEnabled()) return false

        // The compat change is a package-wide platform flag: `am compat` has no user argument,
        // so Auto cannot be set for one copy alone. The saved mode still can, and the forced
        // modes act on the copy that is actually in front.
        val key = FirewallKey.of(userId, packageName)
        // The compat flag is package-wide, so turning one copy Off must not take Auto away from
        // another copy of the same package that still has it. Checked before the compat write.
        val otherCopyWantsAuto = modes().any { (otherKey, otherMode) ->
            otherKey != key && otherMode == RotationMode.AUTO &&
                FirewallKey.packageOf(otherKey) == packageName
        }
        if (mode == RotationMode.AUTO && !setCompat(packageName, true)) return false
        // Off only takes the package-wide compat when no other copy still asks for Auto.
        if (mode == RotationMode.OFF && !otherCopyWantsAuto &&
            !setCompat(packageName, false)
        ) {
            return false
        }
        val entries = prefs().getStringSet(PREF_MODES, emptySet()).orEmpty().toMutableSet()
        entries.removeAll { it.substringBefore('=') == key }
        if (mode != RotationMode.OFF) entries.add("$key=${mode.name}")
        prefs().edit().putStringSet(PREF_MODES, entries).apply()
        cachedModes = null
        return modeFor(userId, packageName) == mode
    }

    /**
     * Applies the lock for [foreground], or puts the display back when that app has no forced
     * mode. Called from the watch every pass, so it has to be cheap when nothing changed.
     */
    fun applyFor(foreground: String?, userId: Int) {
        if (!isEnabled()) {
            restore()
            return
        }

        val packageName = foreground ?: run {
            restore()
            return
        }
        val wanted = modeFor(userId, packageName).takeIf { it.forced } ?: run {
            restore()
            return
        }

        val current = applied()
        if (current?.packageName == packageName && current.userId == userId &&
            current.mode == wanted
        ) {
            return
        }
        if (!ShizukuStateMachine.isRunning()) return

        // The first lock records the display as the user had it. A base left in settings is
        // reused after a process restart: capturing the forced state as the base would make
        // restore put the phone back into the lock it was trying to remove.
        if (readBase() == null) {
            val base = readDisplayState() ?: return
            saveBase(base)
        }

        if (applyLock(wanted)) {
            saveApplied(Applied(packageName, userId, wanted))
        }
    }

    /** The forced mode currently applied, for the notification and for the next pass. */
    fun applied(): Applied? {
        val preferences = prefs()
        ensureListening(preferences)
        if (cachedAppliedLoaded) return cachedApplied
        val raw = preferences.getString(PREF_APPLIED, null)
        val parsed = if (raw == null) {
            null
        } else {
            val key = raw.substringBefore('=')
            val mode = RotationMode.from(raw.substringAfter('=', ""))
            if (key.isEmpty() || !mode.forced) null
            else Applied(FirewallKey.packageOf(key), FirewallKey.userIdOf(key), mode)
        }
        cachedApplied = parsed
        cachedAppliedLoaded = true
        return parsed
    }

    /**
     * Puts the display back exactly as it was before the first lock.
     *
     * Safe to call every pass: with no saved base there is nothing to restore. The order is the
     * one measured on the device: fixed-to-user first, then the two settings, then the user
     * rotation mode that was in force.
     */
    fun restore() {
        val base = readBase()
        if (base == null) {
            clearApplied()
            return
        }

        val commands = ArrayList<String>(4)
        base.fixedToUser?.let { commands.add("wm fixed-to-user-rotation $it") }
        base.autoRotate?.let { commands.add("settings put system accelerometer_rotation $it") }
        base.userRotation?.let { commands.add("settings put system user_rotation $it") }
        base.userRotationMode?.let { commands.add("wm user-rotation $it") }
        if (commands.isNotEmpty()) {
            // Without a shell the lock cannot be undone. Keeping the saved base is what lets
            // the next watch pass put the display back instead of forgetting what it replaced.
            if (!ShizukuStateMachine.isRunning()) return
            val ran = runShellCommand("set -e; ${commands.joinToString("; ")}; echo rotation-ok")
            if (ran?.contains("rotation-ok") != true) {
                // The display was not put back, so the base stays: the next pass can try again.
                return
            }
        }

        clearBase()
        clearApplied()
    }

    // ---- compat ------------------------------------------------------------------

    private fun setCompat(packageName: String, enabled: Boolean): Boolean {
        if (!ShizukuStateMachine.isRunning()) return false

        val current = isEnabled(packageName) ?: return false
        if (current == enabled) return true

        val verb = if (enabled) "enable" else "disable"
        val quotedPkg = "'" + packageName.replace("'", "'\\''") + "'"
        runShellCommand("am compat $verb $CHANGE $quotedPkg")
        return isEnabled(packageName) == enabled
    }

    /** Whether [packageName] holds the override, or null when there is no shell to ask. */
    fun isEnabled(packageName: String): Boolean? {
        val dump = runShellCommand("dumpsys platform_compat") ?: return null
        return packageName in parse(dump)
    }

    /**
     * The packages marked true in the change's `packageOverrides` map.
     *
     * One line of the dump carries the whole map, for example
     * `... packageOverrides={com.example=true}; rawOverrides=...`. A package explicitly set to
     * false is present but not enabled, and an absent package is at the platform default.
     */
    internal fun parse(dump: String?): Set<String> {
        val line = dump
            ?.lineSequence()
            ?.firstOrNull { it.contains("name=$CHANGE") }
            ?: return emptySet()

        val overrides = line
            .substringAfter("packageOverrides={", "")
            .substringBefore("}", "")

        if (overrides.isBlank()) return emptySet()

        val result = mutableSetOf<String>()
        var start = 0
        val len = overrides.length
        while (start < len) {
            val comma = overrides.indexOf(',', start).let { if (it < 0) len else it }
            val eq = overrides.indexOf('=', start)
            if (eq > start && eq < comma) {
                val name = overrides.substring(start, eq).trim()
                val value = overrides.substring(eq + 1, comma).trim()
                if (name.isNotEmpty() && value == "true") {
                    result.add(name)
                }
            }
            start = comma + 1
        }
        return result
    }

    // ---- display lock ------------------------------------------------------------

    private fun readDisplayState(): DisplayState? {
        val output = runShellCommand(
            "settings get system accelerometer_rotation; " +
                "settings get system user_rotation; " +
                "wm fixed-to-user-rotation; " +
                "wm user-rotation"
        ) ?: return null

        val lines = output.lineSequence().map { it.trim() }.toList()
        if (lines.size < 4) return null

        return DisplayState(
            autoRotate = lines[0].usable(),
            userRotation = lines[1].usable(),
            fixedToUser = lines[2].usable(),
            userRotationMode = lines[3].usable()
        )
    }

    private fun applyLock(mode: RotationMode): Boolean {
        val rotation = mode.rotation
        runShellCommand(
            "settings put system accelerometer_rotation 0; " +
                "settings put system user_rotation $rotation; " +
                "wm fixed-to-user-rotation enabled; " +
                "wm user-rotation lock $rotation"
        )

        val state = readDisplayState() ?: return false
        return state.autoRotate == "0" &&
            state.userRotation == rotation.toString() &&
            state.fixedToUser == "enabled" &&
            state.userRotationMode == "lock $rotation"
    }

    private fun saveBase(state: DisplayState) {
        prefs().edit().putString(
            PREF_BASE,
            listOf(
                state.autoRotate,
                state.userRotation,
                state.fixedToUser,
                state.userRotationMode
            ).joinToString(FIELD) { it ?: "" }
        ).apply()
        cachedBase = state
        cachedBaseLoaded = true
    }

    private fun readBase(): DisplayState? {
        val preferences = prefs()
        ensureListening(preferences)
        if (cachedBaseLoaded) return cachedBase
        val raw = preferences.getString(PREF_BASE, null)
        val parsed = if (raw == null) {
            null
        } else {
            val fields = raw.split(FIELD)
            if (fields.size != 4) null
            else DisplayState(
                fields[0].usable(),
                fields[1].usable(),
                fields[2].usable(),
                fields[3].usable()
            )
        }
        cachedBase = parsed
        cachedBaseLoaded = true
        return parsed
    }

    private fun clearBase() {
        val preferences = prefs()
        ensureListening(preferences)
        if (cachedBaseLoaded && cachedBase == null) return
        if (preferences.contains(PREF_BASE)) {
            preferences.edit().remove(PREF_BASE).apply()
        }
        cachedBase = null
        cachedBaseLoaded = true
    }

    private fun saveApplied(applied: Applied) {
        val key = FirewallKey.of(applied.userId, applied.packageName)
        prefs().edit().putString(PREF_APPLIED, "$key=${applied.mode.name}").apply()
        cachedApplied = applied
        cachedAppliedLoaded = true
    }

    private fun clearApplied() {
        val preferences = prefs()
        ensureListening(preferences)
        if (cachedAppliedLoaded && cachedApplied == null) return
        if (preferences.contains(PREF_APPLIED)) {
            preferences.edit().remove(PREF_APPLIED).apply()
        }
        cachedApplied = null
        cachedAppliedLoaded = true
    }

    /** `settings get` prints "null" for an unset key; that is not a value to write back. */
    private fun String?.usable(): String? =
        this?.takeIf { it.isNotBlank() && it != "null" }
}
