// GogFetcher — downloads the Linux installer from the user's GOG library.
//
// GOG has no Linux depots for Silksong, only the offline installer, so this
// fetches that one file (2.5 GB) and GogInstaller unpacks it exactly as it does
// one the user picked. The installer is the app's own while it is here: it is
// deleted once it has been unpacked, and by a reset that removes the game.
//
// Modelled on how GameNative downloads GOG's offline installers
// (GOGBonusDlcInstaller.downloadFile): pick the installer from the product's
// downloads, resolve its file's downlink with the sign-in, download into a
// .part with a Range request from wherever the last attempt stopped, check the
// size and the MD5 from GOG's checksum file, and only then rename it into
// place and record it as done. Two things are added. Accept-Encoding is pinned
// to identity, because OkHttp otherwise asks for gzip and ranges are then
// applied to bytes this end never sees (see ToolchainFetcher.openRange). And a
// dropped connection is retried with a freshly resolved link, because the
// signed URL expires and 2.5 GB over Wi-Fi is long enough for either to happen.

package dev.silksong.launcher

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import okhttp3.Request
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import javax.xml.parsers.DocumentBuilderFactory

object GogFetcher {

    private const val DIR = "gog-download"
    private const val DONE = ".done"
    private const val STEP = "Downloading the game from GOG"

    /** Free space kept in hand beyond the download itself. */
    private const val HEADROOM = 256L shl 20

    /** Attempts in a row that may fail without a byte arriving before the download gives up. */
    private const val MAX_STALLED_ATTEMPTS = 5

    private const val REPORT_EVERY = 8L shl 20

    /** Where the installer is downloaded. Not under the depot: an unpack empties that first. */
    fun dir(context: Context): File? = context.getExternalFilesDir(null)?.let { File(it, DIR) }

