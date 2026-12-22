package org.opennest.core.safety

import org.opennest.core.api.AdapterEvent
import org.opennest.core.api.DeviceId
import org.opennest.core.api.EvidenceId
import org.opennest.core.api.FaultCode
import org.opennest.core.api.LinkState
import org.opennest.core.api.LoadState
import org.opennest.core.api.MaturityLevel
import org.opennest.core.api.MonitoringClass
import org.opennest.core.api.ObservationQuality
import org.opennest.core.api.PhoneMotion
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.PlatformCondition
import org.opennest.core.api.PlatformEvent
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.RecordId
import org.opennest.core.api.RecoveryGap
import org.opennest.core.api.RuntimeAvailability
import org.opennest.core.api.SafetyAssessment
import org.opennest.core.api.SafetyStatus
import org.opennest.core.api.SessionEvent
import org.opennest.core.api.SessionId
import org.opennest.core.api.SessionOrigin
import org.opennest.core.api.SignalValue
import org.opennest.core.api.TerminationCause
import org.opennest.core.api.DeviceObservation
import org.opennest.core.api.LocalAlarmView
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuditTest {
    private val policy = deadlinePolicy()
    private val now = deadlineAt(5_000)
    private val device = deadlineDevice()
    private val id = deadlineDeviceId

    private fun assessment(revision: Long, status: SafetyStatus, reason: ReasonCode, extra: Set<ReasonCode> = emptySet()) =
        SafetyAssessment(
            deviceId = id,
            revision = revision,
            status = status,
            primaryReason = reason,
            reasons = setOf(reason) + extra,
            localAlarm = LocalAlarmView.NOT_CURRENT,
            localAlarmRecordId = null,
            primaryCanReduceRisk = false,
            evidenceIds = setOf(EvidenceId("SEAT_LOAD_PRESENT:dev-1:r1")),
            sessionId = SessionId("dev-1:s1"),
            monitoringClass = MonitoringClass.OCCUPANCY,
            maturity = MaturityLevel.SIMULATED,
            evaluatedAt = now,
        )

    @Test
    fun `inputKind restituisce stringhe stabili per ogni tipo di input`() {
        val observation = DeviceObservation(id, SignalValue.SeatLoad(LoadState.LOAD_DETECTED), ObservationQuality.DIRECT, 1, "e", "k", null)
        assertEquals("Adapter.Observation", inputKind(SafetyInput.Adapter(AdapterEvent.Observation(observation), now)))
        assertEquals(
            "Adapter.Fault",
            inputKind(SafetyInput.Adapter(AdapterEvent.Fault(id, FaultCode.SENSOR_ERROR, emptySet(), true), now)),
        )
        assertEquals(
            "Adapter.CapabilityChanged",
            inputKind(
                SafetyInput.Adapter(
                    AdapterEvent.CapabilityChanged(id, PhysicalSignal.SEAT_OCCUPANCY, RuntimeAvailability.DEGRADED),
                    now,
                ),
            ),
        )
        assertEquals(
            "Platform.LinkChanged",
            inputKind(SafetyInput.Platform(PlatformEvent.LinkChanged(id, LinkState.CONNECTED, null, 1), now)),
        )
        assertEquals(
            "Platform.ConditionsChanged",
            inputKind(SafetyInput.Platform(PlatformEvent.ConditionsChanged(setOf(PlatformCondition.RADIO_OFF)), now)),
        )
        assertEquals(
            "Platform.MotionChanged",
            inputKind(SafetyInput.Platform(PlatformEvent.MotionChanged(PhoneMotion.ON_FOOT), now)),
        )
        assertEquals("Configure", inputKind(SafetyInput.Configure(id, null, false, true, false, false, now)))
        assertEquals("Attestation", inputKind(SafetyInput.Attestation(id, now)))
        assertEquals("ProcessRecovered", inputKind(SafetyInput.ProcessRecovered(RecoveryGap(TerminationCause.CRASH, null), null, now)))
        assertEquals("Tick", inputKind(SafetyInput.Tick))
    }

    @Test
    fun `auditAssessmentChanged riporta precedente e nuovo, policy e profilo`() {
        val previous = assessment(1, SafetyStatus.MONITORING, ReasonCode.OCCUPANCY_OBSERVED)
        val current = assessment(2, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_INTERRUPTED, setOf(ReasonCode.RADIO_OFF))
        val record = auditAssessmentChanged(now, 1_700_000_000_000, "Platform.LinkChanged", previous, current, device, setOf(RecordId("dev-1:r1")), policy)
        assertEquals(SafetyAuditKind.ASSESSMENT_CHANGED, record.kind)
        assertEquals(now, record.at)
        assertEquals(1_700_000_000_000, record.wallClockMs)
        assertEquals("Platform.LinkChanged", record.inputKind)
        assertEquals(id, record.deviceId)
        assertEquals(1L, record.previousRevision)
        assertEquals(2L, record.revision)
        assertEquals(SafetyStatus.MONITORING, record.previousStatus)
        assertEquals(SafetyStatus.ATTENTION_REQUIRED, record.status)
        assertEquals(ReasonCode.OCCUPANCY_OBSERVED, record.previousPrimaryReason)
        assertEquals(ReasonCode.LINK_INTERRUPTED, record.primaryReason)
        assertEquals(setOf(ReasonCode.LINK_INTERRUPTED, ReasonCode.RADIO_OFF), record.reasons)
        assertEquals(current.evidenceIds, record.evidenceIds)
        assertEquals(setOf(RecordId("dev-1:r1")), record.recordIds)
        assertNull(record.sessionEvent)
        assertNull(record.rejected)
        assertEquals("test-policy/1", record.policyVersion)
        assertEquals(deadlineProfileId, record.profileId)
        assertEquals("1.2.3", record.adapterVersion)
    }

    @Test
    fun `auditAssessmentChanged alla prima valutazione non ha valori precedenti`() {
        val current = assessment(1, SafetyStatus.MONITORING, ReasonCode.OCCUPANCY_OBSERVED)
        val record = auditAssessmentChanged(now, 0, "Tick", null, current, device, emptySet(), policy)
        assertNull(record.previousRevision)
        assertNull(record.previousStatus)
        assertNull(record.previousPrimaryReason)
        assertEquals(1L, record.revision)
    }

    @Test
    fun `auditSessionEvent per Started e Ended`() {
        val started = SessionEvent.Started(id, SessionId("dev-1:s1"), now, SessionOrigin.EVIDENCE, RecordId("dev-1:r1"))
        val rec = auditSessionEvent(now, 7, "Adapter.Observation", started, device, policy)
        assertEquals(SafetyAuditKind.SESSION_EVENT, rec.kind)
        assertEquals(started, rec.sessionEvent)
        assertEquals(id, rec.deviceId)
        assertEquals(setOf(RecordId("dev-1:r1")), rec.recordIds)
        assertEquals(deadlineProfileId, rec.profileId)
        assertNull(rec.status)
        assertNull(rec.rejected)

        val ended = SessionEvent.Ended(id, SessionId("dev-1:s1"), now, ReasonCode.SESSION_ENDED_EMPTY)
        val recEnded = auditSessionEvent(now, 7, "Tick", ended, null, policy)
        assertEquals(ended, recEnded.sessionEvent)
        assertTrue(recEnded.recordIds.isEmpty())
        assertNull(recEnded.profileId)
        assertNull(recEnded.adapterVersion)
        assertEquals("test-policy/1", recEnded.policyVersion)
    }

    @Test
    fun `OBS-T09 auditRejected registra il motivo e il tipo di input`() {
        val observation = DeviceObservation(id, SignalValue.SeatLoad(LoadState.NO_LOAD), ObservationQuality.DIRECT, 1, "e", "k", null)
        val input = SafetyInput.Adapter(AdapterEvent.Observation(observation), now)
        val rec = auditRejected(now, 9, input, RejectReason.DUPLICATE, device, policy)
        assertEquals(SafetyAuditKind.INPUT_REJECTED, rec.kind)
        assertEquals("Adapter.Observation", rec.inputKind)
        assertEquals(RejectReason.DUPLICATE, rec.rejected)
        assertEquals(id, rec.deviceId)
        assertEquals(deadlineProfileId, rec.profileId)
        assertNull(rec.revision)
        assertNull(rec.status)
        assertTrue(rec.reasons.isEmpty())
    }

    @Test
    fun `auditRejected con dispositivo sconosciuto usa il DeviceId dell'input e nessun profilo`() {
        val input = SafetyInput.Platform(PlatformEvent.LinkChanged(DeviceId("ignoto"), LinkState.CONNECTED, null, 1), now)
        val rec = auditRejected(now, 9, input, RejectReason.UNKNOWN_DEVICE, null, policy)
        assertEquals(DeviceId("ignoto"), rec.deviceId)
        assertNull(rec.profileId)
        assertNull(rec.adapterVersion)
        assertEquals("Platform.LinkChanged", rec.inputKind)
    }

    @Test
    fun `auditRejected per input senza dispositivo non ha deviceId`() {
        val conditions = SafetyInput.Platform(PlatformEvent.ConditionsChanged(emptySet()), now)
        assertNull(auditRejected(now, 1, conditions, RejectReason.CLOCK_VIOLATION, null, policy).deviceId)
        val tick = auditRejected(now, 1, SafetyInput.Tick, RejectReason.CLOCK_VIOLATION, null, policy)
        assertNull(tick.deviceId)
        assertEquals("Tick", tick.inputKind)
        assertEquals(RejectReason.CLOCK_VIOLATION, tick.rejected)
    }

    @Test
    fun `OBS-T56 auditRejected di un Configure usa il profilo proposto se il dispositivo manca`() {
        val input = SafetyInput.Configure(id, deadlineProfile(), true, true, false, false, now)
        val rec = auditRejected(now, 1, input, RejectReason.DEVICE_RETIRED, null, policy)
        assertEquals(deadlineProfileId, rec.profileId)
        assertEquals("1.2.3", rec.adapterVersion)
        assertEquals(id, rec.deviceId)
    }

    @Test
    fun `auditDeviceConfigured registra dispositivo, profilo e versione di policy`() {
        val rec = auditDeviceConfigured(now, 3, device, policy)
        assertEquals(SafetyAuditKind.DEVICE_CONFIGURED, rec.kind)
        assertEquals("Configure", rec.inputKind)
        assertEquals(id, rec.deviceId)
        assertEquals(deadlineProfileId, rec.profileId)
        assertEquals("1.2.3", rec.adapterVersion)
        assertEquals("test-policy/1", rec.policyVersion)
        assertNull(rec.rejected)
    }

    @Test
    fun `OBS-T13 auditProcessRecovered porta la causa nell'inputKind e ignora il dettaglio libero`() {
        val input = SafetyInput.ProcessRecovered(RecoveryGap(TerminationCause.LOW_MEMORY, "testo libero"), null, now)
        val rec = auditProcessRecovered(now, 4, input, policy)
        assertEquals(SafetyAuditKind.PROCESS_RECOVERED, rec.kind)
        assertEquals("ProcessRecovered:LOW_MEMORY", rec.inputKind)
        assertNull(rec.deviceId)
        assertTrue(!rec.toString().contains("testo libero"))
        for (cause in TerminationCause.entries) {
            val r = auditProcessRecovered(now, 4, SafetyInput.ProcessRecovered(RecoveryGap(cause, null), null, now), policy)
            assertEquals("ProcessRecovered:${cause.name}", r.inputKind)
        }
    }
}
