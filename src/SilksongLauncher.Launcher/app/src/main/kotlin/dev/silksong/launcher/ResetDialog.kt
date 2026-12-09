// ResetDialog — "Reset and re-port?", asked the same way wherever it is offered.
//
// Settings and the porting screen both offer the reset, and the sentence people
// need to read before pressing it should not exist in two versions. Nor should
// the one choice it carries: whether the game's own files go too. That is how
// a new version of Silksong gets in -- the app's copy is deleted, a folder the
// user picked is forgotten, and porting starts by asking for the game again.
//
// Off by default. Deleting the game means downloading or copying eight
// gigabytes again, which nobody resetting a broken build should be signed up
// for without saying so.

package dev.silksong.launcher

import android.app.Activity
import android.app.AlertDialog
import android.widget.CheckBox
import android.widget.FrameLayout

object ResetDialog {

    fun show(activity: Activity, onReset: (removeGameFiles: Boolean) -> Unit) {
        val box = CheckBox(activity).apply { setText(R.string.settings_clear_build_remove_files) }
        // The dialog's own message is inset; a bare custom view is not.
        val inset = (20 * activity.resources.displayMetrics.density).toInt()
        val holder = FrameLayout(activity).apply {
            setPadding(inset, inset / 2, inset, 0)
            addView(box)
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.settings_clear_build_title)
            .setMessage(R.string.settings_clear_build_message)
            .setView(holder)
            .setNegativeButton(R.string.settings_cancel, null)
            .setPositiveButton(R.string.settings_clear_build_confirm) { _, _ -> onReset(box.isChecked) }
            .show()
    }
}
