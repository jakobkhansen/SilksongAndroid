// UnityFetcher — downloads Unity's redistributables, on the device, from Unity.
//
// None of this ships in the APK. Unity's engine and toolchain are Unity's to
// distribute, so each device fetches them from Unity directly, and what
// arrives is checked against a known digest before anything uses it.
//
// This is the Kotlin counterpart of tools/ondevice-il2cpp/fetch-unity.sh: same
// URLs, same digests, same extraction. The shell script is what runs when a PC
// or a terminal is doing the work; this is what runs when the app is.
//
// Everything is streamed and nothing is stored whole. The editor archive alone
// is 4.29 GB, of which about 155 MB is wanted, and a phone should not have to
// find room for the rest -- see the range request below for how most of it is
// never even transferred.

package dev.silksong.launcher

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import org.apache.commons.compress.archivers.cpio.CpioArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.InflaterInputStream
import kotlin.coroutines.coroutineContext

object UnityFetcher {

    /**
     * One Unity release, as far as building a game with it goes.
     *
     * [editorSha256] is what the three files taken out of the editor archive
     * must hash to. It is null for a release this app does not pin, one that
     * was looked up in Unity's release API because a game update moved to it:
     * Unity publishes a digest only for the archive as a whole, and most of
     * that is never downloaded, so those files are trusted on HTTPS from
     * Unity's own servers. The Android module is checked either way, against
     * the MD5 Unity publishes for it.
     */
    data class Engine(
        val version: String,
        /** Part of every download URL, and the hash the player reports at startup. */
        val changeset: String,
        val androidPkgMd5: String,
        val androidPkgBytes: Long,
        val editorSha256: Map<String, String>? = null,
    ) {
        /** What [rootFor] is stamped with: "6000.0.61f1 (74a0adb02c31)". */
        val id: String get() = "$version ($changeset)"
        val downloads: String get() = "https://download.unity3d.com/download_unity/$changeset"
    }

    private fun editor(il2cpp: String, config: String, mscorlib: String) = mapOf(
        "Editor/Data/il2cpp/build/deploy/il2cpp.dll" to il2cpp,
        "Editor/Data/il2cpp/libil2cpp/il2cpp-config.h" to config,
        "Editor/Data/MonoBleedingEdge/lib/mono/unityaot-linux/mscorlib.dll" to mscorlib,
    )

    /**
     * The engines this app has built the game with, and checked. Anything
     * else is looked up when a game needs it; see [resolve].
     *
     * The Android module's MD5 and size are Unity's own, published per
     * artifact through its releases API; for these versions the module is
     * offered only as a macOS .pkg. The editor digests are of the files
     * extracted from the Linux editor archive.
     */
    private val PINNED = listOf(
        Engine(
            "6000.0.52f1", "9e4086222921",
            "cf56c6b46324f8e95f14063b4c5cfea8", 673_854_911L,
            editor(
                "02d9d225cc8968fe39284dfbf2a9912796b3b0666d274294cfa6b90cf5e946bb",
                "38d4d2855d372bb2a12de7dce3cde110d1ec9780232a6a298153bee96c352259",
                "488cadc98f9d6596ae954e6b9bbfbc72f6e1142ff9fa98de6cc9e8baf2034988",
            ),
        ),
        Engine(
            "6000.0.61f1", "74a0adb02c31",
            "0bf2ccdd763b2099183c20d6ee3f6023", 675_183_137L,
            editor(
                "1dce82179954a6edbeb9c71cc20f05f2de3e22690c31078ee7acaa85aad0a1fe",
                "50c73a112814ed24a9c36c067f5f0bc4fc906657bdb4d185335a15be28e2cd6d",
                "ac34797a4113d642776394e192cededc7de5b781761de8fac3725a75aa783e9b",
            ),
        ),
    ).associateBy { it.version }

    /**
     * The game's Unity version -> the engine to build it with, for the games
     * that cannot simply have their own. Every other game gets the public
     * release it was built with ([engineVersionFor]).
     *
     * 6000.0.50f1-uum-100966-branch1 is the game up to its 6000.0.61f1 update:
     * a private Unity build, made for an audio fix (UUM-100966), that is on
     * none of Unity's servers. Stock 6000.0.50f1 is not a substitute: it has
     * UUM-107650, an Animator disabled and re-enabled from script writing
     * only its default pose until it is rebound, which on this game leaves
     * paid bellway toll machines standing, opened gates shut and sand worms
     * frozen. 6000.0.52f1 is the first 6000.0 release with the fix
     * (UUM-109250), carries no serialization or IL2CPP changes, and its
     * il2cpp.dll is byte-identical to 6000.0.50f1's. See
     * tools/depot-to-apk/README.md.
     *
     * A game's own version is not always one an older engine can stand in
     * for: from 6000.0.61f1 the game's UnityEngine.UI calls
     * RectTransform.sendChildDimensionsChange, which earlier engine
     * assemblies do not have, and il2cpp refuses to convert it against them.
     */
    internal val ENGINE_FOR_GAME = mapOf(
        "6000.0.50f1-uum-100966-branch1" to "6000.0.52f1",
    )

