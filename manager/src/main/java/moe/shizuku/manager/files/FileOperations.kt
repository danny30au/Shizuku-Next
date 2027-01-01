package moe.shizuku.manager.files

import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException

/**
 * The things done *to* files, as opposed to with them.
 *
 * All of it runs here rather than in the service, which is a decision worth stating: the service
 * hands over descriptors and nothing else, so a copy is one process reading and writing through
 * two of them. That is what makes progress and cancelling possible at all - the app knows how far
 * along it is because it is the one moving the bytes - where a copy implemented in the service
 * would be a blocking call with nothing to report until it finished.
 *
 * Every operation stops at the first thing it cannot do and says which. A half-finished copy or a
 * zip missing its last entry is worse than a failure, because a failure is a thing a person can
 * see and do something about.
 */
object FileOperations {

    /** How much is moved between the two descriptors at a time. */
    private const val Chunk = 64 * 1024

    /** Minimum interval between progress UI callbacks during multi-file archive work. */
    private const val PROGRESS_INTERVAL_NS = 66_000_000L

    enum class Stage { COPYING, MOVING, DELETING, COMPRESSING, EXTRACTING }

    /** How far along an operation is, in bytes where bytes are being moved and in files where not. */
    data class Progress(
        val stage: Stage,
        val name: String,
        val done: Long,
        val total: Long
    ) {
        /** 0f..1f, or null where nothing knows the total - a delete, and a walk not yet finished. */
        val fraction: Float? get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else null
    }

    sealed interface Outcome {
        data object Done : Outcome
        data object Cancelled : Outcome
        data class Failed(val message: String) : Outcome
    }

    /** What a walk found: how much is under these paths, and how many files. */
    private data class Scale(val bytes: Long, val files: Int)

    suspend fun copy(
        paths: List<String>,
        into: String,
        onProgress: (Progress) -> Unit,
        cancelled: () -> Boolean
    ): Outcome = run("copy") {
        val jobs = plan(paths, into)
        val dirCache = HashMap<String, List<PrivilegedFiles.Entry>>()
        val scale = jobs.fold(Scale(0, 0)) { acc, (from, _) -> acc + weigh(from, cancelled, dirCache = dirCache) }
        val buffer = ByteArray(Chunk)
        var moved = 0L
        for ((from, to) in jobs) {
            if (cancelled()) return@run Outcome.Cancelled
            moved += transfer(from, to, moved, scale.bytes, Stage.COPYING, onProgress, cancelled, buffer, dirCache = dirCache)
                ?: return@run Outcome.Cancelled
        }
        Outcome.Done
    }

    /**
     * Moves, by renaming where it can.
     *
     * A rename is instant and a copy is not, and the only thing that tells them apart is the
     * filesystem: the service is asked first, and only when it says no does the slow path run.
     */
    suspend fun move(
        paths: List<String>,
        into: String,
        onProgress: (Progress) -> Unit,
        cancelled: () -> Boolean
    ): Outcome = run("move") {
        val jobs = plan(paths, into)
        val dirCache = HashMap<String, List<PrivilegedFiles.Entry>>()
        val weighted = jobs.map { job -> job to weigh(job.first, cancelled, dirCache = dirCache) }
        val totalBytes = weighted.sumOf { it.second.bytes }
        val buffer = ByteArray(Chunk)
        var moved = 0L

        for ((job, jobScale) in weighted) {
            val (from, to) = job
            if (cancelled()) return@run Outcome.Cancelled
            val renamed = runCatching { PrivilegedFiles.rename(from, to) }.getOrDefault(false)
            if (renamed) {
                moved += jobScale.bytes
                onProgress(Progress(Stage.MOVING, name(to), moved, totalBytes))
                continue
            }
            // Another filesystem, or a rename the platform refused: same work as a copy, with the
            // source taken away afterwards - and only afterwards, so a failed move leaves the
            // file where it was.
            val copied = transfer(from, to, moved, totalBytes, Stage.MOVING, onProgress, cancelled, buffer, dirCache = dirCache)
                ?: return@run Outcome.Cancelled
            moved += copied
            if (!runCatching { PrivilegedFiles.delete(from) }.isSuccess) {
                return@run Outcome.Failed("copied, but could not remove $from")
            }
        }
        Outcome.Done
    }

