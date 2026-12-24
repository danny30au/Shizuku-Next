package moe.shizuku.manager.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellBookmarksTest {

    @Test
    fun `newBookmark generates unique ids even within the same millisecond`() {
        val first = ShellBookmarks.newBookmark("List", "pm list packages")
        val second = ShellBookmarks.newBookmark("List", "pm list packages")
        assertNotEquals(first.id, second.id)
    }

    @Test
    fun `newBookmark trims command and falls back to first word when name is blank`() {
        val bookmark = ShellBookmarks.newBookmark("   ", "  pm list packages -3  ", id = "id-1", addedAt = 42L)
        assertEquals("id-1", bookmark.id)
        assertEquals("pm", bookmark.name)
        assertEquals("pm list packages -3", bookmark.command)
        assertEquals(42L, bookmark.addedAt)
    }

    @Test
    fun `encode and decode round-trip sorted newest first`() {
        val older = ShellBookmarks.Bookmark("a", "Older", "echo 1", 100L)
        val newer = ShellBookmarks.Bookmark("b", "Newer", "echo 2", 200L)
        val decoded = ShellBookmarks.decode(ShellBookmarks.encode(listOf(older, newer)))
        assertEquals(listOf(newer, older), decoded)
    }

    @Test
    fun `decode drops malformed entries and survives corrupt json`() {
        assertTrue(ShellBookmarks.decode(null).isEmpty())
        assertTrue(ShellBookmarks.decode("not json").isEmpty())
        val raw = """
            [
              "not an object",
              {"id": "", "name": "Missing id", "command": "id", "addedAt": 1},
              {"id": "ok", "name": "Good", "command": "whoami", "addedAt": 50}
            ]
        """.trimIndent()
        val decoded = ShellBookmarks.decode(raw)
        assertEquals(1, decoded.size)
        assertEquals("ok", decoded[0].id)
        assertEquals("whoami", decoded[0].command)
    }
}
