package org.opennest.core.safety

import org.opennest.core.api.AdapterEvent
import org.opennest.core.api.ClosureState
import org.opennest.core.api.DeadlineUrgency
import org.opennest.core.api.DeviceId
import org.opennest.core.api.DeviceObservation
import org.opennest.core.api.LinkCause
import org.opennest.core.api.LinkState
import org.opennest.core.api.LoadState
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.ObservationQuality
import org.opennest.core.api.PlatformCondition
import org.opennest.core.api.PlatformEvent
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.SafetyAssessment
import org.opennest.core.api.SafetyStatus
import org.opennest.core.api.SessionEvent
import org.opennest.core.api.SignalValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Scenari end-to-end su `reduceSafety` (RFC-003 §14, §15): ingresso, sessione, decisione e scadenze insieme.
 * Valori di policy di laboratorio (RFC-003 §4.3): G = 3 s, sync = 5 s, conferma = 2 s, ripristino = 10 s,
 * escalation locale = 60 s, età massima = 15 s.
 */
class ReducerScenarioTest {
    private class Scenario(private val device: DeviceId = ingressDevice) {
        val policy = ingressPolicy()
        var state: SafetyState = SafetyState.EMPTY
        var last: SafetyReduction? = null
        private var sequence = 0L
        private var connectionId = 0L

        fun apply(ms: Long, input: SafetyInput): SafetyReduction {
            val r = reduceSafety(state, input, ingressAt(ms), wallClockMs = 0, policy = policy)
            state = r.state
            last = r
            return r
        }

        fun configure(ms: Long, enabled: Boolean = true, firmwareSupported: Boolean = true, confirmed: Boolean = false) =
            apply(
                ms,
                SafetyInput.Configure(
                    device, ingressProfile(), enabled, firmwareSupported,
                    riskReviewConfirmed = confirmed, stateLost = false, receivedAt = ingressAt(ms),
                ),
            )

        fun connect(ms: Long): SafetyReduction {
            connectionId += 1
            link(ms, LinkState.CONNECTING, null)
            return link(ms, LinkState.CONNECTED, null)
        }

        fun disconnect(ms: Long, cause: LinkCause = LinkCause.TIMEOUT) = link(ms, LinkState.DISCONNECTED, cause)

        private fun link(ms: Long, s: LinkState, cause: LinkCause?) = apply(
            ms,
            SafetyInput.Platform(PlatformEvent.LinkChanged(device, s, cause, connectionId), ingressAt(ms)),
        )

        fun conditions(ms: Long, vararg c: PlatformCondition) = apply(
            ms, SafetyInput.Platform(PlatformEvent.ConditionsChanged(c.toSet()), ingressAt(ms)),
        )

        fun reading(
            ms: Long,
            value: SignalValue,
            quality: ObservationQuality = ObservationQuality.DIRECT,
        ): SafetyReduction {
            sequence += 1
            val obs = DeviceObservation(device, value, quality, sequence, "e1", "k$sequence-$ms", null)
            return apply(ms, SafetyInput.Adapter(AdapterEvent.Observation(obs), ingressAt(ms)))
        }

        fun load(ms: Long, s: LoadState = LoadState.LOAD_DETECTED) = reading(ms, SignalValue.SeatLoad(s))

        fun tick(ms: Long) = apply(ms, SafetyInput.Tick)

        fun assessment(id: DeviceId = device): SafetyAssessment = state.devices.getValue(id).assessment!!
    }

    private fun Scenario.seated(): Scenario {
        configure(0)
        connect(100)
        load(200)
        return this
    }

    @Test
    fun `OBS-T01 OBS-T21 positive reading starts a session automatically`() {
        val s = Scenario()
        s.configure(0)
        s.connect(100)
        val r = s.load(200)
        val a = s.assessment()
        assertEquals(SafetyStatus.MONITORING, a.status)
        assertEquals(ReasonCode.OCCUPANCY_OBSERVED, a.primaryReason)
        assertTrue(ReasonCode.SESSION_STARTED in a.reasons)
        assertTrue(r.sessionEvents.single() is SessionEvent.Started)
    }

