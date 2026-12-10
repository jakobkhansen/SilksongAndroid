// GogInstaller — unpacks the game from the Linux installer GOG sells it as.
//
// GOG ships Silksong for Linux only as an offline installer: a shell script
// (makeself + MojoSetup) with a ZIP appended to it. The game is the ZIP's
// data/noarch/game/ directory, and it is byte for byte the Steam Linux depot
// (1030303) minus Steam's own files (libsteam_api.so, steam_appid.txt), which
// the port never used. So nothing downstream needs to know where the game
// came from: it is unpacked into the app's depot directory in the same layout
// a Steam download leaves, and the build runs exactly as it does for that.
//
// The installer is read in place, through the file descriptor the system file
// picker grants, rather than through a path: a file picked from Downloads
// arrives from the downloads provider, whose document ids do not name a path
// at all. Only the ZIP is read -- its central directory, then each entry under
// data/noarch/game/ -- so the script is never run and nothing is written next
// to the installer.
//
// Same rules as DepotCopy for an unpack that is interrupted: a marker naming
// the installer goes into the app's depot before the first file, every file
// arrives under a temporary name and is renamed once whole and its CRC agrees,
// globalgamemanagers comes last, and DepotLocation.usable refuses a depot that
// still carries the marker. A file already in place at its full size is not
// unpacked again, which is the whole of the resume path.

package dev.silksong.launcher

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import java.util.zip.CRC32

object GogInstaller {

    /** Hollow Knight: Silksong on GOG. */
    const val PRODUCT_ID = "1558393671"

    /** Where the game is inside the installer's ZIP. */
    internal const val GAME_PREFIX = "data/noarch/game/"

    /** MojoSetup's description of the installer: name, version, build, language, product id. */
    private const val GAME_INFO = "data/noarch/gameinfo"

    /** In the app's depot directory while an unpack into it is under way. Holds the installer's URI. */
    private const val MARKER = ".unpacking-from"

    /**
     * The installer that was picked and not yet unpacked, under the app's
     * external files dir. A file rather than preferences for the same reason
     * as DepotLocation's pointer: a reset clears the preferences, and the
     * choice should outlive that.
     */
    private const val CHOICE = "gog-installer.txt"

    private const val STEP = "Unpacking the GOG installer"

    /** Free space kept in hand beyond the game itself. */
    private const val HEADROOM = 256L shl 20

    private const val REPORT_EVERY = 32L shl 20

