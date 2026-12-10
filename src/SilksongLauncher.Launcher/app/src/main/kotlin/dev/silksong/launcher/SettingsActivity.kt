// SettingsActivity — a tiny standalone Activity for the launcher's
// user-tweakable behaviour flags. Currently:
//
//   Launch game when the app opens — opening the app from its icon
//     runs the Launch button's flow straight away (auto-pull included).
//
//   Auto-pull before game launch — when enabled AND a Steam token is
//     on file, tapping Launch runs a pull FIRST and only then starts
//     the game, so the player always boots on their freshest cloud
//     save — the same model Steam uses. analyzePull downloads files
//     where cloud is strictly newer; if a local save is newer than the
//     cloud, the conflict dialog asks the user to keep local or keep
//     remote (or cancel, which aborts the launch).
//
//   Auto-push on game exit — when enabled AND a Steam token is on
//     file, the launcher runs a `safe push` the next time it gains
//     focus after the user returned from playing the game. A conflict
//     (cloud newer than local) raises the same keep-local / keep-remote
//     dialog as the manual Push button; Cancel aborts, nothing uploads.
//
//   Perf overlay — dropdown for the in-game OnGUI HUD: off, minimal
//     (FPS only) or detailed.
//
// All toggles default to OFF so the launcher behaves identically to
// the manual-button-only baseline until the user opts in. Persisted
// via SettingsStore (SharedPreferences).

package dev.silksong.launcher

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.Switch

class SettingsActivity : Activity() {

    private lateinit var settings: SettingsStore
    private lateinit var swAutoLaunch: Switch
    private lateinit var swAutoPull: Switch
    private lateinit var swAutoPush: Switch
    private lateinit var spPerfOverlay: Spinner
    private lateinit var swSkipIntro: Switch
    private lateinit var swDualScreen: Switch
    private lateinit var swShowTopHud: Switch
    private lateinit var swWideAspect: Switch
    private lateinit var swDirectPresent: Switch
    private lateinit var btnClearBuild: Button
    private lateinit var btnClearCache: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        settings = SettingsStore(this)

        swAutoLaunch = findViewById(R.id.sw_auto_launch)
        swAutoPull = findViewById(R.id.sw_auto_pull)
        swAutoPush = findViewById(R.id.sw_auto_push)
        spPerfOverlay = findViewById(R.id.sp_perf_overlay)
        swSkipIntro = findViewById(R.id.sw_skip_intro)
        swDualScreen = findViewById(R.id.sw_dual_screen)
        swShowTopHud = findViewById(R.id.sw_show_top_hud)
        swWideAspect = findViewById(R.id.sw_wide_aspect)
        swDirectPresent = findViewById(R.id.sw_direct_present)

        val btnBack: Button = findViewById(R.id.btn_settings_back)

        swAutoLaunch.isChecked = settings.autoLaunch
        swAutoPull.isChecked = settings.autoPull
        swAutoPush.isChecked = settings.autoPush
        spPerfOverlay.adapter = ArrayAdapter.createFromResource(
            this, R.array.settings_perf_overlay_modes, R.layout.settings_spinner_item,
        ).apply { setDropDownViewResource(R.layout.settings_spinner_dropdown_item) }
        spPerfOverlay.setSelection(settings.perfOverlayMode.ordinal, false)
        swSkipIntro.isChecked = settings.skipIntro
        swDualScreen.isChecked = settings.dualScreen
        swShowTopHud.isChecked = settings.showTopHud
        swShowTopHud.isEnabled = swDualScreen.isChecked
        swWideAspect.isChecked = settings.wideAspect
        swDirectPresent.isChecked = settings.directPresent

