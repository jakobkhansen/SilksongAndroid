// GogAuth — signing in to GOG, and keeping the sign-in.
//
// The same OAuth flow GOG Galaxy uses, and the same one GameNative, Heroic and
// Minigalaxy use with Galaxy's public client: GOG's own login page in a
// WebView (GogLoginActivity), whose redirect to embed.gog.com/on_login_success
// carries a one-time code, exchanged here at auth.gog.com/token for an access
// token (an hour) and a refresh token. The password is typed into GOG's page
// and never passes through this code, and two-step login is GOG's page's to
// handle too.
//
// Modelled on GameNative's GOGAuthManager: the same requests, the same JSON
// kept per client id, the same "refresh once it has expired, and once more if
// the API says 401 anyway". Kept encrypted the way the Steam token is
// (TokenStore, under its own key) rather than as GameNative's plain file.

package dev.silksong.launcher

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

object GogAuth {

    // Galaxy's own client. Public: it ships in every copy of GOG Galaxy and in
    // every open-source GOG client.
    const val CLIENT_ID = "46899977096215655"
    private const val CLIENT_SECRET = "9d85c43b1482497dbbce61f6e4aa173a433796eeae2ca8c5f6129f2dc4de46d9"

    /** Where GOG's login page sends the browser with the code. Caught by GogLoginActivity, never loaded. */
    const val REDIRECT_URI = "https://embed.gog.com/on_login_success?origin=client"

    private const val TOKEN_URL = "https://auth.gog.com/token"

    private const val PREFS = "silksong_launcher_gog_v1"
    private const val KEY_ALIAS = "silksong_launcher_gog_v1"
    private const val SLOT = "auth"

    /** A token this close to its expiry is refreshed rather than used. */
    private const val EXPIRY_MARGIN_S = 60.0

    internal val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    data class Credentials(val accessToken: String, val userId: String)

    /** Sign-in failed in a way that only signing in again fixes. */
    class SignInNeeded(message: String) : IOException(message)

    /**
     * GOG's login page, and the state it must come back with.
     *
     * The state is a fresh random value per attempt: a redirect that does not
     * carry it back was not started here, and its code is not used.
     */
    fun loginUrlWithState(): Pair<String, String> {
        val state = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val url = "https://auth.gog.com/auth?client_id=$CLIENT_ID" +
            "&redirect_uri=${Uri.encode(REDIRECT_URI)}" +
            "&response_type=code&layout=galaxy" +
            "&state=${Uri.encode(state)}"
        return url to state
    }

    private fun store(context: Context) = TokenStore(context, PREFS, KEY_ALIAS)

    private fun read(context: Context): JSONObject? =
        store(context).readString(SLOT)?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun write(context: Context, json: JSONObject) = store(context).writeString(SLOT, json.toString())

    fun isSignedIn(context: Context): Boolean = read(context)?.optString("refresh_token").isNullOrEmpty().not()

    fun signOut(context: Context) {
        store(context).clear()
        LauncherLog.log("gog: signed out")
    }

    /** Exchanges the code from the login redirect for tokens, and keeps them. */
    suspend fun authenticateWithCode(context: Context, code: String): Credentials = withContext(Dispatchers.IO) {
        val json = token(
            "grant_type" to "authorization_code",
            "code" to code,
            "redirect_uri" to REDIRECT_URI,
        )
        keep(context, json)
        LauncherLog.log("gog: signed in")
        credentialsFrom(json)
    }

    /**
     * Credentials to call the API with, refreshed first when the access token
     * has run out. Throws [SignInNeeded] when there is no sign-in or GOG no
     * longer accepts it, which is the cue to show the login page again.
     */
    suspend fun credentials(context: Context): Credentials = withContext(Dispatchers.IO) {
        val json = read(context) ?: throw SignInNeeded("not signed in to GOG")
        val expires = json.optDouble("loginTime", 0.0) + json.optInt("expires_in", 0)
        if (System.currentTimeMillis() / 1000.0 >= expires - EXPIRY_MARGIN_S) refresh(context)
        else credentialsFrom(json)
    }

    /** A new access token, for one that has run out or that the API rejected with 401 before it did. */
    suspend fun refresh(context: Context): Credentials = withContext(Dispatchers.IO) {
        val refreshToken = read(context)?.optString("refresh_token").orEmpty()
        if (refreshToken.isEmpty()) throw SignInNeeded("not signed in to GOG")
        val json = try {
            token("grant_type" to "refresh_token", "refresh_token" to refreshToken)
        } catch (e: HttpError) {
            // 400/401 from the token endpoint is GOG refusing the refresh token
            // -- revoked, or expired after long enough unused. Nothing but a new
            // sign-in gets past that, so the dead one is not kept either.
            if (e.code in 400..499) {
                signOut(context)
                throw SignInNeeded("GOG no longer accepts the sign-in. Sign in to GOG again")
            }
            throw e
        }
        keep(context, json)
        LauncherLog.log("gog: token refreshed")
        credentialsFrom(json)
    }

