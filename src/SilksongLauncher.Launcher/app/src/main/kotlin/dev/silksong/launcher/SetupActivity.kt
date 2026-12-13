// SetupActivity — the first screen, and the app's entry point.
//
// The APK ships neither the game nor the engine. Unity's redistributables are
// fetched from Unity, and the game itself is built on the device out of the
// user's own Steam depot. On a fresh install almost nothing the player needs
// is present yet.
//
// There is exactly one question worth asking: where is your copy of the game?
// Either it is already on this device, or it is in a Steam library that has to
// be signed into. Everything after that answer is machinery -- fetching a
// compiler, a .NET runtime, Unity's toolchain, converting, compiling, packing
// -- and none of it is a decision anybody can usefully make.
//
// An earlier version of this screen listed seven requirements with three
// buttons and left the user to work out which to press in what order. It was
// showing them the shape of the pipeline instead of the shape of the task.
//
// So there are three screens, in order:
//
//   1. Where is your copy of the game?
//   2. What is about to happen, and roughly how long it will take. Answering
//      the first question does not start half an hour of work on its own --
//      signing in is not consent to begin, and a screen that starts working
//      the moment a login returns gives nobody the chance to plug in first.
//   3. Progress, as three numbered steps rather than eleven internal stages.
//      The stages are real but they are not the user's model of the job; the
//      steps are "get the game", "get the tools", "build it".
//
// Nothing here is a layout resource: this screen is a few rows of text and two
// buttons, and building it in code keeps the first screen the app opens
// independent of resource merging.