        // Persist on every toggle — no separate Save button; the
        // settings screen is tiny enough that "click to toggle" is
        // its own commit. setOnCheckedChangeListener fires for the
        // initial isChecked = ... assignment too, so set listeners
        // AFTER seeding the initial state to avoid logging spurious
        // writes.
        swAutoLaunch.setOnCheckedChangeListener { _, checked ->
            settings.autoLaunch = checked
            LauncherLog.log("Settings: launch game when the app opens → $checked")
        }
        swAutoPull.setOnCheckedChangeListener { _, checked ->
            settings.autoPull = checked
            LauncherLog.log("Settings: auto-pull → $checked")
        }
        swAutoPush.setOnCheckedChangeListener { _, checked ->
            settings.autoPush = checked
            LauncherLog.log("Settings: auto-push → $checked")
        }
        spPerfOverlay.setOnItemSelectedListener(object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                val mode = SettingsStore.PerfOverlayMode.values()[position]
                // Spinner reports its first layout as a selection too.
                if (mode == settings.perfOverlayMode) return
                settings.perfOverlayMode = mode
                LauncherLog.log("Settings: perf overlay → ${mode.name.lowercase()} (takes effect on next game launch)")
            }
            override fun onNothingSelected(parent: AdapterView<*>) {}
        })
        swSkipIntro.setOnCheckedChangeListener { _, checked ->
            settings.skipIntro = checked
            LauncherLog.log("Settings: skip intro → $checked (takes effect on next game launch)")
        }
        swDualScreen.setOnCheckedChangeListener { _, checked ->
            settings.dualScreen = checked
            swShowTopHud.isEnabled = checked
            LauncherLog.log("Settings: dual screen → $checked (next game launch; requires DualScreen build)")
        }
        swShowTopHud.setOnCheckedChangeListener { _, checked ->
            settings.showTopHud = checked
            LauncherLog.log("Settings: show health HUD on top screen → $checked (takes effect on next game launch)")
        }
        swWideAspect.setOnCheckedChangeListener { _, checked ->
            settings.wideAspect = checked
            LauncherLog.log("Settings: unlock aspect ratio → $checked (takes effect on next game launch)")
        }
        swDirectPresent.setOnCheckedChangeListener { _, checked ->
            settings.directPresent = checked
            LauncherLog.log("Settings: direct present → $checked (takes effect on next game launch)")
        }

        btnBack.setOnClickListener { finish() }

        btnClearBuild = findViewById(R.id.btn_clear_build)
        btnClearBuild.setOnClickListener { confirmClearBuild() }
        // Offered only when there is a build to clear. A destructive-looking
        // button that does nothing is worse than no button.
        btnClearBuild.isEnabled = BuildReset.hasBuild(this)
        btnClearBuild.alpha = if (btnClearBuild.isEnabled) 1f else 0.4f

        // The same screen the porting flow offers, because the person who
        // needs a log is as likely to have reached this screen as that one.
        findViewById<Button>(R.id.btn_settings_logs).setOnClickListener {
            startActivity(Intent(this, LogActivity::class.java))
        }

        btnClearCache = findViewById(R.id.btn_clear_cache)
        btnClearCache.setOnClickListener { confirmClearCache() }
        refreshClearCache()
    }

    private fun refreshClearCache() {
        btnClearCache.isEnabled = BuildReset.hasCache(this)
        btnClearCache.alpha = if (btnClearCache.isEnabled) 1f else 0.4f
    }

    private fun confirmClearCache() {
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_clear_cache_title)
            .setMessage(R.string.settings_clear_cache_message)
            .setNegativeButton(R.string.settings_cancel, null)
            .setPositiveButton(R.string.settings_clear_cache_confirm) { _, _ -> clearCache() }
            .show()
    }

    private fun clearCache() {
        val progress = AlertDialog.Builder(this)
            .setMessage(getString(R.string.settings_clear_cache_working))
            .setCancelable(false)
            .show()

        Thread({
            val result = runCatching { BuildReset.clearCache(this) }
            result.exceptionOrNull()?.let { LauncherLog.log("could not clear the build cache", it) }
            runOnUiThread {
                runCatching { progress.dismiss() }
                if (isFinishing || isDestroyed) return@runOnUiThread
                refreshClearCache()
                val message = result.fold(
                    { getString(R.string.settings_clear_cache_done, (it / 1024 / 1024).toInt()) },
                    { getString(R.string.settings_clear_cache_failed, it.message ?: it.javaClass.simpleName) },
                )
                AlertDialog.Builder(this)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }, "clear-cache").start()
    }

    /**
     * Asks first, and says what will and will not survive.
     *
     * The scary half of the sentence is what is kept, not what is deleted:
     * "clear data" on Android means the saves go too, and this is the same
     * words for a very different thing.
     */
    private fun confirmClearBuild() {
        ResetDialog.show(this) { removeGameFiles -> clearBuild(removeGameFiles) }
    }

    private fun clearBuild(removeGameFiles: Boolean) {
        // Gigabytes across thousands of small files, so not on the main
        // thread -- and not cancellable either, because a half-deleted build
        // is the state this exists to get out of.
        val progress = AlertDialog.Builder(this)
            .setMessage(getString(R.string.settings_clear_build_working))
            .setCancelable(false)
            .show()

        Thread({
            var error: Throwable? = null
            try {
                BuildReset.clear(this, removeGameFiles)
            } catch (t: Throwable) {
                error = t
                LauncherLog.log("could not clear the build", t)
            }
            runOnUiThread {
                runCatching { progress.dismiss() }
                val failure = error
                if (failure != null) {
                    AlertDialog.Builder(this)
                        .setMessage(getString(R.string.settings_clear_build_failed,
                                              failure.message ?: failure.javaClass.simpleName))
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                    return@runOnUiThread
                }
                startPorting()
            }
        }, "clear-build").start()
    }

    /**
     * Back to the porting screen, with nothing stale behind it.
     *
     * SetupActivity is the app's entry point and works out what to show from
     * what is on disk, which is now "a game that needs building"; its onResume
     * re-reads that, so a reused instance is as correct as a new one.
     *
     * CLEAR_TOP finishes everything above it in the task -- this screen and the
     * launcher behind it, both of which are describing a game that no longer
     * exists -- and SINGLE_TOP delivers to the existing instance rather than
     * stacking a second. finishAffinity is deliberately not used: it would
     * close the task this has just started an activity into.
     */
    private fun startPorting() {
        try {
            startActivity(
                Intent(this, SetupActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
            finish()
        } catch (t: Throwable) {
            LauncherLog.log("could not open the porting screen: $t")
            finish()
        }
    }
}