    /**
     * The system file picker, for the installer.
     *
     * Not the folder picker the rest of setup uses: that one cannot select a
     * file. Any type, because what a .sh is called varies by provider --
     * application/x-sh, x-shellscript, octet-stream -- and filtering on one of
     * them hides the file on the devices that use another. It starts in
     * Download, which is where a browser puts it.
     */
    fun pickIntent(): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            putExtra(
                DocumentsContract.EXTRA_INITIAL_URI,
                DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download"),
            )
        }

    // ── what was chosen ────────────────────────────────────────────────────

    private fun choiceFile(context: Context): File? =
        context.getExternalFilesDir(null)?.let { File(it, CHOICE) }

    /** The installer the user picked, if it has not been unpacked yet. */
    fun chosen(context: Context): Uri? {
        val f = choiceFile(context)?.takeIf { it.isFile } ?: return null
        val text = runCatching { f.readText().trim() }.getOrNull().orEmpty()
        return text.takeIf { it.isNotEmpty() }?.let(Uri::parse)
    }

    fun choose(context: Context, uri: Uri) {
        val out = choiceFile(context) ?: throw IOException("no external storage to remember the installer in")
        BuildInstallation.writeAtomic(out, uri.toString())
        LauncherLog.log("gog: installer chosen: $uri")
    }

    /** Forgets the picked installer. The installer itself is the user's and is never touched. */
    fun forgetChoice(context: Context) {
        choiceFile(context)?.delete()
    }

    /** A depot directory that an unpack into has not finished. */
    fun isUnfinished(depot: File): Boolean = File(depot, MARKER).isFile

    /** The marker's lines: the installer's URI, then which build of the game it was. */
    private fun markerLines(depot: File): List<String> =
        runCatching { File(depot, MARKER).readLines().map { it.trim() } }.getOrNull().orEmpty()

    /** The unfinished unpack, if there is one: the app depot it goes into, and the installer. */
    fun pending(context: Context): Pair<File, Uri>? =
        DepotLocation.appDirs(context).firstNotNullOfOrNull { depot ->
            val from = markerLines(depot).firstOrNull()
            if (from.isNullOrEmpty()) null else depot to Uri.parse(from)
        }

    /**
     * The unfinished unpack [installer] can carry on with, or null when it has
     * to start over.
     *
     * Only one from the same build. Picking the installer again is offered for
     * when it has moved, but what gets picked may be a newer one GOG has
     * published since -- and the resume skips files by their size alone, so a
     * changed file the same size as before (a DLL padded to its alignment)
     * would be kept from the old version and the game left half of each.
     */
    private fun resumable(context: Context, installer: Installer): File? {
        val (depot, _) = pending(context) ?: return null
        val build = installer.build ?: return null
        return depot.takeIf { markerLines(it).getOrNull(1) == build }
    }

    /**
     * The installer the next port unpacks: one picked since, else the one an
     * unfinished unpack came from. Picking again is how an installer that has
     * moved is found again.
     */
    fun source(context: Context): Uri? = chosen(context) ?: pending(context)?.second

    /** Where the game goes: the unfinished unpack's depot, else where a download would. */
    fun target(context: Context): File? = pending(context)?.first ?: DepotLocation.downloadTarget(context)

    // ── checking it ────────────────────────────────────────────────────────

    /**
     * Why [uri] cannot be used, or null when it can. Reads the ZIP's index and
     * nothing else, so it is quick, but it is I/O: not on the main thread.
     */
    fun check(context: Context, uri: Uri): String? = try {
        withInstaller(context, uri) { installer ->
            LauncherLog.log(
                "gog: ${installer.info?.name ?: "unnamed"} ${installer.info?.version ?: "?"} " +
                    "(build ${installer.info?.build ?: "?"}), ${installer.files.size} game files, " +
                    "${installer.totalBytes / 1048576} MB",
            )
            installer.problem()
        }
    } catch (e: Exception) {
        // Anything at all: this runs from a coroutine on the setup screen,
        // and an archive malformed in a way the ZIP reader did not foresee
        // must be a refusal there, not a crash.
        LauncherLog.log("gog: could not read $uri", e)
        (e as? IOException)?.message ?: "that file is not a GOG game installer"
    }

    /**
     * Why the installer cannot be unpacked into the app, or null when it can.
     * Asked before the build is touched. [reclaimable] is space the caller
     * frees before unpacking; the game files already in the app count too,
     * because a fresh unpack deletes them first.
     */
    fun problem(context: Context, uri: Uri, reclaimable: Long): String? = withInstaller(context, uri) { installer ->
        installer.problem()?.let { return@withInstaller it }
        val resumed = resumable(context, installer)
        val depot = resumed ?: target(context) ?: return@withInstaller "no app storage to unpack the game into"
        val needed = (if (resumed != null) installer.bytesToUnpack(depot) else installer.totalBytes) + HEADROOM
        val replaced = if (resumed != null) 0L else depot.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val free = generateSequence(depot) { it.parentFile }.first { it.exists() }.usableSpace +
            reclaimable + replaced
        if (free >= needed) null
        else "not enough free space to unpack the game into the app: ${gb(needed)} GB needed, " +
            "${gb(free)} GB free. Free some space and try again. Nothing has been changed yet"
    }

    // ── unpacking it ───────────────────────────────────────────────────────

    /**
     * Unpacks the game from [uri] into the app, or finishes the unpack that
     * was interrupted.
     */
    fun unpack(context: Context, uri: Uri): Flow<DepotCopy.Progress> = channelFlow {
        send(DepotCopy.Progress(STEP, -1f, "reading the installer"))
        val depot = withInstaller(context, uri) { installer ->
            installer.problem()?.let { throw IOException(it) }
            val resumed = resumable(context, installer)
            if (resumed == null && pending(context) != null) {
                LauncherLog.log("gog: the unfinished unpack is from another build than ${installer.build}; starting over")
            }
            // The same directory target() names, which is where the build then
            // looks: an unfinished unpack's, wiped below when starting over.
            val depot = resumed ?: target(context)
                ?: throw IOException("no app storage to unpack the game into")
            if (resumed == null) {
                trySend(DepotCopy.Progress(STEP, -1f, "making room"))
                // Replaces whatever the app already holds, on every volume, for
                // the same reason DepotCopy does: an old copy elsewhere would win.
                BuildReset.removeGameFiles(context)
                if (depot.list()?.isNotEmpty() == true) {
                    throw IOException("could not delete the copy of the game already in $depot")
                }
                if (!depot.isDirectory && !depot.mkdirs()) throw IOException("could not create $depot")
            }
            // Rewritten on a resume too, so that it names the installer actually
            // being read when that has been picked again from somewhere else.
            BuildInstallation.writeAtomic(File(depot, MARKER), "$uri\n${installer.build.orEmpty()}")
            LauncherLog.log(
                "gog: unpacking $uri (${installer.build}) -> $depot${if (resumed != null) " (resuming)" else ""}",
            )
            var reported = 0L
            installer.unpackInto(depot) { done, total ->
                if (done - reported >= REPORT_EVERY || done == total) {
                    reported = done
                    trySend(DepotCopy.Progress(STEP, done.toFloat() / total, ToolchainFetcher.mb(done, total)))
                }
            }
            depot
        }

        // Before the marker, as in DepotCopy: once that is gone the depot
        // counts as finished, and a folder still remembered would win over it.
        DepotLocation.forget(context)
        forgetChoice(context)
        if (!File(depot, MARKER).delete()) throw IOException("could not finish unpacking into $depot")
        LauncherLog.log("gog: finished; the game is in $depot")
        // An installer this app downloaded has done its job. One the user
        // picked is theirs, and stays.
        if (GogFetcher.isOurs(context, uri)) GogFetcher.clear(context)
        send(DepotCopy.Progress(STEP, 1f, "done"))
    }.flowOn(Dispatchers.IO)

    /**
     * Opens the installer [uri] for random access for the length of [block].
     *
     * A file from cloud storage can arrive as a pipe, which can only be read
     * front to back -- and a ZIP is read from its end. That fails on the
     * first seek, and is said in terms of what to do about it.
     */
    private fun <T> withInstaller(context: Context, uri: Uri, block: (Installer) -> T): T {
        val pfd = try {
            context.contentResolver.openFileDescriptor(uri, "r")
        } catch (e: Exception) {
            // SecurityException after the grant is lost, FileNotFoundException
            // after the file is: both mean "pick it again".
            throw IOException("the installer could not be opened (${e.message}). Choose it again", e)
        } ?: throw IOException("the installer could not be opened. Choose it again")
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).use { stream ->
            val channel = stream.channel
            try {
                channel.size()
                channel.position(0)
            } catch (e: IOException) {
                throw IOException(
                    "that file can only be read from start to end, which is not enough to unpack it. " +
                        "If it is in cloud storage, download it to this device first",
                    e,
                )
            }
            Installer.open(channel).use(block)
        }
    }

    private fun gb(bytes: Long) = String.format("%.1f", bytes / 1073741824.0)

    // ── the archive ────────────────────────────────────────────────────────

    /** What MojoSetup says the installer is. */
    internal data class Info(val name: String, val version: String?, val build: String?, val productId: String?)

    /**
     * A GOG installer's game files. Android-free, so that the JVM tests can
     * drive it with an ordinary file.
     */
    internal class Installer private constructor(private val zip: ZipFile) : Closeable {

        /** The game's files and where each goes, relative to the depot. */
        val files: List<Pair<ZipArchiveEntry, String>> = zip.entries.toList()
            .filter { it.name.startsWith(GAME_PREFIX) && !it.isDirectory && !it.isUnixSymlink }
            .map { it to safeRelative(it.name.removePrefix(GAME_PREFIX)) }

        val totalBytes: Long = files.sumOf { it.first.size }

        val info: Info? = zip.getEntry(GAME_INFO)?.let { entry ->
            val lines = zip.getInputStream(entry).use { it.readBytes() }
                .toString(Charsets.UTF_8).lines().map { it.trim() }
            Info(lines[0], lines.getOrNull(1), lines.getOrNull(2), lines.getOrNull(4))
        }

        /** Which build of the game this is, e.g. "1.0.30000/89670", or null when the installer does not say. */
        val build: String? = info?.let { i ->
            if (i.version.isNullOrEmpty() || i.build.isNullOrEmpty()) null else "${i.version}/${i.build}"
        }

        /** The data directory's globalgamemanagers: the file every later step identifies the game by. */
        private fun isLast(rel: String) = rel.matches(Regex("[^/]+_Data/globalgamemanagers"))

        /** Why this is not an installer the port can be built from, or null. */
        fun problem(): String? {
            info?.productId?.let { id ->
                if (id != PRODUCT_ID) return "that is the GOG installer for ${info.name}, not for Silksong"
            }
            if (files.isEmpty()) return "that file is not a GOG game installer"
            if (files.none { isLast(it.second) }) {
                return "that installer has no \"${DepotFetcher.DATA_DIR}\" with a globalgamemanagers in it"
            }
            if (files.none { it.second == "UnityPlayer.so" }) {
                return "that is not the Linux installer. This port is built from the Linux version " +
                    "of Silksong, which GOG offers as a .sh file"
            }
            return null
        }

        /** How much is left to unpack into [dest]. */
        fun bytesToUnpack(dest: File): Long = files.filterNot { isUnpacked(it, dest) }.sumOf { it.first.size }

        /**
         * Unpacks every game file into [dest], globalgamemanagers last.
         * Safe to call again on an unpack that was interrupted at any point.
         */
        fun unpackInto(dest: File, onProgress: (done: Long, total: Long) -> Unit = { _, _ -> }) {
            val (last, rest) = files.partition { isLast(it.second) }
            // Everything else arrived before it did.
            if (last.all { isUnpacked(it, dest) }) {
                onProgress(totalBytes, totalBytes)
                return
            }
            val todo = (rest + last).filterNot { isUnpacked(it, dest) }
            val needed = todo.sumOf { it.first.size }
            dest.mkdirs()
            val free = generateSequence(dest) { it.parentFile }.first { it.exists() }.usableSpace
            if (needed > 0 && free < needed + HEADROOM) {
                throw IOException(
                    "not enough free space to unpack the game into the app: ${gb(needed + HEADROOM)} GB " +
                        "needed, ${gb(free)} GB free. Free some space and continue",
                )
            }
            val total = totalBytes.coerceAtLeast(1)
            var done = total - needed
            onProgress(done, total)
            for ((entry, rel) in todo) {
                extract(entry, File(dest, rel))
                done += entry.size
                onProgress(done, total)
            }
        }

        /** A file only ever arrives under its own name whole; the size check covers a different installer. */
        private fun isUnpacked(file: Pair<ZipArchiveEntry, String>, dest: File): Boolean {
            val out = File(dest, file.second)
            return out.isFile && out.length() == file.first.size
        }

        private fun extract(entry: ZipArchiveEntry, to: File) {
            val parent = to.parentFile ?: throw IOException("nowhere to put $to")
            if (!parent.isDirectory && !parent.mkdirs()) throw IOException("could not create $parent")
            val part = File(parent, "${to.name}.part")
            val crc = CRC32()
            zip.getInputStream(entry).use { input ->
                FileOutputStream(part).use { output ->
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        crc.update(buf, 0, n)
                        output.write(buf, 0, n)
                    }
                    // On disk before it is renamed into place, not merely in the cache.
                    output.fd.sync()
                }
            }
            if (part.length() != entry.size || (entry.crc != -1L && crc.value != entry.crc)) {
                part.delete()
                throw IOException("${entry.name} came out of the installer damaged. Download the installer again")
            }
            to.delete()
            if (!part.renameTo(to)) {
                part.delete()
                throw IOException("could not move $part into place")
            }
        }

        override fun close() = zip.close()

        companion object {
            fun open(channel: SeekableByteChannel): Installer {
                val start = zipStart(channel)
                val view = if (start == 0L) channel else Shifted(channel, start)
                val zip = try {
                    ZipFile.builder().setSeekableByteChannel(view).setIgnoreLocalFileHeader(true).get()
                } catch (e: IOException) {
                    throw IOException("that file is not a GOG game installer", e)
                }
                return try {
                    Installer(zip)
                } catch (t: Throwable) {
                    zip.close()
                    throw t
                }
            }

            /** Refuses a name that would land outside the depot. */
            private fun safeRelative(rel: String): String {
                if (rel.isEmpty() || rel.startsWith("/") || '\\' in rel || rel.split('/').any { it == ".." }) {
                    throw IOException("that installer contains a file that would be unpacked outside the game: $rel")
                }
                return rel
            }
        }
    }

    /**
     * Where the ZIP begins inside [channel].
     *
     * A ZIP appended to a script records its offsets one of two ways: from the
     * start of the ZIP, which is what GOG's installers do (Silksong's begins
     * 835,575 bytes in), or from the start of the file, which is what a tool
     * that adjusts them leaves. The central directory ends where the end record
     * begins either way, so the difference between where it is and where it
     * says it is, is the answer. Zero for an adjusted archive and for any
     * ordinary ZIP.
     *
     * A ZIP64 archive is taken at its word: its end record is followed by
     * another, and no GOG installer of this size needs one.
     */
    internal fun zipStart(channel: SeekableByteChannel): Long {
        val size = channel.size()
        val tailLength = minOf(size, 22L + 0xFFFF).toInt()
        val tail = ByteBuffer.allocate(tailLength).order(ByteOrder.LITTLE_ENDIAN)
        channel.position(size - tailLength)
        while (tail.hasRemaining()) if (channel.read(tail) < 0) break
        if (tail.hasRemaining()) throw IOException("that file could not be read to its end")
        for (i in tailLength - 22 downTo 0) {
            if (tail.getInt(i) != 0x06054b50) continue
            val cdSize = tail.getInt(i + 12).toLong() and 0xFFFFFFFFL
            val cdOffset = tail.getInt(i + 16).toLong() and 0xFFFFFFFFL
            if (cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) return 0L
            val start = (size - tailLength + i) - cdSize - cdOffset
            if (start < 0) throw IOException("that file is not a GOG game installer")
            return start
        }
        throw IOException("that file is not a GOG game installer")
    }

    /** [inner] seen from [base] onwards, read-only. */
    private class Shifted(private val inner: SeekableByteChannel, private val base: Long) : SeekableByteChannel {
        override fun read(dst: ByteBuffer): Int = inner.read(dst)
        override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()
        override fun position(): Long = inner.position() - base
        override fun position(newPosition: Long): SeekableByteChannel {
            inner.position(newPosition + base)
            return this
        }
        override fun size(): Long = inner.size() - base
        override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()
        override fun isOpen(): Boolean = inner.isOpen
        override fun close() = inner.close()
    }
}