    suspend fun remove(paths: List<String>, onProgress: (Progress) -> Unit): Outcome = run("remove") {
        paths.forEachIndexed { index, path ->
            onProgress(Progress(Stage.DELETING, name(path), index.toLong(), paths.size.toLong()))
            if (!runCatching { PrivilegedFiles.delete(path) }.isSuccess) {
                return@run Outcome.Failed("could not remove ${name(path)}")
            }
        }
        Outcome.Done
    }

    /**
     * Writes a zip of everything under [paths].
     *
     * Entry names are relative to each source's own parent, which is how a zip made from a folder
     * unpacks into that folder rather than into a pile of loose files.
     */
    suspend fun compress(
        paths: List<String>,
        target: String,
        onProgress: (Progress) -> Unit,
        cancelled: () -> Boolean
    ): Outcome = run("compress") {
        data class CompressItem(val path: String, val directory: Boolean, val root: String)
        val allEntries = ArrayList<CompressItem>()
        var totalBytes = 0L

        val dirCache = HashMap<String, List<PrivilegedFiles.Entry>>()
        for (source in paths) {
            val root = File(source).parent.orEmpty()
            collect(source, cancelled, dirCache = dirCache) { path, directory, size ->
                allEntries.add(CompressItem(path, directory, root))
                if (!directory) totalBytes += size
            }
        }
        if (cancelled()) return@run Outcome.Cancelled
        val buffer = ByteArray(Chunk)
        var written = 0L
        var lastProgressNs = System.nanoTime() - PROGRESS_INTERVAL_NS

        var completed = false
        try {
            PrivilegedFiles.openWrite(target).use { descriptor ->
                ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { out ->
                    ZipOutputStream(out.buffered(Chunk)).use { zip ->
                        for ((path, directory, root) in allEntries) {
                            if (cancelled()) return@run Outcome.Cancelled
                            val entryName = path.removePrefix(root).removePrefix("/")
                            if (entryName.isEmpty()) continue

                            if (directory) {
                                // The trailing slash is what makes an unzipper see a directory rather
                                // than an empty file.
                                zip.putNextEntry(ZipEntry("$entryName/"))
                                zip.closeEntry()
                                continue
                            }

                            zip.putNextEntry(ZipEntry(entryName))
                            PrivilegedFiles.openRead(path).use { inDescriptor ->
                                ParcelFileDescriptor.AutoCloseInputStream(inDescriptor).use { input ->
                                    written += pump(input, zip, cancelled, buffer, flush = false)
                                        ?: return@run Outcome.Cancelled
                                }
                            }
                            zip.closeEntry()
                            val nowNs = System.nanoTime()
                            if (written >= totalBytes || nowNs - lastProgressNs >= PROGRESS_INTERVAL_NS) {
                                lastProgressNs = nowNs
                                onProgress(Progress(Stage.COMPRESSING, name(path), written, totalBytes))
                            }
                        }
                    }
                }
            }
            completed = true
        } finally {
            if (!completed) {
                runCatching { PrivilegedFiles.deleteIfExists(target) }
            }
        }
        Outcome.Done
    }

