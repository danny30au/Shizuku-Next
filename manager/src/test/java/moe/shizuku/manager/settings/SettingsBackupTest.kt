package moe.shizuku.manager.settings

import moe.shizuku.manager.ShizukuSettings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Real-world parsing and corruption guards for [SettingsBackup.parse].
 *
 * A backup file is user-supplied JSON that can be truncated, edited by hand, or from an older
 * build. These tests verify every supported preference type round-trips cleanly while malformed
 * values or corrupted sections fail closed instead of silently coercing values or wiping
 * existing accessibility/bookmark/autostart state on restore.
 */
class SettingsBackupTest {

    private fun validRoot(
        settings: JSONObject = JSONObject(),
        accessibility: Any? = JSONObject(),
        bookmarks: Any? = null,
        autostart: Any? = null,
        exportedAt: Any? = "2026-01-01T12:00:00+0000"
    ): JSONObject = JSONObject().apply {
        put("format", "shizuku-next-settings")
        put("version", 1)
        if (exportedAt != null) put("exportedAt", exportedAt)
        put("settings", settings)
        if (accessibility != null) put("accessibility", accessibility)
        if (bookmarks != null) put("bookmarks", bookmarks)
        if (autostart != null) put("autostart", autostart)
    }

    private fun typed(type: String, value: Any?): JSONObject = JSONObject().apply {
        put("type", type)
        put("value", value ?: JSONObject.NULL)
    }

    @Test
    fun `parses all supported preference value types and optional sections`() {
        val settings = JSONObject()
            .put("watchdog", typed("boolean", true))
            .put("language", typed("string", "en"))
            .put("night_mode", typed("int", 2))
            .put("last_check", typed("long", 9_000_000_000L))
            .put("scale", typed("float", 1.5))
            .put("kept_apps", typed("string_set", JSONArray(listOf("com.a", "com.b"))))
        val accessibility = JSONObject()
            .put("locked_services", typed("string_set", JSONArray(listOf("com.svc/.A11y"))))
        val bookmarks = JSONObject()
            .put("saved_commands", typed("string_set", JSONArray(listOf("id"))))
        val autostart = JSONArray(listOf("com.example.app", "10:com.work.app", "   "))

        val backup = SettingsBackup.parse(
            validRoot(
                settings = settings,
                accessibility = accessibility,
                bookmarks = bookmarks,
                autostart = autostart
            ).toString()
        )

        assertNotNull(backup)
        backup!!
        assertEquals(SettingsBackup.Value.Bool(true), backup.settings["watchdog"])
        assertEquals(SettingsBackup.Value.Text("en"), backup.settings["language"])
        assertEquals(SettingsBackup.Value.IntValue(2), backup.settings["night_mode"])
        assertEquals(SettingsBackup.Value.LongValue(9_000_000_000L), backup.settings["last_check"])
        assertEquals(SettingsBackup.Value.FloatValue(1.5f), backup.settings["scale"])
        assertEquals(
            SettingsBackup.Value.StringSetValue(setOf("com.a", "com.b")),
            backup.settings["kept_apps"]
        )
        assertEquals(
            mapOf("locked_services" to SettingsBackup.Value.StringSetValue(setOf("com.svc/.A11y"))),
            backup.accessibility
        )
        assertEquals(
            mapOf("saved_commands" to SettingsBackup.Value.StringSetValue(setOf("id"))),
            backup.bookmarks
        )
        assertEquals(setOf("com.example.app", "10:com.work.app"), backup.autostart)
        assertEquals("2026-01-01T12:00:00+0000", backup.exportedAt)
        assertEquals(6 + 1 + 1 + 1, backup.count)
    }

    @Test
    fun `handles older backups without optional bookmarks, autostart, accessibility, or exportedAt`() {
        val root = JSONObject()
            .put("format", "shizuku-next-settings")
            .put("version", 1)
            .put("settings", JSONObject().put("watchdog", typed("boolean", false)))

        val backup = SettingsBackup.parse(root.toString())

        assertNotNull(backup)
        backup!!
        assertEquals(mapOf("watchdog" to SettingsBackup.Value.Bool(false)), backup.settings)
        assertEquals(emptyMap<String, SettingsBackup.Value>(), backup.accessibility)
        assertNull(backup.bookmarks)
        assertNull(backup.autostart)
        assertNull(backup.exportedAt)
        assertEquals(1, backup.count)
    }

    @Test
    fun `rejects wrong format, wrong version, or invalid JSON`() {
        assertNull(SettingsBackup.parse("not json"))
        assertNull(SettingsBackup.parse("{}"))

        val wrongFormat = validRoot().put("format", "other-app")
        assertNull(SettingsBackup.parse(wrongFormat.toString()))

        val wrongVersion = validRoot().put("version", 2)
        assertNull(SettingsBackup.parse(wrongVersion.toString()))

        val missingSettings = JSONObject()
            .put("format", "shizuku-next-settings")
            .put("version", 1)
        assertNull(SettingsBackup.parse(missingSettings.toString()))
    }

