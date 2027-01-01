package moe.shizuku.manager.files

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.annotation.Keep
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Arrays

/**
 * The other side of [IPrivilegedFiles], running in a process Shizuku started for this app.
 *
 * Nothing here is an Android component: Shizuku loads this class into an `app_process` of its own
 * and calls it by name, which is why it must stay public with a constructor it can find, and why
 * the supplied [Context] is not kept - it is a stub of one rather than a real application context,
 * and framework calls made through it do not behave.
 *
 * What the class is for is the uid it runs under. That process is the adb shell, so `File(path)`
 * here sees the directories the app cannot: `Android/data` and `Android/obb` (the shell has the
 * supplementary group they are opened to), `/system`, `/proc`, `/storage`. `/data/data` stays
 * closed even here - the shell's SELinux domain is denied on it - and nothing in this class
 * pretends otherwise; a refusal comes back as the platform's own exception.
 *
 * Read and write are both offered because an fd is an fd: the transport decides what may be
 * opened, and the screens that offer it decide what a person can reach. Milestone one only reads.
 */
@Keep
class PrivilegedFilesService() : IPrivilegedFiles.Stub() {

    /** Shizuku may construct a user service either way, so both are accepted. */
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : this()

    override fun open(path: String, mode: Int): ParcelFileDescriptor =
        ParcelFileDescriptor.open(File(path), mode)

