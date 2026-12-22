package org.opennest.core.safety

import org.opennest.core.api.LinkState
import org.opennest.core.api.PhoneMotion
import org.opennest.core.api.PlatformCondition
import org.opennest.core.api.RecoveryGap
import org.opennest.core.api.TerminationCause
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IngressRecoveryTest {
    private fun recover(h: IngressHarness, at: org.opennest.core.api.MonotonicInstant) {
        h.accepted(
            SafetyInput.ProcessRecovered(RecoveryGap(TerminationCause.CRASH, null), null, at),
            at,
        )
    }

    private fun sessionLostAt1000(): IngressHarness {
        val h = IngressHarness()
        h.connectedDevice(ingressAt(0))
        h.openSession(ingressAt(0))
        h.link(LinkState.DISCONNECTED, 1, ingressAt(1_000))
        return h
    }

    @Test
    fun `OBS-T53 same boot recovery keeps notConnectedSince, condition instants and the saved gap`() {
        val h = sessionLostAt1000()
        h.conditions(setOf(PlatformCondition.TRANSPORT_PERMISSION_MISSING), ingressAt(1_500))
        val gap = assertNotNull(h.device().primaryGap)
        recover(h, ingressAt(10_000))
        val link = h.device().link
        assertEquals(ingressAt(1_000), link.notConnectedSince)
        assertEquals(ingressAt(10_000), link.graceFrom)
        assertEquals(GraceOrigin.RECOVERY, link.graceOrigin)
        assertNull(link.runtimeConnectionId)
        assertEquals(ingressAt(1_500), h.state.platform[PlatformCondition.TRANSPORT_PERMISSION_MISSING])
        assertEquals(gap, h.device().primaryGap)
        recover(h, ingressAt(15_000))
        assertEquals(gap, h.device().primaryGap)
        assertEquals(ingressAt(1_000), h.device().link.notConnectedSince)
    }

    @Test
    fun `recovery of a connected device with a usable primary starts the gap from now with recovery grace`() {
        val h = IngressHarness()
        h.connectedDevice(ingressAt(0))
        h.openSession(ingressAt(0))
        h.observation(ingressLoad(), 1, ingressAt(100))
        recover(h, ingressAt(2_000))
        assertEquals(LinkState.DISCONNECTED, h.device().link.state)
        assertEquals(ingressAt(2_000), h.device().link.notConnectedSince)
        assertEquals(PrimaryGap(ingressAt(2_000), ingressAt(17_000)), h.device().primaryGap)
        assertNotNull(h.device().session)
    }

    @Test
    fun `OBS-T64 recovery resets the motion context and lostInTransit, a trip after it does not defer`() {
        val h = IngressHarness()
        h.connectedDevice(ingressAt(0))
        h.openSession(ingressAt(0))
        listOf(0L, 20_000L, 40_000L, 60_000L).forEach { h.motion(PhoneMotion.VEHICLE_MOVING, ingressAt(it)) }
        h.link(LinkState.DISCONNECTED, 1, ingressAt(61_000), cause = org.opennest.core.api.LinkCause.TIMEOUT)
        assertTrue(h.device().link.lostInTransit)
        val gap = assertNotNull(h.device().primaryGap)
        recover(h, ingressAt(65_000))
        assertEquals(MotionStatus.UNKNOWN, h.state.motion)
        assertFalse(h.device().link.lostInTransit)
        h.motion(PhoneMotion.VEHICLE_MOVING, ingressAt(66_000))
        assertFalse(h.device().link.lostInTransit)
        assertEquals(gap, h.device().primaryGap) // già oltre transientUntil nello stesso boot
    }

    @Test
    fun `OBS-T64 boot change restarts instants from now with recovery grace`() {
        val h = sessionLostAt1000()
        h.conditions(setOf(PlatformCondition.RADIO_OFF), ingressAt(1_500))
        recover(h, ingressAt(500, ingressBoot2))
        val now = ingressAt(500, ingressBoot2)
        assertEquals(now, h.device().link.notConnectedSince)
        assertEquals(PrimaryGap(now, ingressAt(15_500, ingressBoot2)), h.device().primaryGap)
        assertEquals(now, h.state.platform[PlatformCondition.RADIO_OFF])
        // Nessun record del boot precedente è confrontabile: tutto storico.
        assertEquals(MotionStatus.UNKNOWN, h.state.motion)
    }

    @Test
    fun `recovery clears faults, dedup keys and endCandidate`() {
        val h = IngressHarness()
        h.connectedDevice(ingressAt(0))
        h.openSession(ingressAt(0))
        h.observation(ingressLoad(), 1, ingressAt(100), key = "a")
        h.fault(ingressAt(150))
        val device = h.device()
        h.state = h.state.withDevice(device.copy(session = device.session?.copy(endCandidate = EndCandidate(org.opennest.core.api.RecordId("x"), ingressAt(100)))))
        recover(h, ingressAt(200))
        assertTrue(h.device().faults.isEmpty())
        assertTrue(h.device().ordering.dedupKeysThisConnection.isEmpty())
        assertNull(h.device().session?.endCandidate)
    }

    @Test
    fun `recovery without a session of an eligible device sets blindSinceRecovery until the primary is observed`() {
        val h = IngressHarness()
        h.connectedDevice(ingressAt(0))
        recover(h, ingressAt(100))
        assertTrue(h.device().blindSinceRecovery)
        h.connect(1, ingressAt(200))
        h.tick(ingressAt(250))
        assertTrue(h.device().blindSinceRecovery)
        h.observation(ingressLoad(), 1, ingressAt(300))
        assertFalse(h.device().blindSinceRecovery)
    }

    @Test
    fun `recovery of a disabled or research only device is not blind`() {
        val disabled = IngressHarness()
        disabled.configure(enabled = false)
        recover(disabled, ingressAt(100))
        assertFalse(disabled.device().blindSinceRecovery)
        val research = IngressHarness()
        research.configure(firmwareSupported = false)
        recover(research, ingressAt(100))
        assertFalse(research.device().blindSinceRecovery)
    }
}

