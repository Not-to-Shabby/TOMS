package ph.toms.conductor.ui

import androidx.compose.material3.TextButton
import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.os.Build
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.awaitCancellation
import ph.toms.conductor.ble.RmConnectionState
import ph.toms.conductor.domain.CalcMode
import ph.toms.conductor.domain.StopMatcher
import ph.toms.conductor.reader.CardReaderManager
import ph.toms.conductor.reader.toCardRead
import ph.toms.conductor.service.BatteryOptimization
import ph.toms.conductor.settings.Handedness
import ph.toms.conductor.sync.UplinkState
import ph.toms.conductor.ui.layout.LayoutVariant
import ph.toms.conductor.ui.theme.BigButton
import ph.toms.conductor.ui.theme.Gap
import ph.toms.conductor.ui.theme.QuietButton
import ph.toms.conductor.ui.theme.Status
import ph.toms.conductor.ui.theme.StatusChip
import ph.toms.conductor.ui.theme.TomsColors
import ph.toms.conductor.ui.theme.TouchTarget

@Composable
fun ConductorApp(
    vm: ConductorViewModel,
    syncVm: SyncViewModel,
    historyVm: ShiftHistoryViewModel,
    readers: CardReaderManager,
    header: String,
    state: ConductorState,
    sync: SyncState,
    onSignOut: () -> Unit = {},
    onEnrol: () -> Unit = {},
) {
    val activity = LocalContext.current as Activity
    val lifecycleOwner = LocalLifecycleOwner.current
    val reader by readers.summary.collectAsState()
    val shiftOpen = state.shift != null
    val historyState by historyVm.state.collectAsState()

    // Read cards only while the screen is in use: reader mode (and the USB reader) is switched off in the background.
    // Which reader reads, and the one stream of taps, is the CardReaderManager's; the boarding logic below sees only the taps.
    LaunchedEffect(lifecycleOwner) {
        readers.bindActivity(activity)
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            readers.start()
            try {
                readers.taps.collect { vm.onCardRead(it.toCardRead()) }
            } finally {
                readers.stop()
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) vm.startLocation()
    }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val granted = ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (granted) vm.startLocation() else permission.launch(Manifest.permission.ACCESS_FINE_LOCATION)
            try { awaitCancellation() } finally { if (!shiftOpen) vm.stopLocation() }
        }
    }

    val btLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        if (grants.values.all { it }) vm.startBleScanning()
    }
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val hasScan = ContextCompat.checkSelfPermission(activity, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                val hasConnect = ContextCompat.checkSelfPermission(activity, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                if (hasScan && hasConnect) {
                    vm.startBleScanning()
                } else {
                    btLauncher.launch(arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT))
                }
            } else {
                vm.startBleScanning()
            }
            try { awaitCancellation() } finally { if (!shiftOpen) vm.stopBleScanning() }
        }
    }

    // While a shift is open the foreground service holds the process, so GPS and the Return Machine
    // link keep running with the screen off; stopping them here would kill every fix and scan.
    // Without a shift the app behaves like before: everything stops when the screen is left.

    // Android 13+ needs the notification permission for the shift's foreground-service notification.
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(shiftOpen) {
        if (shiftOpen && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // Keep the screen on while the shift runs, unless the conductor allowed dimming in the settings.
    val keepScreenOn = state.keepScreenOn
    LaunchedEffect(shiftOpen, keepScreenOn) {
        if (shiftOpen && keepScreenOn) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // The system's battery-optimization exemption: asked once, in plain words first, and a refusal
    // simply carries on (the periodic upload worker still runs, just with less Doze protection).
    var askBattery by remember { mutableStateOf(shiftOpen && BatteryOptimization.shouldAsk(activity)) }
    if (askBattery) {
        AlertDialog(
            onDismissRequest = { askBattery = false },
            title = { ph.toms.conductor.reader.ReaderKeyGuard(); Text("Allow background running?") },
            text = {
                Text(
                    "Android stops apps to save battery. Allowing TOMS to run in the background keeps GPS " +
                        "and the Return Machine link working during the whole shift, even with the screen off. " +
                        "You can change this later in Android settings.",
                    style = MaterialTheme.typography.bodyLarge,
                )
            },
            confirmButton = {
                BigButton("Allow", {
                    BatteryOptimization.markAsked(activity)
                    askBattery = false
                    // A work profile may have no handler for this settings screen (its admin limits which system apps exist
                    // there); carrying on without the exemption is the same as the conductor saying "Not now".
                    try {
                        activity.startActivity(BatteryOptimization.requestIntent(activity))
                    } catch (_: ActivityNotFoundException) {
                    }
                })
            },
            dismissButton = {
                QuietButton("Not now", {
                    // Refusal is handled by carrying on; the prompt is not shown again.
                    BatteryOptimization.markAsked(activity)
                    askBattery = false
                })
            },
        )
    }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            syncVm.uplinkRestored.collect {
                if (!sync.needsServer && sync.isEnrolled) {
                    vm.syncApprovedCards()
                    vm.refreshConfig()
                }
            }
        }
    }

    state.endPrompt?.let { prompt ->
        EndShiftDialog(
            prompt = prompt,
            forPreviousShift = state.blockedBy != null,
            busy = state.ending,
            onGoBack = vm::goBackToCollect,
            onWriteOff = { vm.confirmEndShift(writeOff = true) },
            onEnd = { vm.confirmEndShift(writeOff = false) },
            onCancel = if (state.blockedBy != null) vm::abandonBlockedStart else vm::dismissEndPrompt,
        )
    }
    state.rmCandidate?.let { machine ->
        AlertDialog(
            // Only an answer closes it: a stray tap must not decide which machine the phone trusts.
            onDismissRequest = {},
            title = { ph.toms.conductor.reader.ReaderKeyGuard(); Text("Is this your Return Machine?") },
            text = { Text("Check that the screen on your Return Machine shows the name ${machine.name}.") },
            confirmButton = { TextButton(onClick = vm::confirmMachine) { Text("Yes, pair") } },
            dismissButton = { TextButton(onClick = vm::rejectMachine) { Text("No") } },
        )
    }
    state.endedSummary?.let { ShiftEndedDialog(it, state.config, state.endedContinues, vm::acknowledgeEnded) }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        StatusStrip(header, reader, state, sync, layoutLabel = state.layout.takeIf { it != LayoutVariant.A }?.let { "Layout ${it.name}" })
        Box(Modifier.weight(1f).fillMaxWidth().padding(top = 8.dp)) {
            // Shift history replaces the tab content while it is open; Back or its own Back button closes it.
            if (historyState.visible) {
                ShiftHistoryScreen(historyVm)
                return@Box
            }
            val summary = state.summary
            val shift = state.shift
            if (state.showSummary && summary != null && shift != null) {
                ShiftSummaryScreen(
                    summary = summary,
                    config = state.config,
                    conductor = shift.conductor,
                    startedAtMillis = shift.startedAtMillis,
                    nowMillis = System.currentTimeMillis(),
                    onEndShift = vm::requestEndShift,
                    onBack = vm::closeSummary,
                )
                return@Box
            }
            when (state.tab) {
                Tab.Board -> BoardScreen(
                    state = state,
                    onFromTo = { from, id -> if (from) vm.selectBoarding(id) else vm.selectDestination(id) },
                    onAdd = vm::addPassenger,
                    onClear = vm::clearPassengers,
                    onPaid = { vm.markPaid(it.id) },
                    onCalc = vm::openCalcFor,
                    onReturn = { vm.returnCard(it.id) },
                    onClearAlarm = { vm.clearAlarm(it.id) },
                    onPaidNow = { vm.paidAfterReturn(it.id) },
                    onLost = { vm.markLost(it.id) },
                    onUseNearest = vm::useNearestAsBoarding,
                    onCalcPreview = vm::openCalcForBoard,
                    onRetry = vm::refreshConfig,
                    variant = state.layout,
                    onKeepType = vm::setKeepType,
                    onPress = vm::boardPress,
                )
                Tab.Collect -> CollectScreen(
                    state = state,
                    onPaid = { vm.markPaid(it.id) },
                    onCalc = vm::openCalcFor,
                    onReturn = { vm.returnCard(it.id) },
                    onClearAlarm = { vm.clearAlarm(it.id) },
                    onPaidNow = { vm.paidAfterReturn(it.id) },
                    onLost = { vm.markLost(it.id) },
                    variant = state.layout,
                )
                Tab.Calc -> CalcScreen(state = state, onMode = vm::setCalcMode)
                Tab.More -> MoreScreen(
                    state = state,
                    sync = sync,
                    onHand = vm::setHandedness,
                    onKeepScreenOn = vm::setKeepScreenOn,
                    onServerUrl = { syncVm.updateServerUrl(it) },
                    checkServerUrl = syncVm::checkServerUrl,
                    onDeviceToken = syncVm::updateDeviceToken,
                    // A finished upload is followed by a refresh of the approved card list.
                    onUploadNow = {
                        syncVm.flushNow(onFlushed = {
                            vm.syncApprovedCards()
                            vm.refreshConfig()
                        })
                    },
                    onRetryRefused = { syncVm.retryRefused(onFlushed = vm::syncApprovedCards) },
                    reader = reader,
                    onReaderChoice = vm::setReaderChoice,
                    onReaderRetry = readers::retry,
                    onForgetOldPairing = vm::forgetOldPairing,
                    onChangeMachine = vm::changeMachine,
                    onShiftSummary = vm::openSummary,
                    onShiftHistory = historyVm::open,
                    onSignOut = onSignOut,
                    onEnrol = onEnrol,
                    onLayout = vm::setLayout,
                    usabilityCsv = vm::usabilityCsv,
                )
            }
        }
        TabBar(state, vm::selectTab)
    }
}

