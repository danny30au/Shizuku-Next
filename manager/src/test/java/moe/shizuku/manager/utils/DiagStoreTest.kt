package moe.shizuku.manager.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DiagStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `appends directly to disk when unlocked without retaining entries in memory`() {
        val logFile = File(tempFolder.root, "shizuku-log.txt")
        var now = 10_000L
        val store = DiagStore(
            fileProvider = { logFile },
            storageReady = { true },
            clock = { now },
            keepMillis = 60_000L,
            maxLines = 10
        )

        store.append(now, 'I', "Watchdog", "started")
        now += 1_000L
        store.append(now, 'W', "Watchdog", "retrying")

        assertEquals(0, store.pendingCount())
        assertTrue(logFile.exists())
        val entries = store.entries()
        assertEquals(2, entries.size)
        assertEquals("started", entries[0].message)
        assertEquals("retrying", entries[1].message)
        assertEquals(0, store.pendingCount())
    }

    @Test
    fun `buffers pre-unlock lines and flushes them in order after unlock`() {
        val logFile = File(tempFolder.root, "shizuku-log.txt")
        var unlocked = false
        var now = 10_000L
        val store = DiagStore(
            fileProvider = { logFile },
            storageReady = { unlocked },
            clock = { now },
            keepMillis = 60_000L,
            maxLines = 10
        )

        store.append(now, 'I', "Boot", "early-1")
        now += 500L
        store.append(now, 'I', "Boot", "early-2")
        assertEquals(2, store.pendingCount())
        assertFalse(logFile.exists())
        assertEquals(listOf("early-1", "early-2"), store.entries().map { it.message })

        unlocked = true
        now += 500L
        store.append(now, 'I', "Boot", "after-unlock")

        assertEquals(0, store.pendingCount())
        assertEquals(
            listOf("early-1", "early-2", "after-unlock"),
            store.entries().map { it.message }
        )
    }

    @Test
    fun `prunes expired entries and compacts disk file after maxLines appends`() {
        val logFile = File(tempFolder.root, "shizuku-log.txt")
        var now = 100_000L
        val store = DiagStore(
            fileProvider = { logFile },
            storageReady = { true },
            clock = { now },
            keepMillis = 5_000L,
            maxLines = 4
        )

        store.append(90_000L, 'I', "Old", "expired")
        store.append(98_000L, 'I', "Tag", "m1")
        store.append(99_000L, 'I', "Tag", "m2")
        store.append(100_000L, 'I', "Tag", "m3")

        // The 4th append hits maxLines and compacts expired lines on disk.
        val rawLinesAfterCompact = logFile.readLines(Charsets.UTF_8)
        assertEquals(3, rawLinesAfterCompact.size)
        assertEquals(listOf("m1", "m2", "m3"), store.entries().map { it.message })

        store.append(100_100L, 'I', "Tag", "m4")
        store.append(100_200L, 'I', "Tag", "m5")
        assertEquals(listOf("m2", "m3", "m4", "m5"), store.entries().map { it.message })
    }

    @Test
    fun `clear removes pending buffer and deletes backing file`() {
        val logFile = File(tempFolder.root, "shizuku-log.txt")
        val store = DiagStore(
            fileProvider = { logFile },
            storageReady = { true },
            clock = { 10_000L },
            keepMillis = 60_000L,
            maxLines = 10
        )

        store.append(10_000L, 'I', "Tag", "hello")
        assertTrue(logFile.exists())

        store.clear()
        assertFalse(logFile.exists())
        assertEquals(0, store.pendingCount())
        assertTrue(store.entries().isEmpty())
    }
}
