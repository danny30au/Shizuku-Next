package moe.shizuku.manager.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wire-format parsing tests for [PrivilegedFiles.parse].
 *
 * File names on Android external and internal storage can contain spaces, tabs, backslashes,
 * newlines, and carriage returns. The privileged service escapes those control characters so each
 * entry stays on a single tab-delimited line; malformed records must be dropped rather than
 * misparsed into bogus files or directories.
 */
class PrivilegedFilesParseTest {

    @Test
    fun `parses normal directory and file listings`() {
        val listing = listOf(
            "Download\td\t0\t1700000000000",
            "notes.txt\tf\t4096\t1700000001234"
        ).joinToString("\n")

        val entries = PrivilegedFiles.parse(listing)

        assertEquals(2, entries.size)
        assertEquals(PrivilegedFiles.Entry("Download", true, 0L, 1700000000000L), entries[0])
        assertTrue(entries[0].directory)
        assertEquals("Download", entries[0].path)

        assertEquals(PrivilegedFiles.Entry("notes.txt", false, 4096L, 1700000001234L), entries[1])
        assertFalse(entries[1].directory)
    }

    @Test
    fun `unescapes backslashes, tabs, carriage returns, and newlines in filenames`() {
        val listing = listOf(
            """a\\b\tc\rd\ne.txt""" + "\tf\t12\t100",
            """literal\\n\\r\\t""" + "\td\t0\t200"
        ).joinToString("\n")

        val entries = PrivilegedFiles.parse(listing)

        assertEquals(2, entries.size)
        assertEquals("a\\b\tc\rd\ne.txt", entries[0].name)
        assertEquals("literal\\n\\r\\t", entries[1].name)
    }

    @Test
    fun `handles trailing backslash and unknown escape sequences safely`() {
        val listing = listOf(
            """trailing\""" + "\tf\t1\t10",
            """weird\xname""" + "\tf\t2\t20"
        ).joinToString("\n")

        val entries = PrivilegedFiles.parse(listing)

        assertEquals(2, entries.size)
        assertEquals("trailing\\", entries[0].name)
        assertEquals("weirdxname", entries[1].name)
    }

    @Test
    fun `drops malformed records including unknown kinds, bad numbers, and missing columns`() {
        val listing = listOf(
            "",
            "too_few\tf\t10",
            "unknown_kind\tl\t10\t20",
            "bad_size\tf\tnotanumber\t20",
            "bad_mtime\tf\t10\tnotanumber",
            "extra_tab\tf\t10\t20\textra",
            "valid.bin\tf\t99\t12345"
        ).joinToString("\n")

        val entries = PrivilegedFiles.parse(listing)

        assertEquals(1, entries.size)
        assertEquals(PrivilegedFiles.Entry("valid.bin", false, 99L, 12345L), entries[0])
    }

    @Test
    fun `returns empty list for empty listing`() {
        assertTrue(PrivilegedFiles.parse("").isEmpty())
    }
}
