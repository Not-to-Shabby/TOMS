package ph.toms.conductor.ble

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What survives a restart about the Return Machine this phone uses. */
interface RmBindingStore {
    var address: String?

    /** True once the conductor has asked to change machines: an older machine is never adopted again without asking. */
    var adoptionClosed: Boolean
}

/** A machine found by the scan that the conductor has not accepted yet. */
data class RmMachineCandidate(val name: String, val address: String)

enum class RmScanDecision { CONNECT, ASK, IGNORE }

/**
 * Which Return Machine this phone talks to. No Android types, so every rule is a plain test.
 *
 * A machine is remembered (by its Bluetooth address) only after Android reports it bonded, and only if the conductor accepted it
 * or it was adopted on upgrade. Android's public API cannot say whether a bond was authenticated.
 */
@Singleton
class RmMachineBinding @Inject constructor(private val store: RmBindingStore) {
    private val _remembered = MutableStateFlow(store.address)
    val remembered: StateFlow<String?> = _remembered.asStateFlow()

    /** Accepted by the conductor, not yet bonded. */
    private var accepted: String? = null

    /** Machines the conductor said no to, for this run. */
    private val refused = mutableSetOf<String>()

    /**
     * Upgrade: a phone that already holds a key for exactly one machine that is still bonded uses that one without asking.
     */
    @Synchronized
    fun adoptIfEligible(trusted: Set<String>, bonded: Set<String>) {
        if (store.address != null || store.adoptionClosed) return
        val only = (trusted intersect bonded).singleOrNull() ?: return
        remember(only)
    }

    @Synchronized
    fun onFound(address: String): RmScanDecision {
        val mine = store.address
        return when {
            mine != null -> if (address == mine) RmScanDecision.CONNECT else RmScanDecision.IGNORE
            address == accepted -> RmScanDecision.CONNECT
            address in refused -> RmScanDecision.IGNORE
            else -> RmScanDecision.ASK
        }
    }

    @Synchronized
    fun accept(address: String) {
        refused.remove(address)
        accepted = address
    }

    @Synchronized
    fun refuse(address: String) {
        refused.add(address)
    }

    /** Android reports [address] bonded. */
    @Synchronized
    fun onBonded(address: String) {
        if (store.address == null && address == accepted) remember(address)
    }

    /** The link is gone: an acceptance that never led to a bond does not carry over. */
    @Synchronized
    fun onLinkEnded() {
        accepted = null
    }

    @Synchronized
    fun forget() {
        store.address = null
        store.adoptionClosed = true
        accepted = null
        refused.clear()
        _remembered.value = null
    }

    /** The one rule for sending anything to a machine. */
    @Synchronized
    fun mayTalk(address: String?, bonded: Boolean): Boolean = bonded && address != null && address == store.address

    private fun remember(address: String) {
        store.address = address
        accepted = null
        _remembered.value = address
    }
}

enum class RmBondWait { BONDED, FAILED, TIMED_OUT }

/** Waits for Android to finish bonding. [bondState] returns a `BluetoothDevice.BOND_*` value. */
suspend fun awaitBond(
    bondState: () -> Int,
    timeoutMs: Long,
    stepMs: Long = 200,
    wait: suspend (Long) -> Unit = { delay(it) },
): RmBondWait {
    var waited = 0L
    var sawBonding = false
    while (true) {
        when (bondState()) {
            RmPairingTracker.BOND_BONDED -> return RmBondWait.BONDED
            RmPairingTracker.BOND_BONDING -> sawBonding = true
            else -> if (sawBonding) return RmBondWait.FAILED
        }
        if (waited >= timeoutMs) return RmBondWait.TIMED_OUT
        wait(stepMs)
        waited += stepMs
    }
}

/** Runs [setUp] only for the remembered machine and only once it is bonded; otherwise [onFailure] and nothing else. */
suspend fun RmMachineBinding.setUpAfterBond(
    address: String,
    bondState: () -> Int,
    timeoutMs: Long,
    onFailure: (RmBondWait) -> Unit,
    wait: suspend (Long) -> Unit = { delay(it) },
    setUp: suspend () -> Unit,
) {
    val result = awaitBond(bondState, timeoutMs, wait = wait)
    if (result == RmBondWait.BONDED) onBonded(address)
    if (mayTalk(address, result == RmBondWait.BONDED)) setUp() else onFailure(result)
}
