package moe.shizuku.manager.manage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Parsing and mode conversion tests for [RotationOverride] and [RotationMode].
 */
class RotationOverrideTest {

    @Test
    fun `parse extracts only packages explicitly marked true for OVERRIDE_ANY_ORIENTATION_TO_USER`() {
        val dump = """
            ChangeId(12345; name=SOME_OTHER_CHANGE; packageOverrides={com.other=true}; rawOverrides={})
            ChangeId(265464455; name=OVERRIDE_ANY_ORIENTATION_TO_USER; enableSinceTargetSdk=36; packageOverrides={com.example.one=true, com.example.off=false, com.example.two = true}; rawOverrides={com.example.off=false})
        """.trimIndent()

        val enabled = RotationOverride.parse(dump)

        assertEquals(setOf("com.example.one", "com.example.two"), enabled)
    }

    @Test
    fun `parse returns empty set for null, missing change, or empty overrides`() {
        assertTrue(RotationOverride.parse(null).isEmpty())
        assertTrue(RotationOverride.parse("").isEmpty())
        assertTrue(
            RotationOverride.parse("ChangeId(1; name=OTHER; packageOverrides={com.a=true})").isEmpty()
        )
        assertTrue(
            RotationOverride.parse(
                "ChangeId(265464455; name=OVERRIDE_ANY_ORIENTATION_TO_USER; packageOverrides={}; rawOverrides={})"
            ).isEmpty()
        )
        assertTrue(
            RotationOverride.parse(
                "ChangeId(265464455; name=OVERRIDE_ANY_ORIENTATION_TO_USER; packageOverrides={com.a=false, =true})"
            ).isEmpty()
        )
    }

    @Test
    fun `RotationMode from resolves valid names and falls back to OFF`() {
        assertEquals(RotationMode.OFF, RotationMode.from(null))
        assertEquals(RotationMode.OFF, RotationMode.from(""))
        assertEquals(RotationMode.OFF, RotationMode.from("unknown"))
        assertEquals(RotationMode.OFF, RotationMode.from("portrait"))
        assertEquals(RotationMode.OFF, RotationMode.from("OFF"))
        assertEquals(RotationMode.AUTO, RotationMode.from("AUTO"))
        assertEquals(RotationMode.PORTRAIT, RotationMode.from("PORTRAIT"))
        assertEquals(RotationMode.LANDSCAPE, RotationMode.from("LANDSCAPE"))

        assertFalse(RotationMode.OFF.forced)
        assertFalse(RotationMode.AUTO.forced)
        assertTrue(RotationMode.PORTRAIT.forced)
        assertEquals(0, RotationMode.PORTRAIT.rotation)
        assertTrue(RotationMode.LANDSCAPE.forced)
        assertEquals(1, RotationMode.LANDSCAPE.rotation)
    }
}
