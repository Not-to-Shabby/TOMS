package ph.toms.conductor.ui

import androidx.compose.foundation.background
import ph.toms.conductor.ui.layout.stopChoices
import ph.toms.conductor.ui.layout.StopChoices
import ph.toms.conductor.ui.layout.LayoutVariant
import ph.toms.conductor.ui.layout.STOP_BUTTONS_F
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import ph.toms.conductor.domain.CardState
import ph.toms.conductor.domain.Stop
import ph.toms.conductor.domain.Trip
import ph.toms.conductor.domain.formatPesos
import ph.toms.conductor.settings.Handedness
import ph.toms.conductor.ui.theme.BigButton
import ph.toms.conductor.ui.theme.Gap
import ph.toms.conductor.ui.theme.QuietButton
import ph.toms.conductor.ui.theme.Status
import ph.toms.conductor.ui.theme.StatusChip
import ph.toms.conductor.ui.theme.TomsColors
import ph.toms.conductor.ui.theme.TouchTarget

/** "2 Regular · 1 Student" */
fun partyLabel(trip: Trip, categoryName: (String?) -> String): String =
    trip.passengers.joinToString(" · ") { "${it.count} ${categoryName(it.categoryId)}" }

fun stateWords(state: CardState): Pair<String, Status> = when (state) {
    CardState.ASSIGNED_UNPAID -> "Unpaid" to Status.Warn
    CardState.ASSIGNED_PAID -> "Paid" to Status.Good
    CardState.RETURNED -> "Card returned" to Status.Neutral
    CardState.RETURNED_UNPAID -> "Returned UNPAID" to Status.Bad
    CardState.LOST -> "Card lost" to Status.Bad
    CardState.AVAILABLE -> "Free" to Status.Neutral
}