    /** A public release's version: 6000.0.61f1, without any branch suffix. */
    private val PUBLIC_VERSION = Regex("""^\d+\.\d+\.\d+[abfp]\d+""")

    /**
     * Which engine builds a game made with Unity [gameVersion]: the one
     * [ENGINE_FOR_GAME] names, otherwise the game's own. A branch build's
     * suffix is dropped, since only public releases can be fetched.
     */
    fun engineVersionFor(gameVersion: String): String =
        ENGINE_FOR_GAME[gameVersion] ?: PUBLIC_VERSION.find(gameVersion)?.value ?: gameVersion

    /**
     * Which Unity version the game in [depot] was built with, from the header
     * of its globalgamemanagers, or null when that cannot be read.
     */
    fun gameVersion(depot: File): String? {
        val ggm = PlayerImage.depotData(depot)?.let { File(it, "globalgamemanagers") } ?: return null
        return runCatching {
            ggm.inputStream().use { input ->
                val header = ByteArray(128)
                var n = 0
                while (n < header.size) {
                    val r = input.read(header, n, header.size - n)
                    if (r <= 0) break
                    n += r
                }
                serializedFileVersion(header.copyOf(n))
            }
        }.getOrNull()
    }

    /**
     * The Unity version in a serialized file's header.
     *
     * The format version is the big-endian int at 8. From 22 the header grew
     * 64-bit sizes and the version string starts at 48; before that it starts
     * at 20. Either way it is NUL-terminated ASCII.
     */
    internal fun serializedFileVersion(header: ByteArray): String? {
        if (header.size < 12) return null
        val format = java.nio.ByteBuffer.wrap(header, 8, 4).order(java.nio.ByteOrder.BIG_ENDIAN).int
        val start = if (format >= 22) 48 else 20
        if (format !in 9..100 || header.size <= start) return null
        val end = (start until header.size).firstOrNull { header[it].toInt() == 0 } ?: return null
        return String(header, start, end - start, Charsets.US_ASCII)
            .takeIf { PUBLIC_VERSION.containsMatchIn(it) }
    }

    /**
     * The engine for the game in [depot], or null when its version cannot be
     * read. Cheap enough for the main thread: one directory search and 128
     * bytes of one file.
     */
    fun engineVersionFor(depot: File): String? = gameVersion(depot)?.let(::engineVersionFor)

    /**
     * Which engine the build installed on this device is made with, for
     * [BuildInstallation.signature] -- answered without the network, so a
     * pinned engine is named by its id and any other by its version alone.
     * Read from the game's files when they are there, and from what was last
     * fetched when they are not.
     */
    fun buildKey(context: android.content.Context): String {
        val version = DepotLocation.resolve(context)?.let(::engineVersionFor)
            ?: stampedVersion(rootFor(context))
            ?: return "unknown"
        return PINNED[version]?.id ?: version
    }

    /**
     * The engine called [version]: the pinned one, or else Unity's published
     * release of that name, which takes the network.
     */
    fun resolve(version: String): Engine = PINNED[version] ?: released(version)

    private const val RELEASES = "https://services.api.unity.com/unity/editor/release/v1/releases"

    private fun released(version: String): Engine {
        val doc = open("$RELEASES?version=$version").use { it.readBytes().toString(Charsets.UTF_8) }
        val results = org.json.JSONObject(doc).optJSONArray("results")
        val release = (0 until (results?.length() ?: 0)).map { results!!.getJSONObject(it) }
            .firstOrNull { it.optString("version") == version }
            ?: throw java.io.IOException("Unity $version, which this game was built with, is not in Unity's release list")
        val changeset = release.optString("shortRevision")
        if (!Regex("[0-9a-f]{12}").matches(changeset)) {
            throw java.io.IOException("Unity $version: the release list gives no changeset")
        }
        val downloads = release.optJSONArray("downloads")
        val module = (0 until (downloads?.length() ?: 0))
            .flatMap { d ->
                val modules = downloads!!.getJSONObject(d).optJSONArray("modules")
                (0 until (modules?.length() ?: 0)).map { modules!!.getJSONObject(it) }
            }
            .firstOrNull { it.optString("id") == "android" && it.optString("url").endsWith(".pkg") }
            ?: throw java.io.IOException("Unity $version publishes no Android module this app can unpack (a macOS .pkg)")
        val integrity = module.optString("integrity")
        val md5 = integrity.takeIf { it.startsWith("md5-") }
            ?.let { android.util.Base64.decode(it.removePrefix("md5-"), android.util.Base64.DEFAULT) }
            ?.joinToString("") { "%02x".format(it) }
            ?: throw java.io.IOException("Unity $version: the Android module has no MD5 to check it against")
        val bytes = module.optJSONObject("downloadSize")?.optLong("value") ?: 0L
        if (bytes <= 0) throw java.io.IOException("Unity $version: the Android module has no size")
        LauncherLog.log("unity: $version is not pinned; using Unity's published release $changeset")
        return Engine(version, changeset, md5, bytes)
    }

