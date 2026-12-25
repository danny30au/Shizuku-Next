package rikka.shizuku.server.plus

import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Input validation and bounded-timeout command execution helpers for Shizuku+ server services.
 *
 * Uses explicit argv arrays via [ProcessBuilder] rather than raw shell string interpolation,
 * and avoids API 26+ [Process.waitFor] overloads so minSdk 24 builds stay lint-clean.
 */
internal object PlusShellUtil {

    private val PACKAGE_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")
    private val PERMISSION_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_.]*$")
    private val SETTING_KEY_REGEX = Regex("^[a-zA-Z0-9_.:/@-]+$")
    private val SIMPLE_TOKEN_REGEX = Regex("^[a-zA-Z0-9_.:/@+-]+$")
    private val COMPONENT_REGEX = Regex("^[a-zA-Z0-9_.$]+/[a-zA-Z0-9_.$]+$")
    private val VALID_NAMESPACES = setOf("system", "secure", "global")

    private const val DEFAULT_TIMEOUT_MS = 15_000L
    private const val MAX_OUTPUT_BYTES = 1024 * 1024

    private val ioPool = Executors.newCachedThreadPool { r ->
        Thread(r, "shizuku-plus-io").apply { isDaemon = true }
    }

    data class ShellResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
    ) {
        val isSuccess: Boolean get() = exitCode == 0
    }

    fun isValidPackageName(pkg: String?): Boolean =
        !pkg.isNullOrEmpty() && pkg.length <= 255 && PACKAGE_REGEX.matches(pkg)

    fun isValidPermissionName(perm: String?): Boolean =
        !perm.isNullOrEmpty() && perm.length <= 255 && PERMISSION_REGEX.matches(perm)

    fun isValidSettingNamespace(ns: String?): Boolean =
        ns != null && ns in VALID_NAMESPACES

    fun isValidSettingKey(key: String?): Boolean =
        !key.isNullOrEmpty() && key.length <= 255 && SETTING_KEY_REGEX.matches(key)

    fun isValidSimpleToken(token: String?): Boolean =
        !token.isNullOrEmpty() && token.length <= 255 && SIMPLE_TOKEN_REGEX.matches(token)

    fun isValidComponent(component: String?): Boolean =
        !component.isNullOrEmpty() && component.length <= 512 && COMPONENT_REGEX.matches(component)

    fun isSafeAbsolutePath(path: String?): Boolean {
        if (path.isNullOrEmpty() || !path.startsWith("/") || path.indexOf('\u0000') >= 0) {
            return false
        }
        val segments = path.split('/')
        return segments.none { it == ".." }
    }

    fun exec(vararg cmd: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): ShellResult =
        execList(cmd.asList(), timeoutMs)

    fun execList(cmd: List<String>, timeoutMs: Long = DEFAULT_TIMEOUT_MS): ShellResult {
        if (cmd.isEmpty()) return ShellResult(-1, "", "empty command")
        var process: Process? = null
        return try {
            process = ProcessBuilder(cmd).start()
            val proc = process
            val outFuture = ioPool.submit<String> { readBounded(proc.inputStream) }
            val errFuture = ioPool.submit<String> { readBounded(proc.errorStream) }
            val waitFuture = ioPool.submit<Int> { proc.waitFor() }

            val exitCode = try {
                waitFuture.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                proc.destroy()
                waitFuture.cancel(true)
                outFuture.cancel(true)
                errFuture.cancel(true)
                return ShellResult(-1, "", "command timed out")
            }

            val stdout = runCatching { outFuture.get(2_000L, TimeUnit.MILLISECONDS) }.getOrDefault("")
            val stderr = runCatching { errFuture.get(2_000L, TimeUnit.MILLISECONDS) }.getOrDefault("")
            ShellResult(exitCode, stdout, stderr)
        } catch (t: Throwable) {
            process?.destroy()
            ShellResult(-1, "", t.message ?: t.javaClass.simpleName)
        }
    }

    /**
     * Streams stdout of [cmd] through a [ParcelFileDescriptor] pipe back to the caller.
     */
    fun execPipeOutput(cmd: List<String>): ParcelFileDescriptor? {
        if (cmd.isEmpty()) return null
        return try {
            val pipe = ParcelFileDescriptor.createPipe()
            val readEnd = pipe[0]
            val writeEnd = pipe[1]
            ioPool.execute {
                var process: Process? = null
                try {
                    process = ProcessBuilder(cmd).start()
                    ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { out ->
                        process.inputStream.use { input ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                val read = input.read(buf)
                                if (read < 0) break
                                out.write(buf, 0, read)
                            }
                            out.flush()
                        }
                    }
                    runCatching { process.waitFor() }
                } catch (_: Throwable) {
                    process?.destroy()
                    runCatching { writeEnd.close() }
                }
            }
            readEnd
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Feeds [inputPfd] into stdin of [cmd] and waits up to [timeoutMs] for completion.
     */
    fun execWithInputPfd(
        cmd: List<String>,
        inputPfd: ParcelFileDescriptor?,
        timeoutMs: Long = 60_000L,
    ): ShellResult {
        if (cmd.isEmpty() || inputPfd == null) return ShellResult(-1, "", "invalid input")
        var process: Process? = null
        return try {
            process = ProcessBuilder(cmd).start()
            val proc = process
            val copyFuture = ioPool.submit {
                ParcelFileDescriptor.AutoCloseInputStream(inputPfd).use { src ->
                    proc.outputStream.use { dst ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val read = src.read(buf)
                            if (read < 0) break
                            dst.write(buf, 0, read)
                        }
                        dst.flush()
                    }
                }
            }
            val outFuture = ioPool.submit<String> { readBounded(proc.inputStream) }
            val errFuture = ioPool.submit<String> { readBounded(proc.errorStream) }
            val waitFuture = ioPool.submit<Int> { proc.waitFor() }

            runCatching { copyFuture.get(timeoutMs, TimeUnit.MILLISECONDS) }
            val exitCode = try {
                waitFuture.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                proc.destroy()
                return ShellResult(-1, "", "command timed out")
            }
            val stdout = runCatching { outFuture.get(2_000L, TimeUnit.MILLISECONDS) }.getOrDefault("")
            val stderr = runCatching { errFuture.get(2_000L, TimeUnit.MILLISECONDS) }.getOrDefault("")
            ShellResult(exitCode, stdout, stderr)
        } catch (t: Throwable) {
            process?.destroy()
            runCatching { inputPfd.close() }
            ShellResult(-1, "", t.message ?: t.javaClass.simpleName)
        }
    }

    fun openFileReadOnly(file: File): ParcelFileDescriptor? =
        runCatching {
            if (!file.isFile || !file.canRead()) return null
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }.getOrNull()

    private fun readBounded(stream: InputStream): String {
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                val toWrite = minOf(n, MAX_OUTPUT_BYTES - total)
                if (toWrite > 0) {
                    out.write(buf, 0, toWrite)
                    total += toWrite
                }
            }
            return String(out.toByteArray(), StandardCharsets.UTF_8)
        }
    }
}