    /**
     * `sh -c`, with the two streams merged.
     *
     * Merged on purpose: the caller gets one string either way, and leaving stderr as a second
     * stream it never reads is how a command that writes more than a pipe's worth of errors
     * deadlocks the service it is running in. A command that fails says so by throwing, with its
     * own output as the message, so the app does not show a failure as an empty success.
     */
    override fun exec(command: String): String {
        val process = ProcessBuilder("sh", "-c", command)
            .redirectErrorStream(true)
            .start()
        try {
            runCatching { process.outputStream.close() }
            val output = process.inputStream.use { input ->
                val out = DirectByteArrayOutputStream(4096)
                val buffer = ByteArray(8 * 1024)
                var kept = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    val remaining = MAX_OUTPUT_BYTES - kept
                    if (remaining > 0) {
                        val toWrite = minOf(read, remaining)
                        out.write(buffer, 0, toWrite)
                        kept += toWrite
                    }
                }
                out.toUtf8String()
            }
            val code = process.waitFor()
            if (code != 0) {
                throw IllegalStateException(
                    output.trim().ifEmpty { "the command exited with $code" }.take(MAX_MESSAGE)
                )
            }
            return output
        } finally {
            runCatching { process.destroy() }
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
        }
    }

    /**
     * A directory, as records rather than as a shell listing.
     *
     * Parsing `ls` would be shorter and wrong: a name may contain anything including the spaces
     * and newlines the columns are separated by. Reading the directory in-process gives the names
     * the filesystem actually holds, and the escaping in [escape] keeps a name from forging a
     * record of its own.
     */
    private class DirectByteArrayOutputStream(initialCapacity: Int) : ByteArrayOutputStream(initialCapacity) {
        fun toUtf8String(): String = String(buf, 0, count, Charsets.UTF_8)
    }

    private class ListedEntry(
        val name: String,
        val isDir: Boolean,
        val size: Long,
        val modified: Long
    )

    override fun list(path: String): String {
        val entries = File(path).listFiles() ?: return ""
        if (entries.isEmpty()) return ""

        // Directories first, then by name, so the screen and the service agree on the order and
        // the app is not sorting several hundred records it just paid a binder call for.
        // Read mode, size, and mtime in a single Os.stat() syscall per entry instead of three
        // separate File.isDirectory()/length()/lastModified() syscalls.
        val sorted = Array(entries.size) { i ->
            val file = entries[i]
            val stat = runCatching { Os.stat(file.path) }.getOrNull()
            if (stat != null) {
                val isDir = OsConstants.S_ISDIR(stat.st_mode)
                ListedEntry(
                    name = file.name,
                    isDir = isDir,
                    size = if (isDir) 0L else stat.st_size,
                    modified = stat.st_mtime * 1000L
                )
            } else {
                val isDir = file.isDirectory
                ListedEntry(
                    name = file.name,
                    isDir = isDir,
                    size = if (isDir) 0L else runCatching { file.length() }.getOrDefault(0L),
                    modified = file.lastModified()
                )
            }
        }
        Arrays.sort(sorted) { a, b ->
            val dirCmp = b.isDir.compareTo(a.isDir)
            if (dirCmp != 0) dirCmp
            else String.CASE_INSENSITIVE_ORDER.compare(a.name, b.name)
        }

        val sb = StringBuilder(sorted.size * 48)
        for (i in sorted.indices) {
            if (i > 0) sb.append('\n')
            val item = sorted[i]
            sb.append(escape(item.name))
                .append('\t')
                .append(if (item.isDir) 'd' else 'f')
                .append('\t')
                .append(item.size)
                .append('\t')
                .append(item.modified)
        }
        return sb.toString()
    }

    override fun exists(path: String): Boolean = File(path).exists()

    override fun mkdir(path: String): Boolean {
        val file = File(path)
        return file.isDirectory || file.mkdirs()
    }

    override fun rename(from: String, to: String): Boolean = File(from).renameTo(File(to))

    /**
     * Deletes, deepest first.
     *
     * A directory only goes when it is empty, so the children have to be taken before it - and
     * each one's own answer matters, because a tree that could not be finished has to say so
     * rather than report success over the part that went.
     */
    override fun delete(path: String, recursive: Boolean): Boolean =
        deleteInternal(File(path), recursive, 0)

    private fun deleteInternal(file: File, recursive: Boolean, depth: Int): Boolean {
        if (depth > MAX_DELETE_DEPTH) return false
        val symlink = isSymlink(file)
        if (!file.exists() && !symlink) return false
        if (!symlink && file.isDirectory) {
            if (!recursive) return file.delete()
            file.listFiles()?.forEach { child ->
                if (!deleteInternal(child, true, depth + 1)) return false
            }
        }
        return file.delete()
    }

    private fun isSymlink(file: File): Boolean = runCatching {
        OsConstants.S_ISLNK(Os.lstat(file.path).st_mode)
    }.getOrDefault(false)

    /**
     * Leaves the process.
     *
     * Unbinding the service only drops the connection to it; the process keeps running until it
     * is told to stop, which is what this is for.
     */
    override fun destroy() {
        System.exit(0)
    }

    private companion object {
        /** Well under the binder's reply limit, so a long error cannot fail the call itself. */
        const val MAX_MESSAGE = 16 * 1024

        /** Safely below the 1 MB Android Binder transaction buffer so large outputs never crash IPC. */
        const val MAX_OUTPUT_BYTES = 512 * 1024

        /** Caps recursive tree deletion against circular bind mounts or adversarial deep trees. */
        const val MAX_DELETE_DEPTH = 64

        /**
         * Backslash first, or the escapes added for tab, carriage return and newline would be
         * escaped again.
         */
        fun escape(name: String): String {
            var needsEscape = false
            for (i in 0 until name.length) {
                val c = name[i]
                if (c == '\\' || c == '\t' || c == '\r' || c == '\n') {
                    needsEscape = true
                    break
                }
            }
            if (!needsEscape) return name
            val out = StringBuilder(name.length + 4)
            for (i in 0 until name.length) {
                when (val c = name[i]) {
                    '\\' -> out.append("\\\\")
                    '\t' -> out.append("\\t")
                    '\r' -> out.append("\\r")
                    '\n' -> out.append("\\n")
                    else -> out.append(c)
                }
            }
            return out.toString()
        }
    }
}