    /**
     * Roughly how much of the editor archive gets read before everything
     * wanted has gone past. Used only to show a progress bar, so being a
     * little wrong costs nothing: the transfer stops when the archive says to,
     * not when this number is reached.
     */
    private const val EDITOR_APPROX_BYTES = 640L * 1024 * 1024

    /** Everything lands under here, and is skipped if already present. */
    fun rootFor(context: android.content.Context): File =
        File(context.getExternalFilesDir(null), "unity")

    data class Progress(
        val step: String,
        /** 0f..1f within the current step, or -1f when the size is unknown. */
        val fraction: Float,
        val detail: String = "",
    )

    /**
     * True once every piece of the engine is on disk, and they are Unity
     * [version]. The Input System is not one of them: its version follows the
     * game rather than the engine, see [ensureInputSystem].
     */
    fun isPresent(root: File, version: String): Boolean =
        isCurrent(root, version) &&
            File(root, "editor/Editor/Data/il2cpp/build/deploy/il2cpp.dll").isFile &&
            engineLibsIn(File(root, "android")) != null

    /**
     * Which engine the downloads under [root] belong to.
     *
     * The pieces are found by path, and the paths are the same in every
     * version, so without this a game or app update that moves to another
     * engine finds the old one on disk, calls it present, and builds the game
     * against it -- or worse, pairs the new engine's libraries with code
     * compiled for the old one. Nothing downloaded before this existed
     * carries one, which is the right answer for all of it: it is 6000.0.50f1.
     */
    private fun engineStamp(root: File) = File(root, "engine")

    /** Whether everything under [root] was fetched for Unity [version]. */
    fun isCurrent(root: File, version: String): Boolean = stampedVersion(root) == version

