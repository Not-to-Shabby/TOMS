package ph.toms.conductor.ble

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class MemoryStore : RmBindingStore {
    override var address: String? = null
    override var adoptionClosed = false
}

private const val MINE = "AA:BB:CC:DD:3C:48"
private const val OTHER = "AA:BB:CC:DD:99:99"
private const val NONE = RmPairingTracker.BOND_NONE
private const val BONDING = RmPairingTracker.BOND_BONDING
private const val BONDED = RmPairingTracker.BOND_BONDED

class RmMachineBindingTest {

    private val store = MemoryStore()
    private val binding = RmMachineBinding(store)

    /** Plays [states] one per poll, repeating the last, and reports (sent, failure). */
    private suspend fun session(address: String, vararg states: Int): Pair<Boolean, RmBondWait?> {
        var poll = 0
        var sent = false
        var failure: RmBondWait? = null
        binding.setUpAfterBond(
            address = address,
            bondState = { states[minOf(poll, states.lastIndex)] },
            timeoutMs = 1_000,
            onFailure = { failure = it },
            wait = { poll++ },
        ) { sent = true }
        return sent to failure
    }

    @Test fun `nothing is sent until the bond, then the accepted machine is remembered`() = runTest {
        binding.accept(MINE)
        assertFalse(binding.mayTalk(MINE, bonded = true))
        assertEquals(true to null, session(MINE, NONE, BONDING, BONDING, BONDED))
        assertEquals(MINE, store.address)
    }

    @Test fun `a refused bond sends nothing and remembers nothing`() = runTest {
        binding.accept(MINE)
        assertEquals(false to RmBondWait.FAILED, session(MINE, BONDING, NONE))
        assertNull(store.address)
    }

    @Test fun `a bond that never finishes sends nothing and remembers nothing`() = runTest {
        binding.accept(MINE)
        assertEquals(false to RmBondWait.TIMED_OUT, session(MINE, BONDING))
        assertNull(store.address)
    }

    @Test fun `a bonded machine nobody accepted gets nothing`() = runTest {
        assertFalse(session(OTHER, BONDED).first)
        assertNull(store.address)
    }

    @Test fun `an unknown machine needs the conductor, and saying no moves on to the next`() {
        assertEquals(RmScanDecision.ASK, binding.onFound(OTHER))
        binding.refuse(OTHER)
        assertEquals(RmScanDecision.IGNORE, binding.onFound(OTHER))
        assertEquals(RmScanDecision.ASK, binding.onFound(MINE))
    }

    @Test fun `an acceptance does not outlive a link that never bonded`() {
        binding.accept(MINE)
        binding.onLinkEnded()
        binding.onBonded(MINE)
        assertNull(store.address)
        assertEquals(RmScanDecision.ASK, binding.onFound(MINE))
    }

    @Test fun `once remembered, other machines are ignored and it reconnects without asking`() {
        binding.accept(MINE)
        binding.onBonded(MINE)
        val restarted = RmMachineBinding(store)
        assertEquals(RmScanDecision.IGNORE, restarted.onFound(OTHER))
        assertEquals(RmScanDecision.CONNECT, restarted.onFound(MINE))
        assertFalse(restarted.mayTalk(OTHER, bonded = true))
        assertFalse(restarted.mayTalk(MINE, bonded = false))
        assertTrue(restarted.mayTalk(MINE, bonded = true))
    }

    @Test fun `an upgraded phone adopts its one trusted and bonded machine`() {
        binding.adoptIfEligible(trusted = setOf(MINE), bonded = setOf(MINE, OTHER))
        assertEquals(MINE, store.address)
        assertEquals(MINE, binding.remembered.value)
    }

    @Test fun `nothing is adopted when it is not clear which machine is meant`() {
        binding.adoptIfEligible(trusted = setOf(MINE, OTHER), bonded = setOf(MINE, OTHER))
        binding.adoptIfEligible(trusted = setOf(MINE), bonded = setOf(OTHER))
        binding.adoptIfEligible(trusted = emptySet(), bonded = setOf(MINE))
        assertNull(store.address)
    }

    @Test fun `after changing machines the old one is not adopted again`() {
        binding.adoptIfEligible(setOf(MINE), setOf(MINE))
        binding.forget()
        binding.adoptIfEligible(setOf(MINE), setOf(MINE))
        assertNull(store.address)
        assertEquals(RmScanDecision.ASK, binding.onFound(MINE))
    }
}
