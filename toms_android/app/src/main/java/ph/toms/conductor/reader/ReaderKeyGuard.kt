package ph.toms.conductor.reader

import android.view.KeyEvent
import android.view.Window
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider

/**
 * Hands a window's keys to the reader before its views see them, whatever has focus. Android calls the window's callback from the last
 * stage of key delivery, after the input method and before the views, and only for keys nothing earlier took.
 */
class ReaderWindowCallback(private val delegate: Window.Callback, private val sink: () -> ReaderKeySink) : Window.Callback by delegate {
    override fun dispatchKeyEvent(event: KeyEvent): Boolean = sink().offer(event.toReaderKey()) || delegate.dispatchKeyEvent(event)

    /** The callback this one wraps, so it can be put back. */
    val wrapped: Window.Callback get() = delegate
}

/**
 * Put inside a dialog's content. A dialog is a window of its own, so neither the activity nor the screen behind it sees its keys; this
 * gives the reader that window's keys too, so a card tapped while a dialog is open cannot press one of its buttons. The window's own
 * callback is put back when the dialog closes.
 */
@Composable
fun ReaderKeyGuard() {
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window ?: return
    val sink = androidx.compose.runtime.rememberUpdatedState(LocalReaderKeys.current)
    DisposableEffect(window) {
        val original = window.callback
        val guard = if (original != null && original !is ReaderWindowCallback) ReaderWindowCallback(original) { sink.value } else null
        if (guard != null) window.callback = guard
        onDispose { if (guard != null && window.callback === guard) window.callback = guard.wrapped }
    }
}
