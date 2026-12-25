package ph.toms.conductor.ui

import ph.toms.conductor.ui.layout.Boarding
import ph.toms.conductor.ui.layout.BoardingMeter
import ph.toms.conductor.ui.layout.LayoutTest
import ph.toms.conductor.ui.layout.LayoutVariant
import ph.toms.conductor.ui.layout.TapResultKind
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ph.toms.conductor.data.SavedTrip
import ph.toms.conductor.data.StartShiftResult
import ph.toms.conductor.data.InitialConfig
import ph.toms.conductor.data.TripRepository
import ph.toms.conductor.domain.Shift
import ph.toms.conductor.domain.ShiftSummary
import ph.toms.conductor.domain.ApprovedCards
import ph.toms.conductor.domain.BoardFlow
import ph.toms.conductor.domain.CalcMode
import ph.toms.conductor.domain.CardEvent
import ph.toms.conductor.domain.CardState
import ph.toms.conductor.domain.CardStateMachine
import ph.toms.conductor.domain.CollectList
import ph.toms.conductor.domain.GeoFix
import ph.toms.conductor.domain.GroupQuote
import ph.toms.conductor.domain.OpenTrip
import ph.toms.conductor.domain.PassengerTally
import ph.toms.conductor.domain.StopMatch
import ph.toms.conductor.domain.StopMatcher
import ph.toms.conductor.domain.TapDebouncer
import ph.toms.conductor.domain.TapResult
import ph.toms.conductor.domain.TomsConfig
import ph.toms.conductor.domain.Transition
import ph.toms.conductor.domain.Trip
import ph.toms.conductor.domain.TripRejection
import ph.toms.conductor.feedback.Cue
import ph.toms.conductor.feedback.Feedback
import ph.toms.conductor.location.LocationTracker
import ph.toms.conductor.nfc.CardRead
import ph.toms.conductor.settings.DeviceConfigStore
import ph.toms.conductor.settings.Handedness
import ph.toms.conductor.settings.SettingsStore
import ph.toms.conductor.domain.ConfigInfo
import ph.toms.conductor.domain.ServerConfig
import ph.toms.conductor.ble.ReturnMachineLink
import ph.toms.conductor.ble.RmConnectionState
import ph.toms.conductor.ble.RmEvent
import ph.toms.conductor.ble.RmKeyEnrolment
import ph.toms.conductor.ble.RmKeyStatus
import ph.toms.conductor.ble.RmReadIntake
import ph.toms.conductor.service.ShiftServiceController
import ph.toms.conductor.telemetry.DeviceStatusReporter
import ph.toms.conductor.ble.RmProtocol
import ph.toms.conductor.sync.CardRegistrySync
import ph.toms.conductor.sync.ConfigRefresh
import ph.toms.conductor.sync.ConfigRefresher
import ph.toms.conductor.sync.NO_SERVER_MESSAGE

enum class Tab { Board, Collect, Calc, More }

/** What the big result area on the Board shows after a tap. Cleared when the conductor starts the next group. */
sealed interface BoardResult {
    /** [state] is the card's state now, so the card on screen follows Paid and Return like any other trip. */
    data class Started(val trip: Trip, val state: CardState = CardState.ASSIGNED_UNPAID) : BoardResult
    data class Existing(val trip: Trip, val state: CardState) : BoardResult
    data class Refused(val message: String) : BoardResult

    /** The tap was accepted and is waiting for one fresh fix (the vehicle has been waiting at a stop,
     *  or there was no fix at all). Shown for a few seconds at most; the tap then completes as Started,
     *  or records without GPS on timeout. */
    object GettingLocation : BoardResult
}

/** What End Shift has to ask before it can close a shift. Built from the shift's own open trips. */
data class EndShiftPrompt(
    val shiftId: String,
    val shiftConductor: String,
    val unpaidCount: Int,
    val unpaidCentavos: Long,
    /** Paid trips whose card is still out. They stay open and carry into the next shift. */
    val paidOutCount: Int,
)

