// GogCloudStore — Silksong's saves in GOG's cloud storage.
//
// What GOG Galaxy syncs on Windows and macOS, so a save made there is picked
// up here and the other way round. GOG's remote config for the game
// (remote-config.gog.com/components/galaxy_client/clients/<clientId>) names
// one location, "saves", which is
//   Windows:  <LocalLow>/Team Cherry/Hollow Knight Silksong/default
//   macOS:    <Application Support>/unity.Team-Cherry.Silksong/default
// -- the same "default" folder the Android game uses (SaveDir.SUBDIR), so a
// cloud name is just "saves/" + the file's own name. The Linux build has no
// Galaxy and syncs nothing.
//
// Modelled on GameNative's GOGCloudSavesManager, which is in turn heroic-
// gogdl's protocol, and the details are what keep Galaxy on the desktop happy:
//
//   * the API is cloudstorage.gog.com/v1/<userId>/<clientId>/<name>, asked
//     with a token for the GAME's own client (not Galaxy's), which the Galaxy
//     sign-in's refresh token is exchanged for (GogAuth.gameCredentials). The
//     game's client id and secret are in its public Windows build manifest;
//   * uploads are gzipped, Content-Encoding: gzip, with an Etag of the MD5 of
//     the GZIPPED bytes -- that is what GOG lists as a file's hash, and
//     anything else reads to Galaxy as a conflict. The gzip must be
//     byte-stable for the same content, which GZIPOutputStream is (it writes
//     no timestamp);
//   * the save's own modification time goes along as
//     X-Object-Meta-LocalLastModified, formatted as heroic-gogdl sends it;
//   * a deleted file can linger in the listing with the MD5 of an empty
//     gzip, and is not a file.

package dev.silksong.launcher

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.InflaterInputStream