    /** Unpacks [archive] into [into], refusing any entry that tries to escape it. */
    suspend fun extract(
        archive: String,
        into: String,
        onProgress: (Progress) -> Unit,
        cancelled: () -> Boolean,
        openArchive: (String) -> ParcelFileDescriptor = PrivilegedFiles::openRead
    ): Outcome = run("extract") {
        if (!PrivilegedFiles.exists(into)) PrivilegedFiles.mkdir(into)
        val canonicalInto = File(into).canonicalPathOrNull()
            ?: return@run Outcome.Failed("could not resolve destination path")
        val createdDirs = HashSet<String>().apply { add(into) }
        val buffer = ByteArray(Chunk)

        openArchive(archive).use { descriptor ->
            ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
                ZipInputStream(input.buffered(Chunk)).use { zip ->
                    var done = 0L
                    var lastProgressNs = System.nanoTime() - PROGRESS_INTERVAL_NS
                    while (true) {
                        if (cancelled()) return@run Outcome.Cancelled
                        val entry = zip.nextEntry ?: break
                        val entryName = entry.name
                        if (entryName.isEmpty() ||
                            entryName.contains('\u0000') ||
                            entryName.startsWith("/") ||
                            entryName.startsWith("\\") ||
                            hasParentSegment(entryName)
                        ) {
                            return@run Outcome.Failed("archive contains an invalid entry name")
                        }

                        // Zip-slip: an archive may name `../../etc/passwd`, and following that
                        // name is how extracting a harmless-looking zip writes outside the folder
                        // it was pointed at.
                        val target = join(into, entryName)
                        if (!isInside(canonicalInto, target)) {
                            return@run Outcome.Failed("$entryName points outside ${name(into)}")
                        }

                        if (entry.isDirectory) {
                            if (createdDirs.add(target)) {
                                runCatching { PrivilegedFiles.mkdir(target) }
                            }
                        } else {
                            val parent = File(target).parent
                            if (parent != null && createdDirs.add(parent)) {
                                if (!PrivilegedFiles.exists(parent)) {
                                    PrivilegedFiles.mkdir(parent)
                                }
                            }
                            PrivilegedFiles.openWrite(target, ensureParent = false).use { outDescriptor ->
                                ParcelFileDescriptor.AutoCloseOutputStream(outDescriptor).use { out ->
                                    done += pump(zip, out, cancelled, buffer)
                                        ?: return@run Outcome.Cancelled
                                }
                            }
                        }
                        zip.closeEntry()
                        val nowNs = System.nanoTime()
                        if (nowNs - lastProgressNs >= PROGRESS_INTERVAL_NS) {
                            lastProgressNs = nowNs
                            onProgress(Progress(Stage.EXTRACTING, name(entryName), done, entry.size.coerceAtLeast(0)))
                        }
                    }
                }
            }
        }
        Outcome.Done
    }

    // ---- the parts underneath ----------------------------------------------------

    /** Where each source goes when copied into [into], named to avoid what is already there. */
    private fun plan(paths: List<String>, into: String): List<Pair<String, String>> {
        val taken = HashSet<String>()
        return paths.map { from ->
            val wanted = join(into, name(from))
            var candidate = wanted
            var counter = 1
            while (candidate in taken || PrivilegedFiles.exists(candidate)) {
                candidate = "$wanted ($counter)"
                counter++
            }
            taken.add(candidate)
            from to candidate
        }
    }

    /**
     * Copies one path onto another, recursing into directories.
     *
     * Returns the bytes moved, or null if it was cancelled - a count rather than a flag because
     * the caller is keeping the running total the progress bar reads.
     */
    private fun transfer(
        from: String,
        to: String,
        alreadyMoved: Long,
        total: Long,
        stage: Stage,
        onProgress: (Progress) -> Unit,
        cancelled: () -> Boolean,
        buffer: ByteArray,
        knownEntry: PrivilegedFiles.Entry? = null,
        dirCache: MutableMap<String, List<PrivilegedFiles.Entry>>? = null,
        depth: Int = 0
    ): Long? {
        if (depth >= MAX_TREE_DEPTH) return 0L
        val entry = knownEntry ?: entryOf(from, dirCache)
        if (entry == null) return if (cancelled()) null else fail(from)

        if (!entry.directory) {
            PrivilegedFiles.openRead(from).use { source ->
                ParcelFileDescriptor.AutoCloseInputStream(source).use { input ->
                    PrivilegedFiles.openWrite(to, ensureParent = depth == 0).use { sink ->
                        ParcelFileDescriptor.AutoCloseOutputStream(sink).use { output ->
                            val moved = pump(input, output, cancelled, buffer) ?: return null
                            onProgress(Progress(stage, name(from), alreadyMoved + moved, total))
                            return moved
                        }
                    }
                }
            }
        }

        if (!PrivilegedFiles.exists(to) && !runCatching { PrivilegedFiles.mkdir(to) }.isSuccess) {
            return fail(from)
        }

        var moved = 0L
        val children = dirCache?.remove(from) ?: PrivilegedFiles.list(from)
        for (child in children) {
            if (cancelled()) return null
            val childFrom = join(from, child.name)
            val childTo = join(to, child.name)
            val childMoved = transfer(
                childFrom,
                childTo,
                alreadyMoved + moved,
                total,
                stage,
                onProgress,
                cancelled,
                buffer,
                child,
                dirCache,
                depth + 1
            ) ?: return null
            moved += childMoved
        }
        return moved
    }

    /** What the parent believes is at [path], or null when the parent cannot say. */
    private fun entryOf(
        path: String,
        dirCache: MutableMap<String, List<PrivilegedFiles.Entry>>? = null
    ): PrivilegedFiles.Entry? = runCatching {
        val parent = File(path).parent ?: "/"
        val entries = if (dirCache != null) {
            dirCache.getOrPut(parent) { PrivilegedFiles.list(parent) }
        } else {
            PrivilegedFiles.list(parent)
        }
        entries.firstOrNull { it.name == name(path) }
    }.getOrNull()

    /** A file that vanished between the listing and the copy is a failure, not a silent skip. */
    private fun fail(path: String): Nothing = throw IOException("$path is no longer there")

    /** How much is under a path, counted so a progress bar has a denominator. */
    private fun weigh(
        path: String,
        cancelled: () -> Boolean,
        knownEntry: PrivilegedFiles.Entry? = null,
        dirCache: MutableMap<String, List<PrivilegedFiles.Entry>>? = null,
        depth: Int = 0
    ): Scale {
        if (cancelled() || depth >= MAX_TREE_DEPTH) return Scale(0, 0)
        val entry = knownEntry ?: entryOf(path, dirCache) ?: return Scale(0, 0)
        if (!entry.directory) return Scale(entry.size, 1)

        var scale = Scale(0, 0)
        runCatching {
            val children = if (dirCache != null) {
                dirCache.getOrPut(path) { PrivilegedFiles.list(path) }
            } else {
                PrivilegedFiles.list(path)
            }
            for (child in children) {
                if (cancelled()) break
                scale += weigh(join(path, child.name), cancelled, child, dirCache, depth + 1)
            }
        }
        return scale
    }

    /** Every path under one, deepest last, with what each of them is. */
    private fun collect(
        path: String,
        cancelled: () -> Boolean,
        knownEntry: PrivilegedFiles.Entry? = null,
        dirCache: MutableMap<String, List<PrivilegedFiles.Entry>>? = null,
        depth: Int = 0,
        onEach: (String, Boolean, Long) -> Unit
    ) {
        if (cancelled() || depth >= MAX_TREE_DEPTH) return
        val entry = knownEntry ?: entryOf(path, dirCache) ?: return
        onEach(path, entry.directory, entry.size)
        if (!entry.directory) return

        runCatching {
            for (child in PrivilegedFiles.list(path)) {
                if (cancelled()) break
                collect(join(path, child.name), cancelled, child, dirCache, depth + 1, onEach)
            }
        }
    }

    private const val MAX_TREE_DEPTH = 64

    private inline fun run(what: String, block: () -> Outcome): Outcome = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        Outcome.Failed(e.message ?: "could not $what")
    } catch (t: Throwable) {
        Outcome.Failed(t.message ?: "could not $what")
    }

    /** Moves bytes until the input ends, reporting how many, or null when it was cancelled. */
    private fun pump(
        input: InputStream,
        output: OutputStream,
        cancelled: () -> Boolean,
        buffer: ByteArray = ByteArray(Chunk),
        flush: Boolean = true
    ): Long? {
        var moved = 0L
        while (true) {
            if (cancelled()) return null
            val read = input.read(buffer)
            if (read <= 0) break
            output.write(buffer, 0, read)
            moved += read
        }
        // Flushed rather than left to close when writing directly to a descriptor; skipped for
        // ZipOutputStream entries so the buffered stream stays full until zip.close().
        if (flush) output.flush()
        return moved
    }

    private fun isInside(canonicalParent: String, target: String): Boolean {
        val child = File(target).canonicalPathOrNull() ?: return false
        return if (canonicalParent == "/") {
            child.startsWith("/")
        } else {
            child == canonicalParent || child.startsWith("$canonicalParent/")
        }
    }

    private fun File.canonicalPathOrNull(): String? = runCatching { canonicalPath }.getOrNull()

    private operator fun Scale.plus(other: Scale) = Scale(bytes + other.bytes, files + other.files)

    private fun name(path: String): String = path.substringAfterLast('/')

    private fun hasParentSegment(name: String): Boolean {
        var start = 0
        val len = name.length
        while (start <= len) {
            var end = start
            while (end < len && name[end] != '/' && name[end] != '\\') {
                end++
            }
            if (end - start == 2 && name[start] == '.' && name[start + 1] == '.') {
                return true
            }
            start = end + 1
        }
        return false
    }

    private fun join(parent: String, child: String): String =
        if (parent.endsWith("/")) parent + child else "$parent/$child"
}