    private fun keep(context: Context, json: JSONObject) {
        json.put("loginTime", System.currentTimeMillis() / 1000.0)
        write(context, json)
    }

    // ── a game's own client, for its cloud storage ─────────────────────────

    private const val GAME_CLIENT_SLOT = "game-client"
    private fun gameSlot(clientId: String) = "game:$clientId"

    /** The game's client id and secret, once GogCloudStore has found them. */
    fun gameClient(context: Context): Pair<String, String>? {
        val json = store(context).readString(GAME_CLIENT_SLOT)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val id = json?.optString("clientId").orEmpty()
        val secret = json?.optString("clientSecret").orEmpty()
        return if (id.isNotEmpty() && secret.isNotEmpty()) id to secret else null
    }

    fun keepGameClient(context: Context, clientId: String, clientSecret: String) {
        store(context).writeString(GAME_CLIENT_SLOT, JSONObject().put("clientId", clientId).put("clientSecret", clientSecret).toString())
    }

    /**
     * A token for a game's own client, which is what its cloud storage takes.
     *
     * Got the way Galaxy and GameNative get it: Galaxy's refresh token,
     * exchanged at the token endpoint under the game's client id and secret.
     * Kept per client and reused until it runs out; Galaxy's own token is
     * not touched.
     */
    suspend fun gameCredentials(
        context: Context,
        clientId: String,
        clientSecret: String,
        force: Boolean = false,
    ): Credentials =
        withContext(Dispatchers.IO) {
            val kept = if (force) null else store(context).readString(gameSlot(clientId))?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (kept != null) {
                val expires = kept.optDouble("loginTime", 0.0) + kept.optInt("expires_in", 0)
                if (System.currentTimeMillis() / 1000.0 < expires - EXPIRY_MARGIN_S) return@withContext credentialsFrom(kept)
            }
            // Through credentials(), so that a Galaxy token that has run out is
            // refreshed -- and its refresh token rotated -- before it is used.
            credentials(context)
            val refreshToken = read(context)?.optString("refresh_token").orEmpty()
            if (refreshToken.isEmpty()) throw SignInNeeded("not signed in to GOG")
            val json = try {
                token(clientId, clientSecret, "grant_type" to "refresh_token", "refresh_token" to refreshToken)
            } catch (e: HttpError) {
                if (e.code in 400..499) {
                    // Galaxy's refresh token is what was refused, so the whole
                    // sign-in is gone, not only this game's part of it.
                    signOut(context)
                    throw SignInNeeded("GOG no longer accepts the sign-in. Sign in to GOG again")
                }
                throw e
            }
            json.put("loginTime", System.currentTimeMillis() / 1000.0)
            store(context).writeString(gameSlot(clientId), json.toString())
            credentialsFrom(json)
        }

    private fun credentialsFrom(json: JSONObject): Credentials {
        val access = json.optString("access_token")
        val user = json.optString("user_id")
        if (access.isEmpty() || user.isEmpty()) throw SignInNeeded("GOG's sign-in answer was incomplete")
        return Credentials(access, user)
    }

    class HttpError(val code: Int, message: String) : IOException(message)

    /** A GET to auth.gog.com/token with Galaxy's client and [params], as Galaxy makes it. */
    private fun token(vararg params: Pair<String, String>): JSONObject = token(CLIENT_ID, CLIENT_SECRET, *params)

    /** The same for any client: Galaxy's, or a game's own. */
    private fun token(clientId: String, clientSecret: String, vararg params: Pair<String, String>): JSONObject {
        val url = Uri.parse(TOKEN_URL).buildUpon()
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("client_secret", clientSecret)
            .apply { for ((k, v) in params) appendQueryParameter(k, v) }
            .build().toString()
        http.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                // The body is GOG's error description; it carries no secrets.
                throw HttpError(response.code, "GOG sign-in failed: HTTP ${response.code} ${body.take(200)}")
            }
            val json = JSONObject(body)
            if (json.has("error")) {
                throw SignInNeeded("GOG sign-in failed: ${json.optString("error_description", json.optString("error"))}")
            }
            return json
        }
    }
}