    @Test
    fun `OBS-T02 confirmed NO_LOAD ends the session with EMPTY_OBSERVED`() {
        val s = Scenario().seated()
        s.load(1_000, LoadState.NO_LOAD)
        assertEquals(ReasonCode.SESSION_END_PENDING, s.assessment().primaryReason)
        assertEquals(SafetyStatus.MONITORING, s.assessment().status)
        val r = s.tick(3_000)
        assertEquals(SafetyStatus.EMPTY_OBSERVED, s.assessment().status)
        assertTrue(r.sessionEvents.single() is SessionEvent.Ended)
    }

    @Test
    fun `OBS-T43 LOAD_DETECTED during confirmation keeps the session open`() {
        val s = Scenario().seated()
        s.load(1_000, LoadState.NO_LOAD)
        val r = s.load(2_000)
        assertEquals(SafetyStatus.MONITORING, s.assessment().status)
        assertTrue(r.sessionEvents.none { it is SessionEvent.Ended })
        assertNull(s.state.devices.getValue(ingressDevice).session!!.endCandidate)
    }

    @Test
    fun `OBS-T04 link lost after positive reading is never reassuring`() {
        val s = Scenario().seated()
        s.disconnect(1_000)
        assertEquals(ReasonCode.LINK_INTERRUPTED, s.assessment().primaryReason)
        assertEquals(SafetyStatus.ATTENTION_REQUIRED, s.assessment().status)
        s.tick(4_000)
        assertEquals(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, s.assessment().primaryReason)
        assertEquals(SafetyStatus.ATTENTION_REQUIRED, s.assessment().status)
    }

    @Test
    fun `OBS-T04 negative - a lost link with a session never yields a reassuring status over time`() {
        val s = Scenario().seated()
        s.disconnect(1_000)
        for (t in 1_000L..400_000L step 1_000L) {
            s.tick(t)
            val status = s.assessment().status
            assertTrue(
                status == SafetyStatus.ATTENTION_REQUIRED || status == SafetyStatus.DANGER,
                "t=$t status=$status",
            )
        }
    }

    @Test
    fun `OBS-T05 link lost without a session carries no risk reason`() {
        val s = Scenario()
        s.configure(0)
        s.connect(100)
        s.disconnect(1_000)
        s.tick(10_000)
        val a = s.assessment()
        assertEquals(SafetyStatus.NOT_MONITORING, a.status)
        assertEquals(ReasonCode.NO_ACTIVE_SESSION, a.primaryReason)
    }

    @Test
    fun `OBS-T22 link lost after EMPTY_OBSERVED stays not monitoring`() {
        val s = Scenario().seated()
        s.load(1_000, LoadState.NO_LOAD)
        s.tick(3_000)
        s.disconnect(4_000)
        s.tick(20_000)
        assertEquals(SafetyStatus.NOT_MONITORING, s.assessment().status)
    }

    @Test
    fun `OBS-T07 reconnection with a fresh reading returns to MONITORING`() {
        val s = Scenario().seated()
        s.disconnect(1_000)
        s.connect(2_000)
        s.load(2_500)
        assertEquals(SafetyStatus.MONITORING, s.assessment().status)
        assertEquals(ReasonCode.OCCUPANCY_OBSERVED, s.assessment().primaryReason)
    }

    @Test
    fun `OBS-T08 reconnection without a reading never returns to MONITORING by itself`() {
        val s = Scenario().seated()
        s.disconnect(1_000)
        s.connect(2_000)
        assertEquals(ReasonCode.SYNC_PENDING, s.assessment().primaryReason)
        s.tick(60_000)
        assertEquals(ReasonCode.SENSOR_STATE_UNKNOWN, s.assessment().primaryReason)
        assertEquals(SafetyStatus.ATTENTION_REQUIRED, s.assessment().status)
    }

