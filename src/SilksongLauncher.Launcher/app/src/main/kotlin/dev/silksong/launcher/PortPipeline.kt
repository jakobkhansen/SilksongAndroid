package dev.silksong.launcher

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException

// Both setup and the foreground service can install staged files. They
// share the same paths and completion marker, even after a process restart.
internal val Context.pkgDir: File get() = File(filesDir, "pkg")
private val Context.engineDir: File get() = File(pkgDir, "lib/arm64")
internal val Context.stagingDir: File? get() = getExternalFilesDir(null)?.let { File(it, "staging") }
internal val Context.buildSignature: String get() = BuildInstallation.signature(assets, UnityFetcher.buildKey(this))

/**
 * The move itself, with no UI around it.
 *
 * Each file goes through a temporary name, so an interrupted copy is never
 * left looking like a complete library.
 *
 * Everything staged is installed, with no attempt to decide that a copy
 * can be skipped. This used to skip when the sizes matched, which is not a
 * safe question -- see NativeBuild.installTo, where exactly that shipped a
 * stale engine -- and there is nothing to gain by asking it: a staged file
 * is deleted once it is in, so the only way to find one here is for it to
 * be new.
 */
internal fun Context.moveStaged() {
    val src = stagingDir ?: return
    for (f in src.listFiles().orEmpty()) {
        val name = f.name
        val dst = when {
            name.endsWith(".so") -> File(engineDir, name)
            name == "data.apk" -> File(pkgDir, "data.apk")
            else -> continue
        }
        BuildInstallation.invalidate(pkgDir)
        dst.parentFile?.mkdirs()
        val tmp = File(dst.parentFile, "${dst.name}.part")
        f.inputStream().use { i -> tmp.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }
        if (!tmp.renameTo(dst)) throw IOException("rename to $dst")
        if (name.endsWith(".so")) dst.setExecutable(true, true)
        f.delete()
        LauncherLog.log("Installed ${dst.name} (${dst.length()} bytes)")
    }
}

/**
 * Every step, in order, behind one progress bar.
 *
 * Each stage is skipped when its output is already present, so this is
 * also the resume path: a run that was interrupted picks up where it
 * stopped rather than starting again. That is what makes it safe to put
 * behind a single button.
 *
 * Grouped into the three the user was told about: get the game, get the
 * tools, build it. The internal stages are finer than that and several of
 * them are interleaved by necessity -- the engine has to be unpacked
 * before its classes can be dexed, for instance -- but the grouping is
 * honest about which part of the job is running.
 */