    /** What [root] was last stamped with, or null when it never was. */
    fun stampedEngine(root: File): String? =
        runCatching { engineStamp(root).readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

    /** The version part of [stampedEngine]. */
    fun stampedVersion(root: File): String? = stampedEngine(root)?.substringBefore(" (")

    /**
     * Claims [root] for [engine].
     *
     * Only once nothing from another engine is left in it (see
     * [BuildReset.clearEngine]), and before the first piece is fetched: every
     * piece fetched after that was checked against this engine's digests, so
     * an interrupted download resumes instead of starting over.
     */
    fun markCurrent(root: File, engine: Engine) {
        BuildInstallation.writeAtomic(engineStamp(root), engine.id)
    }

    /**
     * Where the Android module's arm64 libraries ended up.
     *
     * The .pkg's payload is rooted wherever Unity's installer wants to place
     * it, which is not something to guess at: the directory is found by the
     * one file that has to be in it. Cheap, and it cannot be wrong.
     */
    private fun engineLibsIn(android: File): File? {
        if (!android.isDirectory) return null
        val suffix = File("Variations/il2cpp/Release/Libs/arm64-v8a")
        android.walkTopDown().maxDepth(8).forEach { d ->
            if (d.isDirectory && d.name == "arm64-v8a" &&
                d.path.replace('\\', '/').endsWith(suffix.path.replace('\\', '/')) &&
                File(d, "libunity.so").isFile
            ) return d
        }
        return null
    }

    /**
     * Fetches whatever is missing. Safe to re-run: each piece is skipped when
     * already extracted, so an interrupted first run is resumed by running it
     * again rather than starting over.
     */
    fun fetch(root: File, engine: Engine): Flow<Progress> = channelFlow {
        root.mkdirs()

        // Progress arrives on whatever thread is reading the socket, which is
        // not the one collecting this flow. trySend is the thread-safe way to
        // publish from there; it drops an update rather than blocking a
        // download, and the next one is along in a few megabytes.
        val report: (String, Long, Long) -> Unit = { step, done, total ->
            trySend(Progress(step, done.toFloat() / total, mb(done, total)))
        }

        val editor = File(root, "editor")
        if (!File(editor, "Editor/Data/il2cpp/build/deploy/il2cpp.dll").isFile) {
            send(Progress("Unity IL2CPP toolchain", 0f, "connecting"))
            fetchEditor(editor, engine) { done, total -> report("Unity IL2CPP toolchain", done, total) }
        }

        val android = File(root, "android")
        if (engineLibsIn(android) == null) {
            send(Progress("Unity Android engine", 0f, "connecting"))
            fetchAndroidModule(android, engine) { done, total -> report("Unity Android engine", done, total) }
        }

        // The engine has to end up somewhere the game can load it from, and
        // that is not here: Android will not map code out of external storage.
        // Putting it where GameActivity looks for arriving libraries means
        // this and a hand-staged copy take exactly the same route in.
        send(Progress("Unity", -1f, "staging the engine"))
        stageEngine(root, File(root.parentFile, "staging"))

        send(Progress("Unity", 1f, "ready"))
    }.flowOn(Dispatchers.IO)

    /**
     * Puts Unity's two engine libraries back in the queue if they are missing.
     *
     * Called on every setup run, not only when the module is downloaded, and
     * that distinction is the whole point. fetch() is skipped once isPresent()
     * is true -- the module is 640 MB and there is no reason to fetch it twice
     * -- but staging used to happen only INSIDE fetch. So anything that
     * removed the installed copies (libmain.so, libunity.so under pkg/lib)
     * without also removing the downloaded module left them gone for good, and
     * the game died at startup with
     *
     *     dlopen failed: library "libmain.so" not found
     *     Your hardware does not support this application.
     *
     * which names neither the file that is missing nor the reason. The reset in
     * BuildReset does exactly that removal, by design: it keeps the expensive
     * download and throws away everything built from it.
     *
     * Cheap to call: it copies only what is absent or the wrong size, and the
     * install step downstream skips files that already match.
     */
    fun ensureEngineStaged(root: File, staging: File) {
        stageEngine(root, staging)
    }

    /**
     * What the build reads out of the Android module, relative to its root.
     * Everything else in there is never opened on the device.
     */
    private val ANDROID_KEEP = listOf(
        "Data",                                                // engine built-in resources
        "Variations/il2cpp/Managed",                           // engine assemblies
        "Variations/il2cpp/Release/Classes",                   // classes.jar, dexed by UnityDex
        "Variations/il2cpp/Release/Libs/arm64-v8a",            // libunity.so, libmain.so
        "Variations/il2cpp/Release/StaticLibs/arm64-v8a/baselib.a",
    )

    /**
     * Deletes what the device never uses out of the Android module, and
     * returns how much that freed.
     *
     * The module is the one Unity ships for the editor, about 2 GB unpacked,
     * and the build reads ~40 MB of it ([ANDROID_KEEP]). The rest is the
     * development player, three other CPU architectures, the Mono player,
     * debug symbols and Unity's own Gradle and tools -- none of which a re-port
     * needs, so dropping them costs nothing but a re-download nobody will ask
     * for. Safe to call on every build: once pruned, there is nothing to walk.
     *
     * Only inside the module's own root, found by its arm64 libraries the way
     * every other reader finds it; if that cannot be found, nothing is touched.
     */
    fun prune(root: File): Long {
        val libs = engineLibsIn(File(root, "android")) ?: return 0
        val module = generateSequence(libs) { it.parentFile }.drop(5).firstOrNull() ?: return 0
        if (!File(module, "Variations/il2cpp/Release/Libs/arm64-v8a").isDirectory) return 0
        val keep = ANDROID_KEEP.map { File(module, it).path }
        var freed = 0L
        fun walk(dir: File) {
            for (child in dir.listFiles().orEmpty()) {
                val path = child.path
                when {
                    keep.any { it == path } -> Unit
                    keep.any { it.startsWith(path + File.separator) } -> walk(child)
                    else -> freed += BuildReset.remove(child)
                }
            }
        }
        walk(module)
        if (freed > 0) LauncherLog.log("unity: pruned ${freed / 1024 / 1024} MB the device never reads")
        return freed
    }

    /**
     * libil2cpp.so is not here: it is the game's own code and is compiled on
     * the device from the depot's assemblies. Only Unity's own two go with it.
     */
    private fun stageEngine(root: File, staging: File) {
        val libs = engineLibsIn(File(root, "android")) ?: return
        staging.mkdirs()
        for (name in listOf("libunity.so", "libmain.so")) {
            val src = File(libs, name)
            val dst = File(staging, name)
            if (!src.isFile || dst.length() == src.length()) continue
            src.copyTo(dst, overwrite = true)
            LauncherLog.log("staged $name for install (${src.length()} bytes)")
        }
    }

    private fun mb(done: Long, total: Long) =
        "${done / 1024 / 1024} of ${total / 1024 / 1024} MB"

    // ── the editor archive ─────────────────────────────────────────────────

    private suspend fun fetchEditor(dest: File, engine: Engine, onProgress: (Long, Long) -> Unit) {
        val tmp = File(dest.parentFile, "editor.part")
        tmp.deleteRecursively()

        open("${engine.downloads}/LinuxEditorInstaller/Unity-${engine.version}.tar.xz").use { raw ->
            val counted = CountingInputStream(raw, EDITOR_APPROX_BYTES, onProgress)
            // Stopping early means closing the stream part-way through, so the
            // decoders are cut off mid-archive and say so. That is the
            // intended end of this operation, not a failure.
            runCatching {
                TarArchiveInputStream(XZCompressorInputStream(BufferedInputStream(counted, 1 shl 16)))
                    .use { tar -> extractTar(tar, tmp, EDITOR_WANTED) }
            }.exceptionOrNull()?.let { if (it is Enough) Unit else throw it }
        }

        if (engine.editorSha256 == null) {
            LauncherLog.log("unity: ${engine.version}'s editor files are not pinned; trusting HTTPS from Unity")
        }
        for (path in EDITOR_REQUIRED) {
            val f = File(tmp, path)
            if (!f.isFile) {
                tmp.deleteRecursively()
                throw java.io.IOException("$path is missing from the editor archive")
            }
            val want = engine.editorSha256?.get(path) ?: continue
            val got = sha256(f)
            if (got != want) {
                tmp.deleteRecursively()
                throw java.io.IOException("$path: expected sha256 $want but got $got")
            }
        }

        dest.deleteRecursively()
        if (!tmp.renameTo(dest)) throw java.io.IOException("could not move $tmp to $dest")
    }

    /** Raised once every wanted tree has been passed. Not an error. */
    private class Enough : java.io.IOException("done reading")

    private fun sha256(f: File): String = digest(f, "SHA-256")

    private fun digest(f: File, algorithm: String): String {
        val digest = MessageDigest.getInstance(algorithm)
        f.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Nothing here says how big the download is, or where in the archive the
     * wanted files sit. tar is sequential and Unity packs it by walking a
     * directory tree, so each directory's entries are contiguous: once a tree
     * has been entered and then left, it is complete. When every wanted tree
     * has been left, there is nothing further to read and the transfer stops.
     *
     * The alternative -- a byte offset measured once and pinned -- is the kind
     * of constant that keeps working until Unity repacks the archive and then
     * fails in a way that looks like corruption. This asks the archive instead
     * of assuming.
     *
     * In practice it stops after roughly 600 MB of 4.29 GB.
     */
    private val EDITOR_WANTED = listOf(
        "Editor/Data/il2cpp/",
        "Editor/Data/MonoBleedingEdge/lib/mono/unityaot-linux/",
    )

    /**
     * What must exist afterwards, and what it must be.
     *
     * Pinning the files that get used is both stronger and more durable than
     * pinning the bytes they arrived in: it survives Unity repacking the
     * archive, and it checks the thing that actually runs. Unity publishes a
     * digest only for the archive as a whole, which is of no use when most of
     * it is never fetched. The digests are per engine, in [Engine.editorSha256].
     */
    private val EDITOR_REQUIRED = listOf(
        "Editor/Data/il2cpp/build/deploy/il2cpp.dll",
        "Editor/Data/il2cpp/libil2cpp/il2cpp-config.h",
        "Editor/Data/MonoBleedingEdge/lib/mono/unityaot-linux/mscorlib.dll",
    )

    // ── Unity packages ─────────────────────────────────────────────────────

    /**
     * com.unity.inputsystem, from Unity's package registry.
     *
     * Packages ship as SOURCE and are compiled per target by whoever builds
     * the player, which is why there is nothing to download prebuilt: the
     * tarball carries no assemblies at all, and neither does the Editor
     * install. The depot's copy is the desktop build, with AndroidGamepad,
     * XboxOneGamepadAndroid and AndroidSupport compiled out -- so the game
     * cannot see a gamepad however well Android describes one.
     *
     * The licence is the Unity Companion License, which states that use is
     * acceptance, so there is nothing to click.
     *
     * The version is the one the DEPOT was built against, not the one an
     * Editor install happens to resolve. Those differ, and the difference is
     * easy to miss: this game ships 1.14.2 while the Editor here resolves
     * 1.11.2. Substituting the Editor's version means the game's own
     * assemblies were compiled against an API surface that is not the one
     * they get at runtime. That worked, because nothing the game calls
     * changed in between -- but it worked by luck, and luck is not a property
     * to build on.
     *
     * So the version is read out of the depot's own copy on every build (see
     * [inputSystemVersionFor]) rather than pinned: a game update that moves
     * to another release of the package gets that release, instead of having
     * its assemblies run against the one this app happened to know about.
     *
     * [INPUTSYSTEM_VERSION] is the release the game is known to ship, and the
     * one used when the depot's copy cannot be read. It is the only release
     * with a digest pinned here; any other is checked against the SHA-1
     * Unity's registry publishes for it.
     */
    private const val INPUTSYSTEM_VERSION = "1.14.2"
    private const val INPUTSYSTEM_SHA256 =
        "875008478396009708fdcd333d8b3108097a575652e36e9f3ecde66e0af21f26"

    /** Only for the progress bar; every release is around this size. */
    private const val INPUTSYSTEM_BYTES = 16_856_398L

    private const val PACKAGE_REGISTRY = "https://packages.unity.com/com.unity.inputsystem"

    fun packageDir(root: File): File = File(root, "packages/com.unity.inputsystem")

    /**
     * Which release of the Input System the game in [depot] was built with.
     *
     * The package's AssemblyVersion is its release number with a trailing
     * ".0", so the first three parts are the version to fetch. Falls back to
     * [INPUTSYSTEM_VERSION], with a log line, when the depot's copy is missing
     * or unreadable.
     */
    fun inputSystemVersionFor(depot: File): String {
        val dll = PlayerImage.depotData(depot)?.let { File(it, "Managed/Unity.InputSystem.dll") }
        val version = dll?.takeIf { it.isFile }
            ?.let { runCatching { assemblyVersion(it.readBytes()) }.getOrNull() }
            ?.split('.')?.take(3)?.joinToString(".")
        if (version == null) {
            LauncherLog.log("input system: could not read the game's version from $dll; using $INPUTSYSTEM_VERSION")
            return INPUTSYSTEM_VERSION
        }
        return version
    }

    /**
     * The "Assembly Version" Roslyn writes into every assembly's version
     * resource, as UTF-16: the key, a NUL, padding to a 4-byte boundary, then
     * the value. Android has no System.Reflection to ask, and this is the one
     * place the version is stored as plain text.
     */
    internal fun assemblyVersion(dll: ByteArray): String? {
        val key = "Assembly Version\u0000".toByteArray(Charsets.UTF_16LE)
        val at = indexOf(dll, key)
        if (at < 0) return null
        var i = at + key.size
        while (i + 1 < dll.size && dll[i].toInt() == 0 && dll[i + 1].toInt() == 0) i += 2
        val value = StringBuilder()
        while (i + 1 < dll.size && value.length <= 32) {
            val c = (dll[i].toInt() and 0xff) or ((dll[i + 1].toInt() and 0xff) shl 8)
            if (c == 0) break
            value.append(c.toChar())
            i += 2
        }
        return value.toString().takeIf { Regex("""\d+(\.\d+){1,3}""").matches(it) }
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    /** The release whose source is under [packageDir], or null when there is none. */
    fun installedInputSystem(root: File): String? {
        val dir = packageDir(root)
        if (!File(dir, "InputSystem/Unity.InputSystem.asmdef").isFile) return null
        return runCatching {
            org.json.JSONObject(File(dir, "package.json").readText()).optString("version")
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Puts the Input System release the game in [depot] was built with under
     * [packageDir], unless it is already there. Cheap when it is: one read of
     * the depot's assembly and one of the package's package.json.
     *
     * Whatever was compiled from a previous release is the caller's to
     * invalidate; compare [installedInputSystem] before and after.
     */
    fun ensureInputSystem(root: File, depot: File): Flow<Progress> = channelFlow {
        val want = inputSystemVersionFor(depot)
        val have = installedInputSystem(root)
        if (have == want) return@channelFlow
        LauncherLog.log("input system: ${have ?: "none"} -> $want")
        send(Progress("Unity Input System $want", 0f, "connecting"))
        fetchInputSystem(root, want) { done, total ->
            trySend(Progress("Unity Input System $want", done.toFloat() / total, mb(done, total)))
        }
        send(Progress("Unity Input System $want", 1f, "ready"))
    }.flowOn(Dispatchers.IO)

    /**
     * The digest [version]'s tarball must have, as (algorithm, lowercase hex).
     * The known release is pinned; any other is taken from Unity's registry,
     * over HTTPS, which publishes an npm-style SHA-1 for every release.
     */
    private fun inputSystemDigest(version: String): Pair<String, String> {
        if (version == INPUTSYSTEM_VERSION) return "SHA-256" to INPUTSYSTEM_SHA256
        val doc = open(PACKAGE_REGISTRY).use { it.readBytes().toString(Charsets.UTF_8) }
        val release = org.json.JSONObject(doc).getJSONObject("versions").optJSONObject(version)
            ?: throw java.io.IOException("com.unity.inputsystem $version is not in Unity's package registry")
        val sha1 = release.getJSONObject("dist").optString("shasum").lowercase()
        if (!Regex("[0-9a-f]{40}").matches(sha1)) {
            throw java.io.IOException("com.unity.inputsystem $version: the registry gives no usable checksum")
        }
        return "SHA-1" to sha1
    }

    private suspend fun fetchInputSystem(root: File, version: String, onProgress: (Long, Long) -> Unit) {
        val dest = packageDir(root)
        val (algorithm, want) = inputSystemDigest(version)
        val url = "$PACKAGE_REGISTRY/-/com.unity.inputsystem-$version.tgz"
        val tmp = File(root, "inputsystem.tgz")
        open(url).use { raw ->
            val counted = CountingInputStream(raw, INPUTSYSTEM_BYTES, onProgress)
            tmp.outputStream().use { out -> counted.copyTo(out, 1 shl 16) }
        }
        val got = digest(tmp, algorithm)
        if (got != want) {
            tmp.delete()
            throw java.io.IOException("com.unity.inputsystem $version: expected $algorithm $want but got $got")
        }
        dest.deleteRecursively()
        dest.mkdirs()
        tmp.inputStream().use { raw ->
            TarArchiveInputStream(GzipCompressorInputStream(BufferedInputStream(raw, 1 shl 16))).use { tar ->
                while (true) {
                    val entry = tar.nextEntry ?: break
                    // npm-style tarballs wrap everything in package/.
                    val name = entry.name.removePrefix("./").removePrefix("package/")
                    if (entry.isDirectory || name.isEmpty()) continue
                    write(File(dest, name), tar)
                }
            }
        }
        tmp.delete()
    }

    // ── the Android module ─────────────────────────────────────────────────
    //
    // Published for the pinned versions only as a macOS .pkg, which is a xar
    // archive wrapping a gzipped cpio payload; [released] accepts nothing else.
    // Neither layer needs a native tool: the
    // xar header is fixed-size and its table of contents is deflate-compressed
    // XML, and commons-compress reads the rest.

    private suspend fun fetchAndroidModule(dest: File, engine: Engine, onProgress: (Long, Long) -> Unit) {
        val pkg = File(dest.parentFile, "android-support.pkg")
        if (pkg.length() != engine.androidPkgBytes) {
            pkg.parentFile?.mkdirs()
            val part = File(dest.parentFile, "android-support.part")
            val digest = MessageDigest.getInstance("MD5")
            open("${engine.downloads}/MacEditorTargetInstaller/UnitySetup-Android-Support-for-Editor-${engine.version}.pkg")
                .use { raw ->
                    val counted = CountingInputStream(raw, engine.androidPkgBytes, onProgress)
                    DigestInputStream(counted, digest).use { input ->
                        part.outputStream().use { out -> input.copyTo(out, 1 shl 20) }
                    }
                }
            val got = digest.digest().joinToString("") { "%02x".format(it) }
            if (got != engine.androidPkgMd5) {
                part.delete()
                throw java.io.IOException(
                    "Android module: expected md5 ${engine.androidPkgMd5} but got $got")
            }
            part.renameTo(pkg)
        }

        val tmp = File(dest.parentFile, "android.part")
        tmp.deleteRecursively()
        payloadOf(pkg).use { payload ->
            CpioArchiveInputStream(GzipCompressorInputStream(BufferedInputStream(payload, 1 shl 16)))
                .use { cpio -> extractCpio(cpio, tmp) }
        }
        if (engineLibsIn(tmp) == null) {
            tmp.deleteRecursively()
            throw java.io.IOException("the Android module unpacked without an arm64 engine in it")
        }
        dest.deleteRecursively()
        if (!tmp.renameTo(dest)) throw java.io.IOException("could not move $tmp to $dest")
        // 642 MB, and nothing needs it once it is unpacked. Kept until the
        // unpack has been checked, so a bug here does not cost the download.
        pkg.delete()
    }

    /**
     * Opens the .pkg's Payload as a stream.
     *
     * xar's header is 28 bytes: magic, header size, version, then the
     * compressed and uncompressed lengths of the table of contents. The TOC is
     * deflate-compressed XML listing every file with its offset and length
     * within the heap that follows. Only one entry is wanted.
     */
    private fun payloadOf(pkg: File): InputStream {
        val raf = java.io.RandomAccessFile(pkg, "r")
        try {
            val header = ByteArray(28)
            raf.readFully(header)
            val buf = java.nio.ByteBuffer.wrap(header).order(java.nio.ByteOrder.BIG_ENDIAN)
            require(buf.int == 0x78617221) { "not a xar archive (bad magic)" }
            val headerSize = buf.short.toInt() and 0xffff
            buf.short // version
            val tocCompressed = buf.long

            raf.seek(headerSize.toLong())
            val tocBytes = ByteArray(tocCompressed.toInt())
            raf.readFully(tocBytes)
            val toc = InflaterInputStream(tocBytes.inputStream())
                .readBytes().toString(Charsets.UTF_8)

            val heap = headerSize + tocCompressed
            val (offset, length) = payloadExtent(toc)
            raf.seek(heap + offset)
            return BoundedStream(raf, length)
        } catch (t: Throwable) {
            raf.close()
            throw t
        }
    }

    /**
     * Finds the payload's offset and length in the xar table of contents.
     *
     * The TOC is XML and each <file> holds its <data> block *before* its
     * <name>, so searching forward from the name lands on the next file's
     * data -- which in this package is a 599-byte install script, and is
     * exactly the mistake that made the first attempt extract 12 KB of
     * postinstall and nothing else. Each file element is therefore taken
     * whole, and its own data read from within it.
     *
     * A .pkg can hold several component packages, each with a Payload; the
     * largest is the one carrying the engine.
     */
    private fun payloadExtent(toc: String): Pair<Long, Long> {
        var best: Pair<Long, Long>? = null
        for (chunk in toc.split("<file ").drop(1)) {
            if (!chunk.contains("<name>Payload</name>")) continue
            val start = chunk.indexOf("<data>")
            val end = chunk.indexOf("</data>", start + 1)
            if (start < 0 || end < 0) continue
            val data = chunk.substring(start, end)
            val offset = tag(data, "offset") ?: continue
            val length = tag(data, "length") ?: continue
            if (best == null || length > best!!.second) best = offset to length
        }
        return best ?: throw java.io.IOException("no Payload in the .pkg table of contents")
    }

    private fun tag(xml: String, name: String): Long? {
        val open = "<$name>"
        val i = xml.indexOf(open)
        if (i < 0) return null
        val j = xml.indexOf("</$name>", i)
        if (j < 0) return null
        return xml.substring(i + open.length, j).trim().toLongOrNull()
    }

    // ── extraction ─────────────────────────────────────────────────────────

    private suspend fun extractTar(tar: TarArchiveInputStream, dest: File, wanted: List<String>) {
        // Per wanted tree: has it been entered, and has it been left again.
        // Entered-then-left means complete, because tar written from a
        // directory walk keeps each directory's entries together.
        val entered = BooleanArray(wanted.size)
        val left = BooleanArray(wanted.size)

        while (true) {
            coroutineContext.ensureActive()
            val entry = tar.nextEntry ?: break
            val name = entry.name.removePrefix("./")

            var inside = -1
            for (i in wanted.indices) {
                if (name.startsWith(wanted[i])) { inside = i; break }
            }
            for (i in wanted.indices) {
                if (entered[i] && i != inside) left[i] = true
            }
            if (inside >= 0) {
                entered[inside] = true
                if (!entry.isDirectory) write(File(dest, name), tar)
            }

            // Everything wanted has been seen and passed; the rest of the
            // archive is of no interest, so stop rather than stream gigabytes
            // to nowhere.
            if (wanted.indices.all { entered[it] && left[it] }) throw Enough()
        }
    }

    private suspend fun extractCpio(cpio: CpioArchiveInputStream, dest: File) {
        while (true) {
            coroutineContext.ensureActive()
            val entry = cpio.nextEntry ?: break
            if (!entry.isRegularFile) continue
            write(File(dest, entry.name.removePrefix("./")), cpio)
        }
    }

    private fun write(out: File, from: InputStream) {
        out.parentFile?.mkdirs()
        out.outputStream().use { o -> from.copyTo(o, 1 shl 16) }
    }

    // ── plumbing ───────────────────────────────────────────────────────────

    private fun open(url: String, rangeEnd: Long? = null): InputStream {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 30_000
        c.readTimeout = 60_000
        c.instanceFollowRedirects = true
        if (rangeEnd != null) c.setRequestProperty("Range", "bytes=0-$rangeEnd")
        val code = c.responseCode
        if (code !in 200..299) {
            c.disconnect()
            throw java.io.IOException("HTTP $code for $url")
        }
        return c.inputStream
    }

    /** Reports progress as bytes go past, without buffering any of them. */
    private class CountingInputStream(
        input: InputStream,
        private val total: Long,
        private val onProgress: (Long, Long) -> Unit,
    ) : FilterInputStream(input) {
        private var seen = 0L
        private var lastReport = 0L

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) advance(1)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) advance(n.toLong())
            return n
        }

        private fun advance(n: Long) {
            seen += n
            // A repaint per 4 MB rather than per read: the UI cannot show more
            // than that and the callback is not free.
            if (seen - lastReport < 4L * 1024 * 1024) return
            lastReport = seen
            onProgress(seen, total)
        }
    }

    /** A slice of a file, for reading one member out of an archive. */
    private class BoundedStream(
        private val raf: java.io.RandomAccessFile,
        private var remaining: Long,
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = raf.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = raf.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }

        override fun close() = raf.close()
    }

    private object NullOutputStream : java.io.OutputStream() {
        override fun write(b: Int) {}
        override fun write(b: ByteArray, off: Int, len: Int) {}
    }
}