    @Test
    fun `OBS-T09 duplicate reading is rejected and leaves the revision unchanged`() {
        val s = Scenario().seated()
        s.tick(250) // SESSION_STARTED è secondario solo nella valutazione che avvia la sessione (§8.3)
        val revision = s.assessment().revision
        val duplicate = DeviceObservation(
            ingressDevice, SignalValue.SeatLoad(LoadState.LOAD_DETECTED), ObservationQuality.DIRECT, 2, "e1", "k1-200", null,
        )
        val r = s.apply(300, SafetyInput.Adapter(AdapterEvent.Observation(duplicate), ingressAt(300)))
        assertEquals(RejectReason.DUPLICATE, r.rejected)
        assertEquals(revision, s.assessment().revision)
    }

    @Test
    fun `OBS-T11 clock going backwards is rejected and leaves the state unchanged`() {
        val s = Scenario().seated()
        val before = s.state
        val r = s.tick(100)
        assertEquals(RejectReason.CLOCK_VIOLATION, r.rejected)
        assertEquals(before, s.state)
    }

    @Test
    fun `OBS-T11 input received after now is rejected`() {
        val s = Scenario().seated()
        val before = s.state
        val r = s.apply(300, SafetyInput.Attestation(ingressDevice, ingressAt(900)))
        assertEquals(RejectReason.CLOCK_VIOLATION, r.rejected)
        assertEquals(before, s.state)
    }

    @Test
    fun `OBS-T14 revoked transport permission with a session asks for attention`() {
        val s = Scenario().seated()
        s.conditions(1_000, PlatformCondition.TRANSPORT_PERMISSION_MISSING)
        assertEquals(SafetyStatus.ATTENTION_REQUIRED, s.assessment().status)
        assertEquals(ReasonCode.PERMISSION_MISSING, s.assessment().primaryReason)
    }

    @Test
    fun `OBS-T26 radio off is a local cause only until localLossEscalationMs`() {
        val s = Scenario().seated()
        s.conditions(1_000, PlatformCondition.RADIO_OFF)
        s.tick(60_999)
        assertEquals(ReasonCode.RADIO_OFF, s.assessment().primaryReason)
        s.tick(61_000)
        assertEquals(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, s.assessment().primaryReason)
        assertEquals(SafetyStatus.ATTENTION_REQUIRED, s.assessment().status)
    }

    @Test
    fun `OBS-T33 interrupted link schedules the evaluation at notConnectedSince plus G as critical window`() {
        val s = Scenario().seated()
        val r = s.disconnect(1_000)
        val next = r.nextEvaluationAt!!
        assertEquals(MonotonicInstant(ingressBoot, 4_000), next.at)
        assertEquals(DeadlineUrgency.CRITICAL_WINDOW, next.urgency)
        s.tick(4_000)
        assertEquals(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, s.assessment().primaryReason)
    }

    @Test
    fun `OBS-T29 connected device without a readable state is MONITORING_LOST without a session`() {
        val s = Scenario()
        s.configure(0)
        s.connect(100)
        s.tick(10_000)
        assertEquals(SafetyStatus.MONITORING_LOST, s.assessment().status)
        assertEquals(ReasonCode.SENSOR_STATE_UNKNOWN, s.assessment().primaryReason)
    }

    @Test
    fun `OBS-T24 INFERRED NO_LOAD does not close the session`() {
        val s = Scenario().seated()
        s.reading(1_000, SignalValue.SeatLoad(LoadState.NO_LOAD), ObservationQuality.INFERRED)
        s.tick(10_000)
        assertEquals(ReasonCode.NEGATIVE_EVIDENCE_UNVERIFIED, s.assessment().primaryReason)
        assertTrue(s.state.devices.getValue(ingressDevice).session != null)
    }

    @Test
    fun `OBS-T06 heartbeat missing beyond max age is STALE at receivedAt plus maxObservationAgeMs`() {
        val s = Scenario().seated()
        s.tick(14_999)
        assertEquals(ReasonCode.OCCUPANCY_OBSERVED, s.assessment().primaryReason)
        s.tick(15_200)
        assertEquals(ReasonCode.OBSERVATION_STALE, s.assessment().primaryReason)
        assertEquals(SafetyStatus.ATTENTION_REQUIRED, s.assessment().status)
    }

