package ph.toms.conductor.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ph.toms.conductor.data.Assignment
import ph.toms.conductor.data.RouteInfo
import ph.toms.conductor.data.SessionRepository
import ph.toms.conductor.data.TripRepository
import ph.toms.conductor.data.Vehicle
import ph.toms.conductor.telemetry.DeviceStatusReporter

data class SessionUiState(
    val conductor: String? = null,
    val loginError: String? = null,
    val busy: Boolean = false,
    val vehicles: List<Vehicle> = emptyList(),
    val routes: List<RouteInfo> = emptyList(),
    val assignment: Assignment? = null,
)

@HiltViewModel
class SessionViewModel @Inject constructor(
    private val repo: SessionRepository,
    private val trips: TripRepository,
    private val statusReporter: DeviceStatusReporter,
) : ViewModel() {

    private val _state = MutableStateFlow(SessionUiState())
    val state: StateFlow<SessionUiState> = _state.asStateFlow()

    init {
        restoreSession()
        viewModelScope.launch {
            trips.observeServerConfig().collect { config ->
                if (config != null) {
                    val vList = if (config.vehicleId.isNotBlank()) {
                        listOf(Vehicle(config.vehicleId, config.vehiclePlate))
                    } else {
                        repo.vehicles()
                    }
                    val rList = if (config.routeId.isNotBlank()) {
                        listOf(RouteInfo(config.routeId, config.routeName))
                    } else {
                        repo.routes()
                    }
                    _state.update { s ->
                        s.copy(
                            vehicles = vList,
                            routes = rList,
                        )
                    }
                }
            }
        }
    }

    fun login(username: String, password: String) {
        _state.update { it.copy(busy = true, loginError = null) }
        viewModelScope.launch {
            repo.login(username, password)
                .onSuccess { name ->
                    val serverConfig = trips.loadServerConfig()
                    val vehicles = if (serverConfig != null && serverConfig.vehicleId.isNotBlank()) {
                        listOf(Vehicle(serverConfig.vehicleId, serverConfig.vehiclePlate))
                    } else {
                        repo.vehicles()
                    }
                    val routes = if (serverConfig != null && serverConfig.routeId.isNotBlank()) {
                        listOf(RouteInfo(serverConfig.routeId, serverConfig.routeName))
                    } else {
                        repo.routes()
                    }
                    _state.update {
                        it.copy(busy = false, conductor = name, vehicles = vehicles, routes = routes)
                    }
                }
                .onFailure { e -> _state.update { it.copy(busy = false, loginError = e.message) } }
        }
    }

    /**
     * After a restart: the conductor who was signed in (until the server's token expires) and, if their shift is
     * still open, straight back to it. A shift that belongs to someone else is left for the usual resume-or-end rules.
     */
    private fun restoreSession() {
        viewModelScope.launch {
            val name = repo.restore(System.currentTimeMillis()) ?: return@launch
            val serverConfig = trips.loadServerConfig()
            val vehicles = if (serverConfig != null && serverConfig.vehicleId.isNotBlank()) {
                listOf(Vehicle(serverConfig.vehicleId, serverConfig.vehiclePlate))
            } else {
                repo.vehicles()
            }
            val routes = if (serverConfig != null && serverConfig.routeId.isNotBlank()) {
                listOf(RouteInfo(serverConfig.routeId, serverConfig.routeName))
            } else {
                repo.routes()
            }
            val open = trips.openShift()?.takeIf { it.conductor.trim().equals(name.trim(), ignoreCase = true) }
            val assignment = open?.let {
                Assignment(
                    name,
                    vehicles.firstOrNull { v -> v.id == it.vehicleId } ?: Vehicle(it.vehicleId, it.vehicleId),
                    routes.firstOrNull { r -> r.id == it.routeId } ?: RouteInfo(it.routeId, it.routeId),
                )
            }
            _state.update { it.copy(conductor = name, vehicles = vehicles, routes = routes, assignment = assignment) }
        }
    }

    /** Ends the sign-in only. The shift stays open in the database, and the same conductor can resume it.
     *  The heartbeat pauses with the sign-in: nobody is on the vehicle, so nobody is reporting. */
    fun signOut() {
        repo.signOut()
        statusReporter.pause()
        _state.update { it.copy(conductor = null, assignment = null, loginError = null) }
    }

    fun assign(vehicle: Vehicle, route: RouteInfo) {
        val conductor = _state.value.conductor ?: return
        _state.update { it.copy(assignment = Assignment(conductor, vehicle, route)) }
    }

    /** Back to choosing a vehicle and route. The conductor stays signed in. */
    fun endAssignment() = _state.update { it.copy(assignment = null) }
}
