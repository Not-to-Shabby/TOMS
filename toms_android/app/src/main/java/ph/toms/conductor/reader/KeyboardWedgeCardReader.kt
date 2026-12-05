package ph.toms.conductor.reader

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * One key from a hardware keyboard, reduced to what the reader needs. Built from an android.view.KeyEvent in [KeyboardReaderKeys];
 * plain data so the parsing is a plain test.
 *
 * [scanCode] is the Linux key code the kernel reports for the physical key. It does not change with the keyboard layout chosen in
 * Android or with Caps Lock, unlike [keyCode] (a French layout turns the key that types "a" on a US keyboard into KEYCODE_Q).
 */
data class ReaderKey(
    val deviceId: Int,
    val down: Boolean,
    val keyCode: Int,
    val scanCode: Int,
    val eventTimeMillis: Long,
    val repeatCount: Int = 0,
)

/** Linux input key codes (linux/input-event-codes.h) and Android key codes for the keys a reader in hex mode sends. */
internal object HexKeys {
    // Linux KEY_* codes: the top-row digits, the letters a-f, the keypad digits, and the two Enter keys.
    private val SCAN = mapOf(
        11 to '0', 2 to '1', 3 to '2', 4 to '3', 5 to '4', 6 to '5', 7 to '6', 8 to '7', 9 to '8', 10 to '9',
        30 to 'A', 48 to 'B', 46 to 'C', 32 to 'D', 18 to 'E', 33 to 'F',
        82 to '0', 79 to '1', 80 to '2', 81 to '3', 75 to '4', 76 to '5', 77 to '6', 71 to '7', 72 to '8', 73 to '9',
    )
    val SCAN_ENTER = setOf(28, 96)
    /** Shift, Ctrl, Alt, Meta, Caps Lock, Num Lock: a reader may press Shift around a capital letter; they carry no digit. */
    private val SCAN_MODIFIERS = setOf(42, 54, 29, 97, 56, 100, 125, 126, 58, 69)

    // Android KeyEvent codes, used only when a key arrives without a scan code (for example one injected by software).
    private const val KEYCODE_0 = 7
    private const val KEYCODE_A = 29
    private const val KEYCODE_ENTER = 66
    private const val KEYCODE_NUMPAD_0 = 144
    private const val KEYCODE_NUMPAD_ENTER = 160
    private val KEYCODE_MODIFIERS = setOf(59, 60, 113, 114, 57, 58, 117, 118, 115, 143)

    fun isEnter(k: ReaderKey) = if (k.scanCode != 0) k.scanCode in SCAN_ENTER else k.keyCode == KEYCODE_ENTER || k.keyCode == KEYCODE_NUMPAD_ENTER

    fun isModifier(k: ReaderKey) = if (k.scanCode != 0) k.scanCode in SCAN_MODIFIERS else k.keyCode in KEYCODE_MODIFIERS

    /** The hex digit this key types, upper case, or null when it is not one. */
    fun hexDigit(k: ReaderKey): Char? {
        if (k.scanCode != 0) return SCAN[k.scanCode]
        return when (k.keyCode) {
            in KEYCODE_0..KEYCODE_0 + 9 -> '0' + (k.keyCode - KEYCODE_0)
            in KEYCODE_A..KEYCODE_A + 5 -> 'A' + (k.keyCode - KEYCODE_A)
            in KEYCODE_NUMPAD_0..KEYCODE_NUMPAD_0 + 9 -> '0' + (k.keyCode - KEYCODE_NUMPAD_0)
            else -> null
        }
    }
}

/** What one Enter from the reader amounted to. */
sealed interface WedgeResult {
    class Card(val uid: ByteArray) : WedgeResult {
        override fun toString() = "Card(${uid.size} bytes)"
    }
    /** The reader sent something that is not a 4, 7 or 10-byte UID in hex. Nothing is guessed from it. */
    data object Unreadable : WedgeResult
}

/**
 * Turns the keys a keyboard-wedge reader types into UIDs. In output mode 0x02 the R65 C types the whole UID as hex digits in normal byte
 * order and then Enter (documentation/usb_reader.md, "Keyboard reader"). Only 8, 14 and 20 digits (4, 7 and 10-byte UIDs) are a card.
 *
 * A read must arrive as one burst: every key down no more than [maxGapMillis] after the one before. A longer gap drops what was
 * collected, so keys typed at a person's speed, or a reader that stalls half way, never add up to a card.
 */
class WedgeParser(private val maxGapMillis: Long = MAX_KEY_GAP_MILLIS) {
    private val digits = StringBuilder()
    private var bad = false
    private var lastDownAt = Long.MIN_VALUE