    @Test
    fun `OBS-T44 unsupported firmware keeps the session open`() {
        val s = Scenario().seated()
        s.configure(1_000, firmwareSupported = false)
        assertTrue(s.state.devices.getValue(ingressDevice).session != null)
        assertEquals(ReasonCode.FIRMWARE_UNSUPPORTED, s.assessment().primaryReason)
        assertNotEquals(SafetyStatus.NOT_MONITORING, s.assessment().status)
    }

    @Test
    fun `OBS-T45 disabling monitoring with a session needs the risk review`() {
        val s = Scenario().seated()
        val before = s.state
        val r = s.configure(1_000, enabled = false)
        assertEquals(RejectReason.RISK_REVIEW_REQUIRED, r.rejected)
        assertEquals(before.devices.getValue(ingressDevice).session, s.state.devices.getValue(ingressDevice).session)
    }

    @Test
    fun `OBS-T34 disabling monitoring with the risk review ends the session`() {
        val s = Scenario().seated()
        val r = s.configure(1_000, enabled = false, confirmed = true)
        assertEquals(SafetyStatus.NOT_MONITORING, s.assessment().status)
        assertEquals(ReasonCode.MONITORING_DISABLED, s.assessment().primaryReason)
        assertTrue(r.sessionEvents.single() is SessionEvent.Ended)
    }

    @Test
    fun `OBS-T27 attestation with the link lost ends the session`() {
        val s = Scenario().seated()
        s.disconnect(1_000)
        val r = s.apply(2_000, SafetyInput.Attestation(ingressDevice, ingressAt(2_000)))
        assertEquals(SafetyStatus.NOT_MONITORING, s.assessment().status)
        assertTrue(r.sessionEvents.single() is SessionEvent.Ended)
    }

    @Test
    fun `OBS-T28 attestation with a current positive reading keeps the session`() {
        val s = Scenario().seated()
        val r = s.apply(500, SafetyInput.Attestation(ingressDevice, ingressAt(500)))
        assertEquals(SafetyStatus.MONITORING, s.assessment().status)
        assertTrue(r.sessionEvents.isEmpty())
    }

    @Test
    fun `OBS-T15 two devices keep independent sessions and states`() {
        val second = DeviceId("ingress-dev-2")
        val a = Scenario(ingressDevice)
        a.seated()
        // secondo dispositivo sullo stesso stato
        val b = Scenario(second)
        b.state = a.state
        b.configure(300)
        b.connect(400)
        b.load(500)
        a.state = b.state
        a.disconnect(1_000)
        a.tick(5_000)
        assertEquals(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, a.assessment(ingressDevice).primaryReason)
        assertEquals(ReasonCode.OCCUPANCY_OBSERVED, a.assessment(second).primaryReason)
    }

    @Test
    fun `OBS-T03 closed clip alone is never an occupancy evidence`() {
        val s = Scenario()
        s.configure(0)
        s.connect(100)
        s.reading(200, SignalValue.Restraint(ClosureState.CLOSED))
        // il profilo cuscino non ha RESTRAINT_CLOSURE: l'osservazione è rifiutata, nessuna sessione
        assertEquals(RejectReason.SIGNAL_NOT_IN_PROFILE, s.last!!.rejected)
        assertNull(s.state.devices.getValue(ingressDevice).session)
    }

    @Test
    fun `changed assessments are reported only when the content changes`() {
        val s = Scenario().seated()
        s.tick(300) // fa sparire il motivo secondario SESSION_STARTED
        val r = s.tick(500)
        assertTrue(r.changedAssessments.isEmpty())
    }
}

class SeparationConfirmedTest {
    private val policy = ingressPolicy()

