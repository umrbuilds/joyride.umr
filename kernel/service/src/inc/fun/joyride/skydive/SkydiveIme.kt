package inc.`fun`.joyride.skydive

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi

/** Isolate API 33 AccessibilityService InputMethod calls so Android 10-12 never resolves InputMethod at runtime. */
internal object SkydiveIme {
    interface Connection {
        fun commitText(text: CharSequence)
        fun performEditorAction(action: Int)
        fun selectAll()
        fun sendKeyEvent(event: KeyEvent)
    }

    class Snapshot(val info: EditorInfo?, val started: Boolean, val connection: Connection?)

    @RequiresApi(33)
    private class Api33Connection(
        private val ic: InputMethod.AccessibilityInputConnection
    ) : Connection {
        override fun commitText(text: CharSequence) = ic.commitText(text, 1, null)
        override fun performEditorAction(action: Int) = ic.performEditorAction(action)
        override fun selectAll() = ic.performContextMenuAction(android.R.id.selectAll)
        override fun sendKeyEvent(event: KeyEvent) = ic.sendKeyEvent(event)
    }

    @RequiresApi(33)
    fun create(service: SkydiveWindows): InputMethod = object : InputMethod(service) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            super.onStartInput(attribute, restarting)
            val active = SkydiveForeground.active ?: return
            val window = service.windows.firstOrNull { it.isFocused }
            service.updateBinding(
                if (window != null && window.isActive && attribute.packageName != null)
                    SkydiveWindows.Binding(window.id, attribute.packageName) else null
            )
            active.observe()
        }

        override fun onFinishInput() {
            super.onFinishInput()
            service.updateBinding(null)
            SkydiveForeground.active?.observe()
        }
    }

    @RequiresApi(33)
    fun snapshot(service: AccessibilityService): Snapshot? {
        val ime = service.inputMethod ?: return null
        val connection = ime.currentInputConnection?.let(::Api33Connection)
        return Snapshot(ime.currentInputEditorInfo, ime.currentInputStarted, connection)
    }
}
