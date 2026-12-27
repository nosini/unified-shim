package eu.nosini.unifiedshim.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import android.os.PersistableBundle
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import eu.nosini.unifiedshim.transport.Pairing

internal class PairingDialogs(private val activity: Activity, private val changed: () -> Unit) {
    private val pairing = Pairing(activity)

    private fun AlertDialog.showSecurely() {
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        show()
    }

    fun showCode() {
        val code = pairing.code ?: generate() ?: return
        val display = TextView(activity).apply {
            typeface = Typeface.MONOSPACE
            textSize = 18f
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            text = code.chunked(8).joinToString(" ")
            textDirection = View.TEXT_DIRECTION_LTR
        }
        AlertDialog.Builder(activity)
            .setTitle("Pair distributor profiles")
            .setMessage("Enter this secret in UnifiedShim in each trusted profile. Anyone with the code can impersonate either side. Only copy it if the clipboard is trusted.")
            .setView(display)
            .setPositiveButton("Done", null)
            .setNegativeButton("Copy") { _, _ ->
                val clip = ClipData.newPlainText("UnifiedShim pairing code", code)
                clip.description.extras = PersistableBundle().apply {
                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                }
                activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
            }
            .setNeutralButton("Replace") { _, _ -> confirmReplacement() }
            .create().showSecurely()
    }

    private fun confirmReplacement() {
        AlertDialog.Builder(activity)
            .setTitle("Replace pairing code?")
            .setMessage("Enter the new code in every distributor profile to resume delivery.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Replace") { _, _ -> if (generate() != null) showCode() }
            .show()
    }

    private fun generate(): String? = try {
        pairing.generate().also { changed() }
    } catch (_: IllegalStateException) {
        Toast.makeText(activity, "Could not save pairing code", Toast.LENGTH_LONG).show()
        null
    }

    fun enterCode() {
        val field = EditText(activity).apply {
            hint = "Pairing code"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Pair with owner")
            .setMessage("Open UnifiedShim in the owner profile and tap Show pairing code. Paste or type the code here.")
            .setView(field)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save", null)
            .create()
        dialog.showSecurely()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try {
                if (pairing.importCode(field.text.toString())) {
                    dialog.dismiss()
                    changed()
                } else {
                    field.error = "Check all 48 characters, including letter case"
                }
            } catch (_: IllegalStateException) {
                field.error = "Could not save pairing code"
            }
        }
    }
}