    /** A download that was started and has not finished. */
    fun partial(context: Context): File? =
        dir(context)?.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".part") }

    /** The finished download, if there is one. */
    fun downloaded(context: Context): File? {
        val d = dir(context) ?: return null
        val name = runCatching { File(d, DONE).readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        return File(d, name).takeIf { it.isFile }
    }

    /** Whether [uri] is an installer this app downloaded, and so may delete. */
    fun isOurs(context: Context, uri: Uri): Boolean {
        if (uri.scheme != "file") return false
        val d = dir(context) ?: return false
        val path = uri.path ?: return false
        return File(path).parentFile?.canonicalPath == runCatching { d.canonicalPath }.getOrNull()
    }

    /** Deletes the downloaded installer, finished or not. */
    fun clear(context: Context) {
        dir(context)?.let { if (it.exists() && it.deleteRecursively()) LauncherLog.log("gog: download deleted") }
    }

    /** The Linux installer from [installers]: English when there is one, else the first. */
    internal fun pick(installers: List<GogApi.Installer>): GogApi.Installer? {
        val linux = installers.filter { it.os.equals("linux", ignoreCase = true) && it.files.isNotEmpty() }
        return linux.firstOrNull { it.language.equals("en", ignoreCase = true) } ?: linux.firstOrNull()
    }

    /**
     * Downloads the installer, or finishes the download that was interrupted.
     * When it is done, [downloaded] is the file.
     */
    fun download(context: Context): Flow<DepotCopy.Progress> = channelFlow {
        val dir = dir(context) ?: throw IOException("no external storage to download the game into")
        downloaded(context)?.let {
            LauncherLog.log("gog: already downloaded: ${it.name}")
            return@channelFlow
        }

        send(DepotCopy.Progress(STEP, -1f, "checking your GOG library"))
        if (!GogApi.owns(context, GogInstaller.PRODUCT_ID)) {
            throw IOException("this GOG account does not own Hollow Knight: Silksong")
        }
        val installer = pick(GogApi.installers(context, GogInstaller.PRODUCT_ID))
            ?: throw IOException("GOG offers no Linux installer for Silksong")
        val file = installer.files.singleOrNull()
            ?: throw IOException("GOG's Linux installer is in ${installer.files.size} parts, which this app cannot put together")
        LauncherLog.log("gog: installer ${installer.id} ${installer.version} (${installer.language}), ${file.size} bytes")

        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("could not create $dir")
        // Named for the version too: GOG keeps a file's id across versions and
        // its downlink always serves the latest, so a part named by id alone
        // would be resumed with a newer build's bytes after an old one's.
        val part = File(dir, "${safeName(file.id)}-${safeName(installer.version)}.part")
        // Another file's leftovers, from an installer GOG has since replaced.
        dir.listFiles()?.filter { it != part }?.forEach { it.delete() }

        val have = if (part.isFile) part.length() else 0L
        val free = dir.usableSpace
        if (file.size > 0 && free < file.size - have + HEADROOM) {
            throw IOException(
                "not enough free space to download the game: ${gb(file.size - have + HEADROOM)} GB needed, " +
                    "${gb(free)} GB free. Free some space and try again",
            )
        }

        var name: String? = null
        var checksumUrl: String? = null
        // The size GOG's server gives the file, which is the real one. The API's
        // `size` is NOT: it is rounded to the MiB (Silksong's installer is
        // 2,513,044,953 bytes and the API says 2,512,388,096), so it is used to
        // estimate space and progress and never compared with anything.
        var total: Long? = null
        var stalled = 0
        var reported = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val before = if (part.isFile) part.length() else 0L
            if (total != null && before == total) break
            try {
                val link = GogApi.resolve(context, file.downlink)
                checksumUrl = link.checksumUrl
                val fetched = fetchInto(link.url, part) { done, of ->
                    val expected = of ?: file.size
                    if (done - reported >= REPORT_EVERY || done == expected) {
                        reported = done
                        trySend(
                            DepotCopy.Progress(
                                STEP,
                                if (expected > 0) (done.toFloat() / expected).coerceAtMost(1f) else -1f,
                                ToolchainFetcher.mb(done, expected),
                            ),
                        )
                    }
                }
                name = fetched.name ?: name
                total = fetched.total ?: total
                val now = if (part.isFile) part.length() else 0L
                // A server that never says how long the file is: what arrived is
                // taken as the file, and the checksum is what decides.
                val known = total ?: break
                if (now == known) break
                if (now > known) {
                    part.delete()
                    throw IOException("the download came out longer than the file; starting it over")
                }
                // A connection that ends early without an error is a stall too,
                // or a server sending nothing would be asked forever.
                if (now <= before) throw IOException("the connection closed without sending anything")
            } catch (e: GogAuth.SignInNeeded) {
                throw e
            } catch (e: IOException) {
                val now = if (part.isFile) part.length() else 0L
                stalled = if (now > before) 0 else stalled + 1
                LauncherLog.log(
                    "gog: download interrupted at $now of ${total ?: file.size} bytes (${e.message}); attempt $stalled",
                )
                if (stalled >= MAX_STALLED_ATTEMPTS) {
                    throw IOException("the download from GOG keeps failing: ${e.message}. Try again to continue it", e)
                }
                send(DepotCopy.Progress(STEP, -1f, "connection lost, retrying"))
                delay(2_000L * stalled)
            }
        }

        LauncherLog.log("gog: received ${part.length()} bytes (the server's size: ${total ?: "not given"})")
        send(DepotCopy.Progress(STEP, -1f, "checking the download"))
        verify(part, checksumUrl)

        val target = File(dir, safeName(name ?: "hollow_knight_silksong_${installer.version}.sh"))
        target.delete()
        if (!part.renameTo(target)) throw IOException("could not move $part into place")
        BuildInstallation.writeAtomic(File(dir, DONE), target.name)
        LauncherLog.log("gog: downloaded ${target.name}")
        send(DepotCopy.Progress(STEP, 1f, "done"))
    }.flowOn(Dispatchers.IO)

    /** What one request got: the server's name for the file, and its full size, when it says either. */
    private class Fetched(val name: String?, val total: Long?)

    /**
     * Fetches [url] into [part], from where [part] ends, reporting the bytes
     * now in [part] and the whole file's size as the server gives it.
     */
    private suspend fun fetchInto(url: String, part: File, onProgress: (done: Long, total: Long?) -> Unit): Fetched {
        var offset = if (part.isFile) part.length() else 0L
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "GOG Galaxy")
            .header("Accept-Encoding", "identity")
            .apply { if (offset > 0) header("Range", "bytes=$offset-") }
            .build()
        GogAuth.http.newCall(request).execute().use { response ->
            val name = fileName(response.header("Content-Disposition"), response.request.url.encodedPath)
            if (response.code == 416 && offset > 0) {
                // Nothing left to send from there: either the part is the whole
                // file -- a run that stopped after the last byte -- or it is
                // longer than the file, and is no good.
                val total = contentRangeTotal(response.header("Content-Range"))
                if (total == null || total == offset) return Fetched(name, total ?: offset)
                part.delete()
                throw IOException("the partial download does not fit the file; starting it over")
            }
            if (!response.isSuccessful) throw IOException("GOG's server answered HTTP ${response.code}")
            val body = response.body ?: throw IOException("GOG's server sent nothing")
            // A server that ignores the range sends the whole file again.
            val append = response.code == 206 && offset > 0
            val total = if (response.code == 206) {
                val range = response.header("Content-Range")
                if (append && contentRangeStart(range) != offset) {
                    throw IOException("GOG's server resumed from the wrong place ($range)")
                }
                contentRangeTotal(range)
            } else {
                body.contentLength().takeIf { it >= 0 }
            }
            if (!append) offset = 0L
            val buffer = ByteArray(1 shl 18)
            var done = offset
            onProgress(done, total)
            FileOutputStream(part, append).use { out ->
                body.byteStream().use { input ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        done += n
                        onProgress(done, total)
                    }
                }
                out.fd.sync()
            }
            return Fetched(name, total)
        }
    }

    /** The full size from a Content-Range header: the number after the slash, as in "bytes 0-99/1234". */
    internal fun contentRangeTotal(header: String?): Long? =
        header?.let { Regex("/\\s*(\\d+)\\s*$").find(it)?.groupValues?.get(1)?.toLongOrNull() }

    /** Where "bytes 100-199/1234" starts. */
    private fun contentRangeStart(header: String?): Long? =
        header?.let { Regex("bytes\\s+(\\d+)-").find(it)?.groupValues?.get(1)?.toLongOrNull() }

    /** The file name from Content-Disposition, else the URL's last segment, if either looks like one. */
    internal fun fileName(disposition: String?, path: String): String? {
        val fromHeader = disposition?.let { Regex("filename\\*?=\"?(?:UTF-8'')?([^\";]+)\"?").find(it)?.groupValues?.get(1) }
        val candidate = fromHeader ?: runCatching {
            java.net.URLDecoder.decode(path.substringAfterLast('/'), "UTF-8")
        }.getOrDefault(path.substringAfterLast('/'))
        return candidate.takeIf { it.endsWith(".sh") }
    }

    private fun safeName(name: String): String = name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "installer" }

    // ── the checksum ───────────────────────────────────────────────────────

    data class Checksum(val md5: String, val totalSize: Long)

    /**
     * Checks [file] against GOG's checksum file, when GOG offers one. Missing
     * is not fatal -- the unpack CRC-checks every file it takes out -- but a
     * mismatch is, and the download is deleted so that trying again fetches
     * it fresh rather than resuming onto the damage.
     */
    private fun verify(file: File, checksumUrl: String?) {
        val info = checksumUrl?.let { url ->
            try {
                val request = Request.Builder().url(url).header("User-Agent", "GOG Galaxy").build()
                GogAuth.http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    parseChecksum(response.body?.string().orEmpty())
                }
            } catch (e: IOException) {
                LauncherLog.log("gog: could not fetch the checksum (${e.message}); relying on the unpack's checks")
                null
            }
        }
        if (info == null || info.md5.isEmpty()) {
            LauncherLog.log("gog: no checksum for ${file.name}; relying on the unpack's checks")
            return
        }
        val mismatch = when {
            info.totalSize > 0 && file.length() != info.totalSize -> "${file.length()} bytes, not ${info.totalSize}"
            else -> md5(file).let { if (it.equals(info.md5, ignoreCase = true)) null else "MD5 $it, not ${info.md5}" }
        }
        if (mismatch != null) {
            file.delete()
            throw IOException("the download from GOG is damaged ($mismatch). Try again to download it afresh")
        }
        LauncherLog.log("gog: checksum matches")
    }

    private fun md5(file: File): String {
        val md = MessageDigest.getInstance("MD5")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                md.update(buffer, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** lgogdownloader's format, which GOG serves: `<file name md5 total_size ...><chunk .../></file>`. */
    internal fun parseChecksum(xml: String): Checksum? {
        if (xml.isBlank()) return null
        return try {
            val factory = DocumentBuilderFactory.newInstance()
            runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { factory.isExpandEntityReferences = false }
            val root: Element = factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray())).documentElement
            if (root.tagName != "file") null
            else Checksum(root.getAttribute("md5"), root.getAttribute("total_size").toLongOrNull() ?: 0L)
        } catch (e: Exception) {
            null
        }
    }

    private fun gb(bytes: Long) = String.format("%.1f", bytes / 1073741824.0)
}