class GogCloudStore private constructor(
    private val context: Context,
    private val userId: String,
    private val clientId: String,
    private val clientSecret: String,
    token: String,
) : CloudStore {

    /** The game's cloud token, replaced when GOG turns it down before it was due to run out. */
    @Volatile private var token: String = token
    private val renewing = Any()

    override val label get() = "GOG cloud"

    override fun list(): List<CloudFile> =
        call({ url(baseUrl().build()).header("Accept", "application/json") }) { response ->
            if (!response.isSuccessful) throw IOException("GOG cloud answered HTTP ${response.code} listing saves")
            val body = response.body?.string().orEmpty()
            if (body.isBlank()) emptyList() else parseListing(body)
        }

    override fun pathFor(basename: String): String = "$LOCATION/$basename"

    override fun download(file: CloudFile): ByteArray =
        call({ url(fileUrl(file.path)) }) { response ->
            if (!response.isSuccessful) throw IOException("GOG cloud answered HTTP ${response.code} for ${file.basename}")
            // GOG stores the gzip and serves it as Content-Encoding: gzip, which
            // OkHttp undoes on its own. Undone here too if it ever arrives as
            // plain bytes: a gzip written over a save is a save the game cannot
            // read, and no save of Silksong's starts with gzip's magic.
            ungzipIfGzipped(response.body?.bytes() ?: ByteArray(0))
        }

    override fun upload(path: String, content: ByteArray, mtimeUnix: Long) {
        val gzipped = gzip(content)
        val body = gzipped.toRequestBody("application/octet-stream".toMediaType())
        call({
            url(fileUrl(path))
                .put(body)
                .header("Content-Encoding", "gzip")
                .header("Etag", md5Hex(gzipped))
                .header("X-Object-Meta-LocalLastModified", localLastModified(mtimeUnix))
        }) { response ->
            if (!response.isSuccessful) throw IOException("GOG cloud answered HTTP ${response.code} uploading $path")
        }
    }

    override fun delete(file: CloudFile) {
        call({ url(fileUrl(file.path)).delete() }) { response ->
            // Already gone is what was wanted.
            if (!response.isSuccessful && response.code != 404) {
                throw IOException("GOG cloud answered HTTP ${response.code} deleting ${file.basename}")
            }
        }
    }

    /**
     * One request, signed with the game's cloud token, and made again once
     * with a fresh token if GOG answers 401 -- it can revoke a token before
     * the hour it was issued for is up. A second 401 is the sign-in itself
     * being refused, which is what [GogAuth.SignInNeeded] says.
     */
    private inline fun <T> call(build: Request.Builder.() -> Unit, handle: (okhttp3.Response) -> T): T {
        repeat(2) { attempt ->
            val used = token
            val request = Request.Builder()
                .apply(build)
                .header("Authorization", "Bearer $used")
                .header("User-Agent", USER_AGENT)
                .header("X-Object-Meta-User-Agent", USER_AGENT)
                .build()
            GogAuth.http.newCall(request).execute().use { response ->
                if (response.code != 401) return handle(response)
            }
            if (attempt == 0) renew(used)
        }
        GogAuth.signOut(context)
        throw GogAuth.SignInNeeded("GOG did not accept the sign-in for cloud saves. Sign in to GOG again")
    }

    /**
     * A new token in place of [rejected]. Transfers run several at a time,
     * and all of them can be turned down by the same expired token; the
     * first to get here renews it and the rest use what it got.
     */
    private fun renew(rejected: String) = synchronized(renewing) {
        if (token == rejected) {
            LauncherLog.log("gog: cloud token refused; renewing it")
            token = runBlocking { GogAuth.gameCredentials(context, clientId, clientSecret, force = true) }.accessToken
        }
    }

    override fun close() = Unit

    private fun baseUrl(): HttpUrl.Builder = HttpUrl.Builder()
        .scheme("https")
        .host("cloudstorage.gog.com")
        .addPathSegment("v1")
        .addPathSegment(userId)
        .addPathSegment(clientId)

    /** Segment by segment, so a name with spaces or brackets is encoded rather than broken. */
    private fun fileUrl(path: String): HttpUrl =
        baseUrl().apply { path.split('/').filter { it.isNotEmpty() }.forEach { addPathSegment(it) } }.build()

    companion object {
        /** The cloud location GOG's remote config names for Silksong. */
        const val LOCATION = "saves"

        /**
         * What Galaxy on the desktop calls itself. GameNative found GOG's
         * storage cares who is writing; this is the version it sends.
         */
        private const val USER_AGENT =
            "GOGGalaxyCommunicationService/2.0.18.181 (Windows_32bit) dont_sync_marker/true installation_source/gog"

        /** What GOG lists for a deleted file: the MD5 of an empty gzip. */
        internal const val DELETED_MD5 = "aadd86936a80ee8a369579c3926f1b3c"

        /** Signs in to the game's cloud storage with the GOG sign-in. */
        suspend fun open(context: Context): GogCloudStore = withContext(Dispatchers.IO) {
            val galaxy = GogAuth.credentials(context)
            val (clientId, clientSecret) = gameClient(context)
            val game = GogAuth.gameCredentials(context, clientId, clientSecret)
            GogCloudStore(context.applicationContext, galaxy.userId, clientId, clientSecret, game.accessToken)
        }

        /**
         * Silksong's own GOG client id and secret, from its Windows build
         * manifest -- public, but fetched rather than written down, because
         * they are GOG's to change. Kept with the sign-in once found, and
         * dropped with it.
         */
        private fun gameClient(context: Context): Pair<String, String> {
            GogAuth.gameClient(context)?.let { return it }
            val builds = getJson("https://content-system.gog.com/products/${GogInstaller.PRODUCT_ID}/os/windows/builds?generation=2")
            val link = builds.optJSONArray("items")?.optJSONObject(0)?.optString("link").orEmpty()
            if (link.isEmpty() || !GogApi.isTrustedGogUrl(link)) throw IOException("GOG lists no Windows build for Silksong")
            val manifest = JSONObject(String(inflateIfCompressed(getBytes(link)), Charsets.UTF_8))
            val id = manifest.optString("clientId")
            val secret = manifest.optString("clientSecret")
            if (id.isEmpty() || secret.isEmpty()) throw IOException("Silksong's GOG build names no cloud client")
            GogAuth.keepGameClient(context, id, secret)
            return id to secret
        }

        private fun getBytes(url: String): ByteArray {
            val request = Request.Builder().url(url).header("User-Agent", "GOG Galaxy").build()
            GogAuth.http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("GOG answered HTTP ${response.code} for $url")
                return response.body?.bytes() ?: ByteArray(0)
            }
        }

        private fun getJson(url: String) = JSONObject(String(getBytes(url), Charsets.UTF_8))

        /** GOG's manifests are zlib-compressed JSON; a plain one is taken as it is. */
        private fun inflateIfCompressed(bytes: ByteArray): ByteArray =
            if (bytes.size >= 2 && bytes[0] == 0x78.toByte()) InflaterInputStream(ByteArrayInputStream(bytes)).readBytes()
            else bytes

        /** The cloud's save files directly in [LOCATION], deleted ones left out. */
        internal fun parseListing(json: String): List<CloudFile> {
            val items = JSONArray(json)
            return (0 until items.length()).mapNotNull { i ->
                val item = items.optJSONObject(i) ?: return@mapNotNull null
                val name = item.optString("name")
                val hash = item.optString("hash")
                val rest = name.removePrefix("$LOCATION/")
                if (rest == name || rest.isEmpty() || '/' in rest || hash.isEmpty() || hash == DELETED_MD5) {
                    return@mapNotNull null
                }
                val time = parseTimestamp(item.optString("last_modified")) ?: return@mapNotNull null
                CloudFile(name, rest, item.optLong("bytes", -1L), time)
            }
        }

        /** GOG's "2026-04-02T20:34:00.123456+00:00", to whole seconds. */
        internal fun parseTimestamp(text: String): Long? =
            try {
                OffsetDateTime.parse(text).toInstant().epochSecond
            } catch (_: DateTimeParseException) {
                null
            }

        /** Seconds and an explicit "+00:00", as heroic-gogdl sends it; ISO_INSTANT would say "Z". */
        internal fun localLastModified(mtimeUnix: Long): String =
            OffsetDateTime.ofInstant(Instant.ofEpochSecond(mtimeUnix), ZoneOffset.UTC)
                .truncatedTo(ChronoUnit.SECONDS)
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx"))

        internal fun gzip(content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            GZIPOutputStream(out).use { it.write(content) }
            return out.toByteArray()
        }

        internal fun ungzipIfGzipped(bytes: ByteArray): ByteArray =
            if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
                GZIPInputStream(ByteArrayInputStream(bytes)).readBytes()
            } else bytes

        internal fun md5Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
