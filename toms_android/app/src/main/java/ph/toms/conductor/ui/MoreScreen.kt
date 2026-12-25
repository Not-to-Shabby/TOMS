package ph.toms.conductor.ui

import android.text.format.DateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.util.Date
import ph.toms.conductor.settings.Handedness
import ph.toms.conductor.settings.sameServer
import ph.toms.conductor.sync.NO_SERVER_MESSAGE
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
fun MoreScreen(
    state: ConductorState,
    sync: SyncState,
    onHand: (Handedness) -> Unit,
    onKeepScreenOn: (Boolean) -> Unit = {},
    onServerUrl: (String) -> Unit = {},
    checkServerUrl: (String) -> String? = { it },
    onDeviceToken: (String?) -> Unit = {},
    onUploadNow: () -> Unit = {},
    onRetryRefused: () -> Unit = {},
    onShiftSummary: () -> Unit = {},
    onShiftHistory: () -> Unit = {},
    reader: ph.toms.conductor.reader.ReaderSummary? = null,
    onReaderChoice: (ph.toms.conductor.reader.ReaderChoice) -> Unit = {},
    onReaderRetry: () -> Unit = {},
    onForgetOldPairing: () -> Unit = {},
    onChangeMachine: () -> Unit = {},
    onSignOut: () -> Unit = {},
    onEnrol: () -> Unit = {},
    onLayout: (LayoutVariant) -> Unit = {},
    usabilityCsv: () -> String = { "" },
) {
    var editUrl by remember { mutableStateOf<String?>(null) }
    var confirmChange by remember { mutableStateOf(false) }
    var confirmUrl by remember { mutableStateOf<String?>(null) }
    var editToken by remember { mutableStateOf<String?>(null) }

    editUrl?.let { current ->
        var input by remember { mutableStateOf(current) }
        var refused by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { editUrl = null },
            title = { ph.toms.conductor.reader.ReaderKeyGuard(); Text("Server URL") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it; refused = false },
                        label = { Text("e.g. https://toms.example.com") },
                        singleLine = true,
                    )
                    if (refused) Text("That address cannot be used. Enter it like https://toms.example.com.", color = TomsColors.Bad)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val checked = checkServerUrl(input)
                        when {
                            checked == null -> refused = true
                            sync.isEnrolled && sync.serverUrl.isNotBlank() && !sameServer(sync.serverUrl, checked) -> {
                                confirmUrl = checked
                                editUrl = null
                            }
                            else -> {
                                onServerUrl(checked)
                                editUrl = null
                            }
                        }
                    },
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { editUrl = null }) { Text("Cancel") }
            },
        )
    }

    confirmUrl?.let { address ->
        AlertDialog(
            onDismissRequest = { confirmUrl = null },
            title = { ph.toms.conductor.reader.ReaderKeyGuard(); Text("Change server?") },
            text = {
                Text(
                    "This phone will need enrolling again. Unsent events and the open shift are kept. " +
                        "Unsent events will upload to the new server once the phone is enrolled there.",
                )
            },
            confirmButton = { TextButton(onClick = { onServerUrl(address); confirmUrl = null }) { Text("Change server") } },
            dismissButton = { TextButton(onClick = { confirmUrl = null }) { Text("Cancel") } },
        )
    }

    if (confirmChange) {
        AlertDialog(
            onDismissRequest = { confirmChange = false },
            title = { ph.toms.conductor.reader.ReaderKeyGuard(); Text("Change Return Machine?") },
            text = { Text("This phone will stop using its current Return Machine and ask you to confirm the next one it finds.") },
            confirmButton = { TextButton(onClick = { onChangeMachine(); confirmChange = false }) { Text("Change") } },
            dismissButton = { TextButton(onClick = { confirmChange = false }) { Text("Cancel") } },
        )
    }

    editToken?.let { current ->
        var input by remember { mutableStateOf(current) }
        AlertDialog(
            onDismissRequest = { editToken = null },
            title = { ph.toms.conductor.reader.ReaderKeyGuard(); Text("Device Token") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Paste <device_id>.<secret> from dashboard enrollment.", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        label = { Text("Device token") },
                        singleLine = true,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { onDeviceToken(input.trim().ifEmpty { null }); editToken = null }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { editToken = null }) { Text("Cancel") }
            },
        )
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(Gap),
    ) {
        if (state.shift != null) {
            BigButton("Shift summary and end shift", onShiftSummary)
        }
        BigButton("Shift history", onShiftHistory)
        BigButton("Sign out (the shift stays open)", onSignOut)

        Text("Settings", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(top = 8.dp))

        Text("Which hand do you use?", style = MaterialTheme.typography.titleMedium, color = TomsColors.InkSoft)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Gap)) {
            HandChoice("Left", state.handedness == Handedness.Left) { onHand(Handedness.Left) }
            HandChoice("Right", state.handedness == Handedness.Right) { onHand(Handedness.Right) }
        }
        Text(
            "Every button is full width, so both hands reach everything. This only swaps the keypad corners.",
            style = MaterialTheme.typography.bodyMedium,
            color = TomsColors.InkSoft,
        )

        if (state.layoutSwitch) TestLayoutSection(state.layout, onLayout, usabilityCsv)

        Text("Card reader", style = MaterialTheme.typography.titleMedium, color = TomsColors.InkSoft)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Gap)) {
            HandChoice("Phone NFC", state.readerChoice == ph.toms.conductor.reader.ReaderChoice.PHONE_NFC) { onReaderChoice(ph.toms.conductor.reader.ReaderChoice.PHONE_NFC) }
            HandChoice("USB reader", state.readerChoice == ph.toms.conductor.reader.ReaderChoice.USB) { onReaderChoice(ph.toms.conductor.reader.ReaderChoice.USB) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Gap)) {
            HandChoice("Keyboard reader", state.readerChoice == ph.toms.conductor.reader.ReaderChoice.KEYBOARD) { onReaderChoice(ph.toms.conductor.reader.ReaderChoice.KEYBOARD) }
            HandChoice("Auto", state.readerChoice == ph.toms.conductor.reader.ReaderChoice.AUTO) { onReaderChoice(ph.toms.conductor.reader.ReaderChoice.AUTO) }
        }
        reader?.let { r ->
            Text(
                "In use: ${r.name}. ${r.detail}",
                style = MaterialTheme.typography.bodyMedium,
                color = if (r.working) TomsColors.Good else TomsColors.Warn,
            )
            if (r.canRetry) QuietButton("Try again", onReaderRetry, Modifier.fillMaxWidth())
        }
        Text(
            "Auto uses a reader plugged into the phone (a keyboard reader first, then a USB reader), and the phone's NFC when none is. Only one is used at a time.",
            style = MaterialTheme.typography.bodyMedium,
            color = TomsColors.InkSoft,
        )

        Text("Keep the screen on during a shift?", style = MaterialTheme.typography.titleMedium, color = TomsColors.InkSoft)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Gap)) {
            HandChoice("Keep on", state.keepScreenOn) { onKeepScreenOn(true) }
            HandChoice("Allow dimming", !state.keepScreenOn) { onKeepScreenOn(false) }
        }
        Text(
            "Keeping the screen on makes reading easier and keeps GPS strong, but uses more battery.",
            style = MaterialTheme.typography.bodyMedium,
            color = TomsColors.InkSoft,
        )

        Text("Server Sync", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(top = 16.dp))
        if (sync.needsServer) {
            Text(NO_SERVER_MESSAGE, style = MaterialTheme.typography.titleMedium, color = TomsColors.Bad)
            Text(
                "Nothing is uploaded or downloaded until the server address is set. Use Change below, then Set Token.",
                style = MaterialTheme.typography.bodyMedium,
                color = TomsColors.InkSoft,
            )
        }
        Fact("Device ID", sync.deviceId.ifEmpty { "loading..." })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Server URL", style = MaterialTheme.typography.bodyLarge, color = TomsColors.InkSoft)
                Text(sync.serverUrl.ifEmpty { "Not set" }, style = MaterialTheme.typography.bodyMedium)
            }
            QuietButton("Change", { editUrl = sync.serverUrl })
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Enrollment", style = MaterialTheme.typography.bodyLarge, color = TomsColors.InkSoft)
                StatusChip(if (sync.isEnrolled) "Enrolled" else "Not enrolled", if (sync.isEnrolled) Status.Good else Status.Warn)
            }
            QuietButton("Set Token", { editToken = "" })
        }
        // A one-time code from the dashboard's Phones page. A phone whose ID was revoked cannot be enrolled again with the same ID.
        QuietButton("Enrol this phone", onEnrol)
        sync.tokenWarning?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = TomsColors.Bad) }

        BigButton(
            text = if (sync.isUploading) "Uploading..." else "Upload now (${sync.pendingCount} pending)",
            onClick = onUploadNow,
            enabled = !sync.isUploading && sync.isEnrolled && !sync.needsServer,
        )
        sync.uploadMessage?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = if (it.startsWith("Uploaded") && "refused" !in it) TomsColors.Good else TomsColors.Bad)
        }
        // Only when the server has refused something: one press puts those events back and tries them once.
        if (sync.parkedCount > 0) {
            QuietButton(
                text = "Retry refused events (${sync.parkedCount})",
                onClick = onRetryRefused,
                modifier = Modifier.fillMaxWidth(),
                enabled = !sync.isUploading && sync.isEnrolled && !sync.needsServer,
            )
        }

        Text("Diagnostics", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(top = 16.dp))
        Text("For whoever is fixing the app, not for the conductor.", style = MaterialTheme.typography.bodyMedium, color = TomsColors.InkSoft)

        val uplinkDesc = when (val u = sync.uplinkState) {
            is UplinkState.Online -> if (u.isCellular) "Online (Mobile Data)" else "Online (Wi-Fi)"
            is UplinkState.Connecting -> "Connecting / Validating..."
            is UplinkState.Offline -> "Offline (saving locally in dead zone)"
        }
        Fact("Cellular Uplink", uplinkDesc)
        Fact("Waiting to upload", "${sync.pendingCount} events")
        if (sync.parkedCount > 0) {
            Fact("Refused by the server", "${sync.parkedCount} events, not retried")
            sync.parked.forEach { e ->
                Text(
                    "${DateFormat.format("d MMM HH:mm", Date(e.createdAtMillis))}  ${e.type}: ${e.reason ?: "no reason given"}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TomsColors.Bad,
                )
            }
            if (sync.parkedCount > sync.parked.size) {
                Text("and ${sync.parkedCount - sync.parked.size} more", style = MaterialTheme.typography.bodyMedium, color = TomsColors.InkSoft)
            }
        }
        val info = state.configInfo
        if (info == null) {
            Fact("Fares", "none loaded")
        } else {
            Fact("Fares version", info.version.toString())
            Fact("Route", info.routeName)
            Fact("Fares synced", info.fetchedAtMillis?.let { DateFormat.format("d MMM yyyy, HH:mm", Date(it)).toString() } ?: "test data")
        }
        state.configMessage?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = TomsColors.Bad) }
        state.serviceNote?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = TomsColors.Warn) }
        Fact("Approved cards", state.config.approvedCards.size.toString())
        Fact("Trips open", state.openTrips.size.toString())
        val fix = state.fix
        Fact(
            "GPS",
            if (fix == null) "no fix yet" else "%.5f, %.5f  ±%s m".format(fix.lat, fix.lon, fix.accuracyMeters?.let { "%.0f".format(it) } ?: "?"),
        )
        Fact("Nearest stop", state.nearestStop?.let { "${it.stop.name} (%.0f m)".format(it.distanceMeters) } ?: "none within range")
        val rmConn = state.rmConnection
        val rmLabel = when (rmConn) {
            is ph.toms.conductor.ble.RmConnectionState.Connected -> "${rmConn.deviceName} (connected)"
            is ph.toms.conductor.ble.RmConnectionState.Connecting -> "${rmConn.deviceName} (connecting...)"
            ph.toms.conductor.ble.RmConnectionState.Scanning -> "searching..."
            ph.toms.conductor.ble.RmConnectionState.Disconnected -> "offline"
        }
        Fact("Return Machine", rmLabel)
        // The signing key's state in plain words: waiting, written, verified, or a mismatch that needs a person.
        Text(
            state.rmKeyStatus.text,
            style = MaterialTheme.typography.bodyMedium,
            color = when (state.rmKeyStatus.severity) {
                ph.toms.conductor.ble.RmKeyStatus.Severity.GOOD -> TomsColors.Good
                ph.toms.conductor.ble.RmKeyStatus.Severity.WARN -> TomsColors.Warn
                ph.toms.conductor.ble.RmKeyStatus.Severity.BAD -> TomsColors.Bad
                ph.toms.conductor.ble.RmKeyStatus.Severity.NEUTRAL -> TomsColors.InkSoft
            },
        )
        // Pairing problems come first: while the phone is not securely paired the machine refuses its writes, whatever the key says.
        state.rmPairingNotice?.let { notice ->
            Text(notice.text, style = MaterialTheme.typography.bodyMedium, color = TomsColors.Bad)
        }
        if (state.rmRemembered != null) {
            QuietButton("Change Return Machine", { confirmChange = true }, Modifier.fillMaxWidth())
        }
        if (state.rmStaleBond) {
            val context = androidx.compose.ui.platform.LocalContext.current
            BigButton("Forget old pairing", onForgetOldPairing, Modifier.fillMaxWidth())
            QuietButton(
                "Open Bluetooth settings",
                {
                    // Some profiles have no settings screen for this; the text above already says what to do by hand.
                    try {
                        context.startActivity(android.content.Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS))
                    } catch (_: android.content.ActivityNotFoundException) {
                    }
                },
                Modifier.fillMaxWidth(),
            )
        }
        state.rmHeartbeat?.let { hb ->
            Fact("RM battery", if (hb.isOnUsb) "USB power" else "${hb.batteryPct}% (${hb.batteryMv} mV)")
            Fact("RM uptime", "${hb.uptimeS}s")
        }

        Text("Last card reads", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
        if (state.recentReads.isEmpty()) {
            Text("None yet", style = MaterialTheme.typography.bodyMedium, color = TomsColors.InkSoft)
        } else {
            state.recentReads.take(10).forEach { r ->
                Text(
                    "${r.uidHex}   ${DateFormat.format("HH:mm:ss", Date(r.readAtMillis))}   ${r.techList.joinToString()}",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        // Only a debug build made with -PtestFares=true runs on placeholder fares and says so; a release build never does.
        if (state.configInfo?.fetchedAtMillis == null && state.faresLoaded) {
            Text(
                "These fares, stops and cards are test placeholders, not published fares.",
                style = MaterialTheme.typography.bodyMedium,
                color = TomsColors.Warn,
                modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
            )
        }
    }
}

/** Only in a build that can switch layouts: the choice, and the export of the usability log to a file the person picks. */
@Composable
private fun TestLayoutSection(layout: LayoutVariant, onLayout: (LayoutVariant) -> Unit, csv: () -> String) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var message by remember { mutableStateOf<String?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        message = try {
            context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(csv().toByteArray()) }
            "Log saved."
        } catch (_: Exception) {
            "The log could not be saved there."
        }
    }
    Text("Test layout", style = MaterialTheme.typography.titleMedium, color = TomsColors.InkSoft)
    LayoutVariant.entries.chunked(3).forEach { row ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Gap)) {
            row.forEach { v -> HandChoice(v.name, v == layout) { onLayout(v) } }
            repeat(3 - row.size) { Box(Modifier.weight(1f)) }
        }
    }
    Text(layout.summary, style = MaterialTheme.typography.bodyMedium, color = TomsColors.InkSoft)
    QuietButton(
        "Export usability log (CSV)",
        {
            message = null
            try {
                save.launch("toms-usability-log.csv")
            } catch (_: android.content.ActivityNotFoundException) {
                message = "This phone has no screen for saving files."
            }
        },
        Modifier.fillMaxWidth(),
    )
    message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
}

@Composable
private fun RowScope.HandChoice(text: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.weight(1f).heightIn(min = TouchTarget)
            .background(if (selected) TomsColors.Primary else TomsColors.Surface, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = MaterialTheme.typography.labelLarge, color = if (selected) TomsColors.OnPrimary else TomsColors.Ink) }
}

@Composable
private fun Fact(label: String, value: String) {
    // The value takes the rest of the line and may wrap, so a long value (the device id) never touches the label.
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(label, style = MaterialTheme.typography.bodyLarge, color = TomsColors.InkSoft)
        Text(value, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f), textAlign = TextAlign.End)
    }
}