@Composable
fun BoardScreen(
    state: ConductorState,
    onFromTo: (from: Boolean, stopId: String) -> Unit,
    onAdd: (String?) -> Unit,
    onClear: () -> Unit,
    onPaid: (Trip) -> Unit,
    onCalc: (Trip) -> Unit,
    onReturn: (Trip) -> Unit,
    onClearAlarm: (Trip) -> Unit,
    onPaidNow: (Trip) -> Unit,
    onLost: (Trip) -> Unit,
    onUseNearest: () -> Unit,
    onCalcPreview: () -> Unit,
    onRetry: () -> Unit = {},
    variant: LayoutVariant = LayoutVariant.A,
    onKeepType: (Boolean) -> Unit = {},
    onPress: () -> Unit = {},
) {
    var picking by remember { mutableStateOf<Boolean?>(null) } // true = from, false = to, null = closed
    val config = state.config
    val nameOf = { id: String? -> if (id == null) "Regular" else config.category(id)?.name ?: id }
    val stopName = { id: String -> config.stop(id)?.name ?: "Choose" }

    // No fares were ever downloaded, so there is nothing to charge from. Say so instead of showing an empty board.
    if (!state.faresLoaded) {
        NoFares(state.noFaresMessage, state.configMessage.takeUnless { state.needsServer }, onRetry, canRetry = !state.needsServer)
        return
    }

    picking?.let { fromPicker ->
        StopPicker(
            title = if (fromPicker) "Boarding at" else "Going to",
            stops = config.stops,
            selectedId = if (fromPicker) state.boardingStopId else state.destinationStopId,
            onPick = { onPress(); onFromTo(fromPicker, it.id); picking = null },
            onCancel = { onPress(); picking = null },
        )
        return
    }

    // Every control on the Board that builds a boarding counts as one press, for the survey's log.
    val pressed = { action: () -> Unit -> onPress(); action() }
    val left = state.handedness == Handedness.Left
    val toRow = @Composable { StopRow(label = "To", value = stopName(state.destinationStopId), onClick = { pressed { picking = false } }) }
    val fromRow = @Composable {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Gap), verticalAlignment = Alignment.CenterVertically) {
            val from = @Composable {
                Text(
                    "From ${stopName(state.boardingStopId)}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TomsColors.InkSoft,
                    modifier = Modifier.weight(1f).clickable { pressed { picking = true } }.padding(vertical = 8.dp),
                )
            }
            val nearest = @Composable {
                if (state.nearestStop != null && state.nearestStop.stop.id != state.boardingStopId) {
                    QuietButton("Use ${state.nearestStop.stop.name}", { pressed(onUseNearest) }, Modifier.heightIn(min = 48.dp))
                }
            }
            // Only variant B, which moves this row under the thumb, mirrors it.
            if (variant == LayoutVariant.B && left) { nearest(); from() } else { from(); nearest() }
        }
    }
    // The total, as big as the screen allows. It updates with every passenger button.
    val total = @Composable {
        val preview = state.preview
        Column(Modifier.fillMaxWidth().clickable(enabled = preview != null) { onCalcPreview() }, horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                if (preview == null) "—" else formatPesos(preview.totalCentavos),
                style = MaterialTheme.typography.displayLarge,
                color = TomsColors.Ink,
            )
            val group = state.tally.toLines().sortedBy { it.categoryId ?: "" }.joinToString(" · ") { "${it.count} ${nameOf(it.categoryId)}" }.ifEmpty { "No passengers" }
            Text(
                if (state.keepType) "$group · kept" else group,
                style = MaterialTheme.typography.titleMedium,
                color = TomsColors.InkSoft,
                textAlign = TextAlign.Center,
            )
        }
    }
    val passengers = @Composable { mirrored: Boolean -> PassengerButtons(state, nameOf, { type -> pressed { onAdd(type) } }, mirrored) }
    val clear = @Composable { modifier: Modifier -> QuietButton("Clear", { pressed(onClear) }, modifier) }
    val result = @Composable { modifier: Modifier -> ResultArea(state, nameOf, onPaid, onCalc, onReturn, onClearAlarm, onPaidNow, onLost, modifier) }

    when (variant) {
        // Thumb zone: what is only read goes up, what is pressed goes down. The result takes the space in between, as it does in A.
        // With a trip card the upper part scrolls instead, so its buttons are never cut off on a small screen or with large text.
        LayoutVariant.B -> Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(Gap)) {
            val card = state.result is BoardResult.Started || state.result is BoardResult.Existing
            val scroll = rememberScrollState()
            LaunchedEffect(state.result, scroll.maxValue) { if (card) scroll.scrollTo(scroll.maxValue) }
            Column(Modifier.weight(1f).then(if (card) Modifier.verticalScroll(scroll) else Modifier), verticalArrangement = Arrangement.spacedBy(Gap)) {
                total()
                result(if (card) Modifier.heightIn(min = 96.dp) else Modifier.weight(1f))
            }
            fromRow()
            toRow()
            passengers(left)
            clear(Modifier.fillMaxWidth().padding(bottom = 8.dp))
        }

        // Stop buttons are taller than the row they replace, so this Board scrolls, and follows the tap result down.
        LayoutVariant.C -> {
            val scroll = rememberScrollState()
            LaunchedEffect(state.result, scroll.maxValue) { if (state.result != null) scroll.scrollTo(scroll.maxValue) }
            Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(Gap)) {
                Text("To", style = MaterialTheme.typography.titleMedium, color = TomsColors.InkSoft)
                StopButtons(
                    stopChoices(config.stops, state.boardingStopId, state.destinationStopId),
                    selectedId = state.destinationStopId,
                    mirrored = left,
                    onPick = { id -> pressed { onFromTo(false, id) } },
                    onMore = { pressed { picking = false } },
                )
                fromRow()
                total()
                passengers(false)
                clear(Modifier.fillMaxWidth())
                result(Modifier.heightIn(min = 96.dp).padding(bottom = 8.dp))
            }
        }

        // Stop buttons with More stops always there, and no TAP CARD box: a chip says to tap, and what a tap gives appears at the top, where nothing can hide it.
        LayoutVariant.F -> {
            val scroll = rememberScrollState()
            LaunchedEffect(state.result) { if (state.result != null) scroll.scrollTo(0) }
            Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.result != null) result(Modifier.heightIn(min = TouchTarget))
                BoardedAt(stopName(state.boardingStopId), state, left, onPick = { pressed { picking = true } }, onUseNearest = { pressed(onUseNearest) })
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("To", style = MaterialTheme.typography.titleMedium, color = TomsColors.InkSoft)
                    if (state.result == null) TapCardChip()
                }
                StopButtons(
                    stopChoices(config.stops, state.boardingStopId, state.destinationStopId, STOP_BUTTONS_F, alwaysMore = true),
                    selectedId = state.destinationStopId,
                    mirrored = left,
                    onPick = { id -> pressed { onFromTo(false, id) } },
                    onMore = { pressed { picking = false } },
                    gap = 8.dp,
                    keepWordsWhole = true,
                )
                // The fare and who it covers on one line, so the buttons below stay on the screen.
                val preview = state.preview
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = preview != null) { onCalcPreview() },
                    horizontalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(if (preview == null) "\u2014" else formatPesos(preview.totalCentavos), style = MaterialTheme.typography.displayLarge.copy(fontSize = 48.sp, lineHeight = 52.sp), color = TomsColors.Ink)
                    Text(
                        state.tally.toLines().sortedBy { it.categoryId ?: "" }.joinToString(" \u00b7 ") { "${it.count} ${nameOf(it.categoryId)}" }.ifEmpty { "No passengers" },
                        style = MaterialTheme.typography.titleMedium,
                        color = TomsColors.InkSoft,
                    )
                }
                passengers(false)
                clear(Modifier.fillMaxWidth().padding(bottom = 8.dp))
            }
        }

        // A is today's Board. D is the same with the lock beside Clear. E changes only Collect.
        LayoutVariant.A, LayoutVariant.D, LayoutVariant.E ->
            Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(Gap)) {
                // Where: two big rows. "To" is the one that changes every trip.
                toRow()
                fromRow()
                total()
                passengers(false)
                if (variant == LayoutVariant.D) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Gap)) {
                        val keep = @Composable { KeepTypeButton(state.keepType, { pressed { onKeepType(!state.keepType) } }, Modifier.weight(1f)) }
                        // The lock sits on the thumb side.
                        if (left) { keep(); clear(Modifier.weight(1f)) } else { clear(Modifier.weight(1f)); keep() }
                    }
                } else {
                    clear(Modifier.fillMaxWidth())
                }
                result(Modifier.weight(1f))
            }
    }
}

