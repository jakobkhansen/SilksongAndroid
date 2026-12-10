// CloudSync — high-level orchestrator for cloud-save sync operations.
//
// Pull: analyzePull → pullItems. Compares each cloud entry's timestamp
// against the matching local file's mtime, buckets them into safe
// (cloud strictly newer or local-doesn't-exist) and conflicting (local
// strictly newer) sets. Caller is expected to feed pullItems either
// just the safe set (no-prompt path) or the union of safe + conflicts
// (after the user OK'd overwriting local progress with older cloud
// data). All-or-nothing — never some slots from cloud, others left
// local.
//
// Push: analyzePush → pushItems. Symmetric: safe (local newer or
// brand-new file) vs conflicting (cloud newer). Caller decides
// whether to include conflicts based on user confirmation.
//
// Target directory:
//   ${context.getExternalFilesDir(null)}/<userId-or-default>/<filename>
//
// Silksong's DesktopPlatform.Awake() sets:
//   saveDirPath = Application.persistentDataPath +
//                 "/" + (onlineSubsystem?.UserId ?: "default")
//
// On Android, Application.persistentDataPath resolves to
// /storage/emulated/0/Android/data/dev.silksong.player/files/ — the
// SAME path as context.getExternalFilesDir(null) for our launcher
// (we share the package with the game).
//
// We use "default" for the userId subdirectory because the Android
// build has no Steam-tied OnlineSubsystem yet; the game will fall
// back to "default" on first launch. Once the launcher learns the
// signed-in SteamID we can write to <steamid>/ too.
//
// Per-file rename: each cloud names a save its own way -- Steam by its
// desktop path, %WinAppDataLocalLow%Team Cherry/Hollow Knight Silksong/
// <accountId>/userN.dat, GOG as saves/userN.dat -- while local Android
// filenames are just `userN.dat`. The store ([CloudStore]: Steam Cloud or
// GOG's cloud storage, whichever account is signed in) maps between the
// two; this side only ever sees basenames and the store's own paths, and
// reuses an existing entry's path when uploading over it.
//
// Conflict model: per-direction last-write-wins by timestamp with a
// single "X is newer for N file(s) — overwrite?" prompt before any
// clobbering. Both directions are all-or-nothing once the analysis
// runs — the user either authorises the clobber and we apply the
// FULL set (safe + conflicts) or the operation aborts entirely.

