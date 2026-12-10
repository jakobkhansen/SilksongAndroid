// CloudStore — one place saves can sync with, and which one that is.
//
// CloudSync decides WHAT to move -- which side is newer, what to prompt
// about, which orphans to prune -- and that does not depend on where the
// saves go. Where they go is this: a list of the cloud's save files, and
// download, upload and delete for one of them. Steam Cloud and GOG's cloud
// storage each implement it (SteamCloudStore here, GogCloudStore), and only
// they know their own paths, protocols and sign-ins.
//
// One account at a time. Cloud saves have to go to one place or the question
// "which copy is newest" has two answers, so signing in to Steam signs out of
// GOG and the other way round -- wherever the sign-in happens, setup included.
// See CloudAccount.

package dev.silksong.launcher

import android.content.Context
import java.io.Closeable

/** A save file in the cloud. [path] is the store's own name for it; [basename] is the file's name on the device. */
data class CloudFile(val path: String, val basename: String, val size: Long, val timestampUnix: Long)

interface CloudStore : Closeable {
    /** For the log: "Steam Cloud", "GOG cloud". */
    val label: String

    /**
     * The save files directly in the game's save folder, and nothing below
     * it: the desktop game keeps backups in subfolders that the Android game
     * neither reads nor writes.
     */
    fun list(): List<CloudFile>

    /** Where a file that is not in the cloud yet goes. */
    fun pathFor(basename: String): String

    fun download(file: CloudFile): ByteArray

    fun upload(path: String, content: ByteArray, mtimeUnix: Long)

    fun delete(file: CloudFile)
}

/** The account cloud saves sync with. */
sealed class CloudAccount {
    /** What the sign-in button calls it: "Steam", "GOG". */
    abstract val label: String

    /** Signs in to the store. Network: not on the main thread. */
    abstract suspend fun open(context: Context): CloudStore

    data class Steam(val credentials: TokenStore.Credentials) : CloudAccount() {
        override val label get() = "Steam"
        override suspend fun open(context: Context): CloudStore = SteamCloudStore(credentials)
    }

    object Gog : CloudAccount() {
        override val label get() = "GOG"
        override suspend fun open(context: Context): CloudStore = GogCloudStore.open(context)
    }

    companion object {
        /**
         * The signed-in account, if there is one.
         *
         * Steam first only for installs from before one-account-at-a-time,
         * which could be signed in to both; any sign-in since leaves one.
         */
        fun current(context: Context): CloudAccount? =
            TokenStore(context).read()?.let(::Steam) ?: if (GogAuth.isSignedIn(context)) Gog else null

        /** Keeps a new Steam sign-in, and drops GOG's. */
        fun signedInToSteam(context: Context, credentials: TokenStore.Credentials) {
            TokenStore(context).write(credentials)
            if (GogAuth.isSignedIn(context)) GogAuth.signOut(context)
            LauncherLog.log("Signed in to Steam")
        }

        /** After a GOG sign-in (GogAuth keeps it): drops Steam's. */
        fun signedInToGog(context: Context) {
            val steam = TokenStore(context)
            if (steam.read() != null) {
                steam.clear()
                LauncherLog.log("Signed out of Steam: signed in to GOG instead")
            }
        }

        fun signOut(context: Context, account: CloudAccount) {
            when (account) {
                is Steam -> TokenStore(context).clear()
                Gog -> GogAuth.signOut(context)
            }
            LauncherLog.log("Signed out of ${account.label}")
        }

        /**
         * Whether [t] -- or what it wraps -- says the sign-in itself is gone,
         * rather than that something failed while using it: the cue to sign
         * out and ask for a new one instead of failing the same way forever.
         */
        fun isSignInLost(t: Throwable): Boolean =
            generateSequence(t) { it.cause }.take(8).any { it is GogAuth.SignInNeeded || it is SteamSession.SignInExpired }
    }
}

/**
 * Steam Cloud, through a Steam session signed in for the length of one
 * operation -- the same lifetime CloudSync always gave it.
 *
 * Steam names a save by its desktop path,
 *   %WinAppDataLocalLow%Team Cherry/Hollow Knight Silksong/<accountId>/user1.dat
 * where the device has only `user1.dat`, so the account's folder is worked
 * out here ([prefix]) and the rest of the app sees basenames.
 */
class SteamCloudStore(credentials: TokenStore.Credentials) : CloudStore {

    private val session = SteamSession()
    private val cloud: SteamCloudClient

    init {
        try {
            session.logOn(credentials)
            cloud = SteamCloudClient(session)
        } catch (t: Throwable) {
            session.close()
            throw t
        }
    }

    override val label get() = "Steam Cloud"

    /** Derived from the first listing, and kept for uploads of new files. */
    private var prefix: String? = null

    override fun list(): List<CloudFile> {
        val all = cloud.enumerateFiles(CloudSync.APP_ID)
        val p = derivePrefix(all, canonicalPrefix())
        prefix = p
        val root = filterRootLevel(all, p)
        if (root.size != all.size) {
            LauncherLog.log(
                "Cloud: ignoring ${all.size - root.size} non-root cloud entr(ies) " +
                    "(Restore_Points etc. — desktop-only backups)",
            )
        }
        return root.map { CloudFile(it.filename, sanitizeFilename(it.filename), it.size, it.timestampUnix) }
    }