/** Variant F: where this passenger boarded, as a full-height row that opens the stop list, with the nearest stop beside it. */
@Composable
private fun BoardedAt(value: String, state: ConductorState, mirrored: Boolean, onPick: () -> Unit, onUseNearest: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        val row = @Composable { Box(Modifier.weight(1f)) { StopRow(label = "From", value = value, onClick = onPick) } }
        val nearest = @Composable {
            if (state.nearestStop != null && state.nearestStop.stop.id != state.boardingStopId) {
                QuietButton("Use ${state.nearestStop.stop.name}", onUseNearest)
            }
        }
        if (mirrored) { nearest(); row() } else { row(); nearest() }
    }
}

/** Variant F: says to tap, where A has the big box. */
@Composable
private fun TapCardChip() {
    Text(
        "Tap card",
        style = MaterialTheme.typography.titleMedium,
        color = TomsColors.InkSoft,
        modifier = Modifier.border(2.dp, TomsColors.Line, RoundedCornerShape(50)).padding(horizontal = 16.dp, vertical = 4.dp),
    )
}

/** Variants C and F: the destinations as buttons in route order, three to a row, the chosen one filled. */
@Composable
private fun StopButtons(choices: StopChoices, selectedId: String, mirrored: Boolean, onPick: (String) -> Unit, onMore: () -> Unit, gap: Dp = Gap, keepWordsWhole: Boolean = false) {
    val cells: List<Stop?> = choices.stops + if (choices.more) listOf<Stop?>(null) else emptyList()
    Column(verticalArrangement = Arrangement.spacedBy(gap)) {
        cells.chunked(3).forEach { row ->
            val padded: List<Pair<Boolean, Stop?>> = row.map { true to it } + List(3 - row.size) { false to null }
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(gap)) {
                (if (mirrored) padded.reversed() else padded).forEach { (present, stop) ->
                    if (!present) {
                        Box(Modifier.weight(1f))
                    } else {
                        val chosen = stop?.id == selectedId
                        Box(
                            Modifier.weight(1f).fillMaxHeight().heightIn(min = TouchTarget)
                                .background(if (chosen) TomsColors.Primary else TomsColors.Surface, RoundedCornerShape(12.dp))
                                .clickable { if (stop == null) onMore() else onPick(stop.id) }
                                .padding(4.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            StopName(stop?.name ?: "More stops", if (chosen) TomsColors.OnPrimary else TomsColors.Ink, keepWordsWhole)
                        }
                    }
                }
            }
        }
    }
}