package dev.silksong.launcher

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class SetupActivity : Activity() {

    companion object {
        /**
         * "Rebuild now", decided on the screen that sent us here.
         *
         * Without it this screen is opened to build a game that is, by every
         * measure it has, already built -- and forwards straight back to the
         * launcher. From the Mods screen that is indistinguishable from the
         * button doing nothing at all, which is exactly what it was reported
         * as. The mods folder is not part of [buildSignature] on purpose: it is
         * not what the build was made by, it is what the build was made FROM,
         * and it is checked separately by [modsPending].
         */
        const val EXTRA_REBUILD = "dev.silksong.launcher.extra.REBUILD"

        /**
         * "Reset the build", decided on the screen that sent us here.
         *
         * The same trap as [EXTRA_REBUILD] and a worse version of it. A build
         * whose player classes cannot be loaded is broken in a way none of
         * this screen's checks can see -- [UnityDex.isBuilt] asks whether a
         * file is present, not whether it works -- so arriving without this
         * means arriving at a screen that declares the game built and
         * forwards straight back to the launcher. The button then reads
         * "Reset the build" and demonstrably resets nothing, which is exactly
         * how it was reported.
         */
        const val EXTRA_RESET = "dev.silksong.launcher.extra.RESET"

        /**
         * "Change game files", from the launcher's rebuild prompt.
         *
         * That prompt is what an app update leads to, and its other button
         * starts the port at once -- which hides this screen's own "Change
         * game files" for the whole half hour. An update is exactly when new
         * game files are likeliest (a game patch or DLC dropped alongside),
         * so the choice is offered before the port rather than after it.
         */
        const val EXTRA_CHOOSE_SOURCE = "dev.silksong.launcher.extra.CHOOSE_SOURCE"

        // Where setup hands off to. The launcher is the app's home screen --
        // Steam login, cloud saves, and the button that starts the game; this
        // screen exists only to get the device to the point where that screen
        // has something to launch.
        private const val LAUNCHER_ACTIVITY_CLASS = "dev.silksong.launcher.LauncherActivity"

        // Mirrors the layout Android installs, so the engine's own library
        // lookup can be pointed at it. GameActivity documents why.
        private const val ABI = "arm64"

        private const val REQ_LOGIN = 1
        private const val REQ_PICK_DEPOT = 2
        private const val REQ_STORAGE = 3
        private const val REQ_PICK_INSTALLER = 4
        private const val REQ_GOG_LOGIN = 5
    }

    private lateinit var header: TextView
    private lateinit var stepLabel: TextView
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var progress: ProgressBar
    private lateinit var primary: Button
    private lateinit var textureOptions: LinearLayout
    private lateinit var textureMode: Spinner
    private lateinit var textureHint: TextView
    private lateinit var secondary: Button
    private lateinit var resetBuild: Button
    private lateinit var changeFolder: Button
    private lateinit var tertiary: Button

    /** The secondary button is "Sign in to GOG" (the first screen), set by [refresh]. */
    private var secondaryIsGog = false
    private var busy = false
    // Opened from the app icon, and not yet forwarded on. Cleared at the first
    // onResume, so only that forward can carry the launcher's auto-launch.
    private var openedFromIcon = false
    // Set by an action to explain what just happened; cleared when the next
    // one starts. Null means the state summary is shown instead.
    private var message: String? = null

    // The user has answered the question -- signed in, or the files are here
    // -- but has not yet said to begin. This is the state the explanation
    // screen is shown in, and it exists so that answering does not silently
    // start half an hour of downloading and compiling.
    private var readyToPort = false
    private var pendingCreds: TokenStore.Credentials? = null

    // The same for GOG: signed in, the library checked, and the download not
    // yet agreed to. Once the installer is downloaded it is remembered as the
    // chosen installer (GogInstaller.choose), so this need not outlive the
    // activity; an interrupted download is found by its .part file instead.
    private var readyToPortGog = false

    // Which numbered step is running, out of how many. Two when the game is
    // already in the app, three when it has to be downloaded or copied first.
    private var stepNumber = 0
    private var stepCount = 3
    private var stepTitle = ""

    // <files>/pkg mirrors an installed package: lib/<abi> beside assets/.
    private val pkgDir: File get() = File(filesDir, "pkg")
    private val engineDir: File get() = File(pkgDir, "lib/$ABI")
    // Where a download leaves things for us to install.
    private val stagingDir: File? get() = getExternalFilesDir(null)?.let { File(it, "staging") }

    // The depot lands on external storage: it is ~8 GB of data, not code, and
    // nothing has to execute out of it.
    //
    // Every volume is considered, not just the primary one, and so is a folder
    // the user picked. DepotLocation owns that order and the reasons for it;
    // this screen asks rather than knowing.
    private val depotDirs: List<File> get() = DepotLocation.candidates(this)
    private val depotDir: File? get() = DepotLocation.resolve(this)
    private val depotStagingDir: File? get() = getExternalFilesDir(null)?.let { File(it, "depot-staging") }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        openedFromIcon = savedInstanceState == null && intent?.action == Intent.ACTION_MAIN
        setContentView(buildUi())
        // Forks a process, so it cannot be answered from refresh(). Warmed
        // once here; every later ask reads the cached result.
        scope.launch {
            withContext(Dispatchers.IO) { Toolchain.canExecute(Toolchain.rootFor(this@SetupActivity)) }
            if (!busy) refresh()
        }
        // The rebuild was already agreed to on the screen that sent us here,
        // so it starts rather than being put behind another button. Only on a
        // first creation: a rotation is not a second press.
        if (savedInstanceState == null && intent?.getBooleanExtra(EXTRA_REBUILD, false) == true) {
            intent.removeExtra(EXTRA_REBUILD)
            LauncherLog.log("setup: rebuilding on request")
            startPort()
        }
        // Same contract as the rebuild above: agreed to on the previous
        // screen, so it starts rather than asking a second time. It sets busy
        // synchronously, which is what stops onResume forwarding past it.
        if (savedInstanceState == null && intent?.getBooleanExtra(EXTRA_RESET, false) == true) {
            intent.removeExtra(EXTRA_RESET)
            LauncherLog.log("setup: resetting the build on request")
            clearBuild()
        }
        if (savedInstanceState == null && intent?.getBooleanExtra(EXTRA_CHOOSE_SOURCE, false) == true) {
            intent.removeExtra(EXTRA_CHOOSE_SOURCE)
            LauncherLog.log("setup: choosing new game files on request")
            chooseSource()
        }
    }

    override fun onResume() {
        super.onResume()
        val autoLaunch = openedFromIcon
        openedFromIcon = false
        if (busy) return
        // Anything already downloaded is moved into place without being asked
        // for: the user has no way of knowing that a file in one directory has
        // to be copied to another before it counts.
        if (stagingDir?.listFiles()?.isNotEmpty() == true) {
            installStaged()
            return
        }
        refresh()
        // A finished build made from a mods folder that has since changed is
        // not somewhere to send anybody: forwarding would put the launcher
        // back up with the new mod still not in the game, and the Rebuild
        // button that led here would have visibly done nothing.
        if (isBuilt() && !modsPending()) startLauncher(autoLaunch)
    }

    // ── what state are we in ───────────────────────────────────────────────

    private val buildSignature: String get() = BuildInstallation.signature(assets, UnityFetcher.buildKey(this))

    /**
     * The game is built and ready to play.
     *
     * The depot counts, and not only because the build reads it: the content
     * is not part of the build, it is read out of the depot every time the game
     * runs, so a game whose files have gone since it was built is not ready to
     * play, however finished the build is. Answering yes would send the user to
     * a Play button that starts a world with nothing in it.
     */
    private fun isBuilt(): Boolean = try {
        BuildInstallation.isReady(pkgDir, buildSignature) &&
            UnityDex.isBuilt(this, UnityFetcher.rootFor(this)) &&
            haveGameFiles()
    } catch (e: java.io.IOException) {
        LauncherLog.log("Could not check the installed build", e)
        false
    }

    /** The game's own files are on this device, however they got here. */
    private fun haveGameFiles(): Boolean = depotDir?.let(DepotLocation::usable) == true

    private fun downloadInterrupted(): Boolean =
        DepotLocation.downloadTarget(this)?.let(DepotFetcher::isInterrupted) == true

    /**
     * A finished build, made from a different mods folder than the one on disk
     * now.
     *
     * Deliberately not part of [isBuilt]. What that answers is "is there a
     * game to play", and there is: a mod that has not been compiled in yet
     * costs the mod, not the build. What this answers is "is it the game the
     * mods folder describes", which is the only question a rebuild request is
     * asking -- and the two have to be separate, or every mods folder edit
     * would put the app back to a screen offering to port Silksong.
     *
     * The folder's contents only, never the switches: a toggle is applied at
     * startup by the gate the weaver wove around each patch, so it is already
     * true of the build that exists. [LauncherActivity] asks this same
     * question before launching and has to get the same answer, or the two
     * screens send each other in a circle.
     */
    private fun modsPending(): Boolean = try {
        val out = Il2cppConverter.rootFor(this)
        Mods.isStale(Mods.dir(this), out, assets)
    } catch (t: Throwable) {
        // A folder that cannot be read is not a reason to withhold a build
        // that works.
        LauncherLog.log("Could not check the mods folder: $t")
        false
    }

    /**
     * The wrong platform's copy, and where it is, or null when there is none.
     *
     * Only asked once there is no usable depot, so a stray Windows folder
     * beside a working Linux one is nobody's problem: [DepotLocation.resolve]
     * has already passed over it, and a screen that complained about it would
     * be complaining about a build that is going to work.
     *
     * Across every candidate rather than the resolved one, because a macOS
     * copy is never resolved at all -- its data directory sits a level below
     * where [PlayerImage.depotData] looks -- and "where is your copy of
     * Silksong" is the wrong thing to say to someone whose copy is right
     * there. See [PlayerImage.foreignBuild].
     */
    private fun wrongBuild(): Pair<File, PlayerImage.ForeignBuild>? {
        if (haveGameFiles()) return null
        return depotDirs.firstNotNullOfOrNull { dir ->
            PlayerImage.foreignBuild(dir)?.let { dir to it }
        }
    }

    /**
     * Says so in the log, once per folder.
     *
     * The screen is where this gets read, and the log is where it gets
     * reported: the whole reason this check exists is a bug report that could
     * not say which copy of the game it was about. [refresh] runs on every
     * resume and every state change, so the folder is remembered to keep one
     * mistake from filling the file.
     */
    private var notedWrongBuild: String? = null

    private fun noteWrongBuild(where: File, build: PlayerImage.ForeignBuild) {
        val key = "${where.absolutePath}:${build.depot}"
        if (notedWrongBuild == key) return
        notedWrongBuild = key
        LauncherLog.log(
            "depot: ${build.label} build (depot ${build.depot}) in ${where.absolutePath}; " +
                "this port needs the Linux depot ${DepotFetcher.DEPOT_ID}",
        )
    }

    /** Signed in to Steam, so the depot can be downloaded. */
    private fun signedIn(): Boolean = TokenStore(this).read() != null

    // ── UI ─────────────────────────────────────────────────────────────────

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0D0A0B"))
            setPadding(dp(28), dp(28), dp(28), dp(28))
            gravity = Gravity.CENTER_VERTICAL
        }

        header = text("Silksong Android", 30f, Color.WHITE, bold = true)
        root.addView(header)
        // "Step 2 of 3" -- present only while something is running.
        stepLabel = text("", 12f, Color.parseColor("#7D3341"), bold = true).apply {
            setPadding(0, dp(16), 0, 0)
            visibility = View.GONE
        }
        root.addView(stepLabel)
        status = text("", 16f, Color.WHITE).apply {
            setPadding(0, dp(18), 0, dp(6))
        }
        root.addView(status)
        detail = text("", 13f, Color.parseColor("#B5A9AC")).apply {
            setPadding(0, 0, 0, dp(18))
            setLineSpacing(dp(4).toFloat(), 1f)
        }
        root.addView(detail)

        textureOptions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        textureOptions.addView(text("Texture conversion", 15f, Color.WHITE, bold = true))
        textureHint = text("", 13f, Color.parseColor("#B5A9AC"))
        textureMode = Spinner(this, Spinner.MODE_DROPDOWN).apply {
            contentDescription = "Texture conversion"
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            setPopupBackgroundResource(R.color.surface_control)
            adapter = ArrayAdapter(context, R.layout.settings_spinner_item, TextureMode.entries.map { it.label })
                .apply { setDropDownViewResource(R.layout.settings_spinner_dropdown_item) }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                    if (!parent.isEnabled || textureOptions.visibility != View.VISIBLE) return
                    val mode = TextureMode.entries[position]
                    SettingsStore(this@SetupActivity).textureMode = mode
                    textureHint.text = mode.description
                }
                override fun onNothingSelected(parent: AdapterView<*>) {}
            }
        }
        textureOptions.addView(textureMode)
        textureOptions.addView(textureHint)
        root.addView(textureOptions)

        // Hidden until something is actually running: a bar sitting at zero
        // reads as broken.
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            visibility = View.INVISIBLE
        }
        root.addView(progress, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(22)
        })

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        // Same palette as the launcher: the action that moves things forward
        // is the red one, and there is never more than one of those on screen.
        primary = Button(this).apply {
            setOnClickListener { onPrimary() }
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#7D3341"))
            setTextColor(Color.WHITE)
            setPadding(paddingLeft, dp(16), paddingRight, dp(16))
        }
        secondary = Button(this).apply {
            setOnClickListener { onSecondary() }
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#B4AEB2"))
            setTextColor(Color.parseColor("#0D0A0B"))
            setPadding(paddingLeft, dp(16), paddingRight, dp(16))
        }
        // Only on the first screen: "Supply manually", beside the two sign-ins.
        tertiary = Button(this).apply {
            text = "Supply manually"
            setOnClickListener { chooseManually() }
            backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#B4AEB2"))
            setTextColor(Color.parseColor("#0D0A0B"))
            setPadding(paddingLeft, dp(16), paddingRight, dp(16))
            visibility = View.GONE
        }
        buttons.addView(primary, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(10)
        })
        buttons.addView(secondary, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        buttons.addView(tertiary, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(10)
        })
        root.addView(buttons)

        // Below the actions, small and quiet, but on THIS screen rather than
        // only in the launcher: setup is where the failures that need
        // reporting happen, and a user who never gets past it would otherwise
        // never reach a log screen at all. The reset is here for the same
        // reason -- a build that went wrong is looked at from this screen, and
        // sending someone into the settings menu to get out of it is a detour
        // through a screen about something else.
        val quiet = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        resetBuild = quietButton("Reset build") { confirmClearBuild() }
        changeFolder = quietButton("Change game files") { chooseSource() }
        quiet.addView(changeFolder)
        quiet.addView(resetBuild)
        quiet.addView(quietButton("View logs") {
            try {
                startActivity(Intent(this@SetupActivity, LogActivity::class.java))
            } catch (t: Throwable) {
                say("Could not open the logs: ${t.message}")
            }
        })
        root.addView(quiet, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // Scrolls rather than clips: on a landscape screen the porting text
        // alone is enough to push the row above off the bottom, and with it
        // the logs and the reset. Filling the viewport keeps a short screen
        // centred as before.
        return ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(Color.parseColor("#0D0A0B"))
            addView(root, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    /** The small text-only actions under the buttons that matter. */
    private fun quietButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
        backgroundTintList = android.content.res.ColorStateList.valueOf(Color.TRANSPARENT)
        setTextColor(Color.parseColor("#7A6E71"))
        textSize = 13f
        setPadding(0, dp(10), 0, 0)
    }

    /**
     * The two quiet actions, which are recovery tools rather than a menu.
     *
     * Both are gone once the game is built. This screen is not where a built
     * game is administered -- the launcher is, and its settings screen already
     * carries the reset; onResume forwards there the moment a build is found,
     * so the built state here lasts only for the moment after a port finishes.
     * Offering "reset the build" beside "Play" at exactly that moment invites
     * undoing the half hour that just ran.
     *
     * Changing the folder is not needed there either, and that is by
     * construction rather than by luck: the depot is part of isBuilt, so files
     * that are moved or deleted put this screen straight back into the state
     * where the picker is the main button.
     */
    private fun updateReset(built: Boolean = isBuilt()) {
        val offer = !busy && !built
        val copying = DepotCopy.pending(this) != null || GogInstaller.pending(this) != null
        // Also during an unfinished copy or unpack, whatever has been built:
        // when the folder or installer it was coming from has gone, deleting
        // the game's files and starting again is the way out.
        resetBuild.visibility =
            if (offer && (copying || BuildReset.hasBuild(this))) View.VISIBLE else View.GONE
        // Not while the big "choose folder" button is up: the same action
        // twice on one screen is a question about which one is different. Nor
        // in the middle of a copy, which finishes from the folder it started in.
        changeFolder.visibility =
            if (offer && !copying && secondary.visibility != View.VISIBLE) View.VISIBLE else View.GONE
    }

    /**
     * Puts the screen into the state the device is actually in.
     *
     * Four of them, and they are a sequence rather than a menu: no copy of the
     * game, a copy (or a sign-in) but nothing started, built, or busy doing
     * one of those.
     */
    private fun refresh() {
        if (busy) return
        progress.visibility = View.INVISIBLE
        stepLabel.visibility = View.GONE
        val built = isBuilt()
        val haveGame = haveGameFiles()
        val foreign = wrongBuild()
        val copyPending = DepotCopy.pending(this) != null
        val unpackPending = GogInstaller.pending(this) != null
        val installerChosen = GogInstaller.chosen(this) != null
        val gogPartial = GogFetcher.partial(this) != null
        secondaryIsGog = false
        tertiary.visibility = View.GONE

        when {
            // Ahead of the plain built case, and the only state where this
            // screen has something to say about a game that is finished: the
            // build is real and playable, it simply is not the one the mods
            // folder now describes.
            built && modsPending() -> {
                status.text = message ?: "Mods waiting to be built in"
                detail.text =
                    "The mods folder has changed since the game was last built. Mods are " +
                    "compiled into the game rather than loaded by it, so the change is not " +
                    "in there yet.\n\n" +
                    "Rebuilding takes several minutes rather than the half hour the first " +
                    "build took: only what actually changed is done again."
                primary.text = "Rebuild"
                primary.visibility = View.VISIBLE
                secondary.text = "Play anyway"
                secondary.visibility = View.VISIBLE
            }
            built -> {
                status.text = message ?: "Ready to play."
                detail.text = ""
                primary.text = "Play"
                primary.visibility = View.VISIBLE
                secondary.visibility = View.GONE
            }
            // Before anything about where the game is: part of it is in the app
            // and the rest is still only in the folder it was copied from, and only
            // finishing the copy puts it together.
            copyPending -> {
                status.text = message ?: "Copying the game into the app did not finish"
                detail.text = "Some of the game's files have been copied into the app and the rest have " +
                    "not yet. Continuing picks up where it stopped.\n\n" +
                    "Leave that folder where it is until this has finished."
                primary.text = "Continue"
                primary.visibility = View.VISIBLE
                secondary.visibility = View.GONE
            }
            // The same, for an installer. Choosing it again is offered because
            // the installer is a single file in Downloads, and moving or
            // re-downloading it is the likeliest reason the unpack cannot go on.
            unpackPending -> {
                status.text = message ?: "Unpacking the GOG installer did not finish"
                detail.text = "Some of the game's files have been unpacked into the app and the rest " +
                    "have not yet. Continuing picks up where it stopped.\n\n" +
                    "Leave the installer where it is until this has finished. If it has moved, " +
                    "choose it again."
                primary.text = "Continue"
                primary.visibility = View.VISIBLE
                secondary.text = "Choose installer"
                secondary.visibility = View.VISIBLE
            }
            // Signed in to GOG and the library checked: this is what the next
            // port does, whatever copy of the game is already here.
            readyToPortGog -> {
                status.text = message ?: "Ready to port Silksong"
                detail.text = portingDetail(
                    "First the game's Linux installer is downloaded from your GOG library " +
                        "(about 2.5 GB) and unpacked into the app. That needs about 11 GB of free " +
                        "space while it runs, and 8.5 GB once it is done.\n\n",
                )
                primary.text = "Start porting"
                primary.visibility = View.VISIBLE
                secondary.visibility = View.GONE
            }
            // Ahead of any copy of the game already found: picking an installer
            // is choosing it over that one.
            installerChosen -> {
                status.text = message ?: "Ready to port Silksong"
                detail.text = portingDetail(
                    "First the game's files are unpacked from the GOG installer you chose into the " +
                        "app, which needs about 8.5 GB of free space. The installer is not changed, " +
                        "and once porting is done the app no longer needs it.\n\n",
                )
                primary.text = "Start porting"
                primary.visibility = View.VISIBLE
                // The way back: without it, an installer that has since been
                // deleted would leave this the only screen, and Steam out of reach.
                secondary.text = "Forget installer"
                secondary.visibility = View.VISIBLE
            }
            // Ahead of "ready to port", and ahead of a Steam download that
            // would otherwise unpack the Linux depot on top of this one and
            // leave a folder that is half of each.
            foreign != null -> {
                val (where, build) = foreign
                noteWrongBuild(where, build)
                status.text = "That is the ${build.label} version of Silksong"
                detail.text = "Found in\n${where.absolutePath}\n\n" +
                    "This port is built from the Linux version, depot " +
                    "${DepotFetcher.DEPOT_ID}. Install Silksong for Linux in Steam, or " +
                    "download that depot with DepotDownloader, then point this at it. " +
                    "GOG's Linux installer (.sh) works too."
                primary.visibility = View.GONE
                secondary.text = "More options"
                secondary.visibility = View.VISIBLE
            }
            !readyToPort && !haveGame && downloadInterrupted() -> {
                status.text = message ?: "The download did not finish"
                detail.text = "The download from Steam stopped part of the way through, so " +
                    "some of the game's files are still missing.\n\n" +
                    "Downloading again picks up where it stopped rather than starting over."
                primary.text = if (signedIn()) "Download from Steam" else "Sign in to Steam"
                primary.visibility = View.VISIBLE
                secondary.text = "More options"
                secondary.visibility = View.VISIBLE
            }
            !readyToPort && !haveGame && gogPartial -> {
                status.text = message ?: "The download from GOG did not finish"
                detail.text = "The game's installer was being downloaded from GOG and stopped part " +
                    "of the way through.\n\n" +
                    "Downloading again picks up where it stopped rather than starting over."
                primary.text = if (GogAuth.isSignedIn(this)) "Download from GOG" else "Sign in to GOG"
                primary.visibility = View.VISIBLE
                secondary.text = "More options"
                secondary.visibility = View.VISIBLE
            }
            readyToPort || haveGame -> {
                status.text = message ?: "Ready to port Silksong"
                // A Steam download lands in the app; a folder the user chose is
                // copied there first.
                val copying = !readyToPort && depotDir?.let { DepotCopy.isNeeded(this, it) } == true
                detail.text = portingDetail(
                    if (copying) {
                        "First the game's files are copied from the folder you chose into the " +
                            "app, which needs about 8 GB of free space. The folder you chose is not " +
                            "changed, and once porting is done the app no longer needs it.\n\n"
                    } else "",
                )
                primary.text = "Start porting"
                primary.visibility = View.VISIBLE
                // Beside the big button rather than in the small row under
                // it: the porting text is long enough to push that row off a
                // landscape screen, and this is the screen an app update
                // lands on -- exactly when new game files (a patch, a DLC)
                // are likeliest to need choosing.
                secondary.text = "Change game files"
                secondary.visibility = View.VISIBLE
            }
            else -> {
                status.text = message ?: "Where is your copy of Silksong?"
                detail.text = "Sign in to Steam or GOG to download it, or supply it yourself: the " +
                    "folder you copied the game's Linux files into, or the Linux installer (.sh) " +
                    "you downloaded from GOG.\n\n" +
                    "Copying the files to\n${depotDir?.absolutePath ?: "external storage"}\nworks too."
                primary.text = if (signedIn()) "Download from Steam" else "Sign in to Steam"
                primary.visibility = View.VISIBLE
                // The three ways in, side by side, rather than one of them
                // and a list.
                secondaryIsGog = true
                secondary.text = if (GogAuth.isSignedIn(this)) "Download from GOG" else "Sign in to GOG"
                secondary.visibility = View.VISIBLE
                tertiary.visibility = View.VISIBLE
            }
        }
        val choosing = !built && (readyToPortGog || installerChosen || readyToPort || haveGame ||
            copyPending || unpackPending || gogPartial || downloadInterrupted())
        textureOptions.visibility = if (choosing) View.VISIBLE else View.GONE
        if (choosing) {
            val recorded = if (readyToPortGog || installerChosen || !haveGame) null else
                runCatching { depotDir?.let(PlayerImage::depotData)?.let(TextureMode::recorded) }.getOrNull()
            val mode = recorded ?: SettingsStore(this).textureMode
            textureMode.isEnabled = recorded == null
            textureMode.setSelection(mode.ordinal, false)
            textureHint.text = if (recorded == null) mode.description else
                "Already converted. Supply fresh game files to change the texture format."
        }
        primary.isEnabled = true
        secondary.isEnabled = true
        updateReset(built)
    }

    /** What "Start porting" leads to, with [first] said before the rest. */
    private fun portingDetail(first: String): String =
        "Silksong will now be ported to Android, here on this device.\n\n" + first +
            "Some supporting tools are downloaded as part of this, so an internet " +
            "connection is needed while it runs.\n\n" +
            "Allow 20-30 minutes on a Snapdragon 8 Gen 2, plus extra time for ASTC " +
            "conversion. Keep the app open while it works."

    /**
     * Names the step that is now running, and how many there are.
     *
     * Three when the game has to be downloaded or copied into the app, two when
     * it is already there. The stages underneath are finer than this and are
     * shown in the detail line, but the numbered step is what tells someone how
     * far through the job they are.
     */
    private fun setStep(number: Int, title: String) {
        stepNumber = number
        stepTitle = title
    }

    /**
     * One place that owns "something long is running".
     *
     * The buttons go away, the bar appears, and the screen says which step it
     * is on, what that step is doing right now, and how far along it is.
     */
    private fun setBusy(running: Boolean, sub: String = "", fraction: Float = -1f, note: String = "") {
        busy = running
        if (running) message = null
        primary.visibility = if (running) View.GONE else View.VISIBLE
        secondary.visibility = if (running) View.GONE else View.VISIBLE
        if (running) tertiary.visibility = View.GONE
        if (running) textureOptions.visibility = View.GONE
        updateReset()
        progress.visibility = if (running) View.VISIBLE else View.INVISIBLE
        stepLabel.visibility = if (running && stepNumber > 0) View.VISIBLE else View.GONE
        // The heading says what the app is doing, not what it is called: this
        // screen is on for half an hour and "Silksong" alone reads as an idle
        // title screen rather than work in progress.
        header.text = if (running) "Porting Silksong" else "Silksong Android"
        if (!running) return
        stepLabel.text = "STEP $stepNumber OF $stepCount"
        status.text = stepTitle.ifEmpty { sub }
        // The sub-stage belongs with the percentage rather than in the
        // headline: it changes several times within one step, and a heading
        // that rewrites itself every few seconds reads as churn.
        val parts = mutableListOf<String>()
        if (fraction >= 0f) {
            progress.isIndeterminate = false
            progress.progress = (fraction * 1000).toInt()
            // A long step sits on "0%" for minutes, which reads as stuck. A
            // decimal place moves early enough to show it is not.
            val pct = fraction * 100
            parts += if (pct < 10f) String.format("%.1f%%", pct) else "${pct.toInt()}%"
        } else {
            progress.isIndeterminate = true
        }
        if (stepTitle.isNotEmpty() && sub.isNotEmpty() && sub != stepTitle) parts += sub
        if (note.isNotEmpty()) parts += note
        detail.text = parts.joinToString("   ")
    }

    /** Shows a message that survives the next refresh. */
    private fun say(text: String) {
        message = text
        status.text = text
    }

    private fun text(s: String, sp: Float, colour: Int, bold: Boolean = false) =
        TextView(this).apply {
            text = s
            setTextColor(colour)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ── Actions ────────────────────────────────────────────────────────────

    private fun onPrimary() {
        when {
            // Before the built case, not after it: this is the one state where
            // "there is a build" is true and starting the game with it is
            // still the wrong thing for this screen to do.
            isBuilt() && modsPending() -> startPort()
            isBuilt() -> startLauncher()
            readyToPortGog -> startPort()
            DepotCopy.pending(this) != null -> startPort()
            GogInstaller.source(this) != null -> startPort()
            // "Download from GOG", continuing the download that did not finish.
            !readyToPort && !haveGameFiles() && !downloadInterrupted() && GogFetcher.partial(this) != null ->
                onGogClicked()
            readyToPort || haveGameFiles() -> startPort()
            else -> onSteamClicked()
        }
    }

    /**
     * "I have the files."
     *
     * The game is eight gigabytes, so the answer cannot be to copy it a second
     * time into somewhere this app can see. It is copied into the app when the
     * port starts -- once, and from a real path, not a Storage Access
     * Framework URI. DepotLocation and DepotCopy carry the
     * whole argument.
     *
     * So: the system folder picker, resolved to a path, checked before it is
     * kept. Storage permission is asked for first, because without it the
     * picked folder is a name this app cannot open -- the picker grants access
     * to a URI, and what happens here is file access to a path.
     *
     * The app's own external directory is still searched first and still
     * works. Nobody who already copied the game there has to do anything.
     */
    private fun onSecondary() {
        // "Sign in to GOG" / "Download from GOG", on the first screen.
        if (secondaryIsGog) {
            onGogClicked()
            return
        }
        // "Play anyway", which is the only thing this button is when a build
        // exists: the folder picker is never offered beside one, because the
        // depot is part of isBuilt.
        if (isBuilt()) {
            startLauncher()
            return
        }
        // "Choose installer", to find the one an unfinished unpack came from.
        if (GogInstaller.pending(this) != null) {
            pickInstaller()
            return
        }
        // "Forget installer": back to wherever the screen was before it.
        GogInstaller.chosen(this)?.let { chosen ->
            GogInstaller.forgetChoice(this)
            // One this app downloaded is the app's, and 2.5 GB nobody will use.
            if (GogFetcher.isOurs(this, chosen)) GogFetcher.clear(this)
            LauncherLog.log("gog: installer choice forgotten")
            message = null
            refresh()
            return
        }
        refresh()
        // "Change game files" on the ready screen as well as "More options"
        // on the others: both are the same list of sources.
        if (!haveGameFiles()) {
            for (dir in depotDirs) LauncherLog.log("depot $dir: ${PlayerImage.depotProblem(dir)}")
        }
        chooseSource()
    }

    /**
     * Everywhere the game can come from.
     *
     * Steam is here as well as on the big button, because the big button is
     * "Start porting" on every screen that offers to change the game's files.
     * Two pickers among the rest, because the system's folder picker cannot
     * select a file and its file picker cannot select a folder.
     */
    private fun chooseSource() {
        val gogSignedIn = GogAuth.isSignedIn(this)
        val options = listOfNotNull(
            (if (signedIn()) "Download from Steam" else "Sign in to Steam and download") to ::onSteamClicked,
            (if (gogSignedIn) "Download from GOG" else "Sign in to GOG and download") to ::onGogClicked,
            "The Linux installer from GOG (.sh file)" to ::pickInstaller,
            "A folder with the game's Linux files" to ::chooseFolder,
            if (gogSignedIn) "Sign out of GOG" to ::signOutOfGog else null,
        )
        android.app.AlertDialog.Builder(this)
            .setTitle("Where should the game come from?")
            .setItems(options.map { it.first }.toTypedArray()) { _, which -> options[which].second() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** "Supply manually": the two ways of handing over files already on the device. */
    private fun chooseManually() {
        val options = listOf(
            "A folder with the game's Linux files" to ::chooseFolder,
            "The Linux installer from GOG (.sh file)" to ::pickInstaller,
        )
        android.app.AlertDialog.Builder(this)
            .setTitle("Where are the game files?")
            .setItems(options.map { it.first }.toTypedArray()) { _, which -> options[which].second() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun signOutOfGog() {
        GogAuth.signOut(this)
        readyToPortGog = false
        say("Signed out of GOG.")
        refresh()
    }

    // ── GOG ────────────────────────────────────────────────────────────────

    /**
     * Sign in first if need be, then make sure the account owns the game.
     *
     * Asked now rather than at the start of the download, so that an account
     * without the game is told so while its owner is looking, not as the
     * first failure of a port they walked away from.
     */
    private fun onGogClicked() {
        if (!GogAuth.isSignedIn(this)) {
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(this, GogLoginActivity::class.java), REQ_GOG_LOGIN)
            } catch (t: Throwable) {
                LauncherLog.log("gog: could not open the login page", t)
                say("Could not open GOG's login page: ${t.message}")
            }
            return
        }
        withGog("Checking your GOG library…") { checkGogLibrary() }
    }

    private fun onGogLogin(resultCode: Int, data: Intent?) {
        val code = data?.getStringExtra(GogLoginActivity.EXTRA_CODE)
        if (resultCode != RESULT_OK || code.isNullOrEmpty()) {
            say("GOG sign-in cancelled.")
            return
        }
        withGog("Signing in to GOG…") {
            GogAuth.authenticateWithCode(this@SetupActivity, code)
            // One account at a time: GOG's sign-in is also the cloud-save
            // account now, so Steam's goes (CloudAccount).
            CloudAccount.signedInToGog(this@SetupActivity)
            checkGogLibrary()
        }
    }

    private suspend fun checkGogLibrary() {
        if (!GogApi.owns(this, GogInstaller.PRODUCT_ID)) {
            LauncherLog.log("gog: the account does not own Silksong")
            say("This GOG account does not own Hollow Knight: Silksong.")
            return
        }
        LauncherLog.log("gog: the account owns Silksong")
        // GOG is the answer now, over an installer or folder chosen before.
        GogInstaller.chosen(this)?.let { if (!GogFetcher.isOurs(this, it)) GogInstaller.forgetChoice(this) }
        readyToPort = false
        pendingCreds = null
        readyToPortGog = true
        message = null
        refresh()
    }

    /**
     * Runs [block] with the screen held busy -- the same reason as the
     * installer check: onResume follows the login result and would otherwise
     * hand the buttons back mid-request.
     */
    private fun withGog(what: String, block: suspend () -> Unit) {
        busy = true
        primary.isEnabled = false
        secondary.isEnabled = false
        updateReset(built = false)
        status.text = what
        detail.text = ""
        scope.launch {
            val failure = try {
                block()
                null
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                t
            } finally {
                busy = false
            }
            if (failure != null) {
                LauncherLog.log("gog: ${what.trimEnd('…')} failed", failure)
                refresh()
                say(
                    if (failure is GogAuth.SignInNeeded) "${failure.message}."
                    else "Could not reach GOG: ${failure.message ?: failure.javaClass.simpleName}",
                )
            } else {
                // Shows the message the block left, if it left one.
                refresh()
            }
        }
    }

    /** No storage permission needed: the picker grants this one file. */
    private fun pickInstaller() {
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(GogInstaller.pickIntent(), REQ_PICK_INSTALLER)
        } catch (t: Throwable) {
            LauncherLog.log("no file picker on this device", t)
            say("This device has no file picker.")
        }
    }

    /**
     * Checked before it is kept, so that the wrong file is turned away while
     * the person who picked it is still looking -- not half an hour into a
     * port. Reading the installer's index is quick, but it is I/O through a
     * content provider, so not on the main thread.
     */
    private fun onInstallerPicked(uri: Uri?) {
        if (uri == null) {
            refresh()
            return
        }
        // Without it the grant ends with this activity, and an unpack resumed
        // after the app was closed could not open the installer again.
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.onFailure { LauncherLog.log("gog: could not keep access to $uri: $it") }
        LauncherLog.log("picked installer $uri")
        // Busy, not merely disabled buttons: onResume follows this callback and
        // refreshes the screen, which would hand the buttons back mid-check --
        // and a port started from them would be overtaken by this choice when
        // it lands. Busy is what refresh, onResume and the quiet buttons respect.
        busy = true
        primary.isEnabled = false
        secondary.isEnabled = false
        updateReset(built = false)
        status.text = "Checking the installer…"
        detail.text = ""
        scope.launch {
            val problem = try {
                withContext(Dispatchers.IO) { GogInstaller.check(this@SetupActivity, uri) }
            } finally {
                busy = false
            }
            if (problem != null) {
                LauncherLog.log("gog: rejected the installer: $problem")
                runCatching {
                    contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                refresh()
                say("That file cannot be used.")
                detail.text = problem.replaceFirstChar { it.uppercase() } + "."
                return@launch
            }
            try {
                withContext(Dispatchers.IO) { GogInstaller.choose(this@SetupActivity, uri) }
            } catch (e: java.io.IOException) {
                refresh()
                say("Could not use that installer: ${e.message}")
                return@launch
            }
            readyToPortGog = false
            message = null
            refresh()
        }
    }

    /** Ask for what the picker needs, then open it. */
    private fun chooseFolder() {
        if (!DepotLocation.hasPermission(this)) {
            requestPermissions(DepotLocation.PERMISSIONS, REQ_STORAGE)
            return
        }
        pickDepotFolder()
    }

    private fun pickDepotFolder() {
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(DepotLocation.pickIntent(), REQ_PICK_DEPOT)
        } catch (t: Throwable) {
            LauncherLog.log("no folder picker on this device", t)
            sayWhereToCopy("This device has no folder picker.")
        }
    }

    /**
     * What was picked, if anything usable was.
     *
     * "Not usable" is never left at that. The person doing this is looking at
     * their own files and needs to know which of the several possible things
     * went wrong -- the wrong folder, an unfinished copy, or a card this app
     * is allowed to read and not to write. All of it goes to the log too,
     * because the report of this failing reaches us second-hand.
     */
    private fun onDepotPicked(uri: Uri?) {
        if (uri == null) {
            refresh()
            return
        }
        val before = depotDir
        // Taken even though the path is what gets used: it costs nothing and
        // it is the only durable record that this folder was granted at all.
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        val dir = DepotLocation.pathFor(uri)
        LauncherLog.log("picked $uri -> ${dir?.absolutePath ?: "no path behind it"}")
        if (dir == null) {
            sayWhereToCopy("That folder is not on this device's own storage.")
            return
        }
        val problem = DepotLocation.problemWith(dir)
        if (problem != null) {
            LauncherLog.log("rejected ${dir.name}: ${PlayerImage.depotProblemSummary(dir)}")
            say("That folder cannot be used.")
            detail.text = "$dir\n\n$problem"
            return
        }
        val moved = before != null && before.absolutePath != dir.absolutePath
        if (moved) {
            try {
                BuildInstallation.invalidate(pkgDir)
            } catch (e: java.io.IOException) {
                LauncherLog.log("Could not prepare to change the game folder", e)
                say("Could not change the game folder: ${e.message}")
                return
            }
        }
        DepotLocation.remember(this, dir)
        // A folder now, so not the installer picked before it, nor GOG.
        GogInstaller.forgetChoice(this)
        readyToPortGog = false
        // A different folder is a different copy of the game, quite possibly a
        // different version, so nothing built from the last one can be trusted
        // with it. The copy into the app, when the port starts, does the same
        // again; this covers a folder that needs no copying.
        if (moved) {
            LauncherLog.log("depot changed from $before; what was built from it will be redone")
            BuildReset.clearGameDerived(Il2cppConverter.rootFor(this))
        }
        message = null
        refresh()
    }

    /**
     * The route that has always worked, offered when picking cannot.
     *
     * The app's own external directory needs no permission and is reachable
     * over USB or from any file manager, so it is the fallback whatever the
     * device does about anything else.
     */
    private fun sayWhereToCopy(why: String) {
        val where = DepotLocation.appDirs(this).firstOrNull()
        if (where == null) {
            say("No external storage to look in.")
            return
        }
        say(why)
        detail.text = "Copy the game's Linux files to\n$where\nso that " +
            "\"Hollow Knight Silksong_Data\" and everything beside it are in there, " +
            "then press this again.\n\nLooked there just now and ${PlayerImage.depotProblem(where)}."
    }

    // Moves what has been downloaded into where it gets used. Android will not
    // map code out of external storage, so the engine has to come inside
    // before anything can load it.
    //
    // This is the same move GameActivity makes when the game starts, in the
    // same layout, so whichever happens first the other finds nothing to do.
    private fun installStaged() {
        setBusy(true, "Installing", -1f, "moving files into place")
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                try { moveStaged(); true } catch (t: Throwable) {
                    LauncherLog.log("Installing staged files failed", t); false
                }
            }
            setBusy(false)
            if (!ok) say("Could not install the downloaded files - see the log.")
            refresh()
        }
    }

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
    private fun moveStaged() {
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
            if (!tmp.renameTo(dst)) throw java.io.IOException("rename to $dst")
            if (name.endsWith(".so")) dst.setExecutable(true, true)
            f.delete()
            LauncherLog.log("Installed ${dst.name} (${dst.length()} bytes)")
        }
    }

    /**
     * Throw the build away and build it again.
     *
     * The same thing the settings screen offers, and deliberately the same
     * dialog: this deletes what the build produced and keeps everything that
     * was expensive to fetch, and the sentence people need to read before
     * pressing it should not exist in two versions. It is the recovery from a
     * build that finished wrong, so it belongs on the screen where that is
     * being looked at.
     */
    private fun confirmClearBuild() {
        ResetDialog.show(this) { removeGameFiles -> clearBuild(removeGameFiles) }
    }

    /**
     * Gigabytes across thousands of small files, so not on the main thread --
     * and not cancellable, because a half-deleted build is the state this
     * exists to get out of.
     */
    private fun clearBuild(removeGameFiles: Boolean = false) {
        setBusy(
            true, "Resetting", -1f,
            if (removeGameFiles) "deleting the build and the game's files" else "deleting what the build produced",
        )
        scope.launch {
            val failure = withContext(Dispatchers.IO) {
                runCatching { BuildReset.clear(this@SetupActivity, removeGameFiles) }.exceptionOrNull()
            }
            setBusy(false)
            if (failure != null) {
                LauncherLog.log("could not clear the build", failure)
                say("Could not reset: ${failure.message ?: failure.javaClass.simpleName}")
            } else if (haveGameFiles()) {
                say("Reset. The game will be built again.")
            } else {
                // The game's files went with the build, so this is now the
                // "where is it" screen and the message has to agree with the
                // buttons under it.
                say("Reset. Download the game from Steam, or choose the folder or GOG installer it is in.")
            }
            refresh()
        }
    }

    // ── Steam ──────────────────────────────────────────────────────────────

    // Sign in first if we have to. The token from QR sign-in is what the
    // downloader logs on with, so there is nothing else to ask the user for.
    //
    // Signing in does not start the port: it answers the question, and the
    // next screen explains what answering it leads to.
    private fun onSteamClicked() {
        val creds = TokenStore(this).read()
        if (creds == null) {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(this, LoginActivity::class.java), REQ_LOGIN)
            return
        }
        offerToPort(creds)
    }

    @Deprecated("The Activity Result APIs would pull in androidx for one call")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PICK_DEPOT) {
            onDepotPicked(if (resultCode == RESULT_OK) data?.data else null)
            return
        }
        if (requestCode == REQ_PICK_INSTALLER) {
            onInstallerPicked(if (resultCode == RESULT_OK) data?.data else null)
            return
        }
        if (requestCode == REQ_GOG_LOGIN) {
            onGogLogin(resultCode, data)
            return
        }
        if (requestCode != REQ_LOGIN) return
        if (resultCode != RESULT_OK || data == null) {
            say("Sign-in cancelled.")
            return
        }
        val account = data.getStringExtra(LoginActivity.EXTRA_ACCOUNT)
        val token = data.getStringExtra(LoginActivity.EXTRA_TOKEN)
        if (account.isNullOrEmpty() || token.isNullOrEmpty()) {
            say("Sign-in returned nothing usable.")
            return
        }
        val creds = TokenStore.Credentials(account, token)
        CloudAccount.signedInToSteam(this, creds)
        offerToPort(creds)
    }

    /**
     * The answer to the storage prompt the folder picker needs.
     *
     * Refusing it is not a dead end: the app's own external directory is
     * readable without any permission at all, so the fallback is named rather
     * than the request being repeated.
     */
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_STORAGE) return
        if (DepotLocation.hasPermission(this)) {
            pickDepotFolder()
        } else {
            sayWhereToCopy("Without storage access the app cannot read a folder you choose.")
        }
    }

    // ── The whole thing ────────────────────────────────────────────────────

    /** Move to the explanation screen, with the game still to be downloaded. */
    private fun offerToPort(creds: TokenStore.Credentials) {
        pendingCreds = creds
        readyToPort = true
        readyToPortGog = false
        // Steam is the answer now, over an installer or folder chosen before:
        // left in place, either would be built from instead (startPort), or
        // at the next rebuild. Neither is touched, only forgotten -- except an
        // installer this app downloaded, which is its own and 2.5 GB.
        GogInstaller.chosen(this)?.let {
            GogInstaller.forgetChoice(this)
            if (GogFetcher.isOurs(this, it)) GogFetcher.clear(this)
        }
        DepotLocation.picked(this)?.let { DepotLocation.forget(this) }
        message = null
        refresh()
    }

    /**
     * Begin. The game is downloaded first when it is not already here, so the
     * long network step happens while the user is still watching, rather than
     * after twenty minutes of quiet work.
     */
    private fun startPort() {
        if (readyToPortGog) {
            run(download = null, gog = true)
            return
        }
        // Steam was chosen just now, so it is downloaded even over a copy of
        // the game already here -- that copy is what the user is replacing.
        // An unfinished copy or unpack is not abandoned for it, though: those
        // screens offer no Steam button, so this cannot be their answer.
        val chosenSteam = pendingCreds
        if (readyToPort && chosenSteam != null && DepotCopy.pending(this) == null && GogInstaller.pending(this) == null) {
            run(download = chosenSteam)
            return
        }
        val haveGame = haveGameFiles() || DepotCopy.pending(this) != null || GogInstaller.source(this) != null
        val creds = if (haveGame) null else (pendingCreds ?: TokenStore(this).read())
        run(download = creds)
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
    private fun run(download: TokenStore.Credentials?, gog: Boolean = false) {
        val requested = if (textureOptions.visibility == View.VISIBLE)
            TextureMode.entries[textureMode.selectedItemPosition] else SettingsStore(this).textureMode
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
            else -> depotDir
        }
        val staging = depotStagingDir
        if (start == null || staging == null) {
            say("No external storage to work in.")
            return
        }
        if (download == null && !gog && pendingCopy == null && unpackFrom == null && DepotFetcher.isInterrupted(start)) {
            LauncherLog.log("depot: the download into $start did not finish, and there is no sign-in to finish it")
            say("The download did not finish. Sign in to Steam to finish it.")
            return
        }
        val copying = download == null && !gog && unpackFrom == null && DepotCopy.isNeeded(this, start)
        val copyTo = if (copying) DepotCopy.target(this, start) else null
        if (copying && copyTo == null) {
            say("No external storage to work in.")
            return
        }

        // Two steps when the game is already in the app, three when it has to
        // be downloaded, copied or unpacked there first.
        stepCount = if (download != null || copying || unpackFrom != null || gog) 3 else 2
        val toolsStep = stepCount - 1
        val buildStep = toolsStep + 1

        setStep(if (stepCount == 3) 1 else toolsStep, "Starting")
        setBusy(true, "", -1f, "")
        LauncherLog.log("depot: $start, data: ${PlayerImage.depotData(start)}")
        // Nothing survives the process being reclaimed, and a screen that
        // sleeps is the most likely way for that to happen during a build
        // nobody is watching. This costs no permission.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        scope.launch {
            var depot: File = start
            try {
                // Before anything is touched. An install that reads its folder
                // in place is copied at its next build, and one without the
                // room for that must be told so while its build is still
                // whole -- not after it has been taken apart.
                if (copyTo != null && pendingCopy == null) {
                    setBusy(true, "checking free space", -1f, "")
                    val problem = withContext(Dispatchers.IO) {
                        DepotCopy.problem(this@SetupActivity, depot, Il2cppConverter.sourcesBytes(out))
                    }
                    if (problem != null) {
                        LauncherLog.log("copy: refused before starting: $problem")
                        throw java.io.IOException(problem)
                    }
                }
                if (unpackFrom != null) {
                    setBusy(true, "checking the installer and free space", -1f, "")
                    val problem = withContext(Dispatchers.IO) {
                        GogInstaller.problem(this@SetupActivity, unpackFrom, Il2cppConverter.sourcesBytes(out))
                    }
                    if (problem != null) {
                        LauncherLog.log("gog: refused before starting: $problem")
                        throw java.io.IOException(problem)
                    }
                }
                withContext(Dispatchers.IO) { BuildInstallation.invalidate(pkgDir) }
                // ── Step 1: the game ──────────────────────────────────────
                if (download != null && !DepotFetcher.isPresent(depot)) {
                    setStep(1, "Downloading game files from Steam")
                    DepotFetcher.download(download, depot, staging).collect { event ->
                        when (event) {
                            is DepotFetcher.Event.Progress ->
                                setBusy(true, "", event.fraction, "${event.bytes / 1024 / 1024} MB")
                            is DepotFetcher.Event.Status ->
                                setBusy(true, "", -1f, event.message)
                            DepotFetcher.Event.Done -> Unit
                        }
                    }
                    // New game files, quite possibly a new version: nothing
                    // built from the previous ones still counts.
                    withContext(Dispatchers.IO) { BuildReset.clearGameDerived(out) }
                }
                if (copyTo != null) {
                    setStep(1, "Copying the game files into the app")
                    // First, not after: nothing built from the old files
                    // counts once the copy is in, and the generated C++ is
                    // 1.4 GB the copy can use. The free-space check counted it.
                    withContext(Dispatchers.IO) { BuildReset.clearGameDerived(out) }
                    DepotCopy.run(this@SetupActivity, depot)
                        .collect { setBusy(true, it.step, it.fraction, it.detail) }
                    depot = copyTo
                }
                var unpacking = unpackFrom
                if (gog) {
                    setStep(1, "Downloading the game from GOG")
                    GogFetcher.download(this@SetupActivity)
                        .collect { setBusy(true, it.step, it.fraction, it.detail) }
                    val installer = withContext(Dispatchers.IO) { GogFetcher.downloaded(this@SetupActivity) }
                        ?: throw java.io.IOException("the download from GOG left no installer behind")
                    val uri = Uri.fromFile(installer)
                    // From here it is an installer like one the user picked,
                    // and remembered as one: a port stopped after this point
                    // unpacks it without downloading anything again.
                    withContext(Dispatchers.IO) { GogInstaller.choose(this@SetupActivity, uri) }
                    readyToPortGog = false
                    setBusy(true, "checking the installer and free space", -1f, "")
                    val problem = withContext(Dispatchers.IO) {
                        GogInstaller.problem(this@SetupActivity, uri, Il2cppConverter.sourcesBytes(out))
                    }
                    if (problem != null) {
                        LauncherLog.log("gog: refused before unpacking: $problem")
                        throw java.io.IOException(problem)
                    }
                    unpacking = uri
                }
                if (unpacking != null) {
                    setStep(1, "Unpacking the GOG installer")
                    // First, for the same reasons as the copy above.
                    withContext(Dispatchers.IO) { BuildReset.clearGameDerived(out) }
                    GogInstaller.unpack(this@SetupActivity, unpacking)
                        .collect { setBusy(true, it.step, it.fraction, it.detail) }
                }

                // ── Step 2: the supporting tools ──────────────────────────
                setStep(toolsStep, "Downloading supporting tools")
                // Which engine follows the game: the Unity version in its
                // files, mapped to one that can be fetched and built with.
                val gameUnity = withContext(Dispatchers.IO) { UnityFetcher.gameVersion(depot) }
                    ?: throw java.io.IOException(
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
                    setBusy(true, "switching to Unity $engineVersion", -1f, "")
                    val engine = withContext(Dispatchers.IO) { UnityFetcher.resolve(engineVersion) }
                    LauncherLog.log(
                        "engine: ${UnityFetcher.stampedEngine(unity) ?: "unstamped"} -> ${engine.id}",
                    )
                    withContext(Dispatchers.IO) {
                        BuildReset.clearEngine(this@SetupActivity, unity)
                        UnityFetcher.markCurrent(unity, engine)
                    }
                }
                if (!UnityFetcher.isPresent(unity, engineVersion)) {
                    val engine = withContext(Dispatchers.IO) { UnityFetcher.resolve(engineVersion) }
                    UnityFetcher.fetch(unity, engine).collect { setBusy(true, it.step, it.fraction, it.detail) }
                }
                // The player's Java classes arrive with the module as ordinary
                // Java bytecode, which ART cannot load. Dexing them here is
                // what lets the APK ship none of them; it takes a couple of
                // seconds. Injection happens at process start, so this only
                // has to be on disk before the game is launched.
                if (!UnityDex.isBuilt(this@SetupActivity, unity)) {
                    setBusy(true, "preparing the engine", -1f, "")
                    withContext(Dispatchers.IO) { UnityDex.build(this@SetupActivity, unity) }
                }
                // Unconditionally, because the fetch above is skipped once the
                // module is on disk -- and the engine libraries are installed
                // from it rather than being part of it. Anything that removes
                // the installed copies without removing the 640 MB module (the
                // reset in BuildReset, by design) would otherwise leave them
                // gone for good, and the game dies at startup saying only that
                // the hardware is unsupported. No-op when they are current.
                stagingDir?.let { staging ->
                    withContext(Dispatchers.IO) { UnityFetcher.ensureEngineStaged(unity, staging) }
                }
                if (stagingDir?.listFiles()?.isNotEmpty() == true) {
                    setBusy(true, "installing the engine", -1f, "")
                    withContext(Dispatchers.IO) { moveStaged() }
                }
                // Most of Unity's module is for other players and other CPUs.
                // Every build, because a module fetched by an older version of
                // this app arrived whole; a pruned one costs a directory listing.
                withContext(Dispatchers.IO) {
                    runCatching { UnityFetcher.prune(unity) }
                        .onFailure { LauncherLog.log("unity: could not prune the Android module", it) }
                }
                if (!ToolchainFetcher.isPresent(tools)) {
                    ToolchainFetcher.fetch(tools).collect { setBusy(true, it.step, it.fraction, it.detail) }
                }
                MonoRuntime.stage(this@SetupActivity).collect { setBusy(true, it.step, it.fraction, it.detail) }

                if (PlayerImage.depotData(depot) == null) {
                    throw java.io.IOException("the game's files are not on this device")
                }
                PlayerImage.wrongBuildProblem(depot)?.let { throw java.io.IOException(it) }
                val textures = withContext(Dispatchers.IO) {
                    PlayerImage.depotData(depot)?.let(TextureMode::recorded) ?: requested
                }
                LauncherLog.log("Texture conversion: ${textures.label}")

                // Per build rather than with the engine: which release of the
                // package is right is the game's to say, and a new version of
                // the game can move it. What was compiled from another release
                // is redone.
                val inputSystemBefore = withContext(Dispatchers.IO) { UnityFetcher.installedInputSystem(unity) }
                UnityFetcher.ensureInputSystem(unity, depot).collect { setBusy(true, it.step, it.fraction, it.detail) }
                withContext(Dispatchers.IO) {
                    val now = UnityFetcher.installedInputSystem(unity)
                    if (inputSystemBefore != null && now != inputSystemBefore) {
                        LauncherLog.log("input system: changed release; recompiling and reconverting")
                        PackageCompiler.invalidate(out)
                        Il2cppConverter.invalidate(out)
                    }
                }

                // ── Step 3: building ──────────────────────────────────────
                setStep(buildStep, "Building Silksong")
                if (!PackageCompiler.isPresent(out)) {
                    PackageCompiler.compile(unity, depot, this@SetupActivity, out).collect { setBusy(true, it.step, it.fraction, it.detail) }
                }
                // Always rebuilt: these are ours and change with the app, and
                // they are a few seconds to compile.
                // Ordered before the patches deliberately, as an experiment
                // turned permanent: see below.
                PackageCompiler.compileIo(unity, depot, this@SetupActivity, out, assets)
                    .collect { setBusy(true, it.step, it.fraction, it.detail) }
                PackageCompiler.compilePatches(unity, depot, this@SetupActivity, out, assets)
                    .collect { setBusy(true, it.step, it.fraction, it.detail) }
                // The BepInEx shims, on the same terms and for the same
                // reason: they are ours, they change with the app, and they
                // have to be compiled against the user's own depot.
                PackageCompiler.compileShims(unity, depot, this@SetupActivity, out, assets)
                    .collect { setBusy(true, it.step, it.fraction, it.detail) }
                val mods = Mods.dir(this@SetupActivity)
                withContext(Dispatchers.IO) { Mods.ensure(mods) }
                if (!Il2cppConverter.isPresent(out) || Il2cppConverter.isStale(out, mods, assets)) {
                    Il2cppConverter.convert(unity, depot, this@SetupActivity, out, mods, assets)
                        .collect { setBusy(true, it.step, it.fraction, it.detail) }
                }
                NativeBuild.build(unity, tools, out, assets, install = engineDir)
                    .collect { setBusy(true, it.step, it.fraction, it.detail) }
                // Both of these are skipped when the image already matches
                // what they would produce, which is every build where the
                // conversion had nothing to do. Together they are a full
                // re-copy of the depot's serialized data and a 55 MB zip.
                if (PlayerImage.isCurrent(out, pkgDir, depot, textures)) {
                    LauncherLog.log("player image is current; not rebuilding or repacking")
                } else {
                    PlayerImage.build(unity, depot, this@SetupActivity, out, assets,
                        PlayerImage.contentRootFor(this@SetupActivity), textures)
                        .collect { setBusy(true, it.step, it.fraction, it.detail) }
                    setBusy(true, "packing the player image", -1f, "")
                    withContext(Dispatchers.IO) {
                        PlayerImage.install(out, pkgDir, filesDir, depot)
                        PlayerImage.markCurrent(out, depot, textures)
                    }
                }
                // Always: the link is in internal storage, so it can go missing
                // without anything about the image having changed. The game's
                // process is left the same answer, so it can remake the link
                // itself if it comes back and finds it gone.
                withContext(Dispatchers.IO) { DepotLocation.relink(this@SetupActivity, depot) }
                PlayerImage.retargetContent(depot, this@SetupActivity, out, assets, textures)
                    .collect { setBusy(true, it.step, it.fraction, it.detail) }

                // Last, and only on the way out of a run that got here: this
                // is what makes the build count as finished.
                withContext(Dispatchers.IO) {
                    Mods.markInstalled(out)
                    BuildInstallation.complete(pkgDir, buildSignature)
                }

                // What the build leaves behind and nothing reads again; see
                // BuildReset.clearIntermediates. After the build counts as
                // finished, so that failing here costs space and nothing else.
                setBusy(true, "cleaning up", -1f, "")
                withContext(Dispatchers.IO) {
                    runCatching { BuildReset.clearIntermediates(out) }
                        .onSuccess { LauncherLog.log("cleanup: freed ${it / 1024 / 1024} MB of build intermediates") }
                        .onFailure { LauncherLog.log("cleanup: could not delete the build intermediates", it) }
                }

                readyToPort = false
                pendingCreds = null
                say("The game is ready.")
            } catch (t: Throwable) {
                LauncherLog.log("Setup failed", t)
                // GOG has dropped the sign-in: back to the screen that asks
                // for it, not one whose Start button would fail the same way.
                if (t is GogAuth.SignInNeeded) readyToPortGog = false
                // The same for Steam: a token Steam refuses is cleared, so
                // the screen offers "Sign in to Steam" rather than a download
                // that will be refused again.
                if (download != null && generateSequence(t) { it.cause }.any { it is SteamSession.SignInExpired }) {
                    TokenStore(this@SetupActivity).clear()
                    LauncherLog.log("Steam no longer accepts the saved sign-in; signed out")
                    pendingCreds = null
                    readyToPort = false
                }
                say("Failed: ${t.message}")
            } finally {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                setBusy(false)
                refresh()
            }
        }
    }

    /**
     * [autoLaunch]: this is the app being opened, so the launcher may start
     * the game straight away if the user has asked for that in Settings.
     */
    private fun startLauncher(autoLaunch: Boolean = false) {
        LauncherLog.log("Setup complete, opening $LAUNCHER_ACTIVITY_CLASS")
        try {
            startActivity(
                Intent().setClassName(packageName, LAUNCHER_ACTIVITY_CLASS)
                    .putExtra(LauncherActivity.EXTRA_AUTO_LAUNCH, autoLaunch),
            )
            // Setup is done and there is nothing to come back to: leaving it
            // on the stack would put it behind the back button forever.
            finish()
        } catch (t: Throwable) {
            say("Could not open the launcher: ${t.message}")
            LauncherLog.log("Failed to open the launcher: $t")
        }
    }
}
