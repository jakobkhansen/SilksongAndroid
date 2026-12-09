// DepotCopy — copies the game from the folder the user chose into the app.
//
// The game's content is not part of the build: ~7.7 GB of Addressables bundles
// are read out of the depot every time the game runs (PlayerImage.linkContent),
// rebuilt in place for Android (PlayerImage.retargetContent), and every rebuild
// reads the depot's assemblies and serialized files again. A depot the app
// downloaded already lives in the app's own directory. A folder the user chose
// used to be read and rewritten in place for the life of the install, which
// made a folder in Documents part of the game: tidying it away broke the game,
// and nothing in the app could replace or remove it.
//
// So a folder chosen now is only where the game comes FROM. The first build
// copies its data directory into the app's depot directory on the same volume
// and forgets the folder, and everything after that is the same as for a
// download. The folder itself is never written to: it stays exactly as the
// user left it, theirs to keep as a backup or to delete for the space.
//
// Copied rather than moved, on purpose: files that vanish from a folder the
// user put them in are more confusing than a few gigabytes of disk, and a
// folder still holding the game is something they can update and choose again.
// The cost is room for a second copy, checked by [problem] before the build
// is touched at all.
//
// Installs set up before this existed read their folder in place. They are
// copied too, at their next build -- and that is why the check comes first:
// a device without the room is told how much to free before anything is
// touched, rather than being left with a build taken apart for a copy that
// cannot fit. The generated C++ is counted as free space, because the
// conversion is redone after a copy anyway and SetupActivity deletes the old
// one first.
//
// Only the data directory is copied. PlayerImage.depotData found it by its
// globalgamemanagers, so it is the game's by construction, while the folder
// around it may hold anything at all. The Linux player and Steam's bookkeeping
// beside it are not needed.
//
// An interrupted copy must never pass for a finished one. A marker naming the
// source is written into the app's depot before anything is copied and removed
// only once the folder has been forgotten, and DepotLocation.usable refuses a
// depot that carries it. Every file arrives under a temporary name and is
// renamed when whole, and globalgamemanagers comes last, so the next run can
// always tell what is left.

package dev.silksong.launcher

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

object DepotCopy {

    data class Progress(val step: String, val fraction: Float, val detail: String = "")

    /** In the app's depot directory while a copy into it is under way. Holds the source's path. */
    private const val MARKER = ".copying-from"

    /** Copied last: the file every step identifies the game by. */
    private const val LAST = "globalgamemanagers"

    /** Free space kept in hand beyond the copy itself. */
    private const val HEADROOM = 256L shl 20

    private const val STEP = "Copying the game files into the app"

    /** A depot directory that a copy into has not finished. */
    fun isUnfinished(depot: File): Boolean = File(depot, MARKER).isFile

    /** The unfinished copy, if there is one: the app depot it goes into, and where it comes from. */
    fun pending(context: Context): Pair<File, File>? =
        DepotLocation.appDirs(context).firstNotNullOfOrNull { depot ->
            val from = runCatching { File(depot, MARKER).readText().trim() }.getOrNull()
            if (from.isNullOrEmpty()) null else depot to File(from)
        }

    /** Whether the game at [depot] has to be copied into the app before it is built from. */
    fun isNeeded(context: Context, depot: File): Boolean =
        pending(context) != null ||
            PlayerImage.depotData(depot)?.let { !DepotLocation.isAppOwned(context, it) } == true

    /** The app depot the game at [chosen] will be built from once [run] has copied it. */
    fun target(context: Context, chosen: File): File? =
        pending(context)?.first ?: DepotLocation.copyTarget(context, chosen)

    /**
     * Why the game at [chosen] cannot be copied into the app, or null when it
     * can. Asked before the build is touched, so that a refusal leaves the
     * installed game as it was: still playable, unless it needed this rebuild
     * anyway. [reclaimable] is space the caller will free before copying.
     *
     * Walks the game's ~2000 files, so not on the main thread.
     */
    fun problem(context: Context, chosen: File, reclaimable: Long): String? {
        DepotLocation.problemWith(chosen)?.let { return it }
        val source = PlayerImage.depotData(chosen) ?: return "no game files in $chosen"
        val depot = target(context, chosen) ?: return "no app storage to copy the game into"
        val needed = source.walkTopDown().filter { it.isFile }.sumOf { it.length() } + HEADROOM
        val free = generateSequence(depot) { it.parentFile }.first { it.exists() }.usableSpace + reclaimable
        if (free >= needed) return null
        return "not enough free space to copy the game's files into the app: ${gb(needed)} GB " +
            "needed, ${gb(free)} GB free. Free some space and try again. Nothing has been changed yet"
    }

