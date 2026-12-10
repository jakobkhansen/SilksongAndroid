// GogApi — the three GOG API calls a download needs.
//
//   embed.gog.com/user/data/games              does this account own the game
//   api.gog.com/products/{id}?expand=downloads  which installers it has
//   <file downlink>                             where one file of one is now
//
// The last is the step that is easy to miss: a file's "downlink" is not the
// file. It is an API URL that, asked with the bearer token, answers with a
// signed CDN URL ("downlink") and a checksum URL, and the signed URL expires.
//
// Modelled on GameNative's GOGApiClient: the same endpoints and parsing, the
// bearer token only ever sent to https gog.com hosts, and one token refresh
// when GOG answers 401 to a token that had not yet run out.

package dev.silksong.launcher

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

object GogApi {

    data class Installer(
        val id: String,
        val os: String,
        val language: String,
        val version: String,
        val totalSize: Long,
        val files: List<InstallerFile>,
    )

    data class InstallerFile(val id: String, val size: Long, val downlink: String)

    /** Where one installer file can be fetched from right now, and its checksum, if GOG offers one. */
    data class Link(val url: String, val checksumUrl: String?)

    /** Whether the signed-in account owns [productId]. */
    suspend fun owns(context: Context, productId: String): Boolean {
        val json = getJson(context, "https://embed.gog.com/user/data/games")
        val owned = json.optJSONArray("owned") ?: JSONArray()
        return (0 until owned.length()).any { owned.get(it).toString() == productId }
    }

    /** The product's offline installers, every platform and language. */
    suspend fun installers(context: Context, productId: String): List<Installer> {
        val json = getJson(context, "https://api.gog.com/products/$productId?expand=downloads")
        return parseInstallers(json)
    }

    internal fun parseInstallers(product: JSONObject): List<Installer> {
        val array = product.optJSONObject("downloads")?.optJSONArray("installers") ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            val item = array.optJSONObject(i) ?: return@mapNotNull null
            val filesArray = item.optJSONArray("files") ?: JSONArray()
            val files = (0 until filesArray.length()).mapNotNull { j ->
                val file = filesArray.optJSONObject(j) ?: return@mapNotNull null
                val downlink = file.optString("downlink")
                if (downlink.isEmpty()) null
                else InstallerFile(file.opt("id")?.toString().orEmpty(), file.optLong("size"), downlink)
            }
            Installer(
                id = item.opt("id")?.toString().orEmpty(),
                os = item.optString("os"),
                language = item.optString("language"),
                version = item.optString("version"),
                totalSize = item.optLong("total_size"),
                files = files,
            )
        }
    }

    /** Resolves a file's downlink to the signed URL to fetch it from. */
    suspend fun resolve(context: Context, downlink: String): Link {
        val json = getJson(context, downlink)
        val url = json.optString("downlink")
        if (url.isEmpty()) throw IOException("GOG's answer for $downlink has no download link")
        // The app allows plain HTTP, because Steam's content servers need it.
        // GOG's do not, and a game installer fetched in the clear could be
        // swapped on the way -- along with a checksum fetched the same way.
        if (!isHttps(url)) throw IOException("GOG offered the installer over an unencrypted connection; refusing it")
        return Link(url, json.optString("checksum").takeIf { it.isNotEmpty() && isHttps(it) })
    }

    private fun isHttps(url: String): Boolean = url.toHttpUrlOrNull()?.isHttps == true

    /** HTTPS on gog.com or a subdomain: the only hosts the bearer token may be sent to. */
    internal fun isTrustedGogUrl(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        return parsed.isHttps && (parsed.host == "gog.com" || parsed.host.endsWith(".gog.com"))
    }

    private suspend fun getJson(context: Context, url: String): JSONObject = withContext(Dispatchers.IO) {
        if (!isTrustedGogUrl(url)) throw IOException("refusing to send the GOG sign-in to $url")
        var credentials = GogAuth.credentials(context)
        repeat(2) { attempt ->
            val request = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${credentials.accessToken}")
                .header("User-Agent", "GOG Galaxy")
                .get()
                .build()
            val refused = GogAuth.http.newCall(request).execute().use { response ->
                if (response.code == 401) return@use true
                if (!response.isSuccessful) throw IOException("GOG answered HTTP ${response.code} for $url")
                return@withContext JSONObject(response.body?.string().orEmpty())
            }
            if (refused && attempt == 0) credentials = GogAuth.refresh(context)
        }
        // Refused even straight after a refresh: the sign-in is no good, and
        // is not kept, so the screens ask for a new one rather than looping.
        GogAuth.signOut(context)
        throw GogAuth.SignInNeeded("GOG did not accept the sign-in. Sign in to GOG again")
    }
}
