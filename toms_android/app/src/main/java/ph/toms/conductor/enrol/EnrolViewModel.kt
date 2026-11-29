package ph.toms.conductor.enrol

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ph.toms.conductor.BuildConfig
import ph.toms.conductor.settings.DeviceConfigStore

enum class EnrolStep { Choose, Confirm, Working, Done }

/** What the person is asked to confirm. Holds the server, never the code. */
data class EnrolConfirm(
    val server: ServerAddress,
    /** The host the phone uses now when it differs from [server]'s, so the dialog can say it is being switched. */
    val switchingFrom: String?,
)

/**
 * No code, QR text or token lives here: the code is kept only in a private field between the scan or typing and the answer, and is
 * cleared on cancel, failure and success.
 */
data class EnrolState(
    val step: EnrolStep = EnrolStep.Choose,
    val deviceId: String = "",
    /** The stored server address, or blank when none is set (then the typed path asks for one). */
    val storedServer: String = "",
    val confirm: EnrolConfirm? = null,
    val message: String? = null,
    /** The camera note: why the scanner did not open. The typed path stays usable whatever it says. */
    val cameraNote: String? = null,
    /** Set by [EnrolViewModel.startScan]; the screen opens the scanner (after the permission) and calls [EnrolViewModel.scanHandled]. */
    val wantsCamera: Boolean = false,
) {
    val needsServerField: Boolean get() = storedServer.isBlank()
}

