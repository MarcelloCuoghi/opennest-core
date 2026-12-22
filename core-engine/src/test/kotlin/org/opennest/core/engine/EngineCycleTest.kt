package org.opennest.core.engine

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.opennest.core.alarm.EscalationStep
import org.opennest.core.alarm.IncidentLifecycle
import org.opennest.core.alarm.ResolutionKind
import org.opennest.core.alarm.RiskFamily
import org.opennest.core.api.AdapterEvent
import org.opennest.core.api.AlarmIntent
import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.AlertIntensity
import org.opennest.core.api.CapabilityAccess
import org.opennest.core.api.CapabilityDescriptor
import org.opennest.core.api.Deadline
import org.opennest.core.api.DeadlineUrgency.CRITICAL_WINDOW
import org.opennest.core.api.DeadlineUrgency.NORMAL
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeliveryOutcome
import org.opennest.core.api.DeliveryStatus
import org.opennest.core.api.DeviceObservation
import org.opennest.core.api.LinkCause
import org.opennest.core.api.LinkState
import org.opennest.core.api.LoadState
import org.opennest.core.api.ObservationQuality
import org.opennest.core.api.ObservationSemantics
import org.opennest.core.api.OrderingGuarantee
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.PlatformCondition
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.SignalValue
import org.opennest.core.api.StateOnConnect
import org.opennest.core.api.UpdateMode
import org.opennest.core.safety.RejectReason
import org.opennest.testfixtures.RecordingDelivery
import org.opennest.testfixtures.Synthetic
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Ordine per input, scadenze e controlli dell'engine (RFC-007 §4.1, §4.3). */
class EngineCycleTest {
    private val outageReasons = setOf(ReasonCode.LINK_INTERRUPTED, ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY)

    private fun List<StateCommit>.primaryReasons(): Set<ReasonCode> =
        mapNotNull { it.state.safety.devices[DEV]?.assessment?.primaryReason }.toSet()

    // --- ENG-T04 ---

    /** Alla policy di simulazione si aggiunge uno step `WARNING` ritardato: produce una scadenza `NORMAL`. */
    private val delayedWarning = Synthetic.alarmPolicy.copy(
        steps = Synthetic.alarmPolicy.steps + EscalationStep(
            "warning-1", AlarmLevel.WARNING, setOf(RiskFamily.MONITORING_DEGRADED), 2_000,
            setOf(DeliveryChannel.SYSTEM_NOTIFICATION), AlertIntensity.NORMAL, false,
        ),
    )

    @Test
    fun `ENG-T04 the earliest deadline is scheduled with the highest pending urgency and the tick refreshes both`() = runTest {
        val host = TestHost(this, alarmPolicy = delayedWarning)
        val p = host.started()
        assertNull(p.scheduler.scheduled)
        p.openDegraded()
        // Allarme: 3 s, NORMAL. Sicurezza: fine della causa locale a 61 s, CRITICAL_WINDOW.
        assertEquals(host.deadline(3_000, CRITICAL_WINDOW), p.scheduler.scheduled)

        val before = p.executed.size
        p.fireAt(3_000)
        assertEquals(listOf(DeliveryChannel.SYSTEM_NOTIFICATION), p.executed.drop(before).map { it.channel })
        assertEquals(host.deadline(61_000, CRITICAL_WINDOW), p.scheduler.scheduled)

        // Un Tick in ritardo non salta la transizione, e lo stesso Tick aggiorna anche la scadenza dell'allarme.
        p.fireAt(80_000)
        assertEquals(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, p.assessment.primaryReason)
        assertEquals(AlarmLevel.CRITICAL, p.incident(RiskFamily.POSSIBLE_SEPARATION).level)
        assertEquals(host.deadline(90_000, CRITICAL_WINDOW), p.scheduler.scheduled)
    }