data class ConductorState(
    val shift: Shift? = null,
    /** An open shift of someone else, or on another vehicle or route. It must be ended before a new shift starts. */
    val blockedBy: Shift? = null,
    val endPrompt: EndShiftPrompt? = null,
    val ending: Boolean = false,
    val showSummary: Boolean = false,
    val summary: ShiftSummary? = null,
    /** Set when a shift has just been ended, so its figures are shown once before moving on. */
    val endedSummary: ShiftSummary? = null,
    val endedContinues: Boolean = false,
    /** The fares, stops and discounts in use. Empty until the server's have been downloaded. */
    val config: TomsConfig = TomsConfig.EMPTY,
    /** Which downloaded fares are loaded and when they arrived. Null while none are. */
    val configInfo: ConfigInfo? = null,
    /** Why the last attempt to download fares changed nothing, for the More screen. Null when it worked. */
    val configMessage: String? = null,
    /** True while no server address is set (a release build starts that way). Nothing is downloaded until one is. */
    val needsServer: Boolean = false,
    val tab: Tab = Tab.Board,
    val boardingStopId: String = "",
    val destinationStopId: String = "",
    val tally: PassengerTally = PassengerTally.starting(),
    val result: BoardResult? = null,
    val openTrips: List<OpenTrip> = emptyList(),
    val fix: GeoFix? = null,
    val nearestStop: StopMatch? = null,
    val calcMode: CalcMode = CalcMode.CHANGE,
    /** Fare shown in the calculator, in centavos. Set from a trip when the conductor opens Calc from Collect. */
    val calcDueCentavos: Int = 0,
    val handedness: Handedness = Handedness.Right,
    /** Keep the screen on while a shift is open; the conductor can allow dimming in the settings. */
    val keepScreenOn: Boolean = true,
    /** Which card reader the conductor picked, and what it says right now (see CardReaderManager). */
    val readerChoice: ph.toms.conductor.reader.ReaderChoice = ph.toms.conductor.reader.ReaderChoice.AUTO,
    /** Set when the foreground service was skipped (location and Bluetooth permissions both off). */
    val serviceNote: String? = null,
    val recentReads: List<CardRead> = emptyList(),
    /** On Collect, the trip of the card that was just tapped, so its row can be highlighted. */
    val focusTripId: String? = null,
    /** A short message for tabs other than Board, such as "Open Board to start a trip". */
    val notice: String? = null,
    /** Connection status to the exit Return Machine (RM) via BLE. */
    val rmConnection: RmConnectionState = RmConnectionState.Disconnected,
    /** Latest telemetry heartbeat received from the Return Machine. */
    val rmHeartbeat: RmProtocol.Heartbeat? = null,
    /** What the conductor reads about the Return Machine's signing key. Plain words, never a key. */
    val rmKeyStatus: RmKeyStatus = RmKeyStatus.NONE,
    /** Set when the pairing with the Return Machine is not secure enough or was refused; null when nothing is wrong. */
    val rmPairingNotice: RmKeyStatus? = null,
    /** True while the phone holds a pairing the Return Machine deleted: More offers to forget it. */
    val rmStaleBond: Boolean = false,
    /** A Return Machine found but not yet accepted by the conductor. */
    val rmCandidate: ph.toms.conductor.ble.RmMachineCandidate? = null,
    val rmRemembered: String? = null,
    /** True in a build that can switch survey layouts. */
    val layoutSwitch: Boolean = false,
    /** The layout on screen. Always [LayoutVariant.A] when [layoutSwitch] is false. */
    val layout: LayoutVariant = LayoutVariant.A,
    /** Variant D's lock: the passenger type and count stay for the next taps. */
    val keepType: Boolean = false,
) {
    val preview: GroupQuote? get() = BoardFlow.previewTotal(tally, boardingStopId, destinationStopId, config)

    /** A trip needs two stops to be priced. Without them no fare was ever published to this phone. */
    val faresLoaded: Boolean get() = config.stops.size >= 2

    /** What the Board and a refused tap say while there are no fares: the missing address first, since nothing can sync without it. */
    val noFaresMessage: String get() = if (needsServer) NO_SERVER_MESSAGE else NO_FARES_MESSAGE
}

/** What the Board says, and the tap shows, when no fares have been downloaded. A paid trip is not started. */
const val NO_FARES_MESSAGE = "No fares loaded. Connect and sync."

/** Shown when the shift foreground service was skipped: both permissions were off at shift start. */
const val SERVICE_NOTE =
    "Background protection is off. Allow location and Bluetooth in Android settings, then restart the shift."

/** Keeps the chosen stops when the new config still has them; otherwise the first stop, and the second as the destination. */
private fun TomsConfig.pickStops(boarding: String, destination: String): Pair<String, String> {
    val b = boarding.takeIf { stop(it) != null } ?: stops.firstOrNull()?.id ?: ""
    val d = destination.takeIf { stop(it) != null } ?: stops.getOrNull(1)?.id ?: stops.firstOrNull()?.id ?: ""
    return b to d
}

