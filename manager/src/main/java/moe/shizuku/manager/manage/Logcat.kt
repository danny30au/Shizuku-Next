package moe.shizuku.manager.manage

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import moe.shizuku.manager.utils.Diag
import moe.shizuku.manager.utils.newShellProcess
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.RandomAccessFile
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Reading the device's own log, which an app cannot do for itself.
 *
 * Since Android 4.1 `READ_LOGS` is signature|privileged, so no app can read another app's log and
 * no user can grant it. Every log reader on Android borrows the privilege from somewhere - root,
 * or a shell - and this app is already holding a shell, which is why this belongs here rather
 * than in a log reader of its own.
 *
 * Two things are read at once and kept apart on purpose. The **screen** gets a ring of recent
 * lines, because a list that grew without bound would be a memory leak with a scrollbar. The
 * **file** gets everything, because a capture exists to be read afterwards and the line that
 * mattered is usually the one that has just scrolled off.
 *
 * One capture at a time, and it says so: a second start while one is running is refused rather
 * than quietly leaving a second `logcat` behind with nothing reading it.
 */
object Logcat {

    private const val TAG = "Logcat"

    /** How many lines the screen holds. The file holds every line there is. */
    private const val MAX_LINES = 3000

    /** How often the screen is handed the ring, rather than once per line. */
    private const val PUBLISH_NANOS = 250L * 1_000_000L

    /** What a capture will not grow past, whichever comes first. */
    private const val MAX_MILLIS = 60 * 60 * 1000L
    private const val MAX_BYTES = 24L * 1024 * 1024

    /** Under the app's own directory on shared storage, where a file manager can reach it. */
    private const val DIRECTORY = "logcat"

    /** How much of the logcat buffer is picked up before the stream is followed. */
    private const val BACKFILL = 40

    /**
     * One line, as logcat's `threadtime` format says it.
     *
     * [id] exists for the list that draws these and for nothing else. A log is full of lines that
     * are identical in every field - an app logging an empty message from three threads inside one
     * millisecond - so "when, which process, which tag, what it said" does not identify a line, and
     * Compose refuses a list whose keys repeat. It did: the whole-device capture crashed the app on
     * the first frame it drew, on DMABUFHEAPS lines that say nothing at all.
     */
    data class Line(
        val at: Long,
        val level: Char,
        val pid: Int,
        val tag: String,
        val message: String,
        /** A line that says something went wrong rather than that something happened. */
        val crash: Boolean = false,
        val id: Long = 0,
        /**
         * The line as logcat wrote it, which is what goes in the file.
         *
         * Kept and written rather than the line this app built out of it: logcat's own stamp
         * carries the date, and one rebuilt from [at] carries only a time - so a capture written
         * the other way reads back with every line at the instant the capture started, and the
         * day it happened is gone.
         */
        val raw: String = ""
    ) {
        /** The shape a reader expects, for copying a line out of the list. */
        val text: String get() = "${Diag.stamp(at)} $level/$tag(${pid}): $message"
    }

    /** What a capture is of. */
    sealed interface Scope {
        /** The name a person would use for it, in a file name and on a row. */
        val label: String

        data class App(
            val packageName: String,
            override val label: String,
            val uid: Int
        ) : Scope

        data object Device : Scope {
            override val label = "device"
        }
    }

    /** A capture that is on disk, running or finished. */
    data class Session(
        val file: File,
        val scope: String,
        val packageName: String,
        val startedAt: Long,
        val bytes: Long
    ) {
        val name: String get() = file.name
    }

    /** Everything the screen draws, in one value so it cannot be read half-updated. */
    data class State(
        val running: Boolean = false,
        val scopeLabel: String = "",
        val lines: List<Line> = emptyList(),
        val crashes: Int = 0,
        val bytes: Long = 0L,
        val file: File? = null,
        /** Set when a capture stopped for a reason nobody asked for. */
        val stoppedBy: StopReason? = null
    )

    enum class StopReason { SIZE, TIME, ENDED }

    private val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    @Volatile
    private var job: Job? = null
    private var process: Process? = null

    /** Hands every line an identity, so two identical ones are still two lines. */
    private val ids = AtomicLong()

    internal fun nextId(): Long = ids.incrementAndGet()