    /**
     * Copies the game at [chosen] into the app, or finishes the copy that was
     * interrupted, in which case [chosen] is not consulted at all.
     */
    fun run(context: Context, chosen: File): Flow<Progress> = channelFlow {
        val resumed = pending(context)
        val depot: File
        val source: File
        if (resumed != null) {
            depot = resumed.first
            source = resumed.second
            LauncherLog.log("copy: resuming $source -> $depot")
        } else {
            source = PlayerImage.depotData(chosen)
                ?: throw IOException("no game files in $chosen: ${PlayerImage.depotProblemSummary(chosen)}")
            DepotLocation.problemWith(chosen)?.let { throw IOException(it) }
            depot = DepotLocation.copyTarget(context, chosen)
                ?: throw IOException("no app storage to copy the game into")
            send(Progress(STEP, -1f, "making room"))
            // The copy replaces whatever the app already holds, on every
            // volume: DepotLocation.resolve takes the first usable app copy it
            // finds, and an old one elsewhere would win.
            BuildReset.removeGameFiles(context)
            // Empty, not merely smaller: a file already in place at the right
            // size counts as copied (see copyFile), so an old one left here
            // could be kept in place of the new one.
            if (depot.list()?.isNotEmpty() == true) {
                throw IOException("could not delete the copy of the game already in $depot")
            }
            if (!depot.isDirectory && !depot.mkdirs()) throw IOException("could not create $depot")
            BuildInstallation.writeAtomic(File(depot, MARKER), source.absolutePath)
            LauncherLog.log("copy: $source -> $depot")
        }

        send(Progress(STEP, 0f, "checking what is already copied"))
        var reported = 0L
        copyTree(source, File(depot, nameFor(source))) { done, total ->
            if (done - reported >= REPORT_EVERY || done == total) {
                reported = done
                trySend(Progress(STEP, done.toFloat() / total, ToolchainFetcher.mb(done, total)))
            }
        }

        // Before the marker: once that is gone the copy counts as finished, and
        // a folder still remembered would be preferred over the app's copy.
        DepotLocation.forget(context)
        if (!File(depot, MARKER).delete()) throw IOException("could not finish the copy into $depot")
        LauncherLog.log("copy: finished; the game is in $depot")
        send(Progress(STEP, 1f, "done"))
    }.flowOn(Dispatchers.IO)

    private const val REPORT_EVERY = 32L shl 20

    /** What the data directory is called in the app. */
    private fun nameFor(source: File): String =
        if (source.name.endsWith("_Data")) source.name else DepotFetcher.DATA_DIR

    /**
     * Copies every file under [source] to the same place under [dest], [LAST]
     * last. [source] is only ever read.
     *
     * Safe to call again on a copy that was interrupted at any point, which is
     * the whole of the resume path: a file that is already in place at its
     * source's size is not copied again. [copy] is there for the tests.
     */
    internal fun copyTree(
        source: File,
        dest: File,
        copy: (File, File) -> Unit = ::copyFile,
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> },
    ) {
        // Everything else arrived before it did.
        if (File(dest, LAST).isFile) return
        if (!File(source, LAST).isFile) {
            throw IOException(
                "the game's files were being copied into the app from $source, and that folder " +
                    "no longer has them. Put it back and continue, or reset with the game's files " +
                    "deleted and supply them again",
            )
        }

        val last = File(source, LAST)
        val files = source.walkTopDown().filter { it.isFile && it != last }.toMutableList()
        files += last
        val todo = files.filterNot { isCopied(it, File(dest, it.relativeTo(source).path)) }
        val needed = todo.sumOf { it.length() }
        dest.mkdirs()
        val free = generateSequence(dest) { it.parentFile }.first { it.exists() }.usableSpace
        if (needed > 0 && free < needed + HEADROOM) {
            throw IOException(
                "not enough free space to copy the game into the app: " +
                    "${gb(needed + HEADROOM)} GB needed, ${gb(free)} GB free. Free some space and " +
                    "continue. The folder you chose is not changed by this; once the game is in " +
                    "the app, you can delete it",
            )
        }

        val total = files.sumOf { it.length() }.coerceAtLeast(1)
        var done = total - needed
        onProgress(done, total)
        for (f in todo) {
            copy(f, File(dest, f.relativeTo(source).path))
            done += f.length()
            onProgress(done, total)
        }
    }

    private fun gb(bytes: Long) = String.format("%.1f", bytes / 1073741824.0)

    /** A file only ever arrives under its own name whole; the size check covers a changed source. */
    private fun isCopied(from: File, to: File): Boolean = to.isFile && to.length() == from.length()

    internal fun copyFile(from: File, to: File) {
        val parent = to.parentFile ?: throw IOException("nowhere to put $to")
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("could not create $parent")
        val size = from.length()
        val part = File(parent, "${to.name}.part")
        FileInputStream(from).use { input ->
            FileOutputStream(part).use { output ->
                input.copyTo(output, 1 shl 20)
                // On disk before it is renamed into place, not merely in the cache.
                output.fd.sync()
            }
        }
        if (part.length() != size) {
            part.delete()
            throw IOException("could not copy $from: ${part.length()} of $size bytes written")
        }
        part.setLastModified(from.lastModified())
        to.delete()
        if (!part.renameTo(to)) {
            part.delete()
            throw IOException("could not move $part into place")
        }
    }
}