@HiltViewModel
class ConductorViewModel @Inject constructor(
    private val trips: TripRepository,
    private val location: LocationTracker,
    private val feedback: Feedback,
    private val settings: SettingsStore,
    private val deviceConfig: DeviceConfigStore,
    private val cardSync: CardRegistrySync,
    private val configRefresher: ConfigRefresher,
    private val rmLink: ReturnMachineLink,
    private val shiftService: ShiftServiceController = ShiftServiceController.None,
    private val statusReporter: DeviceStatusReporter,
    private val rmIntake: RmReadIntake,
    private val rmEnrolment: RmKeyEnrolment,
    initial: InitialConfig,
    private val layoutTest: LayoutTest = LayoutTest.Off,
) : ViewModel() {

    private val _state = MutableStateFlow(
        initial.config.pickStops("", "").let { (boarding, destination) ->
            ConductorState(
                handedness = settings.handedness.value,
                config = initial.config,
                boardingStopId = boarding,
                destinationStopId = destination,
                needsServer = deviceConfig.serverUrl.value.isBlank(),
                layoutSwitch = layoutTest.available,
                layout = if (layoutTest.available) settings.layout.value else LayoutVariant.A,
            )
        },
    )
    val state: StateFlow<ConductorState> = _state.asStateFlow()

    private val debouncer = TapDebouncer()
    private val meter = BoardingMeter()
    private val cardStates = HashMap<String, CardState>()
    private val tripByCard = HashMap<String, Trip>()

    /** Cards whose tap is still waiting for its tap-time fresh fix. A second tap of the same card
     *  inside that wait returns quietly: the first tap's result is about to appear, and without this
     *  guard both taps would pass the not-yet-updated card checks and start two trips. */
    private val pendingFreshFix = HashSet<String>()
    private var locationJob: Job? = null

    init {
        viewModelScope.launch {
            trips.loadApprovedCardList()?.let { cached ->
                if (cached.cards.isNotEmpty() || cached.statuses.isNotEmpty()) {
                    _state.update { it.copy(config = it.config.copy(approvedCards = ApprovedCards(cached.cards, cached.statuses, cached.serials, cached.labels))) }
                }
            }
            if (!deviceConfig.deviceToken.value.isNullOrBlank()) {
                syncApprovedCards()
            }
        }
        viewModelScope.launch { reloadCards() }
        viewModelScope.launch { settings.handedness.collect { h -> _state.update { it.copy(handedness = h) } } }
        viewModelScope.launch { settings.keepScreenOn.collect { on -> _state.update { it.copy(keepScreenOn = on) } } }
        if (layoutTest.available) viewModelScope.launch {
            settings.layout.collect { variant ->
                if (variant != _state.value.layout) meter.reset()
                // A lock must never stay on in a layout that does not show it.
                _state.update { it.copy(layout = variant, keepType = it.keepType && variant == LayoutVariant.D) }
            }
        }
        viewModelScope.launch { settings.readerChoice.collect { c -> _state.update { it.copy(readerChoice = c) } } }
        // The saved fares: what is on the phone now, and any copy a sync saves later, even one made by the background worker.
        viewModelScope.launch { trips.observeServerConfig().collect { saved -> if (saved != null) applyServerConfig(saved) } }
        // Enrolling a phone (a token appears), and starting the app with one, fetches the card list and the fares.
        viewModelScope.launch {
            deviceConfig.deviceToken.collect { tok ->
                if (!tok.isNullOrBlank()) {
                    syncApprovedCards()
                    refreshConfig()
                }
            }
        }
        // Setting the server address (or changing it) fetches the card list and the fares from the new place.
        viewModelScope.launch {
            deviceConfig.serverUrl.collect { url ->
                _state.update { it.copy(needsServer = url.isBlank()) }
                if (url.isNotBlank() && !deviceConfig.deviceToken.value.isNullOrBlank()) {
                    syncApprovedCards()
                    refreshConfig()
                }
            }
        }
        // Monitor Return Machine connection state, telemetry heartbeat, and incoming exit-tap requests
        viewModelScope.launch {
            rmLink.connectionState.collect { conn ->
                _state.update { it.copy(rmConnection = conn) }
                when (conn) {
                    is RmConnectionState.Connected -> {
                        rmIntake.onConnected(conn.deviceAddress)
                        rmEnrolment.onConnected(conn.deviceAddress)
                        syncFullCardSnapshotToRm()
                    }
                    RmConnectionState.Disconnected -> {
                        rmIntake.onDisconnected()
                        rmEnrolment.onDisconnected()
                    }
                    else -> {}
                }
            }
        }
        viewModelScope.launch { rmEnrolment.status.collect { s -> _state.update { it.copy(rmKeyStatus = s) } } }
        viewModelScope.launch { rmLink.pairingNotice.collect { n -> _state.update { it.copy(rmPairingNotice = n) } } }
        viewModelScope.launch { rmLink.machineCandidate.collect { c -> _state.update { it.copy(rmCandidate = c) } } }
        viewModelScope.launch { rmLink.rememberedMachine.collect { a -> _state.update { it.copy(rmRemembered = a) } } }
        viewModelScope.launch { rmLink.staleBond.collect { stale -> _state.update { it.copy(rmStaleBond = stale) } } }
        viewModelScope.launch {
            rmLink.lastHeartbeat.collect { hb ->
                hb?.let(rmIntake::onHeartbeat)
                _state.update { it.copy(rmHeartbeat = hb) }
            }
        }
        viewModelScope.launch {
            rmLink.events.collect { event ->
                when (event) {
                    is RmEvent.PaidCheckReceived -> {
                        rmIntake.onPaidCheck(event.checkSeq, event.layout)
                        handleTerminalPaidCheck(event.checkSeq, event.uidHex)
                    }
                    is RmEvent.CardReadReceived -> {
                        rmIntake.onCardRead(event.read)
                        val read = CardRead(event.read.uidHex, listOf("PN532"), event.read.timestamp * 1000L)
                        _state.update { it.copy(recentReads = (listOf(read) + it.recentReads).take(30)) }
                    }
                    else -> {}
                }
            }
        }
    }

    /**
     * Switches to the downloaded fares. Trips already made keep the fare and version they were made with; only
     * trips started from now on are priced with these. The approved cards are not part of the fares, so they stay.
     */
    private fun applyServerConfig(saved: ServerConfig) = _state.update { s ->
        val config = saved.applyTo(s.config)
        val (boarding, destination) = config.pickStops(s.boardingStopId, s.destinationStopId)
        s.copy(config = config, configInfo = saved.info(), boardingStopId = boarding, destinationStopId = destination)
    }

    /** Asks the server for this phone's fares. A failed or empty answer changes nothing: the saved fares stay in use. */
    fun refreshConfig() {
        // No server address: nothing is asked of the network, and the Board already says what to do.
        if (_state.value.needsServer) return
        viewModelScope.launch {
            // refreshSafely turns every failure into a message but lets cancellation through, so a closed screen stops this.
            val message = when (val r = configRefresher.refreshSafely()) {
                is ConfigRefresh.Updated -> null
                is ConfigRefresh.Kept -> r.reason
            }
            _state.update { it.copy(configMessage = message) }
        }
    }

    // ---- Return Machine BLE integration

    /** Removes the phone's old pairing with the Return Machine, after the machine cleared its own (firmware/PROTOCOL.md 8.7). */
    fun forgetOldPairing() {
        viewModelScope.launch { rmLink.forgetStalePairing() }
    }

    fun confirmMachine() = rmLink.confirmMachine()
    fun rejectMachine() = rmLink.rejectMachine()
    fun changeMachine() = rmLink.changeMachine()

    fun startBleScanning() = rmLink.startScanning()
    fun stopBleScanning() = rmLink.stopScanning()

    /**
     * Resolves an instant exit tap query (`paid_check`) received from the Return Machine over BLE.
     * Checks the local CardStateMachine and writes the payment verdict to `paid_reply`.
     */
    private fun handleTerminalPaidCheck(checkSeq: Long, uidHex: String) {
        val key = ApprovedCards.normalizeUid(uidHex)
        val isApproved = _state.value.config.approvedCards.cardUuidFor(key) != null
        val trip = tripByCard[key]
        val current = cardStates[key] ?: CardState.AVAILABLE

        val verdict = when {
            !isApproved -> RmProtocol.VERDICT_UNKNOWN
            current == CardState.ASSIGNED_PAID -> {
                trip?.let { apply(it.id, CardEvent.RETURNED_AT_TERMINAL) }
                RmProtocol.VERDICT_OK
            }
            current == CardState.ASSIGNED_UNPAID -> {
                trip?.let { apply(it.id, CardEvent.RETURNED_AT_TERMINAL) }
                RmProtocol.VERDICT_UNPAID
            }
            current == CardState.RETURNED_UNPAID -> {
                feedback.play(Cue.Refused)
                RmProtocol.VERDICT_UNPAID
            }
            current == CardState.RETURNED || current == CardState.AVAILABLE -> {
                RmProtocol.VERDICT_ALREADY_RETURNED
            }
            else -> RmProtocol.VERDICT_UNPAID
        }
        rmLink.sendPaidReply(checkSeq, verdict)
        rmIntake.onPaidReplySent(checkSeq)
    }

    private fun syncFullCardSnapshotToRm() {
        val entries = cardStates.map { (uid, state) ->
            RmProtocol.StateEntry(uid, RmProtocol.cardStateToStatus(state))
        }
        rmLink.sendStateUpdate(
            tableVersion = System.currentTimeMillis(),
            snapshot = true,
            entries = entries,
        )
    }

    /** Reads card states and each card's newest trip back from the database. */
    private suspend fun reloadCards() {
        cardStates.clear()
        tripByCard.clear()
        cardStates.putAll(trips.loadCardStates())
        trips.loadTrips().forEach { t ->
            // Newest trip per card wins; loadTrips returns newest first.
            tripByCard.putIfAbsent(t.nfcUid, t)
        }
        refreshOpen()
    }

    // ---- shifts

    /** Who is signed in. Written on every closing event as the person who ended the shift. */
    private var actor: String = ""
    private var pendingStart: Triple<String, String, String>? = null

    /**
     * Opens the shift for this conductor, vehicle and route, or resumes the open one. If another shift is
     * still open, the shift is not started: its End Shift prompt is shown first, so its unpaid trips are asked about.
     */
    fun startShift(conductor: String, vehicleId: String, routeId: String) {
        actor = conductor.trim()
        pendingStart = Triple(conductor, vehicleId, routeId)
        viewModelScope.launch { applyStart(trips.startShift(conductor, vehicleId, routeId)) }
    }

    private suspend fun applyStart(result: StartShiftResult) {
        when (result) {
            is StartShiftResult.Started -> {
                val note = if (shiftService.startForShift(result.shift.vehicleId, result.shift.routeId)) null else SERVICE_NOTE
                statusReporter.start(result.shift.id) { _state.value.fix }
                rmLink.startScanning()
                _state.update { it.copy(shift = result.shift, blockedBy = null, endPrompt = null, serviceNote = note, keepType = false) }
            }
            is StartShiftResult.Resumed -> {
                val note = if (shiftService.startForShift(result.shift.vehicleId, result.shift.routeId)) null else SERVICE_NOTE
                statusReporter.start(result.shift.id) { _state.value.fix }
                rmLink.startScanning()
                _state.update { it.copy(shift = result.shift, blockedBy = null, endPrompt = null, serviceNote = note, keepType = false) }
            }
            is StartShiftResult.NeedsEnding -> {
                val prompt = promptFor(result.open)
                _state.update { it.copy(shift = null, blockedBy = result.open, endPrompt = prompt) }
            }
        }
    }

    private suspend fun promptFor(shift: Shift): EndShiftPrompt {
        val open: List<SavedTrip> = trips.openTripsOf(shift.id)
        val unpaid = open.filter { it.cardState == CardState.ASSIGNED_UNPAID || it.cardState == CardState.RETURNED_UNPAID }
        return EndShiftPrompt(
            shiftId = shift.id,
            shiftConductor = shift.conductor,
            unpaidCount = unpaid.size,
            unpaidCentavos = unpaid.sumOf { it.trip.fareCentavos.toLong() },
            paidOutCount = open.count { it.cardState == CardState.ASSIGNED_PAID },
        )
    }

    fun requestEndShift() {
        val shift = _state.value.shift ?: return
        viewModelScope.launch { _state.update { it.copy(endPrompt = promptFor(shift)) } }
    }

    /** "Go back and collect": closes the prompt and opens Collect. Nothing is changed. */
    fun goBackToCollect() = _state.update { it.copy(endPrompt = null, showSummary = false, tab = Tab.Collect, notice = null, focusTripId = null) }

    fun dismissEndPrompt() = _state.update { it.copy(endPrompt = null) }

    /** Gives up starting a shift that is blocked by an open one. The conductor goes back to choosing a vehicle. */
    fun abandonBlockedStart() {
        pendingStart = null
        _state.update { it.copy(blockedBy = null, endPrompt = null) }
    }

    /**
     * Ends the shift the prompt is about. With [writeOff], each unpaid trip is written off and its card released
     * first; the write-off is recorded as a write-off, never as a terminal return. Ignored while already ending,
     * so a double tap cannot end twice.
     */
    fun confirmEndShift(writeOff: Boolean) {
        val prompt = _state.value.endPrompt ?: return
        if (_state.value.ending) return
        _state.update { it.copy(ending = true) }
        viewModelScope.launch {
            if (writeOff) {
                trips.openTripsOf(prompt.shiftId)
                    .filter { it.cardState == CardState.ASSIGNED_UNPAID || it.cardState == CardState.RETURNED_UNPAID }
                    .forEach { trips.writeOffAndRelease(prompt.shiftId, it.trip.id, actor) }
            }
            val summary = trips.endShift(prompt.shiftId, actor)
            reloadCards()
            val wasBlocked = _state.value.blockedBy != null
            meter.reset()
            _state.update {
                it.copy(
                    ending = false, endPrompt = null, showSummary = false, summary = null,
                    shift = if (wasBlocked) it.shift else null,
                    blockedBy = null,
                    endedSummary = summary,
                    endedContinues = wasBlocked,
                    keepType = false,
                )
            }
            if (wasBlocked) {
                pendingStart?.let { (c, v, r) -> applyStart(trips.startShift(c, v, r)) }
            } else {
                statusReporter.stop(prompt.shiftId)
                shiftService.stop()
                rmLink.stopScanning()
                rmLink.disconnect()
            }
        }
    }

    fun acknowledgeEnded() = _state.update { it.copy(endedSummary = null, endedContinues = false) }

    fun openSummary() {
        val shift = _state.value.shift ?: return
        viewModelScope.launch { _state.update { it.copy(summary = trips.summaryFor(shift.id), showSummary = true) } }
    }

    fun closeSummary() = _state.update { it.copy(showSummary = false) }

    // ---- navigation and board choices

    fun selectTab(tab: Tab) = _state.update { it.copy(tab = tab, notice = null, focusTripId = null) }
    fun selectDestination(id: String) = _state.update { it.copy(destinationStopId = id, result = null) }
    fun selectBoarding(id: String) = _state.update { it.copy(boardingStopId = id) }

    /** Each tap adds one passenger of that type. Starting a new group clears the last result. */
    fun addPassenger(categoryId: String?) = _state.update {
        val base = if (it.result != null) PassengerTally() else it.tally
        // A changed group is no longer the kept one, so variant D's lock goes off.
        it.copy(tally = base.add(categoryId), result = null, keepType = false)
    }

    fun clearPassengers() {
        if (layoutTest.available) meter.clearUsed()
        _state.update { it.copy(tally = PassengerTally(), result = null, keepType = false) }
    }

    // ---- the survey layouts

    fun setLayout(value: LayoutVariant) {
        if (layoutTest.available) settings.setLayout(value)
    }

    fun setKeepType(on: Boolean) = _state.update { it.copy(keepType = on && it.layout == LayoutVariant.D && it.tally.total > 0) }

    /** A Board control was pressed while building a boarding. */
    fun boardPress() {
        if (layoutTest.available) meter.press(System.currentTimeMillis())
    }

    fun usabilityCsv(): String = layoutTest.log.csv()

    private fun logTap(boarding: Boarding?, tapAtMillis: Long, result: TapResultKind) {
        if (boarding == null) return
        layoutTest.log.record(_state.value.layout, layoutTest.appVersion, tapAtMillis, boarding, result)
        if (result != TapResultKind.STARTED) meter.giveBack(boarding)
    }
    fun dismissResult() = _state.update { it.copy(result = null) }

    fun setHandedness(value: Handedness) = settings.setHandedness(value)

    /** Keep the screen on while a shift is open; off lets it dim normally. */
    fun setKeepScreenOn(value: Boolean) = settings.setKeepScreenOn(value)

    fun setReaderChoice(value: ph.toms.conductor.reader.ReaderChoice) = settings.setReaderChoice(value)

    // ---- the tap

    fun onCardRead(read: CardRead) {
        val s0 = _state.value
        _state.update { it.copy(recentReads = (listOf(read) + it.recentReads).take(30)) }
        if (!debouncer.accept(read.uidHex, read.readAtMillis)) return

        val key = ApprovedCards.normalizeUid(read.uidHex)

        // A tap of this card is already being processed (waiting for its fresh fix); the first tap
        // will show its result on the Board shortly.
        if (key in pendingFreshFix) return

        // A trip is only ever started from the Board. Elsewhere a tap finds the card's trip, or says why not,
        // so a stray tap while collecting cannot create a trip for whatever group was left on the Board.
        if (s0.tab != Tab.Board) {
            val trip = tripByCard[key]
            if (trip != null && (cardStates[key] ?: CardState.AVAILABLE) != CardState.AVAILABLE) {
                feedback.play(Cue.Opened)
                _state.update { it.copy(focusTripId = trip.id, notice = null) }
            } else {
                feedback.play(Cue.Refused)
                _state.update { it.copy(focusTripId = null, notice = "Open Board to start a trip") }
            }
            return
        }

        val boarding = if (layoutTest.available) meter.take() else null

        // Every trip belongs to a shift, so no trip is started until one is open.
        val shiftId = s0.shift?.id ?: return refuse("No shift open").also { logTap(boarding, read.readAtMillis, TapResultKind.REFUSED) }

        // No fares were ever downloaded, so a new trip could only be charged from invented numbers. It is refused.
        // A card that is already out still shows its trip, because that charges nobody.
        if (!s0.faresLoaded && (cardStates[key] ?: CardState.AVAILABLE) == CardState.AVAILABLE) {
            refuse(s0.noFaresMessage)
            return logTap(boarding, read.readAtMillis, TapResultKind.REFUSED)
        }

        // Only a trip about to START needs a location; a card already on a trip just shows its trip.
        // TripFactory drops a stale fix from the trip, and while the vehicle waits at a stop no new fix
        // arrives (the 5 m update distance never triggers) — after a cold start there may be none at
        // all. Either way, take one fresh fix at tap time, briefly; if none comes in time, the trip is
        // still recorded — just without GPS, as before.
        val fixUsable = s0.fix != null && !StopMatcher.isStale(s0.fix, read.readAtMillis)
        val cardAvailable = (cardStates[key] ?: CardState.AVAILABLE) == CardState.AVAILABLE
        if (cardAvailable && !fixUsable) {
            pendingFreshFix.add(key)
            _state.update { it.copy(result = BoardResult.GettingLocation) }
            viewModelScope.launch {
                val fresh = try {
                    location.freshFix(nowMillis = read.readAtMillis)
                } finally {
                    pendingFreshFix.remove(key)
                }
                startTap(read, s0, key, shiftId, fresh ?: s0.fix, boarding)
            }
        } else {
            viewModelScope.launch { startTap(read, s0, key, shiftId, s0.fix, boarding) }
        }
    }

    /** Prices and records the tap, with the freshest fix the phone had for it. The conductor's choices
     *  are the ones on screen when the card was read, not whatever changed during the fix wait. */
    private suspend fun startTap(read: CardRead, s0: ConductorState, key: String, shiftId: String, fix: GeoFix?, boarding: Boarding?) {
        val result = BoardFlow.handleTap(
            nfcUid = read.uidHex,
            passengers = s0.tally,
            boardingStopId = s0.boardingStopId,
            destinationStopId = s0.destinationStopId,
            config = s0.config,
            stateOf = { cardStates[it] ?: CardState.AVAILABLE },
            tripFor = { tripByCard[it] },
            newTripId = { UUID.randomUUID().toString() },
            nowMillis = read.readAtMillis,
            fix = fix,
        )
        logTap(
            boarding, read.readAtMillis,
            when (result) {
                is TapResult.Started -> TapResultKind.STARTED
                is TapResult.Existing -> TapResultKind.EXISTING
                else -> TapResultKind.REFUSED
            },
        )
        when (result) {
            is TapResult.Started -> {
                cardStates[key] = result.cardState
                tripByCard[key] = result.trip
                feedback.play(Cue.Done)
                // The result card now carries the group, so the next group starts fresh (one regular, the
                // common case). The destination stays: the next passengers usually go to the same place.
                // With variant D's lock on, the group stays for the next card instead.
                _state.update { it.copy(result = BoardResult.Started(result.trip), tally = if (it.keepType) it.tally else PassengerTally.starting()) }
                refreshOpen()
                rmLink.sendStateUpdate(
                    tableVersion = System.currentTimeMillis(),
                    snapshot = false,
                    entries = listOf(RmProtocol.StateEntry(key, RmProtocol.cardStateToStatus(result.cardState))),
                )
                viewModelScope.launch { trips.recordTrip(result.trip, result.cardState, read.readAtMillis, shiftId) }
            }
            is TapResult.Existing -> {
                feedback.play(Cue.Opened)
                _state.update { it.copy(result = BoardResult.Existing(result.trip, result.cardState)) }
            }
            is TapResult.UnknownCard -> refuse("Card not recognised")
            is TapResult.CardBlocked -> refuse(blockedCardText(result.status))
            is TapResult.NeedsAttention -> refuse(
                if (result.cardState == CardState.LOST) "Card marked lost. See Collect." else "Unpaid return. See Collect.",
            )
            is TapResult.Invalid -> refuse(reasonText(result.reason))
        }
    }

    /** What the conductor reads when a card that the office has taken out of service is tapped. */
    private fun blockedCardText(status: String): String = when (status) {
        "lost" -> "Card reported lost. Keep it and tell the office."
        "retired" -> "Card retired. Do not use."
        "suspended" -> "Card suspended. Do not use."
        else -> "Card not in service."
    }

    private fun refuse(message: String) {
        feedback.play(Cue.Refused)
        _state.update { it.copy(result = BoardResult.Refused(message)) }
    }

    // ---- collect

    fun markPaid(tripId: String) = apply(tripId, CardEvent.MARK_PAID)
    fun returnCard(tripId: String) = apply(tripId, CardEvent.RETURNED_AT_TERMINAL)

    /** Marks the trip's card lost after the confirm step. The trip stays open and the card stays lost
     *  until reconciliation; the state machine refuses to mark anything but a card still on a trip. */
    fun markLost(tripId: String) = apply(tripId, CardEvent.MARK_LOST)

    /** Trips whose late payment is being written, so nothing else acts on them until it is done. */
    private val recordingPaid = HashSet<String>()

    /**
     * "Paid now" on a card that came back unpaid, after the confirm step. The screen and the Return Machine are told only once
     * the payment is stored, and the machine gets the same alarm clear as for "Clear alarm".
     */
    fun paidAfterReturn(tripId: String) {
        val key = tripByCard.values.firstOrNull { it.id == tripId }?.nfcUid ?: return
        if (!recordingPaid.add(tripId)) return
        viewModelScope.launch {
            if (trips.recordPaidAfterReturn(tripId, actor)) {
                rmLink.sendAlarmClear()
                cardStates[key] = CardState.AVAILABLE
                tripByCard.remove(key)
                feedback.play(Cue.Done)
                rmLink.sendStateUpdate(
                    tableVersion = System.currentTimeMillis(),
                    snapshot = false,
                    entries = listOf(RmProtocol.StateEntry(key, RmProtocol.cardStateToStatus(CardState.AVAILABLE))),
                )
                showOnResult(tripId, CardState.AVAILABLE)
                refreshOpen()
            } else {
                feedback.play(Cue.Refused)
            }
            recordingPaid.remove(tripId)
        }
    }

    /**
     * If the result on screen is this trip, show what just happened to it. Both a trip just started and one opened by tapping
     * its card are shown, so Paid and Return always show on the Board.
     */
    private fun showOnResult(tripId: String, state: CardState) = _state.update {
        val shown = it.result
        it.copy(
            result = when {
                shown is BoardResult.Started && shown.trip.id == tripId -> shown.copy(state = state)
                shown is BoardResult.Existing && shown.trip.id == tripId -> shown.copy(state = state)
                else -> shown
            },
        )
    }

    fun clearAlarm(tripId: String) {
        if (tripId in recordingPaid) return
        rmLink.sendAlarmClear()
        apply(tripId, CardEvent.CONDUCTOR_RESOLVE)
    }

    private fun apply(tripId: String, event: CardEvent) {
        val trip = tripByCard.values.firstOrNull { it.id == tripId } ?: return
        val key = trip.nfcUid
        val current = cardStates[key] ?: return
        when (val t = CardStateMachine.apply(current, event)) {
            is Transition.Ok -> {
                // A paid card that comes back is free again straight away: there is no separate "release"
                // step for the conductor. Both changes are recorded, in order, so the server sees the return.
                val steps = mutableListOf(t.state)
                if (t.state == CardState.RETURNED) {
                    (CardStateMachine.apply(t.state, CardEvent.RELEASE_RETURNED) as? Transition.Ok)?.let { steps += it.state }
                }
                val finalState = steps.last()
                cardStates[key] = finalState
                if (finalState == CardState.AVAILABLE) tripByCard.remove(key)
                feedback.play(Cue.Done)
                rmLink.sendStateUpdate(
                    tableVersion = System.currentTimeMillis(),
                    snapshot = false,
                    entries = listOf(RmProtocol.StateEntry(key, RmProtocol.cardStateToStatus(finalState))),
                )
                showOnResult(tripId, steps.first())
                refreshOpen()
                // Tagged with the shift open now, so a payment counts in the shift where it happens.
                val shiftId = _state.value.shift?.id
                viewModelScope.launch {
                    steps.forEach { trips.recordCardState(key, trip.cardUuid, trip.id, it, System.currentTimeMillis(), shiftId) }
                }
            }
            is Transition.Rejected -> feedback.play(Cue.Refused)
        }
    }

    private fun refreshOpen() {
        val open = tripByCard.values.map { OpenTrip(it, cardStates[it.nfcUid] ?: CardState.AVAILABLE) }
        _state.update { it.copy(openTrips = CollectList.of(open)) }
    }

    // ---- calculator

    fun setCalcMode(mode: CalcMode) = _state.update { it.copy(calcMode = mode) }

    /** Opens Calc already showing this trip's fare, so the conductor only picks the bill. */
    fun openCalcFor(trip: Trip) = _state.update { it.copy(tab = Tab.Calc, calcMode = CalcMode.CHANGE, calcDueCentavos = trip.fareCentavos) }

    fun openCalcForBoard() = _state.update {
        it.copy(tab = Tab.Calc, calcMode = CalcMode.CHANGE, calcDueCentavos = it.preview?.totalCentavos ?: 0)
    }

    // ---- approved cards (uploads, enrollment and the server URL are in SyncViewModel)

    fun syncApprovedCards() {
        if (_state.value.needsServer) return
        viewModelScope.launch {
            // Only a successful answer changes the list. A failed fetch (no signal, server down) leaves the saved
            // list alone, so the conductor keeps working. An answer with no cards is real: every card was taken
            // out of service, and the phone must stop accepting them.
            cardSync.fetchApprovedCards()
                .onSuccess { list ->
                    trips.saveApprovedCardList(list)
                    _state.update {
                        it.copy(config = it.config.copy(approvedCards = ApprovedCards(list.cards, list.statuses, list.serials, list.labels)))
                    }
                }
        }
    }

    // ---- location

    fun startLocation() {
        if (locationJob?.isActive == true) return
        locationJob = viewModelScope.launch {
            location.fixes().collect { fix ->
                val match = StopMatcher.nearest(fix, _state.value.config.stops, System.currentTimeMillis())
                _state.update { it.copy(fix = fix, nearestStop = match) }
            }
        }
    }

    fun stopLocation() {
        locationJob?.cancel()
        locationJob = null
    }

    fun useNearestAsBoarding() {
        _state.value.nearestStop?.let { m -> _state.update { it.copy(boardingStopId = m.stop.id) } }
    }

    private fun reasonText(reason: TripRejection) = when (reason) {
        TripRejection.NO_PASSENGERS -> "Add a passenger first"
        TripRejection.GROUP_TOO_LARGE -> "Too many passengers for one card"
        TripRejection.UNKNOWN_STOP -> "Choose a destination"
        TripRejection.UNKNOWN_CATEGORY -> "That passenger type is not available"
        TripRejection.UNKNOWN_CARD -> "Card not recognised"
        TripRejection.CARD_NOT_AVAILABLE -> "Card is in use"
        TripRejection.OVERRIDE_NEEDS_REASON, TripRejection.INVALID_OVERRIDE_FARE -> "Fare could not be set"
    }
}