    private val ring = ArrayDeque<Line>(MAX_LINES + 1)
    private var startedNanos = 0L
    private var written = 0L
    private var crashes = 0
    private var lastPublishNanos = 0L
    @Volatile
    private var outFile: File? = null

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    fun isRunning(): Boolean = job != null

    /**
     * Starts reading [scope] into a new file, or says no.
     *
     * False means nothing was started - one is already running, or there is no shell to run it
     * with - which is a thing the screen has to be able to say rather than show an empty list
     * that looks like a quiet device.
     */
    fun start(context: Context, scope: Scope): Boolean {
        synchronized(lock) {
            if (job != null) return false

            val app = context.applicationContext
            val proc = newShellProcess(command(scope)) ?: return false

            val dir = File(app.getExternalFilesDir(null) ?: app.filesDir, DIRECTORY)
            runCatching { dir.mkdirs() }
            val stamp = FILE_STAMP_FORMAT.format(Date())
            val safeLabel = sanitizeFileName(scope.label)
            val file = File(dir, "$stamp-$safeLabel.log")
            val started = System.currentTimeMillis()

            if (!runCatching { file.writeText(header(scope, started)) }.isSuccess) {
                closeProcess(proc)
                return false
            }

            this.process = proc
            this.outFile = file
            startedNanos = System.nanoTime()
            written = 0
            crashes = 0
            lastPublishNanos = startedNanos - PUBLISH_NANOS
            ring.clear()
            _state.value = State(running = true, scopeLabel = scope.label, file = file)

            Diag.info(TAG, "started a capture of ${scope.label}")

            val createdJob = work.launch(start = CoroutineStart.LAZY) {
                val selfJob = coroutineContext[Job]
                var writer: Writer? = null
                val stderrDrainer = launch {
                    runCatching {
                        proc.errorStream.use { err ->
                            val buf = ByteArray(1024)
                            while (err.read(buf) > 0) {
                                // Drain stderr so logcat never blocks on a full pipe.
                            }
                        }
                    }
                }
                try {
                    runCatching { proc.outputStream.close() }
                    writer = BufferedWriter(
                        OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8),
                        32 * 1024
                    )
                    BufferedReader(
                        InputStreamReader(proc.inputStream, Charsets.UTF_8),
                        32 * 1024
                    ).useLines { lines ->
                        for (raw in lines) {
                            val nowNanos = System.nanoTime()
                            val line = parseInternal(raw, System.currentTimeMillis(), nextId(), "")
                            val currentWritten = append(line, raw, writer, nowNanos)

                            if (currentWritten >= MAX_BYTES) {
                                stopIfCurrent(selfJob, StopReason.SIZE)
                                break
                            } else if ((nowNanos - startedNanos) / 1_000_000L >= MAX_MILLIS) {
                                stopIfCurrent(selfJob, StopReason.TIME)
                                break
                            }
                        }
                    }
                    // The stream ended on its own, which happens when the shell goes away under it.
                    stopIfCurrent(selfJob, StopReason.ENDED)
                } catch (tr: Throwable) {
                    val isActiveCapture = synchronized(lock) { job === selfJob }
                    if (isActiveCapture) {
                        Diag.warn(TAG, "the capture stopped reading", tr)
                        stopIfCurrent(selfJob, StopReason.ENDED)
                    }
                } finally {
                    runCatching { writer?.flush() }
                    runCatching { writer?.close() }
                    closeProcess(proc)
                    stderrDrainer.cancel()
                }
            }
            job = createdJob
            createdJob.start()

            return true
        }
    }

    private fun stopIfCurrent(target: Job?, reason: StopReason) {
        if (target == null) return
        val isCurrent = synchronized(lock) { job === target }
        if (isCurrent) stop(reason)
    }

    /** Ends the capture, and says why if it was not the user. */
    fun stop(reason: StopReason? = null) {
        val stopped: Job
        val proc: Process?
        val snapshotLines: List<Line>
        val snapshotCrashes: Int
        val snapshotWritten: Long
        synchronized(lock) {
            stopped = job ?: return
            job = null
            proc = process
            process = null
            outFile = null
            snapshotLines = ring.toList()
            ring.clear()
            snapshotCrashes = crashes
            snapshotWritten = written
        }

        proc?.let(::closeProcess)

        _state.value = _state.value.copy(
            running = false,
            lines = snapshotLines,
            crashes = snapshotCrashes,
            bytes = snapshotWritten,
            stoppedBy = reason
        )
        Diag.info(
            TAG,
            "stopped the capture after ${snapshotWritten / 1024} kB" + (reason?.let { " ($it)" } ?: "")
        )

        // Nothing else uses the job; it ends when the process dies, which is what destroying it
        // above does. Cancelled as well so a reader parked on a stream that never ends is not
        // left holding a coroutine.
        stopped.cancel()
    }

    private fun closeProcess(proc: Process) {
        runCatching { proc.outputStream.close() }
        runCatching { proc.inputStream.close() }
        runCatching { proc.errorStream.close() }
        runCatching { proc.destroy() }
    }

    /**
     * Releases lines retained from an already-finished capture when the UI goes to the background
     * or memory is trimmed. Active captures are untouched, and finished captures remain on disk in
     * [sessions].
     */
    fun clearIdleBuffer() {
        val shouldClear = synchronized(lock) {
            if (job != null) return
            val hadLines = ring.isNotEmpty() || _state.value.lines.isNotEmpty()
            ring.clear()
            hadLines
        }
        if (shouldClear) {
            _state.value = _state.value.copy(lines = emptyList())
        }
    }

    /** Forgets whatever the last capture had to say about stopping. */
    fun clearStopReason() {
        _state.value = _state.value.copy(stoppedBy = null)
    }

    // ---- reading one line --------------------------------------------------------

    /**
     * `MM-DD HH:MM:SS.mmm PID TID LEVEL TAG: message`.
     *
     * Anything that is not that shape is kept as a line of its own rather than dropped: logcat
     * prints separators between its buffers and crash handlers print lines of their own, and a
     * reader that silently loses those is worse than one that shows them unparsed. The tag is
     * taken up to the first ": " because that is what separates it from the message, and tags are
     * padded with spaces rather than truncated.
     */
    private val LINE = Regex(
        "^(\\d{2}-\\d{2})\\s+(\\d{2}:\\d{2}:\\d{2}\\.\\d{3})\\s+(\\d+)\\s+(\\d+)\\s+" +
            "([VDIWEFAS])\\s+(.*?):\\s?(.*)$"
    )

    private fun parseThreadTime(raw: String, at: Long, id: Long, retainedRaw: String): Line? {
        val len = raw.length
        if (len < 31 || raw[2] != '-' || raw[5] != ' ' || raw[8] != ':' || raw[11] != ':' || raw[14] != '.') {
            return null
        }
        if (raw[0] !in '0'..'9' || raw[1] !in '0'..'9' || raw[3] !in '0'..'9' || raw[4] !in '0'..'9') {
            return null
        }

        var i = 18
        while (i < len && raw[i] == ' ') i++
        val pidStart = i
        var pid = 0
        while (i < len) {
            val ch = raw[i]
            if (ch !in '0'..'9') break
            val digit = ch.code - '0'.code
            if (pid > (Int.MAX_VALUE - digit) / 10) return null
            pid = pid * 10 + digit
            i++
        }
        if (i == pidStart) return null

        while (i < len && raw[i] == ' ') i++
        val tidStart = i
        while (i < len && raw[i] in '0'..'9') i++
        if (i == tidStart) return null

        while (i < len && raw[i] == ' ') i++
        if (i >= len) return null
        val level = raw[i]
        when (level) {
            'V', 'D', 'I', 'W', 'E', 'F', 'A', 'S' -> Unit
            else -> return null
        }
        i++

        while (i < len && raw[i] == ' ') i++
        var tagStart = i
        val colonIdx = raw.indexOf(':', tagStart)
        if (colonIdx < 0) return null

        while (tagStart < colonIdx && raw[tagStart] <= ' ') tagStart++
        var tagEnd = colonIdx
        while (tagEnd > tagStart && raw[tagEnd - 1] <= ' ') tagEnd--
        val tag = if (tagEnd > tagStart) raw.substring(tagStart, tagEnd) else ""
        val msgStart = if (colonIdx + 1 < len && raw[colonIdx + 1] == ' ') colonIdx + 2 else colonIdx + 1
        val message = if (msgStart <= len) raw.substring(msgStart) else ""

        return Line(
            at = at,
            level = level,
            pid = pid,
            tag = tag,
            message = message,
            crash = isCrash(message),
            id = id,
            raw = retainedRaw
        )
    }

    fun parse(raw: String, at: Long): Line = parseInternal(raw, at, 0L, raw)

    private fun parseInternal(raw: String, at: Long, id: Long, retainedRaw: String): Line {
        if (raw.isEmpty() || raw[0] !in '0'..'9') {
            return Line(at, 'I', 0, "", raw, crash = isCrash(raw), id = id, raw = retainedRaw)
        }
        parseThreadTime(raw, at, id, retainedRaw)?.let { return it }
        val match = LINE.matchEntire(raw)
            ?: return Line(at, 'I', 0, "", raw, crash = isCrash(raw), id = id, raw = retainedRaw)

        return Line(
            at = at,
            level = match.groupValues[5].firstOrNull() ?: 'I',
            pid = match.groupValues[3].toIntOrNull() ?: 0,
            // Trimmed because logcat pads a tag out to a fixed width before the colon, so
            // "Tag" arrives as "Tag     " - and a tag with trailing spaces is a tag that will
            // not match the filter somebody typed.
            tag = match.groupValues[6].trim(),
            message = match.groupValues[7],
            crash = isCrash(match.groupValues[7]),
            id = id,
            raw = retainedRaw
        )
    }

    /**
     * Caches the epoch milliseconds for the start of the most recent second parsed from a
     * saved logcat file. Logcat bursts routinely emit dozens of lines within the same second,
     * so reusing the second's base timestamp avoids ~90%+ of Gregorian Calendar recomputations.
     */
    private class StampCache(
        private val calendar: Calendar,
        private val fallbackYear: Int
    ) {
        private var lastMonth = -1
        private var lastDay = -1
        private var lastHour = -1
        private var lastMin = -1
        private var lastSec = -1
        private var lastSecBaseMillis = 0L

        fun stampOf(raw: String, fallback: Long): Long {
            if (raw.length < 18) return fallback
            if (raw[2] != '-' || raw[5] != ' ' || raw[8] != ':' || raw[11] != ':' || raw[14] != '.') {
                return fallback
            }
            val c0 = raw[0]
            val c1 = raw[1]
            val c3 = raw[3]
            val c4 = raw[4]
            val c6 = raw[6]
            val c7 = raw[7]
            val c9 = raw[9]
            val c10 = raw[10]
            val c12 = raw[12]
            val c13 = raw[13]
            val c15 = raw[15]
            val c16 = raw[16]
            val c17 = raw[17]
            if (!c0.isDigit() || !c1.isDigit() || !c3.isDigit() || !c4.isDigit() ||
                !c6.isDigit() || !c7.isDigit() || !c9.isDigit() || !c10.isDigit() ||
                !c12.isDigit() || !c13.isDigit() || !c15.isDigit() || !c16.isDigit() || !c17.isDigit()
            ) {
                return fallback
            }
            val month = (c0.code - '0'.code) * 10 + (c1.code - '0'.code)
            val day = (c3.code - '0'.code) * 10 + (c4.code - '0'.code)
            val hour = (c6.code - '0'.code) * 10 + (c7.code - '0'.code)
            val min = (c9.code - '0'.code) * 10 + (c10.code - '0'.code)
            val sec = (c12.code - '0'.code) * 10 + (c13.code - '0'.code)
            val ms = (c15.code - '0'.code) * 100 + (c16.code - '0'.code) * 10 + (c17.code - '0'.code)

            if (month != lastMonth || day != lastDay || hour != lastHour ||
                min != lastMin || sec != lastSec
            ) {
                calendar.set(Calendar.YEAR, fallbackYear)
                calendar.set(Calendar.MONTH, month - 1)
                calendar.set(Calendar.DAY_OF_MONTH, day)
                calendar.set(Calendar.HOUR_OF_DAY, hour)
                calendar.set(Calendar.MINUTE, min)
                calendar.set(Calendar.SECOND, sec)
                calendar.set(Calendar.MILLISECOND, 0)
                lastSecBaseMillis = calendar.timeInMillis
                lastMonth = month
                lastDay = day
                lastHour = hour
                lastMin = min
                lastSec = sec
            }
            return lastSecBaseMillis + ms
        }
    }

    /**
     * The lines that say something went wrong.
     *
     * A crash is not one line: `FATAL EXCEPTION` is followed by the stack, and a native one is a
     * `Fatal signal` line with the frames after it. Flagging the line that announces it is what
     * makes "jump to the next crash" possible without understanding the frames.
     */
    private val CRASH_MARKERS = arrayOf(
        "FATAL EXCEPTION",
        "Fatal signal",
        "ANR in ",
        "beginning of crash",
        "Process: "
    )

    fun isCrash(message: String): Boolean {
        if (message.length < 7) return false
        for (i in 0 until CRASH_MARKERS.size) {
            if (message.contains(CRASH_MARKERS[i])) return true
        }
        if (message.contains("signal ")) {
            if (message.contains("signal 6") || message.contains("signal 11")) return true
        }
        return false
    }

    // ---- the capture itself ------------------------------------------------------

    /**
     * The command for [scope].
     *
     * `--uid` rather than `--pid`: an app's log is its processes', it usually has more than one,
     * and its pid changes every time it restarts - which, while somebody is reproducing a crash,
     * is often exactly what it just did.
     *
     * `-T` picks up the last few lines and then follows, so a capture starts with the context it
     * needs rather than at a blank line.
     */
    private fun command(scope: Scope): String = when (scope) {
        is Scope.App -> "logcat -v threadtime --uid=${scope.uid} -T $BACKFILL"
        Scope.Device -> "logcat -v threadtime -T $BACKFILL"
    }

    /** The first line of the file, so a capture read back says what it was of. */
    private fun header(scope: Scope, startedAt: Long): String {
        val packageName = sanitizeHeaderToken((scope as? Scope.App)?.packageName.orEmpty())
        val label = sanitizeHeaderToken(scope.label).ifEmpty { "device" }
        return "$MARK scope=$label package=$packageName started=$startedAt\n"
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.replace(UNSAFE_FILENAME_CHARS, "_").trim('_', '.')
        return cleaned.ifEmpty { "capture" }.take(64)
    }

    private fun sanitizeHeaderToken(raw: String): String =
        raw.replace(HEADER_WHITESPACE, "_").trim()

    private val FILE_STAMP_FORMAT = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
    private val UNSAFE_FILENAME_CHARS = Regex("[^A-Za-z0-9._-]")
    private val HEADER_WHITESPACE = Regex("[\\s\\r\\n]+")

    private const val MARK = "#shizuku-logcat"
    private const val TAIL_SCAN_CHUNK_BYTES = 64 * 1024

    private fun append(
        line: Line,
        rawText: String,
        writer: Writer?,
        nowNanos: Long = System.nanoTime()
    ): Long {
        // The file gets the line as logcat wrote it, not as this app parsed it: whoever reads it
        // afterwards may have a better parser, and its own stamp carries the date, which the one
        // this app builds out of it does not.
        val text = rawText.ifEmpty { line.text }
        runCatching {
            writer?.write(text)
            writer?.append('\n')
        }

        val currentWritten: Long
        val snapshotLines: List<Line>?
        val snapshotCrashes: Int
        synchronized(lock) {
            ring.addLast(line)
            while (ring.size > MAX_LINES) ring.removeFirst()
            if (line.crash) crashes++
            written += text.length
            currentWritten = written
            if (nowNanos - lastPublishNanos >= PUBLISH_NANOS) {
                lastPublishNanos = nowNanos
                snapshotLines = ring.toList()
                snapshotCrashes = crashes
            } else {
                snapshotLines = null
                snapshotCrashes = 0
            }
        }

        if (snapshotLines != null) {
            runCatching { writer?.flush() }
            _state.value = _state.value.copy(
                lines = snapshotLines,
                crashes = snapshotCrashes,
                bytes = currentWritten
            )
        }
        return currentWritten
    }

    // ---- what is on disk ---------------------------------------------------------

    fun directory(context: Context): File {
        val app = context.applicationContext
        return File(app.getExternalFilesDir(null) ?: app.filesDir, DIRECTORY)
    }

    /** Every capture there is, newest first. */
    fun sessions(context: Context): List<Session> {
        val dir = directory(context)
        val files = runCatching { dir.listFiles() }.getOrNull() ?: return emptyList()

        val matchingFiles = ArrayList<File>()
        for (file in files) {
            if (file.isFile && file.name.endsWith(".log")) {
                matchingFiles.add(file)
            }
        }
        matchingFiles.sortByDescending { it.name }

        val sessions = ArrayList<Session>(matchingFiles.size)
        for (file in matchingFiles) {
            val head = runCatching { file.bufferedReader().use { it.readLine() } }.getOrNull()
            val scope = head?.substringAfter("scope=", "")?.substringBefore(' ') ?: ""
            val packageName = head?.substringAfter("package=", "")?.substringBefore(' ') ?: ""
            val started = head?.substringAfter("started=", "")?.substringBefore(' ')?.toLongOrNull()
                ?: file.lastModified()
            sessions.add(
                Session(
                    file = file,
                    scope = scope.ifEmpty { "device" },
                    packageName = packageName,
                    startedAt = started,
                    bytes = file.length()
                )
            )
        }
        return sessions
    }

    fun delete(session: Session): Boolean {
        if (isRunning() && session.file == outFile) return false
        return runCatching { session.file.delete() }.getOrDefault(false)
    }

    /**
     * Locates the byte offset where the last [maxLines] lines begin by scanning backwards in
     * 64 KB chunks. In UTF-8, `0x0A` ('\n') never appears inside multi-byte sequences, so any
     * byte immediately after `0x0A` is guaranteed to start on a valid UTF-8 character boundary.
     */
    private fun findTailStartOffset(file: File, maxLines: Int): Long {
        RandomAccessFile(file, "r").use { raf ->
            val fileLen = raf.length()
            if (fileLen <= 0L) return 0L

            var endPos = fileLen
            raf.seek(endPos - 1)
            if (raf.read() == '\n'.code) {
                endPos--
            }

            var remainingNewlines = maxLines
            var scanPos = endPos
            val chunk = ByteArray(TAIL_SCAN_CHUNK_BYTES)
            while (scanPos > 0L) {
                val readLen = minOf(chunk.size.toLong(), scanPos).toInt()
                scanPos -= readLen
                raf.seek(scanPos)
                raf.readFully(chunk, 0, readLen)
                for (i in readLen - 1 downTo 0) {
                    if (chunk[i] == '\n'.code.toByte()) {
                        remainingNewlines--
                        if (remainingNewlines == 0) {
                            return scanPos + i + 1
                        }
                    }
                }
            }
            return 0L
        }
    }

    /**
     * A saved capture, read back as lines.
     *
     * The last [limit] of them, because the interesting end of a log is the end: a capture that
     * ran for an hour is a hundred thousand lines and the screen can hold a few thousand.
     */
    fun read(session: Session, limit: Int = MAX_LINES): List<Line> {
        val cap = limit.coerceAtLeast(1)
        val rawLines = ArrayDeque<String>(cap + 1)
        runCatching {
            val file = session.file
            if (!file.isFile || file.length() <= 0L) return@runCatching
            val tailStart = findTailStartOffset(file, cap)
            FileInputStream(file).use { fis ->
                if (tailStart > 0L) {
                    fis.channel.position(tailStart)
                }
                BufferedReader(InputStreamReader(fis, Charsets.UTF_8), 32 * 1024).use { reader ->
                    var checkHeader = tailStart == 0L
                    reader.forEachLine { raw ->
                        if (checkHeader) {
                            // The header, which is about the capture rather than in it.
                            checkHeader = false
                            if (raw.startsWith(MARK)) return@forEachLine
                        }
                        rawLines.addLast(raw)
                        if (rawLines.size > cap) rawLines.removeFirst()
                    }
                }
            }
        }
        if (rawLines.isEmpty()) return emptyList()

        val at = session.startedAt
        val calendar = Calendar.getInstance()
        calendar.timeInMillis = at
        val stampCache = StampCache(calendar, calendar.get(Calendar.YEAR))
        var id = 0L
        val lines = ArrayList<Line>(rawLines.size)
        for (raw in rawLines) {
            lines.add(
                parseInternal(raw, stampCache.stampOf(raw, at), ++id, "")
            )
        }
        return lines
    }
}
