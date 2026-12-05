package ph.toms.conductor.reader

import android.content.Context
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreInterceptKeyBeforeSoftKeyboard
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What tells the reader's keyboard from every other one, using only public InputDevice calls: an external device (API 29+;
 * [InputDevice.isExternal]) that is not virtual, sends keyboard keys, and has the reader's USB vendor and product id. The R65 C is
 * documented by its configuration tool as VID FFFF, PID 0035 (third-party tool, not verified by us). The ids are a list so another
 * model can be added without new code.
 */
data class InputDeviceFacts(
    val id: Int,
    val vendorId: Int,
    val productId: Int,
    val isVirtual: Boolean,
    val isExternal: Boolean,
    val isKeyboard: Boolean,
)

object KeyboardReaderMatch {
    /** USB vendor/product pairs of keyboard readers the app takes keys from. */
    val KNOWN: Set<Pair<Int, Int>> = setOf(0xFFFF to 0x0035)

    fun isReader(d: InputDeviceFacts, known: Set<Pair<Int, Int>> = KNOWN): Boolean =
        !d.isVirtual && d.isExternal && d.isKeyboard && (d.vendorId to d.productId) in known
}

/** The attached keyboard readers, from InputManager's device list and its plug and unplug callbacks. */
@Singleton
class AndroidKeyboardReaderDevices @Inject constructor(@ApplicationContext context: Context) : KeyboardReaderDevices, InputManager.InputDeviceListener {

    private val manager = context.getSystemService(Context.INPUT_SERVICE) as? InputManager
    private val _ids = MutableStateFlow<Set<Int>>(emptySet())
    override val readerIds: StateFlow<Set<Int>> = _ids.asStateFlow()
    @Volatile private var listening = false

    @Synchronized
    override fun ensureListening() {
        if (listening || manager == null) return
        listening = true
        manager.registerInputDeviceListener(this, Handler(Looper.getMainLooper()))
        refresh()
    }

    private fun refresh() {
        val m = manager ?: return
        val found = HashSet<Int>()
        for (deviceId: Int in m.getInputDeviceIds()) {
            val device: InputDevice = m.getInputDevice(deviceId) ?: continue
            if (KeyboardReaderMatch.isReader(facts(device))) found += deviceId
        }
        _ids.value = found
    }

    override fun onInputDeviceAdded(deviceId: Int) = refresh()
    override fun onInputDeviceRemoved(deviceId: Int) = refresh()
    override fun onInputDeviceChanged(deviceId: Int) = refresh()

    companion object {
        fun facts(d: InputDevice) = InputDeviceFacts(
            id = d.id,
            vendorId = d.vendorId,
            productId = d.productId,
            isVirtual = d.isVirtual,
            // isExternal is public from API 29. On older phones every non-virtual device is treated as possibly external; the vendor and
            // product id still have to match.
            isExternal = if (android.os.Build.VERSION.SDK_INT >= 29) d.isExternal else true,
            isKeyboard = d.supportsSource(InputDevice.SOURCE_KEYBOARD),
        )
    }
}

fun KeyEvent.toReaderKey() = ReaderKey(
    deviceId = deviceId,
    down = action == KeyEvent.ACTION_DOWN,
    keyCode = keyCode,
    scanCode = scanCode,
    eventTimeMillis = eventTime,
    repeatCount = repeatCount,
)

/**
 * Where a window hands the reader its keys. Android delivers a key to the focused window first through its pre-IME pass, then to the
 * input method, then to the views; a key taken in the pre-IME pass reaches neither the input method nor a text field nor a button.
 * Each dialog is its own window, so every window that can hold focus applies [readerKeys] to its content.
 */
fun interface ReaderKeySink {
    /** True when the key came from the reader and is taken. */
    fun offer(key: ReaderKey): Boolean
}

/** Nothing takes keys when no sink is provided (previews, tests of a single screen). */
val LocalReaderKeys = staticCompositionLocalOf<ReaderKeySink> { ReaderKeySink { false } }

/** Takes the reader's keys before the input method and before the focused view on this window; every other key passes untouched. */
@OptIn(ExperimentalComposeUiApi::class)
fun Modifier.readerKeys(sink: ReaderKeySink): Modifier = onPreInterceptKeyBeforeSoftKeyboard { sink.offer(it.nativeKeyEvent.toReaderKey()) }

/**
 * Wraps a window's whole content: provides the sink to the dialogs inside it ([ReaderKeyGuard]) and takes the reader's keys in the
 * window's pre-IME pass while anything inside has focus. The pre-IME pass only reaches the focused node, so the window's view-stage hook
 * (MainActivity.dispatchKeyEvent) covers the case where nothing has focus.
 */
@Composable
fun ReaderKeysScope(sink: ReaderKeySink, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalReaderKeys provides sink) {
        Box(Modifier.readerKeys(sink)) { content() }
    }
}