internal suspend fun Context.port(session: PortSession) {
    val download = session.download
    val gog = session.gog
    val unity = UnityFetcher.rootFor(this)
    val tools = ToolchainFetcher.rootFor(this)
    val out = Il2cppConverter.rootFor(this)
    // A download goes to the app's own directory and never to a folder the
    // user picked: the resume path deletes files it did not write (see
    // DepotFetcher.dropUnwritten), which is only ever safe somewhere
    // nothing else lives. A copy already on the device is built from the
    // app's own directory too, and copied there first when it was chosen
    // anywhere else -- or the copy that was interrupted is finished. An
    // installer from GOG is unpacked into the app's own directory as well,
    // and when one is chosen it is what the game is built from. One
    // downloaded from GOG first is unpacked the same way.
    val unpackFrom = if (download == null && !gog) GogInstaller.source(this) else null
    val unpackTo = if (unpackFrom != null || gog) GogInstaller.target(this) else null
    val pendingCopy = if (unpackFrom == null && !gog) DepotCopy.pending(this) else null
    val start = when {
        download != null -> DepotLocation.downloadTarget(this)
        unpackFrom != null || gog -> unpackTo
        pendingCopy != null -> pendingCopy.first
        else -> DepotLocation.resolve(this)
    }
    val staging = getExternalFilesDir(null)?.let { File(it, "depot-staging") }
    if (start == null || staging == null) {
        throw IOException("No external storage to work in.")
    }
    if (download == null && !gog && pendingCopy == null && unpackFrom == null && DepotFetcher.isInterrupted(start)) {
        LauncherLog.log("depot: the download into $start did not finish, and there is no sign-in to finish it")
        throw IOException("The download did not finish. Sign in to Steam to finish it.")
    }
    val copying = download == null && !gog && unpackFrom == null && DepotCopy.isNeeded(this, start)
    val copyTo = if (copying) DepotCopy.target(this, start) else null
    if (copying && copyTo == null) {
        throw IOException("No external storage to work in.")
    }

    // Two steps when the game is already in the app, three when it has to
    // be downloaded, copied or unpacked there first.
    val stepCount = if (download != null || copying || unpackFrom != null || gog) 3 else 2
    val toolsStep = stepCount - 1
    val buildStep = toolsStep + 1

    var step = PortProgress(number = 1, count = stepCount)
    fun setStep(number: Int, title: String) {
        step = PortProgress(number, stepCount, title)
        session.report(step)
    }
    fun report(sub: String, fraction: Float = -1f, note: String = "") {
        session.report(step.copy(sub = sub, fraction = fraction, note = note))
    }

    session.report(step)
    LauncherLog.log("depot: $start, data: ${PlayerImage.depotData(start)}")
    var depot: File = start
    // Before anything is touched. An install that reads its folder
    // in place is copied at its next build, and one without the
    // room for that must be told so while its build is still
    // whole -- not after it has been taken apart.
    if (copyTo != null && pendingCopy == null) {
        report("checking free space")
        val problem = DepotCopy.problem(this, depot, Il2cppConverter.sourcesBytes(out))
        if (problem != null) {
            LauncherLog.log("copy: refused before starting: $problem")
            throw IOException(problem)
        }
    }
    if (unpackFrom != null) {
        report("checking the installer and free space")
        val problem = GogInstaller.problem(this, unpackFrom, Il2cppConverter.sourcesBytes(out))
        if (problem != null) {
            LauncherLog.log("gog: refused before starting: $problem")
            throw IOException(problem)
        }
    }
    BuildInstallation.invalidate(pkgDir)
    // ── Step 1: the game ──────────────────────────────────────
    if (download != null && !DepotFetcher.isPresent(depot)) {
        setStep(1, "Downloading game files from Steam")
        DepotFetcher.download(download, depot, staging).collect { event ->
            when (event) {
                is DepotFetcher.Event.Progress ->
                    report("", event.fraction, "${event.bytes / 1024 / 1024} MB")
                is DepotFetcher.Event.Status ->
                    report("", -1f, event.message)
                DepotFetcher.Event.Done -> Unit
            }
        }
        // New game files, quite possibly a new version: nothing
        // built from the previous ones still counts.
        BuildReset.clearGameDerived(out)
    }
    if (copyTo != null) {
        setStep(1, "Copying the game files into the app")
        // First, not after: nothing built from the old files
        // counts once the copy is in, and the generated C++ is
        // 1.4 GB the copy can use. The free-space check counted it.
        BuildReset.clearGameDerived(out)
        DepotCopy.run(this, depot)
            .collect { report(it.step, it.fraction, it.detail) }
        depot = copyTo
    }
    var unpacking = unpackFrom
    if (gog) {
        setStep(1, "Downloading the game from GOG")
        GogFetcher.download(this)
            .collect { report(it.step, it.fraction, it.detail) }
        val installer = GogFetcher.downloaded(this)
            ?: throw IOException("the download from GOG left no installer behind")
        val uri = Uri.fromFile(installer)
        // From here it is an installer like one the user picked,
        // and remembered as one: a port stopped after this point
        // unpacks it without downloading anything again.
        GogInstaller.choose(this, uri)
        session.installerChosen = true
        report("checking the installer and free space")
        val problem = GogInstaller.problem(this, uri, Il2cppConverter.sourcesBytes(out))
        if (problem != null) {
            LauncherLog.log("gog: refused before unpacking: $problem")
            throw IOException(problem)
        }
        unpacking = uri
    }
    if (unpacking != null) {
        setStep(1, "Unpacking the GOG installer")
        // First, for the same reasons as the copy above.
        BuildReset.clearGameDerived(out)
        GogInstaller.unpack(this, unpacking)
            .collect { report(it.step, it.fraction, it.detail) }
    }

    // ── Step 2: the supporting tools ──────────────────────────
    setStep(toolsStep, "Downloading supporting tools")
    // Which engine follows the game: the Unity version in its
    // files, mapped to one that can be fetched and built with.
    val gameUnity = UnityFetcher.gameVersion(depot)
        ?: throw IOException(
            "could not read which Unity version the game was made with from its globalgamemanagers",
        )
    val engineVersion = UnityFetcher.engineVersionFor(gameUnity)
    LauncherLog.log("engine: the game is Unity $gameUnity; building with $engineVersion")
    // A game or app update can move to another Unity engine, and
    // every piece below finds the old one by a path that has not
    // changed. So the old engine and what was built from it go
    // first, once, before anything is fetched -- but only once the
    // new one is known to exist, so a failed lookup costs nothing.
    if (!UnityFetcher.isCurrent(unity, engineVersion)) {
        report("switching to Unity $engineVersion")
        val engine = UnityFetcher.resolve(engineVersion)
        LauncherLog.log(
            "engine: ${UnityFetcher.stampedEngine(unity) ?: "unstamped"} -> ${engine.id}",
        )
        BuildReset.clearEngine(this, unity)
        UnityFetcher.markCurrent(unity, engine)
    }
    if (!UnityFetcher.isPresent(unity, engineVersion)) {
        val engine = UnityFetcher.resolve(engineVersion)
        UnityFetcher.fetch(unity, engine).collect { report(it.step, it.fraction, it.detail) }
    }
    // The player's Java classes arrive with the module as ordinary
    // Java bytecode, which ART cannot load. Dexing them here is
    // what lets the APK ship none of them; it takes a couple of
    // seconds. Injection happens at process start, so this only
    // has to be on disk before the game is launched.
    if (!UnityDex.isBuilt(this, unity)) {
        report("preparing the engine")
        UnityDex.build(this, unity)
    }
    // Unconditionally, because the fetch above is skipped once the
    // module is on disk -- and the engine libraries are installed
    // from it rather than being part of it. Anything that removes
    // the installed copies without removing the 640 MB module (the
    // reset in BuildReset, by design) would otherwise leave them
    // gone for good, and the game dies at startup saying only that
    // the hardware is unsupported. No-op when they are current.
    stagingDir?.let { staging ->
        UnityFetcher.ensureEngineStaged(unity, staging)
    }
    if (stagingDir?.listFiles()?.isNotEmpty() == true) {
        report("installing the engine")
        moveStaged()
    }
    // Most of Unity's module is for other players and other CPUs.
    // Every build, because a module fetched by an older version of
    // this app arrived whole; a pruned one costs a directory listing.
    runCatching { UnityFetcher.prune(unity) }
        .onFailure { LauncherLog.log("unity: could not prune the Android module", it) }
    if (!ToolchainFetcher.isPresent(tools)) {
        ToolchainFetcher.fetch(tools).collect { report(it.step, it.fraction, it.detail) }
    }
    MonoRuntime.stage(this).collect { report(it.step, it.fraction, it.detail) }

    if (PlayerImage.depotData(depot) == null) {
        throw IOException("the game's files are not on this device")
    }
    PlayerImage.wrongBuildProblem(depot)?.let { throw IOException(it) }

    // Per build rather than with the engine: which release of the
    // package is right is the game's to say, and a new version of
    // the game can move it. What was compiled from another release
    // is redone.
    val inputSystemBefore = UnityFetcher.installedInputSystem(unity)
    UnityFetcher.ensureInputSystem(unity, depot).collect { report(it.step, it.fraction, it.detail) }
    val now = UnityFetcher.installedInputSystem(unity)
    if (inputSystemBefore != null && now != inputSystemBefore) {
        LauncherLog.log("input system: changed release; recompiling and reconverting")
        PackageCompiler.invalidate(out)
        Il2cppConverter.invalidate(out)
    }

    // ── Step 3: building ──────────────────────────────────────
    setStep(buildStep, "Building Silksong")
    if (!PackageCompiler.isPresent(out)) {
        PackageCompiler.compile(unity, depot, this, out).collect { report(it.step, it.fraction, it.detail) }
    }
    // Always rebuilt: these are ours and change with the app, and
    // they are a few seconds to compile.
    // Ordered before the patches deliberately, as an experiment
    // turned permanent: see below.
    PackageCompiler.compileIo(unity, depot, this, out, assets)
        .collect { report(it.step, it.fraction, it.detail) }
    PackageCompiler.compilePatches(unity, depot, this, out, assets)
        .collect { report(it.step, it.fraction, it.detail) }
    // The BepInEx shims, on the same terms and for the same
    // reason: they are ours, they change with the app, and they
    // have to be compiled against the user's own depot.
    PackageCompiler.compileShims(unity, depot, this, out, assets)
        .collect { report(it.step, it.fraction, it.detail) }
    val mods = Mods.dir(this)
    Mods.ensure(mods)
    if (!Il2cppConverter.isPresent(out) || Il2cppConverter.isStale(out, mods, assets)) {
        Il2cppConverter.convert(unity, depot, this, out, mods, assets)
            .collect { report(it.step, it.fraction, it.detail) }
    }
    NativeBuild.build(unity, tools, out, assets, install = engineDir)
        .collect { report(it.step, it.fraction, it.detail) }
    // Both of these are skipped when the image already matches
    // what they would produce, which is every build where the
    // conversion had nothing to do. Together they are a full
    // re-copy of the depot's serialized data and a 55 MB zip.
    if (PlayerImage.isCurrent(out, pkgDir, depot)) {
        LauncherLog.log("player image is current; not rebuilding or repacking")
    } else {
        PlayerImage.build(unity, depot, this, out, assets, PlayerImage.contentRootFor(this))
            .collect { report(it.step, it.fraction, it.detail) }
        report("packing the player image")
        PlayerImage.install(out, pkgDir, filesDir, depot)
        PlayerImage.markCurrent(out, depot)
    }
    // Always: the link is in internal storage, so it can go missing
    // without anything about the image having changed. The game's
    // process is left the same answer, so it can remake the link
    // itself if it comes back and finds it gone.
    DepotLocation.relink(this, depot)
    PlayerImage.retargetContent(depot, this, out, assets)
        .collect { report(it.step, it.fraction, it.detail) }

    // Last, and only on the way out of a run that got here: this
    // is what makes the build count as finished.
    Mods.markInstalled(out)
    BuildInstallation.complete(pkgDir, buildSignature)

    // What the build leaves behind and nothing reads again; see
    // BuildReset.clearIntermediates. After the build counts as
    // finished, so that failing here costs space and nothing else.
    report("cleaning up")
    runCatching { BuildReset.clearIntermediates(out) }
        .onSuccess { LauncherLog.log("cleanup: freed ${it / 1024 / 1024} MB of build intermediates") }
        .onFailure { LauncherLog.log("cleanup: could not delete the build intermediates", it) }
}