@HiltViewModel
class EnrolViewModel @Inject constructor(
    private val config: DeviceConfigStore,
    private val pairing: PairService,
) : ViewModel() {

    /** Debug builds may enrol with an http server; release builds never. Overridable so a test can run both. */
    internal var policy: ServerPolicy = ServerPolicy(allowHttp = BuildConfig.DEBUG)

    private val _state = MutableStateFlow(EnrolState(deviceId = config.deviceId, storedServer = config.serverUrl.value))
    val state: StateFlow<EnrolState> = _state.asStateFlow()

    private var pendingCode: String? = null
    private var pendingServer: ServerAddress? = null

    /** For tests: whether the code is still held in memory. It must be false after cancel, success and failure. */
    internal val holdsCode: Boolean get() = pendingCode != null

    /** Called when the screen opens, so the stored address and a clean slate are what it shows. */
    fun reset() {
        clearPending()
        _state.value = EnrolState(deviceId = config.deviceId, storedServer = config.serverUrl.value)
    }

    fun startScan() {
        if (_state.value.step != EnrolStep.Choose) return
        _state.update { it.copy(wantsCamera = true, message = null, cameraNote = null) }
    }

    fun scanHandled() = _state.update { it.copy(wantsCamera = false) }

    /** The permission prompt was answered no. [permanent]: Android will not ask again, so the person has to use Settings. */
    fun onCameraDenied(permanent: Boolean) {
        val where = if (permanent) " To use the camera, allow it in Settings > Apps > TOMS > Permissions." else ""
        _state.update { it.copy(wantsCamera = false, cameraNote = "The camera is not allowed for TOMS. You can type the code instead.$where") }
    }

    /** The scanner closed without a code. [missingPermission] is the library's own flag for a camera refusal. */
    fun onScanCancelled(missingPermission: Boolean) {
        if (missingPermission) onCameraDenied(permanent = false) else _state.update { it.copy(wantsCamera = false) }
    }

    fun onScanned(text: String) {
        if (_state.value.step != EnrolStep.Choose) return
        when (val parsed = EnrolQr.parse(text, policy)) {
            QrParse.Invalid -> _state.update { it.copy(wantsCamera = false, message = "That is not a TOMS enrolment code.") }
            is QrParse.Ok -> askToConfirm(parsed.server, parsed.code)
        }
    }

    /** The typed path. [serverText] is used only when no server address is stored. */
    fun submitTyped(codeText: String, serverText: String) {
        if (_state.value.step != EnrolStep.Choose) return
        val code = PairingCode.parse(codeText)
        if (code == null) {
            _state.update { it.copy(message = "That code is not in the right form. It is 12 letters and digits, like ABCD-EFGH-JKMN.") }
            return
        }
        val stored = config.serverUrl.value
        val server = if (stored.isNotBlank()) EnrolQr.parseServer(stored, policy) ?: EnrolQr.parseTypedServer(serverText, policy)
        else EnrolQr.parseTypedServer(serverText, policy)
        if (server == null) {
            _state.update {
                it.copy(message = if (policy.allowHttp) "Enter the server address, like https://toms.example.com." else "Enter the server address. It must start with https://.")
            }
            return
        }
        askToConfirm(server, code)
    }

    private fun askToConfirm(server: ServerAddress, code: String) {
        pendingCode = code
        pendingServer = server
        val current = config.serverUrl.value
        val currentServer = if (current.isBlank()) null else EnrolQr.parseServer(current, ServerPolicy(allowHttp = true))
        val switching = when {
            current.isBlank() -> null
            currentServer == null -> current
            currentServer.sameServerAs(server) -> null
            else -> currentServer.hostForDisplay
        }
        _state.update { it.copy(step = EnrolStep.Confirm, confirm = EnrolConfirm(server, switching), message = null, wantsCamera = false) }
    }

    fun cancel() {
        clearPending()
        _state.update { it.copy(step = EnrolStep.Choose, confirm = null) }
    }

    /** The person tapped Enrol. This is the first moment anything goes to the network. */
    fun confirm() {
        val server = pendingServer
        val code = pendingCode
        if (_state.value.step != EnrolStep.Confirm || server == null || code == null) return
        _state.update { it.copy(step = EnrolStep.Working) }
        viewModelScope.launch {
            val result = try {
                pairing.pair(server, code, config.deviceId)
            } finally {
                clearPending()
            }
            when (result) {
                is PairResult.Failed -> _state.update { it.copy(step = EnrolStep.Choose, confirm = null, message = plainWords(result.why)) }
                is PairResult.Enrolled -> store(server, result.token)
            }
        }
    }

    /** Server first, so the card and fare download that the new token starts goes to the right place; undone if the token fails. */
    private fun store(server: ServerAddress, token: String) {
        val previous = config.serverUrl.value
        try {
            config.setServerUrl(server.url)
            config.setDeviceToken(token)
        } catch (_: Exception) {
            try { config.setServerUrl(previous) } catch (_: Exception) {}
            _state.update { it.copy(step = EnrolStep.Choose, confirm = null, message = "The phone could not save the enrolment. Nothing was changed.") }
            return
        }
        _state.update { it.copy(step = EnrolStep.Done, confirm = null, message = null, storedServer = server.url) }
    }

    private fun clearPending() {
        pendingCode = null
        pendingServer = null
    }

    override fun onCleared() = clearPending()

    companion object {
        fun plainWords(why: PairFailure): String = when (why) {
            PairFailure.Refused -> "That code did not work. Check it, or ask for a new one. A code works once and only for 10 minutes."
            PairFailure.AlreadyEnrolled ->
                "This phone is already enrolled, or its ID was revoked. Ask your administrator for help. A revoked phone needs a new ID, " +
                    "which means clearing this app's data in Android settings. That erases events not yet uploaded and the open shift."
            is PairFailure.TooMany ->
                if (why.retryAfterSeconds != null) "Too many tries from this connection. Wait ${why.retryAfterSeconds} seconds." else "Too many tries from this connection. Wait a minute."
            PairFailure.BadForm -> "That code is not in the right form."
            PairFailure.NoConnection -> "No connection to the server. Nothing was saved."
            PairFailure.Redirected -> "The server tried to send this phone somewhere else, so nothing was sent on. Nothing was saved."
            PairFailure.ServerError -> "The server had a problem. Nothing was saved. Try again in a moment."
            PairFailure.BadAnswer -> "The server's answer was not what this phone expected. Nothing was saved."
        }
    }
}