    @Test
    fun `rejects non-boolean or coerced values for boolean and string entries`() {
        val stringForBool = validRoot(
            settings = JSONObject().put("watchdog", typed("boolean", "true"))
        )
        assertNull(SettingsBackup.parse(stringForBool.toString()))

        val numberForBool = validRoot(
            settings = JSONObject().put("watchdog", typed("boolean", 1))
        )
        assertNull(SettingsBackup.parse(numberForBool.toString()))

        val nullForString = validRoot(
            settings = JSONObject().put("language", typed("string", null))
        )
        assertNull(SettingsBackup.parse(nullForString.toString()))

        val numberForString = validRoot(
            settings = JSONObject().put("language", typed("string", 123))
        )
        assertNull(SettingsBackup.parse(numberForString.toString()))
    }

    @Test
    fun `rejects invalid numeric, overflow float, unknown type, and malformed string_set entries`() {
        val badInt = validRoot(settings = JSONObject().put("n", typed("int", "42")))
        assertNull(SettingsBackup.parse(badInt.toString()))

        val badLong = validRoot(settings = JSONObject().put("l", typed("long", false)))
        assertNull(SettingsBackup.parse(badLong.toString()))

        val overflowFloat = validRoot(settings = JSONObject().put("f", typed("float", 1e40)))
        assertNull(SettingsBackup.parse(overflowFloat.toString()))

        val unknownType = validRoot(settings = JSONObject().put("x", typed("bytes", "abc")))
        assertNull(SettingsBackup.parse(unknownType.toString()))

        val nonStringInSet = validRoot(
            settings = JSONObject().put("s", typed("string_set", JSONArray(listOf("ok", 42))))
        )
        assertNull(SettingsBackup.parse(nonStringInSet.toString()))

        val missingValue = validRoot(
            settings = JSONObject().put("k", JSONObject().put("type", "boolean"))
        )
        assertNull(SettingsBackup.parse(missingValue.toString()))
    }

    @Test
    fun `rejects non-boolean package handler keys`() {
        val badDefaultHandler = validRoot(
            settings = JSONObject().put(
                ShizukuSettings.Keys.KEY_USE_DEFAULT_PACKAGE_HANDLER,
                typed("string", "true")
            )
        )
        assertNull(SettingsBackup.parse(badDefaultHandler.toString()))

        val badSplitHandler = validRoot(
            settings = JSONObject().put(
                ShizukuSettings.Keys.KEY_USE_DEFAULT_HANDLER_FOR_SPLITS,
                typed("int", 1)
            )
        )
        assertNull(SettingsBackup.parse(badSplitHandler.toString()))

        val validHandlers = validRoot(
            settings = JSONObject()
                .put(ShizukuSettings.Keys.KEY_USE_DEFAULT_PACKAGE_HANDLER, typed("boolean", true))
                .put(ShizukuSettings.Keys.KEY_USE_DEFAULT_HANDLER_FOR_SPLITS, typed("boolean", false))
        )
        val parsed = SettingsBackup.parse(validHandlers.toString())
        assertNotNull(parsed)
        assertEquals(
            SettingsBackup.Value.Bool(true),
            parsed!!.settings[ShizukuSettings.Keys.KEY_USE_DEFAULT_PACKAGE_HANDLER]
        )
    }

    @Test
    fun `rejects corrupted accessibility, bookmarks, or autostart sections instead of wiping them`() {
        val badAccessibilityType = validRoot(accessibility = "corrupt")
        assertNull(SettingsBackup.parse(badAccessibilityType.toString()))

        val badAccessibilityEntry = validRoot(
            accessibility = JSONObject().put("a11y", typed("boolean", "not-a-bool"))
        )
        assertNull(SettingsBackup.parse(badAccessibilityEntry.toString()))

        val badBookmarksType = validRoot(bookmarks = JSONArray())
        assertNull(SettingsBackup.parse(badBookmarksType.toString()))

        val badBookmarksEntry = validRoot(
            bookmarks = JSONObject().put("bm", typed("unknown", "x"))
        )
        assertNull(SettingsBackup.parse(badBookmarksEntry.toString()))

        val badAutostartType = validRoot(autostart = JSONObject())
        assertNull(SettingsBackup.parse(badAutostartType.toString()))

        val badAutostartElement = validRoot(
            autostart = JSONArray(listOf("com.valid.app", 123))
        )
        assertNull(SettingsBackup.parse(badAutostartElement.toString()))
    }
}