    /** Feeds one key. Returns a result on Enter, null otherwise. Key-up, repeats and modifier keys only keep the burst going. */
    fun feed(k: ReaderKey): WedgeResult? {
        if (!k.down || k.repeatCount > 0) return null
        // A key stamped earlier than the last one (a clock that went back) cannot be part of the same burst either.
        if (lastDownAt != Long.MIN_VALUE && (k.eventTimeMillis - lastDownAt > maxGapMillis || k.eventTimeMillis < lastDownAt)) clear()
        lastDownAt = k.eventTimeMillis
        if (HexKeys.isModifier(k)) return null
        if (HexKeys.isEnter(k)) {
            val result = finish()
            clear()
            lastDownAt = Long.MIN_VALUE
            return result
        }
        val d = HexKeys.hexDigit(k)
        if (d == null) bad = true
        // A reader in the wrong mode can type a lot: stop collecting past the longest UID, it is already unreadable.
        else if (digits.length <= MAX_DIGITS) digits.append(d) else bad = true
        return null
    }

    /** Drops anything half read: the reader was unplugged, the app went to the background, or another reader was chosen. */
    fun clear() {
        digits.setLength(0)
        bad = false
        lastDownAt = Long.MIN_VALUE
    }

    private fun finish(): WedgeResult {
        if (bad || digits.length !in VALID_DIGITS) return WedgeResult.Unreadable
        val uid = ByteArray(digits.length / 2) { i -> digits.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        return WedgeResult.Card(uid)
    }

    companion object {
        /**
         * The longest gap allowed between two keys of one read. **Not measured** on the R65 C: no reader timing was captured. Chosen as
         * a margin over how a USB keyboard sends a key (a press report and a release report, each at most one polling interval
         * apart; full-speed devices may ask for 1 to 255 ms but keyboards commonly use about 10 ms, also not confirmed for this reader)
         * and well under the gap between two keys a person types. Tune it here once a real burst is timed.
         */
        const val MAX_KEY_GAP_MILLIS = 50L

        /** 4, 7 and 10-byte UIDs: the ISO 14443-A lengths the app accepts from every reader. */
        val VALID_DIGITS = setOf(8, 14, 20)
        private const val MAX_DIGITS = 20
    }
}

/** Which attached input devices are a keyboard reader. Kept apart from the reader so a test can plug and unplug one. */
interface KeyboardReaderDevices {
    /** The input device ids that belong to a keyboard reader that is plugged in now (a composite reader can have more than one). */
    val readerIds: StateFlow<Set<Int>>

    /** Starts watching for plug-in and unplug. Safe to call again. */
    fun ensureListening() {}
}

/**
 * A USB NFC reader that acts as a keyboard ("keyboard wedge"), such as the R65 C: on a tap it types the card's UID and presses Enter.
 * It needs no USB permission and no driver; Android treats it as a keyboard.
 *
 * Every key from the reader's device is taken by [offer], whether or not this reader is in use, so the reader can never type into a
 * text field or press a button. Keys from any other keyboard and from the phone's own keys are left alone. Only a burst that ends in
 * Enter and holds a valid UID becomes a [CardTap], and only while the reader is started.
 */
class KeyboardWedgeCardReader(
    private val devices: KeyboardReaderDevices,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
    maxGapMillis: Long = WedgeParser.MAX_KEY_GAP_MILLIS,
) : CardReader {

    override val kind = ReaderKind.KEYBOARD

    private val _status = MutableStateFlow<ReaderStatus>(if (devices.readerIds.value.isEmpty()) ReaderStatus.NoReader else ReaderStatus.Ready)
    override val status: StateFlow<ReaderStatus> = _status.asStateFlow()

    private val _taps = MutableSharedFlow<CardTap>(extraBufferCapacity = 16)
    override val taps: SharedFlow<CardTap> = _taps.asSharedFlow()

    private val parser = WedgeParser(maxGapMillis)
    @Volatile private var running = false
    private var watch: Job? = null

    init {
        devices.ensureListening()
        // Plug-in and unplug change the status whether or not the reader is in use, so Auto can choose it.
        watch = scope.launch {
            devices.readerIds.collect { ids ->
                synchronized(parser) {
                    if (ids.isEmpty()) {
                        parser.clear()
                        _status.value = ReaderStatus.NoReader
                    } else if (_status.value == ReaderStatus.NoReader) {
                        _status.value = ReaderStatus.Ready
                    }
                }
            }
        }
    }

    override fun start() { running = true }

    override fun stop() {
        running = false
        synchronized(parser) { parser.clear() }
    }

    /** True when [key] came from the reader and was taken (it must go no further); false leaves it to the app as before. */
    fun offer(key: ReaderKey): Boolean {
        if (key.deviceId !in devices.readerIds.value) return false
        val result = synchronized(parser) { parser.feed(key) } ?: return true
        when (result) {
            is WedgeResult.Card -> {
                _status.value = ReaderStatus.Ready
                if (running) {
                    log("tap uid=${result.uid.take(2).joinToString("") { "%02X".format(it) }}..")
                    _taps.tryEmit(CardTap(result.uid, clock(), ReaderKind.KEYBOARD))
                }
            }
            WedgeResult.Unreadable -> {
                log("unreadable read")
                _status.value = ReaderStatus.Error(UNREADABLE)
            }
        }
        return true
    }

    companion object {
        const val UNREADABLE = "The reader sent something the app cannot read. Check the reader's output mode."
    }
}
