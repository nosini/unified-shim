package eu.nosini.unifiedshim

import android.app.AlertDialog
import android.content.ClipboardManager
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import androidx.core.view.descendants
import eu.nosini.unifiedshim.common.Config
import eu.nosini.unifiedshim.role.Role
import eu.nosini.unifiedshim.transport.Pairing
import eu.nosini.unifiedshim.ui.MainActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
class PairingUiTest {
    private val app = RuntimeEnvironment.getApplication()

    private fun dialog(role: Role, label: String, test: (AlertDialog) -> Unit) {
        Config(app).forcedRole = role
        Robolectric.buildActivity(MainActivity::class.java).create().use { activity ->
            val root = activity.get().findViewById<ViewGroup>(android.R.id.content)
            root.descendants.filterIsInstance<Button>().single { it.text == label }.performClick()
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(dialog.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            test(dialog)
        }
    }

    @Test fun onlyExplicitCopyExportsCodeAndInvalidInputDoesNotReplaceIt() {
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        dialog(Role.OWNER, "Show pairing code") { dialog ->
            assertFalse(clipboard.hasPrimaryClip())
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        }
        val code = clipboard.primaryClip!!.getItemAt(0).text.toString()
        assertEquals(code, Pairing(app).code)
        assertTrue(clipboard.primaryClipDescription!!.extras!!.getBoolean("android.content.extra.IS_SENSITIVE"))
        val previous = Pairing(app).generate()
        dialog(Role.PRIVATE, "Enter pairing code") { dialog ->
            val input = dialog.findViewById<ViewGroup>(android.R.id.content).descendants.filterIsInstance<EditText>().single()
            assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, input.importantForAutofill)
            val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            input.setText("bad")
            save.performClick()
            assertTrue(dialog.isShowing)
            assertEquals(previous, Pairing(app).code)
            input.setText(code)
            save.performClick()
            assertFalse(dialog.isShowing)
            assertEquals(code, Pairing(app).code)
        }
    }
}
