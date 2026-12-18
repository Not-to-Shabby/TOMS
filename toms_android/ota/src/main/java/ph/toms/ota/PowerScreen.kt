package ph.toms.ota

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val Bg = Color(0xFF161B22)
private val Border = Color(0xFF30363D)
private val Slate = Color(0xFF8E8E93)
private val Blue = Color(0xFF0A84FF)
private val Green = Color(0xFF30D158)
private val Orange = Color(0xFFFF9F0A)
private val Red = Color(0xFFFF453A)

/**
 * The Power view: live voltage and current from the machine's optional INA219, min / max / average, the charging
 * flag, the charge counter, and a Start / Stop logging button that writes a CSV the owner can open. It only ever
 * READS (diag command 09); the unlock and every other command are untouched. It uses the diagnostics connection:
 * connect from the bottom bar first, then the diagnostic session is open and the machine answers.
 */
@Composable
fun PowerSection(s: OtaUiState, vm: OtaViewModel) {
    // Poll only while this view is on screen and the diagnostics are connected.
    DisposableEffect(s.isDiagConnected) {
        if (s.isDiagConnected) vm.startPowerPolling()
        onDispose { vm.stopPowerPolling() }
    }

    val r = s.power
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PowerCard(title = "STATE") {
            val headline = if (!s.isDiagConnected) "Connect to the machine first" else powerHeadline(r)
            val colour = when {
                !s.isDiagConnected -> Slate
                r == null -> Slate
                r.status == PowerStatus.OK -> if (r.charging) Green else Blue
                r.status == PowerStatus.READ_ERROR || r.status == PowerStatus.REFUSED -> Red
                else -> Orange
            }
            Text(headline, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = colour)
        }

        if (r != null && r.hasData && s.isDiagConnected) {
            PowerCard(title = "NOW") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Value("Voltage", formatVolts(r.millivolts))
                    Value("Current", format01ma(r.current01ma))
                }
            }
            PowerCard(title = "LAST ${r.samples.coerceAtMost(60)} SAMPLES") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Value("Min", format01ma(r.min01ma))
                    Value("Average", format01ma(r.avg01ma))
                    Value("Max", format01ma(r.max01ma))
                }
            }
            PowerCard(title = "CHARGE SINCE POWER-UP") {
                Text(formatCharge(r.chargeUah), fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Text(
                    "Counted from the current readings, so it drifts. It starts again from zero when the machine powers up.",
                    fontSize = 11.sp, color = Slate,
                )
            }
        }

        PowerCard(title = "LOG") {
            Text(
                if (s.powerLogging) "Logging: ${s.powerLogRows} rows" else "Not logging",
                fontSize = 14.sp, color = Color.White,
            )
            Spacer(Modifier.height(4.dp))
            Button(
                onClick = { if (s.powerLogging) vm.stopPowerLog() else vm.startPowerLog() },
                enabled = s.isDiagConnected || s.powerLogging,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(42.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (s.powerLogging) Red else Blue,
                    contentColor = Color.White,
                ),
            ) {
                Text(if (s.powerLogging) "Stop and save CSV" else "Start logging", fontWeight = FontWeight.SemiBold)
            }
            s.powerLogMessage?.let { Text(it, fontSize = 12.sp, color = Slate) }
            Text("time_ms, mV, 0.1 mA. Only readings with data are written.", fontSize = 11.sp, color = Slate)
        }

        Text(POWER_NOTE, fontSize = 11.sp, color = Slate, modifier = Modifier.padding(horizontal = 4.dp))
    }
}

@Composable
private fun PowerCard(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = Bg),
        border = BorderStroke(1.dp, Border),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = Slate)
            content()
        }
    }
}

@Composable
private fun Value(label: String, text: String) {
    Column {
        Text(label, fontSize = 11.sp, color = Slate)
        Text(text, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Color.White)
    }
}