    @Test
    fun `ENG-T04 a deadline without critical candidates is NORMAL and is cancelled when nothing is pending`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        p.at(0, Synthetic.configure(DEV))
        assertNull(p.scheduler.scheduled)
        p.at(0, Synthetic.link(DEV, LinkState.CONNECTED, 1))
        assertEquals(host.deadline(5_000, NORMAL), p.scheduler.scheduled)
        p.at(1_000, Synthetic.link(DEV, LinkState.DISCONNECTED, 1, LinkCause.TIMEOUT))
        assertNull(p.scheduler.scheduled)
    }

    @Test
    fun `ENG-T04 merging keeps the minimum and the highest urgency in either order`() = runTest {
        val host = TestHost(this@runTest)
        val soon = host.deadline(1_000, NORMAL)
        val late = host.deadline(2_000, CRITICAL_WINDOW)
        val expected: Deadline = host.deadline(1_000, CRITICAL_WINDOW)
        assertEquals(expected, mergeDeadlines(soon, late))
        assertEquals(expected, mergeDeadlines(late, soon))
        assertEquals(soon, mergeDeadlines(soon, host.deadline(2_000, NORMAL)))
        assertEquals(soon, mergeDeadlines(null, soon))
        assertEquals(late, mergeDeadlines(late, null))
        assertNull(mergeDeadlines(null, null))
    }

    // --- ENG-T06, ENG-T16 ---

    @Test
    fun `ENG-T06 ConfirmPhysicalCheck closes the session and resolves incidents in one commit`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        p.openCritical()
        val before = host.memory.commits.size
        p.at(5_000, confirmCheck())
        val commits = host.memory.inputsAfter(before)
        assertEquals(listOf("User.ConfirmPhysicalCheck"), commits.kinds())
        assertEquals(host.memory.commits[before], commits.single())
        val state = commits.single().state
        assertNull(state.safety.devices.getValue(DEV).session)
        val incident = state.alarm.incidents.values.single()
        assertEquals(IncidentLifecycle.RESOLVED, incident.lifecycle)
        assertEquals(ResolutionKind.USER_ATTESTATION, incident.resolution?.kind)
        assertTrue(p.snapshot.openIncidents.isEmpty())
    }

    @Test
    fun `ENG-T06 with a current positive the check resolves incidents but keeps the session`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        p.openCritical()
        p.at(5_000, Synthetic.link(DEV, LinkState.CONNECTED, 2))
        p.at(5_000, Synthetic.load(DEV, LoadState.LOAD_DETECTED, 2))
        assertEquals(IncidentLifecycle.RESOLUTION_PENDING, p.incident(RiskFamily.POSSIBLE_SEPARATION).lifecycle)
        val before = host.memory.commits.size
        p.at(6_000, confirmCheck())
        val state = host.memory.inputsAfter(before).single().state
        assertNotNull(state.safety.devices.getValue(DEV).session)
        assertEquals(ResolutionKind.USER_ATTESTATION, state.alarm.incidents.values.single().resolution?.kind)
    }

    @Test
    fun `ENG-T16 a degraded incident is resolved by attestation and not by evidence`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        p.openDegraded()
        assertEquals(IncidentLifecycle.ACTIVE, p.incident(RiskFamily.MONITORING_DEGRADED).lifecycle)
        assertTrue(p.saved.safety.devices.getValue(DEV).link.state != LinkState.CONNECTED)
        p.at(2_000, confirmCheck())
        assertNull(p.session)
        val incident = p.incident(RiskFamily.MONITORING_DEGRADED)
        assertEquals(IncidentLifecycle.RESOLVED, incident.lifecycle)
        assertEquals(ResolutionKind.USER_ATTESTATION, incident.resolution?.kind)
    }

    // --- ENG-T08 ---

    private suspend fun TestScope.replay(): Pair<List<StateCommit>, List<AlarmIntent>> {
        val host = TestHost(this)
        val p = host.started()
        p.delivery.onExecute = {
            if (it.channel == DeliveryChannel.LOCAL_AUDIO) DeliveryOutcome(DeliveryStatus.FAILED, "audio") else RecordingDelivery.ACCEPTED
        }
        p.at(0, Synthetic.configure(DEV2))
        p.openCritical()
        p.fireAt(9_000)
        p.acknowledge(9_500)
        p.at(10_000, Synthetic.link(DEV, LinkState.CONNECTED, 2))
        p.at(10_500, Synthetic.load(DEV, LoadState.LOAD_DETECTED, 2))
        p.at(11_000, confirmCheck())
        p.kill()
        val second = host.newProcess()
        second.start()
        return host.memory.commits to p.executed + second.executed
    }

    @Test
    fun `ENG-T08 the same inputs and clocks produce identical commits`() = runTest {
        val first = replay()
        val second = replay()
        assertTrue(first.first.size > 15)
        assertEquals(first.first, second.first)
        assertEquals(first.second, second.second)
    }

    // --- ENG-T11 ---

    @Test
    fun `ENG-T11 an observation sent before CONNECTED is historical and starts no session`() = runTest {
        val p = TestHost(this).started()
        p.at(0, Synthetic.configure(DEV))
        p.at(0, Synthetic.load(DEV, LoadState.LOAD_DETECTED, 1))
        p.at(0, Synthetic.link(DEV, LinkState.CONNECTED, 1))
        val record = p.saved.safety.devices.getValue(DEV).latestBySignal.getValue(PhysicalSignal.SEAT_OCCUPANCY)
        assertNull(record.connectionSerial)
        assertNull(p.session)
        p.fireAt(5_000)
        assertNull(p.session)
        assertEquals(ReasonCode.SENSOR_STATE_UNKNOWN, p.assessment.primaryReason)
    }

    @Test
    fun `ENG-T11 with CONNECTED first the observation is current and starts the session`() = runTest {
        val p = TestHost(this).started()
        p.openSession()
        val device = p.saved.safety.devices.getValue(DEV)
        assertEquals(device.link.connectionSerial, device.latestBySignal.getValue(PhysicalSignal.SEAT_OCCUPANCY).connectionSerial)
        assertEquals(ReasonCode.OCCUPANCY_OBSERVED, p.assessment.primaryReason)
    }

    // --- ENG-T12, ENG-T20 ---

    private suspend fun TestScope.reconnectAfterMissedTick(receivedAt: Long) {
        val host = TestHost(this)
        val p = host.started()
        p.openSession()
        p.loseLink()
        assertEquals(host.deadline(R6_AT, CRITICAL_WINDOW), p.scheduler.scheduled)
        val before = host.memory.commits.size
        p.at(receivedAt, Synthetic.link(DEV, LinkState.CONNECTED, 2))

        val commits = host.memory.inputsAfter(before)
        assertEquals(listOf("Tick", "Platform.LinkChanged"), commits.kinds())
        val tick = commits[0].state
        assertEquals(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, tick.safety.devices.getValue(DEV).assessment?.primaryReason)
        assertEquals(LinkState.DISCONNECTED, tick.safety.devices.getValue(DEV).link.state)
        val opened = tick.alarm.incidents.values.single()
        assertEquals(RiskFamily.POSSIBLE_SEPARATION, opened.family)
        assertEquals(AlarmLevel.CRITICAL, opened.level)
        // Poi la connessione, che non risolve l'incidente.
        assertEquals(LinkState.CONNECTED, commits[1].state.safety.devices.getValue(DEV).link.state)
        assertEquals(IncidentLifecycle.ACTIVE, p.incident(RiskFamily.POSSIBLE_SEPARATION).lifecycle)
        assertTrue(p.executed.any { it.channel == DeliveryChannel.LOCAL_AUDIO })
    }

    @Test
    fun `ENG-T12 a missed deadline runs a full tick cycle before the reconnection`() = runTest { reconnectAfterMissedTick(8_000) }

    @Test
    fun `ENG-T12 an input received exactly at the deadline is preceded by the tick`() = runTest { reconnectAfterMissedTick(R6_AT) }

    @Test
    fun `ENG-T20 a reconnection received before the deadline and processed after it causes no R6`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        p.openSession()
        p.loseLink()
        val before = host.memory.commits.size
        // La coda resta ferma sul commit di un input precedente mentre passa la scadenza.
        val gate = host.memory.holdCommits()
        p.at(3_000, conditions())
        p.at(3_900, Synthetic.link(DEV, LinkState.CONNECTED, 2))
        host.clock.setMs(6_000)
        gate.complete(Unit)
        p.settle()

        assertEquals(listOf("Platform.ConditionsChanged", "Platform.LinkChanged"), host.memory.commits.drop(before).kinds())
        assertEquals(6_000, p.saved.lastCommitAt?.elapsedMs)
        assertEquals(3_900, p.saved.safety.devices.getValue(DEV).link.connectedSince?.elapsedMs)
        p.at(6_100, Synthetic.load(DEV, LoadState.LOAD_DETECTED, 2))
        assertFalse(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY in host.memory.commits.primaryReasons())
        assertFalse(p.hasIncident(RiskFamily.POSSIBLE_SEPARATION))
        assertEquals(ReasonCode.OCCUPANCY_OBSERVED, p.assessment.primaryReason)
    }

    // --- ENG-T18, ENG-T19, ENG-T23 ---

    private val batteryProfile = Synthetic.padProfile.copy(
        capabilities = Synthetic.padProfile.capabilities + (
            PhysicalSignal.DEVICE_BATTERY to CapabilityDescriptor(
                CapabilityAccess.READABLE,
                ObservationSemantics(UpdateMode.ON_CHANGE, null, StateOnConnect.READ_AVAILABLE, OrderingGuarantee.CONNECTION_ORDER, true),
            )
            ),
    )

    @Test
    fun `ENG-T18 disabling or removing with an open incident and no session needs the risk review`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        p.at(0, Synthetic.configure(DEV, profile = batteryProfile))
        p.at(0, Synthetic.link(DEV, LinkState.CONNECTED, 1))
        val battery = DeviceObservation(DEV, SignalValue.Battery(true, 5), ObservationQuality.DIRECT, null, null, "b1", null)
        p.at(0, EngineInput.FromAdapter(AdapterEvent.Observation(battery)))
        assertNull(p.session)
        assertEquals(IncidentLifecycle.ACTIVE, p.incident(RiskFamily.DEVICE_BATTERY_LOW).lifecycle)

        val requests = listOf(
            Synthetic.configure(DEV, profile = batteryProfile, enabled = false),
            Synthetic.configure(DEV, profile = null),
        )
        for (request in requests) {
            val before = p.saved
            p.at(100, request)
            val envelope = host.memory.audit.last()
            assertEquals("Configure", envelope.inputKind)
            assertEquals(listOf(RejectReason.RISK_REVIEW_REQUIRED), envelope.safety.map { it.rejected })
            // Solo audit: nessuno dei due stati cambia.
            assertTrue(envelope.alarm.isEmpty())
            assertEquals(before.safety, p.saved.safety)
            assertEquals(before.alarm, p.saved.alarm)
        }

        p.at(200, Synthetic.configure(DEV, profile = batteryProfile, enabled = false, riskReviewConfirmed = true))
        assertEquals(ResolutionKind.MONITORING_DISABLED, p.incident(RiskFamily.DEVICE_BATTERY_LOW).resolution?.kind)
    }

    @Test
    fun `ENG-T19 an alarm policy without immediate visual and audible CRITICAL steps is refused at construction`() = runTest {
        val base = Synthetic.alarmPolicy
        fun changed(stepId: String, change: (EscalationStep) -> EscalationStep) =
            base.copy(steps = base.steps.map { if (it.stepId == stepId) change(it) else it })

        val invalid = mapOf(
            "senza visivo" to base.copy(steps = base.steps.filter { it.stepId != "critical-0-visual" }),
            "senza sonoro" to base.copy(steps = base.steps.filter { it.stepId != "critical-0-audible" }),
            "visivo ritardato" to changed("critical-0-visual") { it.copy(afterMs = 1) },
            "sonoro ritardato" to changed("critical-0-audible") { it.copy(afterMs = 1) },
            "sonoro solo per una famiglia" to changed("critical-0-audible") { it.copy(families = setOf(RiskFamily.POSSIBLE_SEPARATION)) },
            "riemissione nulla" to base.copy(localAlertRetryMs = 0),
        )
        for ((name, policy) in invalid) {
            assertFailsWith<IllegalArgumentException>(name) { TestHost(this, alarmPolicy = policy).newProcess() }
        }
        TestHost(this).newProcess()
    }

    @Test
    fun `ENG-T23 disabling before closing the link ends the session without R5 or R6`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        p.openSession()
        val before = host.memory.commits.size
        p.at(1_000, Synthetic.configure(DEV, enabled = false, riskReviewConfirmed = true))
        assertNull(p.session)
        assertEquals(LinkState.CONNECTED, p.saved.safety.devices.getValue(DEV).link.state)
        p.at(1_100, Synthetic.link(DEV, LinkState.DISCONNECTED, 1, LinkCause.REQUESTED))
        p.at(60_000, EngineInput.Tick)
        val commits = host.memory.commits.drop(before)
        assertTrue(commits.primaryReasons().none { it in outageReasons }, "motivi: ${commits.primaryReasons()}")
        assertTrue(p.saved.alarm.incidents.isEmpty())
        assertTrue(p.executed.all { it.incidentId == null })
    }

    @Test
    fun `ENG-T23 closing the link first documents why the host must wait`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        p.openSession()
        p.at(1_000, Synthetic.link(DEV, LinkState.DISCONNECTED, 1, LinkCause.REQUESTED))
        assertEquals(ReasonCode.LINK_INTERRUPTED, p.assessment.primaryReason)
        p.fireAt(R6_AT)
        assertTrue(p.hasIncident(RiskFamily.POSSIBLE_SEPARATION))
    }

    // --- CLOCK_VIOLATION (§4.1 punto 4) ---

    @Test
    fun `a clock violation saves only the audit and reports a diagnostic fault`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        p.openSession()
        p.at(LOST_AT, EngineInput.Tick)
        val before = p.saved
        val scheduled = p.scheduler.scheduled
        val commits = host.memory.commits.size
        val executed = p.executed
        p.at(500, conditions(PlatformCondition.ALERT_PERMISSION_MISSING))

        assertEquals(commits + 1, host.memory.commits.size)
        val envelope = host.memory.audit.last()
        assertEquals(listOf(RejectReason.CLOCK_VIOLATION), envelope.safety.map { it.rejected })
        assertTrue(envelope.alarm.isEmpty())
        assertEquals(before.safety, p.saved.safety)
        assertEquals(before.alarm, p.saved.alarm)
        assertEquals(executed, p.executed)
        assertEquals(1, p.diagnostics.count { it is EngineDiagnostic.ClockViolation })
        // La scadenza critica pendente non si perde.
        assertNotNull(scheduled)
        assertEquals(scheduled, p.scheduler.scheduled)

        // Quando il clock torna valido l'engine riprende.
        p.at(1_500, conditions(PlatformCondition.ALERT_PERMISSION_MISSING))
        assertTrue(p.hasIncident(RiskFamily.ALERT_PATH_COMPROMISED))
    }
}
