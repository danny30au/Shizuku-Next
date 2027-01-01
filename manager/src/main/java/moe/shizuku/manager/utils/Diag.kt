package moe.shizuku.manager.utils

import android.util.Log
import moe.shizuku.manager.ShizukuApplication
import moe.shizuku.manager.ktx.isUserUnlockedCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What this app did, kept where it can be read back without a computer.
 *
 * Everything the manager decides - the watch hiding and putting back, the watchdog starting a
 * server that fell over, the state machine changing its mind - happens on a device with no
 * screen for it, and the way to see it was `adb logcat`. That window is about ninety-five seconds
 * on a busy phone, so by the time anybody asks "did it work" the answer has usually scrolled
 * away: twice while this was being built, the lines that mattered had been evicted before they
 * could be read.
 *
 * So the same messages go here as well: an in-memory ring, appended to a file, pruned to the last
 * day. The ring is what the screen reads, the file is what survives the process and the phone
 * being locked, and [log] still writes to logcat so nothing that watched it before has to change.
 *
 * Deliberately not a general logger for the whole app: a line belongs here when somebody would
 * want it while holding the phone, which is the watch, the watchdog, the state machine and the
 * permissions they need. Chatty code should keep using [Log] alone.
 */
object Diag {

    /** One line: when, what kind, who said it, and what it said. */
    data class Entry(val at: Long, val level: Char, val tag: String, val message: String)

    /** How long a line is kept. A day is long enough to read yesterday's failure and short
     * enough that the file cannot grow without bound. */
    internal const val KEEP_MILLIS = 24 * 60 * 60 * 1000L

    /** The most lines held in the rolling window on disk and returned to callers. */
    internal const val MAX_LINES = 4000

    private const val FILE_NAME = "shizuku-log.txt"

    /**
     * Field separator. A unit separator rather than a comma or a tab, because the message is
     * prose that may contain anything at all and only this character cannot appear in it.
     */
    internal const val SEP = '\u001F'

    private val stampFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val stampDate = Date()

    private val store = DiagStore(
        fileProvider = { File(ShizukuApplication.application.filesDir, FILE_NAME) },
        storageReady = { ShizukuApplication.application.isUserUnlockedCompat() },
        clock = { System.currentTimeMillis() },
        keepMillis = KEEP_MILLIS,
        maxLines = MAX_LINES
    )

    /**
     * Writes one line, to logcat as well as here.
     *
     * Both from one call so that a call site cannot end up in one and not the other: the logcat
     * line is what a developer watching `adb logcat` sees, and the stored line is what the phone
     * can show hours later.
     */
    fun log(level: Char, tag: String, message: String, throwable: Throwable? = null) {
        val at = System.currentTimeMillis()
        // The exception's own name and message rather than its stack: a stack drawn onto one line
        // is unreadable on a phone, and the class and message are what say what went wrong. The
        // stack is still in logcat, which the throwable overload passes on.
        val said = if (throwable == null) {
            message
        } else {
            "$message | ${throwable.javaClass.simpleName}: ${throwable.message}"
        }
        // One line each, because the file is one line each.
        val clean = sanitizeMessage(said)

        Log.println(
            when (level) {
                'E' -> Log.ERROR
                'W' -> Log.WARN
                'D' -> Log.DEBUG
                'V' -> Log.VERBOSE
                else -> Log.INFO
            },
            tag,
            // The stack goes to logcat and not into the stored line, which is one line by
            // definition: whoever is reading the file on a phone wants the class and the message,
            // and whoever is watching logcat wants the frames.
            if (throwable == null) clean else "$clean\n${Log.getStackTraceString(throwable)}"
        )

        store.append(at, level, tag, clean)
    }

