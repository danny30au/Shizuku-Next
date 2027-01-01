package moe.shizuku.manager.utils

import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter

/**
 * Disk-backed rolling log store used by [Diag].
 *
 * Lines written after the user unlocks credential-encrypted storage are appended directly to disk
 * instead of being mirrored in a permanent 4,000-entry in-memory ring. That keeps headless wakes
 * (`WatchdogService`, `HidingWatchService`, `RingerLockService`, tiles, and widgets) from holding
 * megabytes of log strings in RAM for the life of the process.
 *
 * Lines written before the first unlock (Direct Boot) are buffered in [pending] until storage is
 * ready, then flushed to disk in chronological order.
 */
internal class DiagStore(
    private val fileProvider: () -> File,
    private val storageReady: () -> Boolean,
    private val clock: () -> Long,
    private val keepMillis: Long = Diag.KEEP_MILLIS,
    private val maxLines: Int = Diag.MAX_LINES
) {
    private val lock = Any()
    private val pending = ArrayDeque<Diag.Entry>()
    private var appendedSinceCompact = 0
    private var ensuredParent: File? = null

    fun append(at: Long, level: Char, tag: String, clean: String) {
        synchronized(lock) {
            val entry = Diag.Entry(at, level, tag, clean)
            if (!storageReady()) {
                pending.addLast(entry)
                while (pending.size > maxLines) pending.removeFirst()
                return
            }

            val f = fileProvider()
            val pendingCountBefore = pending.size
            val appended = runCatching {
                val parent = f.parentFile
                if (parent != null && ensuredParent != parent) {
                    parent.mkdirs()
                    ensuredParent = parent
                }
                if (pendingCountBefore == 0) {
                    FileOutputStream(f, true).use { fos ->
                        fos.write(entry.serialiseLine().toByteArray(Charsets.UTF_8))
                    }
                } else {
                    OutputStreamWriter(FileOutputStream(f, true), Charsets.UTF_8).buffered().use { writer ->
                        for (queued in pending) {
                            writer.writeEntry(queued)
                        }
                        writer.writeEntry(entry)
                    }
                }
            }.isSuccess

            if (appended) {
                pending.clear()
                appendedSinceCompact += pendingCountBefore + 1
                if (appendedSinceCompact >= maxLines) {
                    compactLocked(f, clock() - keepMillis)
                }
            } else {
                ensuredParent = null
                pending.addLast(entry)
                while (pending.size > maxLines) pending.removeFirst()
            }
        }
    }

    fun entries(): List<Diag.Entry> = synchronized(lock) {
        val cutoff = clock() - keepMillis
        if (!storageReady()) {
            while (pending.isNotEmpty() && pending.first().at < cutoff) {
                pending.removeFirst()
            }
            return pending.toList()
        }

        val f = fileProvider()
        val (window, pruned) = readWindowLocked(f, cutoff)
        val hadPending = pending.isNotEmpty()
        var pendingPruned = false
        for (queued in pending) {
            if (queued.at < cutoff) {
                pendingPruned = true
                continue
            }
            window.addLast(queued)
            if (window.size > maxLines) {
                window.removeFirst()
                pendingPruned = true
            }
        }

        if (pruned || pendingPruned || hadPending) {
            if (runCatching { rewriteLocked(f, window) }.isSuccess) {
                pending.clear()
            }
        }
        window.toList()
    }

    fun clear() {
        synchronized(lock) {
            pending.clear()
            appendedSinceCompact = 0
            ensuredParent = null
            runCatching { fileProvider().delete() }
        }
    }

    internal fun pendingCount(): Int = synchronized(lock) { pending.size }

    private fun compactLocked(file: File, cutoff: Long) {
        val (window, _) = readWindowLocked(file, cutoff)
        runCatching { rewriteLocked(file, window) }
    }

    private fun readWindowLocked(file: File, cutoff: Long): Pair<ArrayDeque<Diag.Entry>, Boolean> {
        val window = ArrayDeque<Diag.Entry>(minOf(maxLines, 256).coerceAtLeast(16))
        var pruned = false
        if (file.exists()) {
            runCatching {
                file.forEachLine(Charsets.UTF_8) { line ->
                    val p1 = line.indexOf(Diag.SEP)
                    if (p1 < 0) {
                        pruned = true
                        return@forEachLine
                    }
                    val p2 = line.indexOf(Diag.SEP, p1 + 1)
                    if (p2 < 0) {
                        pruned = true
                        return@forEachLine
                    }
                    val p3 = line.indexOf(Diag.SEP, p2 + 1)
                    if (p3 < 0) {
                        pruned = true
                        return@forEachLine
                    }

                    val at = parseTimestampOrNull(line, p1)
                    if (at == null || at < cutoff) {
                        pruned = true
                        return@forEachLine
                    }

                    val level = if (p2 > p1 + 1) line[p1 + 1] else 'I'
                    val tag = line.substring(p2 + 1, p3)
                    val rawMsg = line.substring(p3 + 1)
                    val message = if (rawMsg.indexOf(Diag.SEP) >= 0) rawMsg.replace(Diag.SEP.toString(), "") else rawMsg

                    window.addLast(
                        Diag.Entry(
                            at = at,
                            level = level,
                            tag = tag,
                            message = message
                        )
                    )
                    if (window.size > maxLines) {
                        window.removeFirst()
                        pruned = true
                    }
                }
            }
        }
        return window to pruned
    }

    private fun parseTimestampOrNull(line: String, end: Int): Long? {
        if (end <= 0) return null
        var i = 0
        var negative = false
        var limit = -Long.MAX_VALUE
        val first = line[0]
        if (first < '0') {
            if (first == '-') {
                negative = true
                limit = Long.MIN_VALUE
            } else if (first != '+') {
                return null
            }
            if (end == 1) return null
            i = 1
        }
        val multMin = limit / 10L
        var result = 0L
        while (i < end) {
            val digit = line[i] - '0'
            if (digit !in 0..9) return null
            if (result < multMin) return null
            result *= 10L
            if (result < limit + digit) return null
            result -= digit
            i++
        }
        return if (negative) result else -result
    }

    private fun rewriteLocked(file: File, window: ArrayDeque<Diag.Entry>) {
        appendedSinceCompact = 0
        if (window.isEmpty()) {
            file.delete()
            return
        }
        val parent = file.parentFile
        parent?.mkdirs()
        // Write to a sibling temporary file and atomically swap it into place so a process kill
        // mid-compaction cannot leave the diagnostic log truncated or empty.
        val tmp = File(parent, "${file.name}.tmp")
        try {
            tmp.bufferedWriter(Charsets.UTF_8).use { writer ->
                for (entry in window) {
                    writer.writeEntry(entry)
                }
            }
            if (!tmp.renameTo(file)) {
                file.bufferedWriter(Charsets.UTF_8).use { writer ->
                    for (entry in window) {
                        writer.writeEntry(entry)
                    }
                }
                tmp.delete()
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    private fun BufferedWriter.writeEntry(entry: Diag.Entry) {
        write(entry.at.toString())
        append(Diag.SEP)
        append(entry.level)
        append(Diag.SEP)
        write(entry.tag)
        append(Diag.SEP)
        write(entry.message)
        append('\n')
    }

    private fun Diag.Entry.serialiseLine(): String =
        StringBuilder(tag.length + message.length + 24)
            .append(at)
            .append(Diag.SEP)
            .append(level)
            .append(Diag.SEP)
            .append(tag)
            .append(Diag.SEP)
            .append(message)
            .append('\n')
            .toString()
}
