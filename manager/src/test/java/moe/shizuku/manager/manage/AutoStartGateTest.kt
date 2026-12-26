package moe.shizuku.manager.manage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parsing and UID label tests for [AutoStartGate].
 *
 * `dumpsys appops --op RUN_ANY_IN_BACKGROUND` varies slightly across Android versions and OEM
 * skins (for instance One UI 9 drops the leading "Current"), and includes both UID-wide and
 * per-package modes as well as watcher/silent noise and error banners.
 */
class AutoStartGateTest {

    @Test
    fun `parses AOSP dumpsys output with uid-wide and per-package modes`() {
        val dump = """
            Current AppOps Service state:
              Settings:
              Uid u0a123:
                RUN_ANY_IN_BACKGROUND: mode=ignore
                Package com.example.one:
                  RUN_ANY_IN_BACKGROUND (allow / switch ignore): time=+1d2h ago
                    Reject: [fg]2026-01-01 00:00:00.000
              Uid u10a45:
                Package com.work.app:
                  RUN_ANY_IN_BACKGROUND (deny): time=+5m ago
                  RUN_ANY_IN_BACKGROUND: WATCHER
                  RUN_ANY_IN_BACKGROUND: SILENT
              Uid 1000:
                Package android:
                  RUN_ANY_IN_BACKGROUND (default): time=+1s ago
            APPOPS_OK
        """.trimIndent()

        val parsed = AutoStartGate.parseDump(dump)

        assertNotNull(parsed)
        parsed!!
        assertEquals("ignore", parsed["u0a123" to null])
        assertEquals("allow", parsed["u0a123" to "com.example.one"])
        assertEquals("deny", parsed["u10a45" to "com.work.app"])
        assertEquals("default", parsed["1000" to "android"])
        assertEquals(4, parsed.size)
    }

    @Test
    fun `parses One UI 9 header without leading Current`() {
        val dump = """
            AppOps Service state:
              Settings:
              Uid u0a77:
                Package com.samsung.sample:
                  RUN_ANY_IN_BACKGROUND (foreground): time=+2m ago
        """.trimIndent()

        val parsed = AutoStartGate.parseDump(dump)

        assertNotNull(parsed)
        assertEquals(mapOf(("u0a77" to "com.samsung.sample") to "foreground"), parsed)
    }

    @Test
    fun `parses dumpsys output with CRLF line endings and trailing uid mode metadata`() {
        val dump = listOf(
            "Current AppOps Service state:  ",
            "  Settings:",
            "  Uid u0a42:",
            "    RUN_ANY_IN_BACKGROUND: mode=ignore; duration=+5m",
            "    Package com.example.crlf:",
            "      RUN_ANY_IN_BACKGROUND (deny): time=+1s ago  ",
            "APPOPS_OK"
        ).joinToString("\r\n")

        val parsed = AutoStartGate.parseDump(dump)

        assertNotNull(parsed)
        parsed!!
        assertEquals("ignore", parsed["u0a42" to null])
        assertEquals("deny", parsed["u0a42" to "com.example.crlf"])
    }

    @Test
    fun `rejects missing header, missing Settings marker, or error banners`() {
        assertNull(AutoStartGate.parseDump(""))
        assertNull(AutoStartGate.parseDump("Something else\n  Settings:"))
        assertNull(AutoStartGate.parseDump("Current AppOps Service state:\n  Uid u0a1:"))

        val errorBanner = """
            Current AppOps Service state:
              Settings:
            *** Failure dumping appops
        """.trimIndent()
        assertNull(AutoStartGate.parseDump(errorBanner))
    }

    @Test
    fun `rejects malformed uid labels, package names, and unknown modes`() {
        val badUid = """
            Current AppOps Service state:
              Settings:
              Uid bad-uid:
        """.trimIndent()
        assertNull(AutoStartGate.parseDump(badUid))

        val badPackage = """
            Current AppOps Service state:
              Settings:
              Uid u0a10:
                Package ../evil:
        """.trimIndent()
        assertNull(AutoStartGate.parseDump(badPackage))

        val unknownMode = """
            Current AppOps Service state:
              Settings:
              Uid u0a10:
                Package com.example.app:
                  RUN_ANY_IN_BACKGROUND (mystery): time=+1s ago
        """.trimIndent()
        assertNull(AutoStartGate.parseDump(unknownMode))
    }

    @Test
    fun `formats personal, work profile, and system uid labels`() {
        assertEquals("u0a0", AutoStartGate.appOpsUidLabel(10_000))
        assertEquals("u0a234", AutoStartGate.appOpsUidLabel(10_234))
        assertEquals("u0s1000", AutoStartGate.appOpsUidLabel(1_000))
        assertEquals("u10a45", AutoStartGate.appOpsUidLabel(1_010_045))
        assertEquals("u10s2000", AutoStartGate.appOpsUidLabel(1_002_000))
    }

    @Test
    fun `Mode treats null and allow as unblocked and all other recorded modes as blocked`() {
        assertFalse(AutoStartGate.Mode(null, uidWide = false).blocked)
        assertFalse(AutoStartGate.Mode("allow", uidWide = false).blocked)
        assertTrue(AutoStartGate.Mode("deny", uidWide = false).blocked)
        assertTrue(AutoStartGate.Mode("ignore", uidWide = true).blocked)
        assertTrue(AutoStartGate.Mode("default", uidWide = false).blocked)
        assertTrue(AutoStartGate.Mode("foreground", uidWide = false).blocked)
    }
}
