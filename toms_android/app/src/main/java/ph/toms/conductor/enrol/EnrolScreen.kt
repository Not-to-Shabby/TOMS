package ph.toms.conductor.enrol

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import ph.toms.conductor.ui.theme.BigButton
import ph.toms.conductor.ui.theme.QuietButton
import ph.toms.conductor.ui.theme.TomsColors

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Enrol this phone with a one-time pairing code, by scanning the QR on the dashboard's Phones page or by typing the code. One screen,
 * opened from the login screen and from More. Nothing is sent or saved until the person confirms the server on the dialog.
 *
 * The code and the QR text are held in `remember` (never `rememberSaveable`), so they are not written into the saved instance state.
 */
@Composable
fun EnrolScreen(onClose: () -> Unit, vm: EnrolViewModel = hiltViewModel()) {
    val state by vm.state.collectAsState()
    val context = LocalContext.current
    var code by remember { mutableStateOf("") }
    var server by remember { mutableStateOf("") }

    LaunchedEffect(Unit) { vm.reset() }
    LaunchedEffect(state.step) { if (state.step == EnrolStep.Done) { code = ""; server = "" } }

    // The scanner only ever opens after the camera permission is granted here, so the library never shows its own
    // "restart the device" message for a plain refusal.
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result ->
        val text = result.contents
        if (text != null) vm.onScanned(text)
        else vm.onScanCancelled(missingPermission = result.originalIntent?.getBooleanExtra(MISSING_CAMERA_PERMISSION, false) == true)
    }
    fun openScanner() {
        scanner.launch(
            ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setOrientationLocked(false)
                .setBeepEnabled(false)
                .setPrompt("Point the camera at the code on the dashboard")
                .addExtra(SHOW_MISSING_CAMERA_PERMISSION_DIALOG, false),
        )
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) openScanner()
        else {
            val activity = context.findActivity()
            val canAskAgain = activity != null && androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.CAMERA)
            vm.onCameraDenied(permanent = !canAskAgain)
        }
    }
    LaunchedEffect(state.wantsCamera) {
        if (!state.wantsCamera) return@LaunchedEffect
        vm.scanHandled()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) openScanner()
        else permission.launch(Manifest.permission.CAMERA)
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Enrol this phone", style = MaterialTheme.typography.headlineMedium)
        if (state.step == EnrolStep.Done) {
            Text("This phone is enrolled.", style = MaterialTheme.typography.titleMedium, color = TomsColors.Good)
            Text(
                "Card lists and fares now download. On the dashboard's Phones page it shows as the phone that used the code.",
                style = MaterialTheme.typography.bodyMedium,
            )
            BigButton("Done", onClose)
            return@Column
        }
        Text("Your administrator shows a code and a QR on the dashboard's Phones page. Scan the QR, or type the code.", style = MaterialTheme.typography.bodyMedium)
        Text("This phone's ID: ${state.deviceId}", style = MaterialTheme.typography.bodyMedium, color = TomsColors.InkSoft)

        val busy = state.step == EnrolStep.Working
        BigButton("Scan to enrol", { vm.startScan() }, enabled = !busy)
        state.cameraNote?.let { Text(it, color = TomsColors.Bad, style = MaterialTheme.typography.bodyMedium) }

        Text("Or type the code", style = MaterialTheme.typography.titleMedium)
        OutlinedTextField(
            code, { code = it }, label = { Text("Code, like ABCD-EFGH-JKMN") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(), enabled = !busy,
        )
        if (state.needsServerField) {
            OutlinedTextField(
                server, { server = it }, label = { Text("Server address") }, singleLine = true,
                modifier = Modifier.fillMaxWidth(), enabled = !busy,
            )
        }
        state.message?.let { Text(it, color = TomsColors.Bad, style = MaterialTheme.typography.bodyMedium) }
        BigButton(if (busy) "Enrolling..." else "Enrol with this code", { vm.submitTyped(code, server) }, enabled = !busy)
        QuietButton("Back", onClose, enabled = !busy)
    }

    state.confirm?.let { ask ->
        AlertDialog(
            onDismissRequest = { if (state.step != EnrolStep.Working) vm.cancel() },
            title = { ph.toms.conductor.reader.ReaderKeyGuard(); Text("Enrol with this server?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // The full host, never shortened: a look-alike host must be readable to the end.
                    Text(ask.server.hostForDisplay, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text(if (ask.server.scheme == "https") "Secure connection (https)" else "NOT secure (http). Debug build only.")
                    ask.switchingFrom?.let {
                        Text("This phone currently uses $it. Enrolling will switch it to ${ask.server.hostForDisplay}.", color = TomsColors.Bad)
                    }
                    Text("Nothing is sent until you tap Enrol.")
                }
            },
            confirmButton = { TextButton({ vm.confirm() }, enabled = state.step != EnrolStep.Working) { Text(if (state.step == EnrolStep.Working) "Enrolling..." else "Enrol") } },
            dismissButton = { TextButton({ vm.cancel() }, enabled = state.step != EnrolStep.Working) { Text("Cancel") } },
        )
    }
}

// The library's own extra names (com.google.zxing.client.android.Intents.Scan), kept as text so this file does not need that class.
private const val MISSING_CAMERA_PERMISSION = "MISSING_CAMERA_PERMISSION"
private const val SHOW_MISSING_CAMERA_PERMISSION_DIALOG = "SHOW_MISSING_CAMERA_PERMISSION_DIALOG"
