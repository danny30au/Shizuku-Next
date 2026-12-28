package moe.shizuku.manager.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellHistoryTest {

    @Test
    fun `append ignores blank commands and keeps existing list intact`() {
        val existing = listOf(ShellHistory.Entry("id", 10L))
        assertEquals(existing, ShellHistory.append(existing, "   ", ranAt = 20L))
    }

    @Test
    fun `append deduplicates command and moves it to the front with new timestamp`() {
        val existing = listOf(
            ShellHistory.Entry("echo 1", 100L),
            ShellHistory.Entry("pm list packages", 90L),
            ShellHistory.Entry("echo 2", 80L)
        )
        val updated = ShellHistory.append(existing, "  pm list packages  ", ranAt = 200L)
        assertEquals(
            listOf(
                ShellHistory.Entry("pm list packages", 200L),
                ShellHistory.Entry("echo 1", 100L),
                ShellHistory.Entry("echo 2", 80L)
            ),
            updated
        )
    }

    @Test
    fun `append caps history at 100 entries dropping oldest`() {
        var entries = emptyList<ShellHistory.Entry>()
        for (i in 1..120) {
            entries = ShellHistory.append(entries, "cmd $i", ranAt = i.toLong())
        }
        assertEquals(100, entries.size)
        assertEquals("cmd 120", entries.first().command)
        assertEquals("cmd 21", entries.last().command)
    }

    @Test
    fun `encode and decode round-trip sorted newest first and drop invalid items`() {
        val a = ShellHistory.Entry("echo a", 10L)
        val b = ShellHistory.Entry("echo b", 50L)
        assertEquals(listOf(b, a), ShellHistory.decode(ShellHistory.encode(listOf(a, b))))

        assertTrue(ShellHistory.decode(null).isEmpty())
        assertTrue(ShellHistory.decode("{corrupt").isEmpty())
        val raw = """[{"command":"   ","ranAt":9},{"command":"ls","ranAt":3},42]"""
        assertEquals(listOf(ShellHistory.Entry("ls", 3L)), ShellHistory.decode(raw))
    }
}
