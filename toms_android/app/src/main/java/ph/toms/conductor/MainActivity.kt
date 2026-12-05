package ph.toms.conductor

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import ph.toms.conductor.reader.CardReaderManager
import ph.toms.conductor.reader.ReaderKeysScope
import ph.toms.conductor.reader.toReaderKey
import ph.toms.conductor.ui.AssignmentScreen
import ph.toms.conductor.ui.ConductorApp
import ph.toms.conductor.ui.ConductorViewModel
import ph.toms.conductor.ui.EndShiftDialog
import ph.toms.conductor.ui.LoginScreen
import ph.toms.conductor.ui.SessionViewModel
import ph.toms.conductor.ui.ShiftEndedDialog
import ph.toms.conductor.ui.ShiftHistoryViewModel
import ph.toms.conductor.ui.SyncViewModel
import ph.toms.conductor.ui.theme.TomsTheme
import ph.toms.conductor.workprofile.WorkProfileScreen
import ph.toms.conductor.workprofile.WorkProfileViewModel

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    /** Sign-in and the choice of vehicle and route. The server checks the password; the token is kept encrypted so a restart returns to the open shift. */
    private val session: SessionViewModel by viewModels()
    private val conductor: ConductorViewModel by viewModels()
    private val sync: SyncViewModel by viewModels()
    private val history: ShiftHistoryViewModel by viewModels()
    private val workProfile: WorkProfileViewModel by viewModels()

    @Inject lateinit var readers: CardReaderManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            // The keyboard reader takes its keys on this window before a text field or the input method sees them.
            ReaderKeysScope(readers.keys) { TomsTheme {
                // The phone-setup check comes first: nothing else starts until the app runs the way the research setup needs.
                val wp by workProfile.state.collectAsState()
                if (!wp.passed) {
                    WorkProfileScreen(wp.check, workProfile::continueApp, workProfile::continueWithoutProfile, workProfile::recheck)
                    return@TomsTheme
                }
                val s by session.state.collectAsState()
                val c by conductor.state.collectAsState()
                val sy by sync.state.collectAsState()
                // Enrolling opens over everything else, from the login screen and from More. Plain remember: nothing here is secret.
                var enrolOpen by remember { mutableStateOf(false) }
                if (enrolOpen) {
                    ph.toms.conductor.enrol.EnrolScreen(onClose = { enrolOpen = false })
                    return@TomsTheme
                }
                val assignment = s.assignment

                // Choosing a vehicle and route opens the shift (or resumes the same person's open one).
                LaunchedEffect(assignment) {
                    if (assignment != null) {
                        conductor.startShift(assignment.conductor, assignment.vehicle.id, assignment.route.id)
                    }
                }
                // When the shift has ended, or a blocked start was given up, go back to choosing a vehicle.
                LaunchedEffect(c.shift, c.blockedBy, c.endPrompt) {
                    if (assignment != null && c.shift == null && c.blockedBy == null && c.endPrompt == null) {
                        session.endAssignment()
                    }
                }

                when {
                    s.conductor == null -> LoginScreen(s.loginError, s.busy, session::login, enrolled = sy.isEnrolled, onEnrol = { enrolOpen = true })
                    assignment == null -> {
                        AssignmentScreen(s.vehicles, s.routes, session::assign)
                        // The final figures of the shift that just ended stay visible on the vehicle screen.
                        c.endedSummary?.let { ShiftEndedDialog(it, c.config, c.endedContinues, conductor::acknowledgeEnded) }
                    }
                    c.shift == null -> {
                        // Waiting for the shift to open, or for an earlier shift to be ended first.
                        AssignmentScreen(s.vehicles, s.routes, session::assign)
                        c.endPrompt?.let { prompt ->
                            EndShiftDialog(
                                prompt = prompt,
                                forPreviousShift = c.blockedBy != null,
                                busy = c.ending,
                                onGoBack = conductor::abandonBlockedStart,
                                onWriteOff = { conductor.confirmEndShift(writeOff = true) },
                                onEnd = { conductor.confirmEndShift(writeOff = false) },
                                onCancel = conductor::abandonBlockedStart,
                            )
                        }
                    }
                    else -> {
                        val vehicleDisplay = if (assignment.vehicle.id.isNotBlank() && assignment.vehicle.plate.isNotBlank() && assignment.vehicle.id != assignment.vehicle.plate) {
                            "${assignment.vehicle.id} (${assignment.vehicle.plate})"
                        } else {
                            assignment.vehicle.plate.ifBlank { assignment.vehicle.id }
                        }
                        ConductorApp(
                            vm = conductor,
                            syncVm = sync,
                            historyVm = history,
                            readers = readers,
                            header = "$vehicleDisplay  ·  ${assignment.route.name}",
                            state = c,
                            sync = sy,
                            onSignOut = session::signOut,
                            onEnrol = { enrolOpen = true },
                        )
                    }
                }
            } }
        }
    }

    /** The keyboard reader's keys never reach a view of this window, whatever has focus. Other keys go on as before. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean = readers.keys.offer(event.toReaderKey()) || super.dispatchKeyEvent(event)
}
