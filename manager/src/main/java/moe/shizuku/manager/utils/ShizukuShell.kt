package moe.shizuku.manager.utils

import android.util.Log
import java.lang.reflect.Method
import rikka.shizuku.Shizuku

private const val TAG = "ShizukuShell"

private val newProcessMethod: Method? by lazy {
    try {
        // Shizuku#newProcess is private, reach it through reflection once and reuse it.
        Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        ).apply { isAccessible = true }
    } catch (e: Throwable) {
        Log.w(TAG, "Could not resolve Shizuku#newProcess", e)
        null
    }
}

private const val MAX_OUTPUT_CHARS = 4 * 1024 * 1024

/**
 * Runs [cmd] as shell through Shizuku and returns its output, or null when it couldn't
 * run at all (server down, permission denied, no output).
 *
 * For the few facts an app is not allowed to read itself the SELinux status lives in
 * selinuxfs, which is world-readable on disk but denied to app domains by policy.
 */
fun runShellCommand(cmd: String): String? {
    val process = newShellProcess(cmd) ?: return null

    return try {
        runCatching { process.outputStream.close() }
        val output = java.io.InputStreamReader(process.inputStream, Charsets.UTF_8).use { reader ->
            val sb = StringBuilder(4096)
            val buf = CharArray(16384)
            while (sb.length < MAX_OUTPUT_CHARS) {
                val maxRead = (MAX_OUTPUT_CHARS - sb.length).coerceAtMost(buf.size)
                val n = reader.read(buf, 0, maxRead)
                if (n <= 0) break
                sb.append(buf, 0, n)
            }
            var start = 0
            var end = sb.length
            while (start < end && sb[start].isWhitespace()) start++
            while (end > start && sb[end - 1].isWhitespace()) end--
            if (start >= end) null else sb.substring(start, end)
        }
        output
    } catch (e: Throwable) {
        Log.w(TAG, "Shell command via Shizuku failed: $cmd", e)
        null
    } finally {
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.destroy() }
    }
}

/**
 * Starts [cmd] as shell through Shizuku and hands the process back without waiting for it.
 *
 * The other one reads the output to the end, which is what almost every command here wants and
 * is exactly wrong for `logcat`: it never ends. The caller reads the stream itself and kills the
 * process when it has seen enough.
 *
 * Null when there is nothing to start it with - no server, or the call refused - so a caller can
 * say so rather than sitting in front of a stream that will never produce anything.
 */
fun newShellProcess(cmd: String): Process? {
    if (!Shizuku.pingBinder()) return null
    val method = newProcessMethod ?: return null

    return try {
        method.invoke(null, arrayOf("sh", "-c", cmd), null, null) as? Process
    } catch (e: Throwable) {
        Log.w(TAG, "Could not start a shell process via Shizuku: $cmd", e)
        null
    }
}