    private fun seatedState(): SafetyState {
        var state = SafetyState.EMPTY
        fun go(ms: Long, input: SafetyInput) {
            state = reduceSafety(state, input, ingressAt(ms), 0, policy).state
        }
        go(0, SafetyInput.Configure(ingressDevice, ingressProfile(), true, true, false, false, ingressAt(0)))
        go(100, SafetyInput.Platform(PlatformEvent.LinkChanged(ingressDevice, LinkState.CONNECTING, null, 1), ingressAt(100)))
        go(100, SafetyInput.Platform(PlatformEvent.LinkChanged(ingressDevice, LinkState.CONNECTED, null, 1), ingressAt(100)))
        val obs = DeviceObservation(
            ingressDevice, SignalValue.SeatLoad(LoadState.LOAD_DETECTED), ObservationQuality.DIRECT, 1, "e1", "k1", null,
        )
        go(200, SafetyInput.Adapter(AdapterEvent.Observation(obs), ingressAt(200)))
        return state
    }

    @Test
    fun `OBS-T16 injected SEPARATION_CONFIRMED with a session is DANGER immediately`() {
        val r = reduceSafetyWith(
            seatedState(), SafetyInput.Tick, ingressAt(300), 0, policy, separationConfirmed = setOf(ingressDevice),
        )
        val a = r.state.devices.getValue(ingressDevice).assessment!!
        assertEquals(SafetyStatus.DANGER, a.status)
        assertEquals(ReasonCode.SEPARATION_CONFIRMED, a.primaryReason)
        assertTrue(a.evidenceIds.any { it.value.startsWith("SEPARATION_CONFIRMED:") })
    }

    @Test
    fun `OBS-T16 injected SEPARATION_CONFIRMED without a session has no effect`() {
        var state = SafetyState.EMPTY
        state = reduceSafety(
            state,
            SafetyInput.Configure(ingressDevice, ingressProfile(), true, true, false, false, ingressAt(0)),
            ingressAt(0), 0, policy,
        ).state
        val r = reduceSafetyWith(state, SafetyInput.Tick, ingressAt(300), 0, policy, setOf(ingressDevice))
        assertNotEquals(SafetyStatus.DANGER, r.state.devices.getValue(ingressDevice).assessment!!.status)
    }

    @Test
    fun `a lost link never produces SEPARATION_CONFIRMED`() {
        var state = seatedState()
        state = reduceSafety(
            state,
            SafetyInput.Platform(
                PlatformEvent.LinkChanged(ingressDevice, LinkState.DISCONNECTED, LinkCause.TIMEOUT, 1), ingressAt(1_000),
            ),
            ingressAt(1_000), 0, policy,
        ).state
        val r = reduceSafety(state, SafetyInput.Tick, ingressAt(100_000), 0, policy)
        val a = r.state.devices.getValue(ingressDevice).assessment!!
        assertNotEquals(ReasonCode.SEPARATION_CONFIRMED, a.primaryReason)
        assertEquals(SafetyStatus.ATTENTION_REQUIRED, a.status)
    }
}

/** Rilievi della review (issue #12): esiti fail-open sul segnale primario. */
class ReviewRegressionTest {
    private val policy = ingressPolicy()
    private var state = SafetyState.EMPTY
    private var seq = 0L

    private fun go(ms: Long, input: SafetyInput): SafetyReduction {
        val r = reduceSafety(state, input, ingressAt(ms), 0, policy)
        state = r.state
        return r
    }

    private fun seated() {
        go(0, SafetyInput.Configure(ingressDevice, ingressProfile(), true, true, false, false, ingressAt(0)))
        go(100, SafetyInput.Platform(PlatformEvent.LinkChanged(ingressDevice, LinkState.CONNECTING, null, 1), ingressAt(100)))
        go(100, SafetyInput.Platform(PlatformEvent.LinkChanged(ingressDevice, LinkState.CONNECTED, null, 1), ingressAt(100)))
        reading(200, LoadState.LOAD_DETECTED)
    }