/** The smallest a stop name is drawn so that its words stay whole. A word longer than this allows is still split. */
private const val SMALLEST_STOP_NAME_SP = 14

/**
 * A stop's name on its button. With [keepWordsWhole] the text gets one step smaller while a line ends in the middle of a word, so
 * "Mahayahay" is not drawn as "Mahayaha" and "y"; a name whose words already fit keeps the normal size.
 */
@Composable
private fun StopName(name: String, color: Color, keepWordsWhole: Boolean) {
    var size by remember(name) { mutableStateOf<TextUnit?>(null) }
    val base = MaterialTheme.typography.labelLarge
    val style = size?.let { base.copy(fontSize = it, lineHeight = it * 1.25f) } ?: base
    Text(
        name,
        style = style,
        color = color,
        textAlign = TextAlign.Center,
        onTextLayout = { layout ->
            if (keepWordsWhole && style.fontSize.value > SMALLEST_STOP_NAME_SP && splitsAWord(layout, name)) size = (style.fontSize.value - 1).sp
        },
    )
}

/** True when any line but the last ends between two letters or digits. */
internal fun splitsAWord(layout: TextLayoutResult, text: String): Boolean =
    (0 until layout.lineCount - 1).any { line ->
        val end = layout.getLineEnd(line)
        end in 1 until text.length && text[end - 1].isLetterOrDigit() && text[end].isLetterOrDigit()
    }

/** Variant D: filled, ticked and worded differently while it is on, and the line under the total says "kept". */
@Composable
private fun KeepTypeButton(on: Boolean, onClick: () -> Unit, modifier: Modifier) {
    if (on) BigButton("✓ Keeping this type", onClick, modifier) else QuietButton("Keep this type", onClick, modifier)
}

@Composable
private fun NoFares(headline: String, reason: String?, onRetry: () -> Unit, canRetry: Boolean) {
    Column(
        Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(Gap, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(headline, style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
        Text(
            "A trip is not started until the fares for this route have been downloaded.",
            style = MaterialTheme.typography.bodyLarge,
            color = TomsColors.InkSoft,
            textAlign = TextAlign.Center,
        )
        reason?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = TomsColors.Bad, textAlign = TextAlign.Center) }
        // With no server address there is nothing to sync from: the way forward is More, not this button.
        if (canRetry) BigButton("Sync now", onRetry)
    }
}