package dev.silksong.launcher

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object CloudSync {

    // Hollow Knight: Silksong. Same as the .NET launcher.
    const val APP_ID = 1030300

    // Cloud transfers are latency-bound: every file is its own
    // begin/commit RPC pair plus a CDN round-trip, and Steam has no
    // multi-file transfer API. Running several at once is the only way
    // to cut the wall-clock cost. Bounded to stay well under Steam's
    // per-file TooManyPending lease and any global pending cap — 4
    // captures most of the win at low risk. Tune here if needed.
    private const val MAX_PARALLEL_TRANSFERS = 4

    /**
     * Silksong reads from <persistentDataPath>/default/userN.dat when
     * no online subsystem provides a userId. We sync cloud saves to
     * that exact directory so the game picks them up on its next
     * launch.
     *
     * Defined by [SaveDir], which is also what prepares the directory
     * before a launch -- one definition, because a cloud pull writing
     * to a different directory than the one the game reads is a bug
     * with no symptom until somebody loses a save.
     */
    private const val SAVE_SUBDIR = SaveDir.SUBDIR

    /** Phases emitted by [pullItems] and [pushItems]. */
    sealed class Event {
        data class EnumeratingFiles(val message: String) : Event()
        data class FilesListed(val files: List<CloudFile>) : Event()
        data class FileStarted(val filename: String, val index: Int, val total: Int) : Event()
        data class FileDone(val filename: String, val bytesWritten: Long) : Event()
        data class FileFailed(val filename: String, val error: String) : Event()
        data class Complete(val ok: Int, val failed: Int, val totalBytes: Long) : Event()
    }

    /**
     * A single local-target save to download from the cloud, plus the
     * matching cloud metadata so the caller can show progress info or
     * decide which subset to apply.
     */
    data class PullItem(
        val cloudFile: CloudFile,
        val localFile: File,
        val cloudTimestampUnix: Long,
        val localMtimeUnix: Long,
    )

    /**
     * Result of [analyzePull]. Symmetric to [PushAnalysis]:
     *   - [toDownload]: cloud files that are strictly newer than the
     *     local copy (or that have no local counterpart yet). Safe to
     *     fetch without prompting.
     *   - [conflicts]: cloud files where LOCAL is newer than the cloud
     *     copy. A safe auto-pull skips these (so we don't clobber a
     *     fresh local save with an older cloud version); manual / UI
     *     callers can present them as overrides if they want.
     *   - [skipped]: cloud files whose timestamp matches local
     *     exactly. No-op — would only burn bandwidth.
     */
    data class PullAnalysis(
        val toDownload: List<PullItem>,
        val conflicts: List<PullItem>,
        val skipped: List<String>,
    ) {
        val hasConflicts: Boolean get() = conflicts.isNotEmpty()
    }

    /**
     * Mirror of [analyzePush] for the pull side. Logs in, enumerates,
     * compares each cloud file's timestamp against the matching local
     * file's mtime, and buckets them by direction:
     *
     *   cloud > local (or no local file) → toDownload
     *   local > cloud                    → conflicts
     *   timestamps equal                 → skipped
     *
     * Used by auto-pull, which only ever downloads [PullAnalysis.toDownload]
     * — the conflicts list is for diagnostics only there. Manual pull
     * does NOT use this analyser (it still clobbers local with the
     * full cloud set via [pullAll]); that matches what the user
     * explicitly asked for when they originally wired the manual Pull
     * button.
     */
    suspend fun analyzePull(
        context: Context,
        account: CloudAccount,
    ): PullAnalysis = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val saveDir = saveDirFor(context)
        saveDir.mkdirs()

        account.open(context).use { store ->
            LauncherLog.log("Pull analyze: enumerating ${store.label} files…")
            val cloudFiles = store.list()

            val toDownload = mutableListOf<PullItem>()
            val conflicts = mutableListOf<PullItem>()
            val skipped = mutableListOf<String>()

            for (cf in cloudFiles) {
                val basename = cf.basename
                val local = File(saveDir, basename)
                val localMtime = if (local.isFile) local.lastModified() / 1000L else -1L
                val item = PullItem(
                    cloudFile = cf,
                    localFile = local,
                    cloudTimestampUnix = cf.timestampUnix,
                    localMtimeUnix = localMtime,
                )
                when {
                    localMtime < 0 -> {
                        toDownload.add(item)
                        LauncherLog.log(
                            "  to-download (new): $basename cloud=${cf.timestampUnix} size=${cf.size}"
                        )
                    }
                    cf.timestampUnix > localMtime -> {
                        toDownload.add(item)
                        LauncherLog.log(
                            "  to-download (cloud-newer): $basename local=$localMtime cloud=${cf.timestampUnix} delta=${cf.timestampUnix - localMtime}s sizes=${local.length()}↔${cf.size}"
                        )
                    }
                    cf.timestampUnix == localMtime -> skipped.add(basename)
                    else -> {
                        conflicts.add(item)
                        LauncherLog.log(
                            "  local-newer: $basename local=$localMtime cloud=${cf.timestampUnix} delta=${localMtime - cf.timestampUnix}s"
                        )
                    }
                }
            }

            LauncherLog.log(
                "Pull analyze: ${toDownload.size} to download, ${conflicts.size} local-newer (skipped), " +
                    "${skipped.size} unchanged"
            )
            PullAnalysis(toDownload, conflicts, skipped)
        }
    }

    /**
     * Downloads [items] in order, writing each into the local save
     * directory. Caller is expected to feed this the [PullAnalysis.toDownload]
     * list (potentially augmented with [PullAnalysis.conflicts] for a
     * "force overwrite" path, though no current caller does that).
     * Opens its own session — same rationale as [pushItems].
     */
    fun pullItems(
        context: Context,
        account: CloudAccount,
        items: List<PullItem>,
    ): Flow<Event> = channelFlow {
        if (items.isEmpty()) {
            send(Event.Complete(0, 0, 0))
            return@channelFlow
        }
        val saveDir = saveDirFor(context)
        saveDir.mkdirs()

        account.open(context).use { store ->
            val gate = Semaphore(MAX_PARALLEL_TRANSFERS)
            val ok = AtomicInteger(0)
            val failed = AtomicInteger(0)
            val totalBytes = AtomicLong(0L)
            val started = AtomicInteger(0)

            // Fan out downloads, at most MAX_PARALLEL_TRANSFERS in flight.
            // Each file is independent and its failure is caught per-item,
            // so one bad download never cancels its siblings. channelFlow
            // makes send() safe to call from these child coroutines.
            items.map { item ->
                launch(Dispatchers.IO) {
                    gate.withPermit {
                        send(Event.FileStarted(item.cloudFile.basename, started.incrementAndGet(), items.size))
                        try {
                            val bytes = store.download(item.cloudFile)
                            item.localFile.parentFile?.mkdirs()
                            item.localFile.writeBytes(bytes)
                            // Match the cloud timestamp on disk so a subsequent
                            // analyzePull recognises this file as in-sync rather
                            // than re-downloading on the next start.
                            item.localFile.setLastModified(item.cloudTimestampUnix * 1000L)
                            totalBytes.addAndGet(bytes.size.toLong())
                            ok.incrementAndGet()
                            LauncherLog.log("  ↓ ${item.localFile.name}: ${bytes.size} bytes")
                            send(Event.FileDone(item.localFile.name, bytes.size.toLong()))
                        } catch (t: Throwable) {
                            failed.incrementAndGet()
                            val msg = t.message ?: t.javaClass.simpleName
                            LauncherLog.log("  ↓ ${item.localFile.name}: FAILED — $msg")
                            android.util.Log.e("SilksongLauncher.Cloud", "pull failed for ${item.cloudFile.path}", t)
                            send(Event.FileFailed(item.localFile.name, msg))
                        }
                    }
                }
            }.joinAll()

            LauncherLog.log("Cloud pull (safe) done: ${ok.get()} ok, ${failed.get()} failed, ${totalBytes.get()} bytes")
            send(Event.Complete(ok.get(), failed.get(), totalBytes.get()))
        }
    }.flowOn(Dispatchers.IO)

    /**
     * A single local save that's a candidate for upload, paired with
     * the cloud destination path we'll write to. [cloudTimestampUnix]
     * is -1 if the cloud has no counterpart yet (i.e. a new file).
     */
    data class PushItem(
        val localFile: File,
        val cloudPath: String,
        val localMtimeUnix: Long,
        val cloudTimestampUnix: Long,
    )

    /**
     * Result of [analyzePush]:
     *   - [toUpload]: files where local mtime ≥ cloud (or cloud doesn't
     *     have it). These are safe to push without asking.
     *   - [conflicts]: files where cloud is NEWER than local. Pushing
     *     these would clobber a remote write the user hasn't seen. UI
     *     should prompt before including them.
     *   - [skipped]: local files where cloud already has the exact same
     *     timestamp (down to the second). Not uploaded — push would
     *     just churn the server-side timestamp for no gain.
     */
    data class PushAnalysis(
        val toUpload: List<PushItem>,
        val conflicts: List<PushItem>,
        val skipped: List<String>,
        /**
         * Cloud entries with no matching local file. Silksong
         * rotates its `userN.dat.bakM` backups: it keeps creating
         * new ones with higher M (e.g. bak12, bak13, …) and prunes
         * the old ones once it hits its in-game backup cap. Those
         * pruned files stay on Steam Cloud forever unless we delete
         * them, which then makes every subsequent pull
         * re-download them as "new" — Silksong locally deletes
         * them again on the next save, and we loop.
         *
         * pushItems deletes these on the cloud side AFTER any
         * uploads succeed. Two guards keep it safe:
         *   1. analyzePush returns an EMPTY list here when no local
         *      files were visible at all (external storage
         *      unavailable, save dir missing…), so a transient read
         *      failure can never wipe the whole cloud save set.
         *   2. pushFlow runs a push even when this is the only
         *      non-empty bucket (nothing to upload), so a delete-only
         *      push still prunes orphans instead of skipping them.
         */
        val toDelete: List<CloudFile>,
    ) {
        val hasConflicts: Boolean get() = conflicts.isNotEmpty()
        val all: List<PushItem> get() = toUpload + conflicts
    }

    /**
     * Logs in, enumerates the cloud, walks the local save directory and
     * partitions every `user*.dat` (and its sidecars) into upload /
     * conflict / skip buckets. Returns synchronously; no Flow, since
     * the UI normally wants the full picture before deciding whether
     * to show a confirmation dialog. Throws on log-on failure or
     * Steam-side errors.
     */
    suspend fun analyzePush(
        context: Context,
        account: CloudAccount,
    ): PushAnalysis = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val saveDir = saveDirFor(context)
        val locals = collectLocalSaveFiles(saveDir)
        LauncherLog.log("Push analyze: found ${locals.size} local save file(s) in ${saveDir.absolutePath}")

        account.open(context).use { store ->
            LauncherLog.log("Push analyze: enumerating ${store.label} files…")
            val cloudFiles = store.list()

            // Map cloud entries by basename. The store lists only the
            // root save folder, so basenames are unique 1:1 — desktop-only
            // subfolder duplicates are not in it.
            val cloudByBasename = cloudFiles.associateBy { it.basename }

            val toUpload = mutableListOf<PushItem>()
            val conflicts = mutableListOf<PushItem>()
            val skipped = mutableListOf<String>()

            val localBasenames = locals.map { it.name }.toSet()
            // Cloud entries the local side no longer has — typically
            // Silksong's rotated-out userN.dat.bakM backups. See
            // PushAnalysis.toDelete kdoc.
            //
            // CRITICAL safety: only ever prune when we actually saw
            // local files. An empty `locals` (external storage
            // unmounted, app data wiped before a sync, the save dir
            // not yet created…) would otherwise leave `localBasenames`
            // empty, flag EVERY cloud entry as an orphan, and wipe the
            // user's entire cloud save set. No visible local files →
            // delete nothing.
            val toDelete = if (locals.isEmpty()) {
                emptyList()
            } else {
                cloudFiles.filter { it.basename !in localBasenames }
            }

            for (local in locals) {
                val basename = local.name
                val mtimeSec = local.lastModified() / 1000L
                val cloud = cloudByBasename[basename]
                if (cloud == null) {
                    // New file — push it.
                    toUpload.add(
                        PushItem(
                            localFile = local,
                            cloudPath = store.pathFor(basename),
                            localMtimeUnix = mtimeSec,
                            cloudTimestampUnix = -1,
                        )
                    )
                    continue
                }
                val item = PushItem(
                    localFile = local,
                    cloudPath = cloud.path,
                    localMtimeUnix = mtimeSec,
                    cloudTimestampUnix = cloud.timestampUnix,
                )
                when {
                    mtimeSec == cloud.timestampUnix -> skipped.add(basename)
                    mtimeSec > cloud.timestampUnix -> toUpload.add(item)
                    else -> conflicts.add(item)
                }
            }

            LauncherLog.log(
                "Push analyze: ${toUpload.size} to upload, ${conflicts.size} conflict(s), " +
                    "${skipped.size} unchanged, ${toDelete.size} cloud orphan(s) to delete"
            )
            PushAnalysis(toUpload, conflicts, skipped, toDelete)
        }
    }

    /**
     * Performs the actual upload of [items] (which the caller built
     * from [PushAnalysis], optionally including conflicts the user
     * confirmed). Opens its own session — analyze + push are
     * independent operations; the small extra login cost is worth not
     * having to thread a signed-in store across UI boundaries.
     */
    fun pushItems(
        context: Context,
        account: CloudAccount,
        items: List<PushItem>,
        toDelete: List<CloudFile> = emptyList(),
    ): Flow<Event> = channelFlow {
        if (items.isEmpty() && toDelete.isEmpty()) {
            send(Event.Complete(0, 0, 0))
            return@channelFlow
        }

        account.open(context).use { store ->
            val gate = Semaphore(MAX_PARALLEL_TRANSFERS)
            val ok = AtomicInteger(0)
            val failed = AtomicInteger(0)
            val totalBytes = AtomicLong(0L)
            val started = AtomicInteger(0)
            val succeeded = ConcurrentLinkedQueue<PushItem>()

            // Fan out uploads, at most MAX_PARALLEL_TRANSFERS in flight.
            // Per-file errors are caught so one failure never cancels the
            // rest; TooManyPending is a per-file lease, so distinct files
            // uploading concurrently are safe. channelFlow makes send()
            // safe to call from these child coroutines.
            items.map { item ->
                launch(Dispatchers.IO) {
                    gate.withPermit {
                        send(Event.FileStarted(item.localFile.name, started.incrementAndGet(), items.size))
                        try {
                            val content = item.localFile.readBytes()
                            store.upload(item.cloudPath, content, item.localMtimeUnix)
                            totalBytes.addAndGet(content.size.toLong())
                            ok.incrementAndGet()
                            succeeded.add(item)
                            LauncherLog.log(
                                "  ↑ ${item.localFile.name}: ${content.size} bytes -> ${item.cloudPath} (ts=${item.localMtimeUnix})"
                            )
                            send(Event.FileDone(item.localFile.name, content.size.toLong()))
                        } catch (t: Throwable) {
                            failed.incrementAndGet()
                            val msg = t.message ?: t.javaClass.simpleName
                            LauncherLog.log("  ↑ ${item.localFile.name}: FAILED — $msg")
                            android.util.Log.e("SilksongLauncher.Cloud", "push failed for ${item.cloudPath}", t)
                            send(Event.FileFailed(item.localFile.name, msg))
                        }
                    }
                }
            }.joinAll()

            // Drop cloud-side orphans (files local no longer has).
            // Done AFTER all uploads finish so a partial-failure scenario
            // doesn't lose data — we only ever remove from cloud what we
            // KNOW exists somewhere as the desktop copy already (the user
            // pulled it once and the game then expired it). Failures here
            // are non-fatal; they'll be retried next push. Parallelised
            // with the same bound.
            toDelete.map { orphan ->
                launch(Dispatchers.IO) {
                    gate.withPermit {
                        try {
                            store.delete(orphan)
                            LauncherLog.log("  ✗ deleted cloud orphan: ${orphan.basename}")
                        } catch (t: Throwable) {
                            val msg = t.message ?: t.javaClass.simpleName
                            LauncherLog.log("  ✗ delete failed for ${orphan.basename}: $msg")
                            android.util.Log.e("SilksongLauncher.Cloud", "delete failed for ${orphan.path}", t)
                        }
                    }
                }
            }.joinAll()

            // Re-align local mtimes with whatever Steam ended up
            // storing for each file. Steam dedupes uploads by SHA-1
            // of the raw bytes: if the file we just uploaded has
            // the same content as the existing cloud copy, the
            // upload succeeds but the cloud's timestamp is NOT
            // updated — and we'd then perpetually re-detect
            // "local-newer" for that file (the game touches mtime
            // even when the bytes don't change — common for
            // `shared.dat`, which gets rewritten with identical 305
            // bytes on every launch). One re-enumeration after the
            // push lets us snap local mtime to cloud's authoritative
            // timestamp for each succeeded file, breaking the loop.
            //
            // It also proves the upload landed: Steam has accepted an
            // upload and then not stored it (a path outside Silksong's
            // cloud folder), and counting those as "ok" hid that from
            // the user on every push.
            if (succeeded.isNotEmpty()) {
                try {
                    val after = store.list().associateBy { it.path }
                    for (item in succeeded) {
                        val cur = after[item.cloudPath]
                        if (cur == null) {
                            ok.decrementAndGet()
                            failed.incrementAndGet()
                            LauncherLog.log("  ↑ ${item.localFile.name}: FAILED — not on ${store.label} after upload (${item.cloudPath})")
                            continue
                        }
                        item.localFile.setLastModified(cur.timestampUnix * 1000L)
                    }
                } catch (t: Throwable) {
                    LauncherLog.log("  (post-push verification skipped: ${t.message ?: t.javaClass.simpleName})")
                }
            }

            LauncherLog.log("Cloud push done: ${ok.get()} ok, ${failed.get()} failed, ${totalBytes.get()} bytes, ${toDelete.size} deleted")
            send(Event.Complete(ok.get(), failed.get(), totalBytes.get()))
        }
    }.flowOn(Dispatchers.IO)

    private fun saveDirFor(context: Context): File = SaveDir.of(context)

    /**
     * Local save files we consider candidates for push: every plain
     * file directly inside the save directory (skipping
     * subdirectories and dot-prefixed hidden files, but otherwise
     * not filtering by extension). Silksong scatters its writes
     * across `user1.dat`, `user1.dat.bak1`, `user1_1.0.30000.dat`,
     * `shared.dat`, `shared.dat.bak`, `restoreData2.dat`,
     * `NodeLrestoreData1.dat`, …, and there's no guarantee the
     * extension set won't grow in a patch. Sticking to an
     * extension allow-list lost us pushes of `.bak*` files
     * previously; better to round-trip whatever Silksong's writers
     * leave in the directory.
     *
     * We DO skip dot-files because Android filesystems occasionally
     * deposit `.thumbs` / `.nomedia` / similar artefacts in
     * persistent dirs, and there's no reason to round-trip those
     * through Steam Cloud.
     */
    private fun collectLocalSaveFiles(saveDir: File): List<File> {
        if (!saveDir.isDirectory) return emptyList()
        val children = saveDir.listFiles() ?: return emptyList()
        return children
            .filter { it.isFile && !it.name.startsWith(".") }
            .sortedBy { it.name }
    }
}