    override fun pathFor(basename: String): String =
        (prefix ?: derivePrefix(cloud.enumerateFiles(CloudSync.APP_ID), canonicalPrefix()).also { prefix = it }) + basename

    override fun download(file: CloudFile): ByteArray = cloud.downloadFile(CloudSync.APP_ID, file.path)

    override fun upload(path: String, content: ByteArray, mtimeUnix: Long) {
        cloud.uploadFile(appId = CloudSync.APP_ID, cloudPath = path, rawContent = content, timestampUnix = mtimeUnix)
    }

    override fun delete(file: CloudFile) {
        cloud.deleteFile(CloudSync.APP_ID, file.path)
    }

    override fun close() = session.close()

    /**
     * Derives the cloud-path directory prefix (everything up to and
     * including the last '/') of the user's root save folder.
     *
     * [canonical] (`<root><accountId>/`, the folder the desktop game
     * itself writes) wins whenever the cloud is empty or already holds
     * something under it. An empty cloud used to fall back to the bare
     * root with no account folder, and Steam silently dropped every
     * upload there — a first push from Android never reached the cloud.
     *
     * Otherwise we sniff the cloud entry with the FEWEST path segments:
     * Silksong on desktop scatters historical backups across
     * `Restore_Points1/`, `Restore_Points2/` etc., and we want the
     * prefix those folders live UNDER, not one of the subfolders.
     */
    private fun derivePrefix(cloudFiles: List<SteamCloudClient.CloudFile>, canonical: String): String {
        if (cloudFiles.isEmpty() || cloudFiles.any { it.filename.startsWith(canonical) }) return canonical
        val shortest = cloudFiles.minBy { f -> f.filename.count { it == '/' } }
        val lastSlash = shortest.filename.lastIndexOf('/')
        return if (lastSlash >= 0) shortest.filename.substring(0, lastSlash + 1) else canonical
    }

    /** `<root><accountId>/` for the signed-in user. */
    private fun canonicalPrefix(): String {
        val accountId = session.steamClient.steamID?.accountID ?: 0L
        if (accountId == 0L) throw RuntimeException("Steam did not report an account id for this sign-in")
        return "$CLOUD_ROOT$accountId/"
    }

    /**
     * Keeps only the cloud entries whose path is exactly
     * `<prefix><basename>` — i.e., directly under the root save
     * folder, no intermediate subdirectories. Drops things like
     *
     *   `%WinAppDataLocalLow%/…/85122579/Restore_Points1/user2.dat.bak4`
     *
     * which are Silksong desktop's "Steam Cloud Conflict UI" historical
     * snapshots; the Android game neither reads nor writes them, and
     * keeping them in our analysis caused basename collisions with
     * the root entries that broke push/pull symmetry (the same local
     * file would sometimes upload to the subfolder path and leave the
     * actual root entry stale).
     */
    private fun filterRootLevel(cloudFiles: List<SteamCloudClient.CloudFile>, prefix: String) =
        cloudFiles.filter { cf ->
            // No remaining slash → file sits directly under the prefix.
            // (If the file doesn't even share the prefix it'll also pass
            // this check — but then it's an unrelated entry from some
            // other Silksong client layout, and matching it by basename
            // is the best we can do anyway. Empirically Silksong only
            // emits one prefix scheme.)
            !cf.filename.removePrefix(prefix).contains('/')
        }

    // Steam cloud filenames for Silksong come back with Windows-style
    // "remote save root" path prefixes — e.g.
    //   %WinAppDataLocalLow%Team Cherry/Hollow Knight Silksong/85122579/user1.dat
    // The leading %TOKEN% segment is a Steam-defined path variable that
    // expands per-platform on the desktop client; the directory tail is
    // the Windows save layout (per-Steam-ID subfolder). None of that
    // applies on Android — Silksong reads bare userN.dat (and its
    // .bak / _<version> sidecars) from <persistentDataPath>/default/.
    //
    // Strip everything up to and including the last '/' so we end up
    // with just the basename. Also strip any "user://" prefix (Godot/
    // Unity convention Steam sometimes prepends) and normalise
    // backslashes that show up on legacy Windows-format entries.
    private fun sanitizeFilename(raw: String): String {
        val normalised = raw.removePrefix("user://").replace('\\', '/')
        val lastSlash = normalised.lastIndexOf('/')
        return if (lastSlash >= 0) normalised.substring(lastSlash + 1) else normalised
    }

    private companion object {
        /**
         * Root of Silksong's cloud paths. `%WinAppDataLocalLow%` is Steam's
         * per-platform path token; on Windows the desktop client expands it
         * to LocalLow/Team Cherry/…, on Linux to a platform-equivalent path.
         *
         * Saves live one folder deeper, in `<root><accountId>/`: the desktop
         * game's save dir is persistentDataPath + "/" + UserId, and
         * SteamOnlineSubsystem.UserId is GetSteamID().GetAccountID(). See
         * [canonicalPrefix].
         */
        const val CLOUD_ROOT = "%WinAppDataLocalLow%Team Cherry/Hollow Knight Silksong/"
    }
}