    /**
     * Stores a line that came from logcat, without writing it back there.
     *
     * Writing it back is how the log grew on every pull: the copy this app emitted matched the
     * tags the pull reads, so the next pull imported it again, one generation per refresh
     * (issue #122). The timestamp is the one the line arrived with rather than now, which also
     * makes what has been pulled a question the cursor can answer.
     */
    fun store(at: Long, level: Char, tag: String, message: String) =
        store.append(at, level, tag, sanitizeMessage(message))

    private fun sanitizeMessage(raw: String): String {
        var dirty = false
        for (i in 0 until raw.length) {
            val c = raw[i]
            if (c == SEP || c == '\n' || c == '\r') {
                dirty = true
                break
            }
        }
        if (!dirty) return raw.trim()
        val sb = StringBuilder(raw.length)
        for (i in 0 until raw.length) {
            val c = raw[i]
            sb.append(if (c == SEP || c == '\n' || c == '\r') ' ' else c)
        }
        return sb.toString().trim()
    }

    fun info(tag: String, message: String, throwable: Throwable? = null) =
        log('I', tag, message, throwable)

    fun warn(tag: String, message: String, throwable: Throwable? = null) =
        log('W', tag, message, throwable)

    fun error(tag: String, message: String, throwable: Throwable? = null) =
        log('E', tag, message, throwable)

    fun debug(tag: String, message: String, throwable: Throwable? = null) =
        log('D', tag, message, throwable)

    /**
     * The window, oldest first.
     *
     * Read from disk on demand rather than pinned in RAM for the life of the process: headless
     * watchdog and tile wakes only append lines and never open the log screen, so avoiding a
     * permanent 4,000-entry ring keeps long-lived background processes lean.
     */
    fun entries(): List<Entry> = store.entries()

    /** The tags that have said something, most talkative first, for the screen's filters. */
    fun tags(): List<String> = entries()
        .groupingBy { it.tag }
        .eachCount()
        .entries
        .sortedByDescending { it.value }
        .map { it.key }

    fun clear() {
        store.clear()
        Log.i("ShizukuManager", "the log was cleared")
    }

    /**
     * Writes the window out as a file to share, and returns where it went.
     *
     * Somewhere the user can reach without root: the app's own directory on shared storage, which
     * a file manager and the share sheet can both read.
     */
    fun export(): File? {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val dir = ShizukuApplication.application.getExternalFilesDir(null)
            ?: ShizukuApplication.application.filesDir
        val out = File(dir, "shizuku-log-$stamp.txt")
        return out.takeIf { write(it) }
    }

    /**
     * The whole window written to [file], one line each, and whether it was written.
     *
     * A file rather than the text so the caller decides where it goes: the screen saves one where
     * a file manager can find it, and a bug report shares one from the cache, which the file
     * provider already hands out - the other place a report could write is under the external
     * files directory, and everything else the app keeps there, its modules included, would be
     * reachable through the same provider if that path were exposed to it.
     */
    fun write(file: File): Boolean = runCatching {
        val snapshot = entries()
        file.bufferedWriter().use { writer ->
            synchronized(stampFormat) {
                for (entry in snapshot) {
                    stampDate.time = entry.at
                    writer.write(stampFormat.format(stampDate))
                    writer.write(' '.code)
                    writer.write(entry.level.code)
                    writer.write(' '.code)
                    writer.write(entry.tag)
                    writer.write(": ")
                    writer.write(entry.message)
                    writer.newLine()
                }
            }
        }
        true
    }.getOrDefault(false)

    /**
     * One line as a report reads it: when, how loud, who said it, and what it said.
     *
     * The same shape the export writes and a bug report carries, in one place, so the three
     * cannot drift apart.
     */
    fun line(entry: Entry): String =
        "${stamp(entry.at)} ${entry.level} ${entry.tag}: ${entry.message}"

    /** `HH:mm:ss.SSS`, the shape a log line wants. */
    fun stamp(at: Long): String = synchronized(stampFormat) {
        stampDate.time = at
        stampFormat.format(stampDate)
    }
}