/** One line, dots and words, so a glance is enough: which bus, is the card reader on, is GPS good, what is unsent. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun StatusStrip(header: String, readerSummary: ph.toms.conductor.reader.ReaderSummary, state: ConductorState, sync: SyncState, layoutLabel: String? = null) {
    val gps: Pair<String, Status> = run {
        val fix = state.fix
        when {
            fix == null -> "GPS searching" to Status.Warn
            StopMatcher.isStale(fix, System.currentTimeMillis()) -> "GPS old" to Status.Warn
            else -> "GPS ok" to Status.Good
        }
    }
    val reader: Pair<String, Status> = readerSummary.chip to when {
        readerSummary.working -> Status.Good
        readerSummary.status is ph.toms.conductor.reader.ReaderStatus.PermissionNeeded &&
            !(readerSummary.status as ph.toms.conductor.reader.ReaderStatus.PermissionNeeded).denied -> Status.Neutral
        else -> Status.Bad
    }
    val rm: Pair<String, Status> = when (val c = state.rmConnection) {
        is RmConnectionState.Connected -> {
            val batt = state.rmHeartbeat?.takeIf { !it.isOnUsb }?.let { " ${it.batteryPct}%" } ?: ""
            "RM ok$batt" to Status.Good
        }
        is RmConnectionState.Connecting, RmConnectionState.Scanning -> "RM searching" to Status.Neutral
        RmConnectionState.Disconnected -> "RM offline" to Status.Warn
    }
    val uplink: Pair<String, Status> = when (val u = sync.uplinkState) {
        is UplinkState.Online -> {
            val label = if (u.isCellular) "Cellular" else "Wi-Fi"
            label to Status.Good
        }
        is UplinkState.Connecting -> "Connecting..." to Status.Neutral
        is UplinkState.Offline -> "Offline" to Status.Warn
    }
    Column(Modifier.fillMaxWidth().background(TomsColors.Surface).padding(horizontal = 16.dp, vertical = 6.dp)) {
        if (layoutLabel == null) {
            Text(header, style = MaterialTheme.typography.titleMedium, maxLines = 1)
        } else {
            // On the header line, so the label takes no height from the layout being tried.
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(header, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(layoutLabel, style = MaterialTheme.typography.titleMedium, color = TomsColors.Bad, maxLines = 1)
            }
        }
        // Five chips wrap across lines if needed on narrower screens
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            StatusChip(reader.first, reader.second)
            StatusChip(gps.first, gps.second)
            state.serviceNote?.let { StatusChip("BG off", Status.Warn) }
            StatusChip(rm.first, rm.second)
            StatusChip(uplink.first, uplink.second)
            if (sync.pendingCount > 0) StatusChip("${sync.pendingCount} unsent", Status.Neutral)
        }
    }
}

@Composable
internal fun TabBar(state: ConductorState, onSelect: (Tab) -> Unit) {
    val unpaid = state.openTrips.count { it.state != ph.toms.conductor.domain.CardState.ASSIGNED_PAID }
    // The tab order mirrors for a left-handed conductor, so the Board tab stays under the thumb.
    val tabs = Tab.entries.let { if (state.handedness == Handedness.Left) it.reversed() else it }
    Row(Modifier.fillMaxWidth().background(TomsColors.Surface)) {
        tabs.forEach { tab ->
            val selected = tab == state.tab
            val label = when (tab) {
                Tab.Board -> "Board"
                Tab.Collect -> if (unpaid > 0) "Collect ($unpaid)" else "Collect"
                Tab.Calc -> "Calc"
                Tab.More -> "More"
            }
            Box(
                Modifier.weight(1f).heightIn(min = TouchTarget)
                    .background(if (selected) TomsColors.Primary else TomsColors.Surface)
                    .clickable { onSelect(tab) },
                contentAlignment = Alignment.Center,
            ) {
                Text(label, style = MaterialTheme.typography.titleMedium, color = if (selected) TomsColors.OnPrimary else TomsColors.Ink)
            }
        }
    }
}
