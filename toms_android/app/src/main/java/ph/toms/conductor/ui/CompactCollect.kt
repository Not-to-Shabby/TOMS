package ph.toms.conductor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ph.toms.conductor.domain.CardState
import ph.toms.conductor.domain.OpenTrip
import ph.toms.conductor.domain.Trip
import ph.toms.conductor.domain.formatPesos
import ph.toms.conductor.settings.Handedness
import ph.toms.conductor.ui.theme.Status
import ph.toms.conductor.ui.theme.TomsColors
import ph.toms.conductor.ui.theme.TouchTarget

/**
 * Variant E: the trips of the Collect list grouped by destination. Money still owed (unpaid and unpaid returns) comes first, then the
 * paid cards still to be returned, as on the full list; each part is grouped by destination, so a destination can head two groups.
 * Groups come in the order their first trip has on the list, and trips keep the list's order inside a group.
 */
fun groupByDestination(trips: List<OpenTrip>): List<Pair<String, List<OpenTrip>>> {
    val (paid, owed) = trips.partition { it.state == CardState.ASSIGNED_PAID }
    return listOf(owed, paid).flatMap { part -> part.groupBy { it.trip.declaredDestinationStopId }.toList() }
}

/**
 * A shorter Collect row: what the trip is on one side, its buttons on the thumb side. The same actions as the full row; "Lost" is
 * behind "⋯" and still asks before it does anything.
 */
@Composable
internal fun CompactCollectRow(
    open: OpenTrip,
    focused: Boolean,
    nameOf: (String?) -> String,
    cardNumber: String?,
    handedness: Handedness,
    onPaid: (Trip) -> Unit,
    onCalc: (Trip) -> Unit,
    onReturn: (Trip) -> Unit,
    onClearAlarm: (Trip) -> Unit,
    onPaidNow: (Trip) -> Unit,
    onLost: (Trip) -> Unit,
) {
    val (words, status) = stateWords(open.state)
    var confirmLost by remember { mutableStateOf(false) }
    var more by remember { mutableStateOf(false) }
    if (confirmLost) ConfirmMarkLostDialog(onConfirm = { confirmLost = false; more = false; onLost(open.trip) }, onDismiss = { confirmLost = false })
    var confirmPaidNow by remember { mutableStateOf(false) }
    if (confirmPaidNow) ConfirmPaidNowDialog(open.trip, onConfirm = { confirmPaidNow = false; onPaidNow(open.trip) }, onDismiss = { confirmPaidNow = false })
    val right = handedness == Handedness.Right
    Column(
        Modifier.fillMaxWidth()
            .background(TomsColors.Surface, RoundedCornerShape(12.dp))
            .border(if (focused) 4.dp else 0.dp, if (focused) TomsColors.Primary else TomsColors.Surface, RoundedCornerShape(12.dp))
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Who and which card, on one full-width line so a card number is not broken in two.
        Text(
            listOfNotNull(partyLabel(open.trip, nameOf), cardNumber).joinToString(" \u00b7 "),
            style = MaterialTheme.typography.bodyMedium,
            color = TomsColors.Ink,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            val info: @Composable (Modifier) -> Unit = { m ->
                Column(m.padding(horizontal = 4.dp)) {
                    Text(formatPesos(open.trip.fareCentavos), style = MaterialTheme.typography.titleLarge)
                    Text("${statusMarkFor(status)} $words", style = MaterialTheme.typography.bodyMedium, color = statusColor(status))
                }
            }
            val buttons: @Composable () -> Unit = {
                when (open.state) {
                    CardState.ASSIGNED_UNPAID -> {
                        val moreButton = @Composable { SmallAction("⋯", 64.dp, filled = false, description = "More actions") { more = !more } }
                        val calc = @Composable { SmallAction("Calc", 64.dp, filled = false) { onCalc(open.trip) } }
                        val paid = @Composable { SmallAction("Paid", 72.dp, filled = true) { onPaid(open.trip) } }
                        if (right) { moreButton(); calc(); paid() } else { paid(); calc(); moreButton() }
                    }
                    CardState.ASSIGNED_PAID -> SmallAction("Card returned", 144.dp, filled = true) { onReturn(open.trip) }
                    CardState.RETURNED_UNPAID -> {
                        val clearAlarm = @Composable { SmallAction("Clear alarm", 120.dp, filled = false) { onClearAlarm(open.trip) } }
                        val paidNow = @Composable { SmallAction("Paid now", 96.dp, filled = true) { confirmPaidNow = true } }
                        if (right) { clearAlarm(); paidNow() } else { paidNow(); clearAlarm() }
                    }
                    else -> Unit
                }
            }
            if (right) { info(Modifier.weight(1f)); buttons() } else { buttons(); info(Modifier.weight(1f)) }
        }
        if (more && open.state == CardState.ASSIGNED_UNPAID) {
            // Away from the Paid button: on the far side of the row from the thumb.
            Box(Modifier.fillMaxWidth(), contentAlignment = if (right) Alignment.CenterStart else Alignment.CenterEnd) {
                SmallAction("Lost", 120.dp, filled = false) { confirmLost = true }
            }
        }
    }
}

/** A button of a set width that is still [TouchTarget] high. */
@Composable
private fun SmallAction(text: String, width: Dp, filled: Boolean, description: String? = null, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        Modifier.width(width).heightIn(min = TouchTarget)
            .background(if (filled) TomsColors.Primary else TomsColors.Paper, shape)
            .border(1.dp, if (filled) TomsColors.Primary else TomsColors.Line, shape)
            .clickable(onClick = onClick)
            .then(if (description != null) Modifier.semantics { contentDescription = description } else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge, color = if (filled) TomsColors.OnPrimary else TomsColors.Ink, textAlign = TextAlign.Center)
    }
}

private fun statusMarkFor(kind: Status) = when (kind) {
    Status.Good -> "✓"
    Status.Warn -> "!"
    Status.Bad -> "✕"
    Status.Neutral -> "•"
}

private fun statusColor(kind: Status) = when (kind) {
    Status.Good -> TomsColors.Good
    Status.Warn -> TomsColors.Warn
    Status.Bad -> TomsColors.Bad
    Status.Neutral -> TomsColors.InkSoft
}