@Composable
private fun StopRow(label: String, value: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = TouchTarget).background(TomsColors.Surface, RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(label, style = MaterialTheme.typography.titleMedium, color = TomsColors.InkSoft)
        Text(value, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
        Text("▾", style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun PassengerButtons(state: ConductorState, nameOf: (String?) -> String, onAdd: (String?) -> Unit, mirrored: Boolean = false) {
    val types: List<String?> = listOf(null) + state.config.discountCategories.filter { it.active }.map { it.id }
    Column(verticalArrangement = Arrangement.spacedBy(Gap)) {
        types.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Gap)) {
                if (mirrored && pair.size == 1) Box(Modifier.weight(1f))
                (if (mirrored) pair.reversed() else pair).forEach { type ->
                    val count = state.tally.counts[type] ?: 0
                    val on = count > 0
                    Box(
                        Modifier.weight(1f).heightIn(min = TouchTarget)
                            .background(if (on) TomsColors.Primary else TomsColors.Paper, RoundedCornerShape(12.dp))
                            .border(2.dp, TomsColors.Primary, RoundedCornerShape(12.dp))
                            .clickable { onAdd(type) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (on) "${nameOf(type)}  $count" else nameOf(type),
                            style = MaterialTheme.typography.labelLarge,
                            color = if (on) TomsColors.OnPrimary else TomsColors.Primary,
                        )
                    }
                }
                if (!mirrored && pair.size == 1) Box(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun ResultArea(
    state: ConductorState,
    nameOf: (String?) -> String,
    onPaid: (Trip) -> Unit,
    onCalc: (Trip) -> Unit,
    onReturn: (Trip) -> Unit,
    onClearAlarm: (Trip) -> Unit,
    onPaidNow: (Trip) -> Unit,
    onLost: (Trip) -> Unit,
    modifier: Modifier,
) {
    when (val r = state.result) {
        null -> Box(
            modifier.fillMaxWidth().heightIn(min = 96.dp).border(3.dp, TomsColors.Line, RoundedCornerShape(16.dp)),
            contentAlignment = Alignment.Center,
        ) { Text("TAP CARD", style = MaterialTheme.typography.headlineMedium, color = TomsColors.InkSoft) }

        is BoardResult.Refused -> Column(
            modifier.fillMaxWidth().background(TomsColors.BadBg, RoundedCornerShape(16.dp)).padding(16.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            StatusChip("Not started", Status.Bad)
            Text(r.message, style = MaterialTheme.typography.titleLarge, color = TomsColors.Bad, textAlign = TextAlign.Center)
        }

        BoardResult.GettingLocation -> Column(
            modifier.fillMaxWidth().background(TomsColors.Paper, RoundedCornerShape(16.dp)).padding(16.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("Getting location…", style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Text(
                "The vehicle has been waiting, so the phone is taking one fresh fix. Boarding continues " +
                    "as soon as it arrives — or without GPS after a few seconds.",
                style = MaterialTheme.typography.bodyMedium,
                color = TomsColors.InkSoft,
                textAlign = TextAlign.Center,
            )
        }

        is BoardResult.Started -> TripCard(r.trip, r.state, "Started", nameOf, modifier, onPaid, onCalc, onReturn, onClearAlarm, onPaidNow, onLost)
        is BoardResult.Existing -> TripCard(r.trip, r.state, "Already on a trip", nameOf, modifier, onPaid, onCalc, onReturn, onClearAlarm, onPaidNow, onLost)
    }
}

@Composable
private fun TripCard(
    trip: Trip,
    state: CardState,
    heading: String,
    nameOf: (String?) -> String,
    modifier: Modifier,
    onPaid: (Trip) -> Unit,
    onCalc: (Trip) -> Unit,
    onReturn: (Trip) -> Unit,
    onClearAlarm: (Trip) -> Unit,
    onPaidNow: (Trip) -> Unit,
    onLost: (Trip) -> Unit,
) {
    val (words, status) = stateWords(state)
    val bg = when (status) {
        Status.Good -> TomsColors.GoodBg
        Status.Bad -> TomsColors.BadBg
        Status.Warn -> TomsColors.WarnBg
        Status.Neutral -> TomsColors.Surface
    }
    var confirmLost by remember { mutableStateOf(false) }
    var confirmPaidNow by remember(trip.id) { mutableStateOf(false) }
    if (confirmPaidNow) ConfirmPaidNowDialog(trip, onConfirm = { confirmPaidNow = false; onPaidNow(trip) }, onDismiss = { confirmPaidNow = false })
    if (confirmLost) ConfirmMarkLostDialog(onConfirm = { confirmLost = false; onLost(trip) }, onDismiss = { confirmLost = false })
    Column(modifier.fillMaxWidth().background(bg, RoundedCornerShape(16.dp)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StatusChip(words, status)
            Text(heading, style = MaterialTheme.typography.bodyMedium, color = TomsColors.InkSoft)
        }
        Text("${formatPesos(trip.fareCentavos)}  ·  ${partyLabel(trip, nameOf)}", style = MaterialTheme.typography.titleLarge, color = TomsColors.Ink)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Gap)) {
            when (state) {
                CardState.ASSIGNED_UNPAID -> {
                    BigButton("Paid", { onPaid(trip) }, Modifier.weight(1f))
                    QuietButton("Calc", { onCalc(trip) }, Modifier.weight(1f))
                    QuietButton("Lost", { confirmLost = true }, Modifier.weight(1f))
                }
                // Not offered on a paid card: the money is already collected, the only step left is the
                // physical return, and losing a paid card is an office matter, not a shift action.
                CardState.ASSIGNED_PAID -> BigButton("Return card", { onReturn(trip) }, Modifier.weight(1f))
                CardState.RETURNED_UNPAID -> {
                    BigButton("Paid now", { confirmPaidNow = true }, Modifier.weight(1f))
                    QuietButton("Clear alarm", { onClearAlarm(trip) }, Modifier.weight(1f))
                }
                else -> Unit
            }
        }
    }
}

/** Asks before a fare is recorded as paid on a card that came back unpaid, showing the amount. */
@Composable
fun ConfirmPaidNowDialog(trip: Trip, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { ph.toms.conductor.reader.ReaderKeyGuard(); Text("Record ${formatPesos(trip.fareCentavos)} as paid?") },
        text = { Text("Only if the passenger has handed over the money. The card then becomes available again.") },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Record paid") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Asks before a card is marked lost. A lost card is not a write-off: the trip stays open, and the
 *  card stays unusable until reconciliation. The trip is still settled when the shift ends. */
@Composable
fun ConfirmMarkLostDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { ph.toms.conductor.reader.ReaderKeyGuard(); Text("Mark this card lost?") },
        text = {
            Text(
                "The card stays lost until it is reconciled, so it cannot be used again. Its trip stays " +
                    "open and is still collected or written off when the shift ends. A lost card is not a write-off.",
                style = MaterialTheme.typography.bodyLarge,
            )
        },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Mark lost") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun StopPicker(title: String, stops: List<Stop>, selectedId: String, onPick: (Stop) -> Unit, onCancel: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(Gap)) {
        Text(title, style = MaterialTheme.typography.headlineMedium)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(stops, key = { it.id }) { stop ->
                val chosen = stop.id == selectedId
                Row(
                    Modifier.fillMaxWidth().heightIn(min = TouchTarget)
                        .background(if (chosen) TomsColors.Primary else TomsColors.Surface, RoundedCornerShape(12.dp))
                        .clickable { onPick(stop) }.padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stop.name, style = MaterialTheme.typography.titleLarge, color = if (chosen) TomsColors.OnPrimary else TomsColors.Ink)
                }
            }
        }
        QuietButton("Cancel", onCancel, Modifier.fillMaxWidth())
    }
}