    private fun reading(ms: Long, s: LoadState) {
        seq += 1
        val o = DeviceObservation(ingressDevice, SignalValue.SeatLoad(s), ObservationQuality.DIRECT, seq, "e1", "k$seq", null)
        go(ms, SafetyInput.Adapter(AdapterEvent.Observation(o), ingressAt(ms)))
    }

    private fun device() = state.devices.getValue(ingressDevice)

    @Test
    fun `DEGRADED survives a fault and a newer record and never lets NO_LOAD reduce the risk`() {
        seated()
        go(300, SafetyInput.Adapter(
            AdapterEvent.CapabilityChanged(ingressDevice, org.opennest.core.api.PhysicalSignal.SEAT_OCCUPANCY, org.opennest.core.api.RuntimeAvailability.DEGRADED),
            ingressAt(300),
        ))
        go(400, SafetyInput.Adapter(
            AdapterEvent.Fault(ingressDevice, org.opennest.core.api.FaultCode.SENSOR_ERROR, setOf(org.opennest.core.api.PhysicalSignal.SEAT_OCCUPANCY), true),
            ingressAt(400),
        ))
        reading(500, LoadState.NO_LOAD)
        assertTrue(org.opennest.core.api.PhysicalSignal.SEAT_OCCUPANCY in device().degraded)
        go(10_000, SafetyInput.Tick)
        assertTrue(device().session != null)
        assertNotEquals(SafetyStatus.EMPTY_OBSERVED, device().assessment!!.status)
        assertEquals(ReasonCode.NEGATIVE_EVIDENCE_UNVERIFIED, device().assessment!!.primaryReason)
    }

    @Test
    fun `AVAILABLE clears the DEGRADED marking`() {
        seated()
        val sig = org.opennest.core.api.PhysicalSignal.SEAT_OCCUPANCY
        go(300, SafetyInput.Adapter(AdapterEvent.CapabilityChanged(ingressDevice, sig, org.opennest.core.api.RuntimeAvailability.DEGRADED), ingressAt(300)))
        go(400, SafetyInput.Adapter(AdapterEvent.CapabilityChanged(ingressDevice, sig, org.opennest.core.api.RuntimeAvailability.AVAILABLE), ingressAt(400)))
        assertTrue(device().degraded.isEmpty())
    }

    @Test
    fun `a fault listing an unknown signal still applies to the known primary`() {
        seated()
        val unknown = org.opennest.core.api.PhysicalSignal.VEHICLE_DOOR
        val r = go(
            300,
            SafetyInput.Adapter(
                AdapterEvent.Fault(
                    ingressDevice, org.opennest.core.api.FaultCode.SENSOR_ERROR,
                    setOf(org.opennest.core.api.PhysicalSignal.SEAT_OCCUPANCY, unknown), true,
                ),
                ingressAt(300),
            ),
        )
        assertNull(r.rejected)
        assertEquals(ReasonCode.DEVICE_FAULT, device().assessment!!.primaryReason)
        assertEquals(SafetyStatus.ATTENTION_REQUIRED, device().assessment!!.status)
    }

    @Test
    fun `a fault listing only unknown signals is rejected`() {
        seated()
        val r = go(
            300,
            SafetyInput.Adapter(
                AdapterEvent.Fault(ingressDevice, org.opennest.core.api.FaultCode.SENSOR_ERROR, setOf(org.opennest.core.api.PhysicalSignal.VEHICLE_DOOR), true),
                ingressAt(300),
            ),
        )
        assertEquals(RejectReason.SIGNAL_NOT_IN_PROFILE, r.rejected)
    }

    @Test
    fun `a negative grace in the policy is rejected as POLICY_MISSING`() {
        val bad = policy.copy(recoveryGraceMs = -1)
        val r = reduceSafety(
            SafetyState.EMPTY,
            SafetyInput.Configure(ingressDevice, ingressProfile(), true, true, false, false, ingressAt(0)),
            ingressAt(0), 0, bad,
        )
        assertEquals(RejectReason.POLICY_MISSING, r.rejected)
    }
}
