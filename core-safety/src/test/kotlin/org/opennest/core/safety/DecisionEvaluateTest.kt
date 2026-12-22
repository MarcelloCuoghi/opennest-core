package org.opennest.core.safety

import org.opennest.core.api.ClosureState
import org.opennest.core.api.EvidenceId
import org.opennest.core.api.FaultCode
import org.opennest.core.api.LoadState
import org.opennest.core.api.LocalAlarmView
import org.opennest.core.api.MonitoringClass
import org.opennest.core.api.ObservationQuality
import org.opennest.core.api.PhoneMotion
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.PlatformCondition
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.SafetyStatus
import org.opennest.core.api.SignalValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DecisionEvaluateTest {
    private val seatOn = decisionRecord(1, decisionLoad(LoadState.LOAD_DETECTED), at = 1_000)
    private val session = decisionSession()

    private fun lostSession(
        lostAt: Long = 10_000,
        origin: GraceOrigin = GraceOrigin.LOSS,
        inTransit: Boolean = false,
        gapUntil: Long = lostAt + 8_000,
        graceFrom: Long = lostAt,
    ) = decisionDevice(
        listOf(seatOn),
        link = decisionLostLink(lostAt, origin = origin, inTransit = inTransit, graceFrom = graceFrom),
        session = session,
        gap = PrimaryGap(decisionAt(lostAt), decisionAt(gapUntil)),
    )

    private fun DeviceDecision.check(rule: DecisionRule, status: SafetyStatus, reason: ReasonCode) {
        assertEquals(rule, this.rule)
        assertEquals(status, assessment.status)
        assertEquals(reason, assessment.primaryReason)
        assertTrue(reason in assessment.reasons)
    }

    // ---- R0 ----
    @Test
    fun `R0 disabled without session is NOT_MONITORING and precedes an active hardware alarm`() {
        val alarm = decisionRecord(5, SignalValue.LocalAlarm(true), at = 1_500)
        decisionOf(decisionDevice(listOf(alarm), enabled = false), 2_000)
            .check(DecisionRule.R0, SafetyStatus.NOT_MONITORING, ReasonCode.MONITORING_DISABLED)
    }

    @Test
    fun `R0 does not apply while a session is open (INV-008)`() {
        val d = decisionOf(decisionDevice(listOf(seatOn), session = session, enabled = false), 2_000)
        d.check(DecisionRule.R10, SafetyStatus.MONITORING, ReasonCode.OCCUPANCY_OBSERVED)
    }

    @Test
    fun `OBS-T34 R0 as primary reason when the session was closed by this input, with the ended reason`() {
        val d = decisionOf(
            decisionDevice(listOf(seatOn), enabled = false), 2_000,
            SessionTransition(started = false, endedReason = ReasonCode.MONITORING_DISABLED),
        )
        d.check(DecisionRule.R0, SafetyStatus.NOT_MONITORING, ReasonCode.MONITORING_DISABLED)
    }

    // ---- R1 ----
    @Test
    fun `OBS-T19 R1 research only without session shows PROFILE_RESEARCH_ONLY and FIRMWARE_UNSUPPORTED`() {
        val d = decisionOf(decisionDevice(firmwareSupported = false), 2_000)
        d.check(DecisionRule.R1, SafetyStatus.NOT_MONITORING, ReasonCode.PROFILE_RESEARCH_ONLY)
        assertTrue(ReasonCode.FIRMWARE_UNSUPPORTED in d.assessment.reasons)
        assertEquals(MonitoringClass.RESEARCH_ONLY, d.assessment.monitoringClass)
    }

    @Test
    fun `R1 research only for the profile does not add FIRMWARE_UNSUPPORTED and precedes R3`() {
        val alarm = decisionRecord(5, SignalValue.LocalAlarm(true), at = 1_500)
        val d = decisionOf(decisionDevice(listOf(alarm), profile = decisionProfile(firmwareKnown = false)), 2_000)
        d.check(DecisionRule.R1, SafetyStatus.NOT_MONITORING, ReasonCode.PROFILE_RESEARCH_ONLY)
        assertFalse(ReasonCode.FIRMWARE_UNSUPPORTED in d.assessment.reasons)
    }

    // ---- R2 ----
    @Test
    fun `R2 SEPARATION_CONFIRMED is never produced by the 0x state, a lost link is not separation`() {
        val d = decisionOf(lostSession(), 20_000)
        assertTrue(d.rule != DecisionRule.R2)
        assertFalse(ReasonCode.SEPARATION_CONFIRMED in d.assessment.reasons)
        assertFalse(hasSeparationConfirmed(lostSession()))
    }

    // ---- R3 ----
    @Test
    fun `R3 active current hardware alarm gives ATTENTION_REQUIRED and precedes R4 and R10`() {
        val alarm = decisionRecord(5, SignalValue.LocalAlarm(true), at = 1_500)
        val d = decisionOf(decisionDevice(listOf(seatOn, alarm), session = session), 2_000)
        d.check(DecisionRule.R3, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.HARDWARE_ALARM)
        assertEquals(LocalAlarmView.ACTIVE_CURRENT, d.assessment.localAlarm)
        assertEquals("dev1:r5", d.assessment.localAlarmRecordId?.value)
        assertTrue(EvidenceId("HARDWARE_ALARM:dev1:r5") in d.assessment.evidenceIds)

        val lost = lostSession().let { it.copy(latestBySignal = it.latestBySignal + (PhysicalSignal.DEVICE_LOCAL_ALARM to alarm)) }
        // alarme su connessione precedente: storico, non vale R3 (NOT_CURRENT)
        val d2 = decisionOf(lost, 12_000, platform = mapOf(PlatformCondition.RADIO_OFF to decisionAt(10_000)))
        assertEquals(LocalAlarmView.NOT_CURRENT, d2.assessment.localAlarm)
        d2.check(DecisionRule.R4, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.RADIO_OFF)
    }

    @Test
    fun `R3 without session still raises the hardware alarm`() {
        val alarm = decisionRecord(5, SignalValue.LocalAlarm(true), at = 1_500)
        decisionOf(decisionDevice(listOf(alarm)), 2_000)
            .check(DecisionRule.R3, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.HARDWARE_ALARM)
    }

    @Test
    fun `R3 inactive alarm gives INACTIVE_CURRENT and no R3`() {
        val alarm = decisionRecord(5, SignalValue.LocalAlarm(false), at = 1_500)
        val d = decisionOf(decisionDevice(listOf(seatOn, alarm), session = session), 2_000)
        assertEquals(LocalAlarmView.INACTIVE_CURRENT, d.assessment.localAlarm)
        assertEquals(DecisionRule.R10, d.rule)
    }

    // ---- R4 ----
    @Test
    fun `OBS-T26 R4 radio off shows RADIO_OFF until localLossEscalationMs, then R6 with RADIO_OFF secondary`() {
        val platform = mapOf(PlatformCondition.RADIO_OFF to decisionAt(10_000))
        val device = lostSession()
        decisionOf(device, 12_000, platform = platform)
            .check(DecisionRule.R4, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.RADIO_OFF)
        decisionOf(device, 69_999, platform = platform)
            .check(DecisionRule.R4, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.RADIO_OFF)
        val late = decisionOf(device, 70_000, platform = platform)
        late.check(DecisionRule.R6, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY)
        assertTrue(ReasonCode.RADIO_OFF in late.assessment.reasons)
    }

    @Test
    fun `OBS-T47 R4 permission missing wins over radio off`() {
        val platform = mapOf(
            PlatformCondition.RADIO_OFF to decisionAt(10_000),
            PlatformCondition.TRANSPORT_PERMISSION_MISSING to decisionAt(10_000),
        )
        val d = decisionOf(lostSession(), 12_000, platform = platform)
        d.check(DecisionRule.R4, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.PERMISSION_MISSING)
        assertTrue(d.evidences.any { it.kind == EvidenceKind.PLATFORM_BLOCKED })
    }

    @Test
    fun `R4 does not apply to a condition that appeared after the grace G`() {
        val platform = mapOf(PlatformCondition.RADIO_OFF to decisionAt(14_000))
        decisionOf(lostSession(), 15_000, platform = platform)
            .check(DecisionRule.R6, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY)
    }

    @Test
    fun `R4 does not apply without a session`() {
        val device = decisionDevice(
            listOf(seatOn), link = decisionLostLink(10_000),
        )
        val d = decisionOf(device, 12_000, platform = mapOf(PlatformCondition.RADIO_OFF to decisionAt(10_000)))
        d.check(DecisionRule.R14, SafetyStatus.NOT_MONITORING, ReasonCode.NO_ACTIVE_SESSION)
    }

    // ---- R5, R6 ----
    @Test
    fun `OBS-T04 R5 within grace, then R6 at graceEnd and never a reassuring status`() {
        val device = lostSession()
        val interrupted = decisionOf(device, 12_999)
        interrupted.check(DecisionRule.R5, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_INTERRUPTED)
        assertTrue(interrupted.evidences.any { it.kind == EvidenceKind.LINK_INTERRUPTED })
        assertTrue(interrupted.evidences.any { it.kind == EvidenceKind.SEAT_LOAD_PRESENT })
        val lost = decisionOf(device, 13_000)
        lost.check(DecisionRule.R6, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY)
        assertTrue(lost.evidences.any { it.kind == EvidenceKind.LINK_LOST })
    }

    @Test
    fun `OBS-T38 R5 needs the primaryGap to still be transient, otherwise R6`() {
        val device = lostSession(gapUntil = 11_000)
        decisionOf(device, 12_000)
            .check(DecisionRule.R6, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY)
    }

    @Test
    fun `R6 never gives MONITORING_LOST in session even much later`() {
        val d = decisionOf(lostSession(), 5_000_000)
        assertEquals(SafetyStatus.ATTENTION_REQUIRED, d.assessment.status)
    }

    @Test
    fun `OBS-T32 R5 and R6 carry RESTART_RECOVERY after a recovery`() {
        val device = lostSession(origin = GraceOrigin.RECOVERY)
        val interrupted = decisionOf(device, 15_000)
        interrupted.check(DecisionRule.R5, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_INTERRUPTED)
        assertTrue(ReasonCode.RESTART_RECOVERY in interrupted.assessment.reasons)
        val lost = decisionOf(lostSession(origin = GraceOrigin.RECOVERY, gapUntil = 18_000), 20_000)
        lost.check(DecisionRule.R6, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY)
        assertTrue(ReasonCode.RESTART_RECOVERY in lost.assessment.reasons)
    }

    @Test
    fun `OBS-T22 link lost without session is NOT_MONITORING with no risk reason`() {
        val d = decisionOf(decisionDevice(listOf(seatOn), link = decisionLostLink(10_000)), 20_000)
        d.check(DecisionRule.R14, SafetyStatus.NOT_MONITORING, ReasonCode.NO_ACTIVE_SESSION)
        assertEquals(setOf(ReasonCode.NO_ACTIVE_SESSION), d.assessment.reasons)
    }

    // ---- R5b ----
    @Test
    fun `OBS-T57 R5b after the grace while the loss stays in transit, never R6`() {
        val device = lostSession(inTransit = true)
        val motion = decisionMoving(travelSince = 0, confirmedAt = 20_000)
        decisionOf(device, 12_000, motion = motion)
            .check(DecisionRule.R5, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_INTERRUPTED)
        val d = decisionOf(device, 25_000, motion = motion)
        d.check(DecisionRule.R5B, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_LOST_IN_TRANSIT)
        assertTrue(d.evidences.any { it.kind == EvidenceKind.LINK_LOST })
    }

    @Test
    fun `OBS-T58 R5b closes on foot, with unknown context and never reopens`() {
        val device = lostSession(inTransit = true)
        val onFoot = decisionMoving(0, 20_000).copy(motion = PhoneMotion.ON_FOOT, travelSince = null)
        decisionOf(device, 25_000, motion = onFoot)
            .check(DecisionRule.R6, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY)
        decisionOf(device, 25_000, motion = MotionStatus.UNKNOWN)
            .check(DecisionRule.R6, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY)
        // una volta interrotta lostInTransit = false: un nuovo VEHICLE_MOVING non riapre il rinvio
        val interrupted = lostSession(inTransit = false)
        decisionOf(interrupted, 25_000, motion = decisionMoving(20_000, 24_000))
            .check(DecisionRule.R6, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY)
    }

    @Test
    fun `OBS-T59 R5b ends after a long stop and after motionMaxAgeMs without confirmation`() {
        val device = lostSession(inTransit = true)
        val stationary = decisionMoving(0, 20_000).copy(motion = PhoneMotion.STATIONARY, since = decisionAt(20_000))
        decisionOf(device, 49_999, motion = stationary.copy(confirmedAt = decisionAt(49_000)))
            .check(DecisionRule.R5B, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_LOST_IN_TRANSIT)
        decisionOf(device, 50_000, motion = stationary.copy(confirmedAt = decisionAt(49_500)))
            .check(DecisionRule.R6, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY)
        // OBS-T63: nessuna conferma oltre motionMaxAgeMs
        val moving = decisionMoving(0, 20_000)
        decisionOf(device, 50_000, motion = moving)
            .check(DecisionRule.R6, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY)
    }

    @Test
    fun `OBS-T65 R5b after a local loss carries RADIO_OFF as secondary reason`() {
        val device = lostSession(inTransit = true)
        val platform = mapOf(PlatformCondition.RADIO_OFF to decisionAt(10_000))
        val motion = decisionMoving(0, 69_000)
        val d = decisionOf(device, 70_000, platform = platform, motion = motion)
        d.check(DecisionRule.R5B, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_LOST_IN_TRANSIT)
        assertTrue(ReasonCode.RADIO_OFF in d.assessment.reasons)
    }

    @Test
    fun `R5b does not apply without session`() {
        val device = decisionDevice(listOf(seatOn), link = decisionLostLink(10_000, inTransit = true))
        decisionOf(device, 25_000, motion = decisionMoving(0, 20_000))
            .check(DecisionRule.R14, SafetyStatus.NOT_MONITORING, ReasonCode.NO_ACTIVE_SESSION)
    }

    // ---- R7 ----
    private fun connectedSession(records: List<IngressRecord>, since: Long = 20_000, gapUntil: Long = 28_000) =
        decisionDevice(
            records,
            link = decisionConnectedLink(serial = 2, since = since),
            session = session,
            gap = PrimaryGap(decisionAt(10_000), decisionAt(gapUntil)),
        )

    @Test
    fun `OBS-T08 R7 SYNC_PENDING then SENSOR_STATE_UNKNOWN, whichever limit comes first`() {
        val device = connectedSession(listOf(seatOn))
        decisionOf(device, 24_999).check(DecisionRule.R7, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.SYNC_PENDING)
        decisionOf(device, 25_000).check(DecisionRule.R7, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.SENSOR_STATE_UNKNOWN)
        val tight = connectedSession(listOf(seatOn), gapUntil = 22_000)
        decisionOf(tight, 22_000).check(DecisionRule.R7, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.SENSOR_STATE_UNKNOWN)
    }

    @Test
    fun `OBS-T06 R7 OBSERVATION_STALE at receivedAt plus maxObservationAgeMs`() {
        val record = decisionRecord(1, decisionLoad(LoadState.LOAD_DETECTED), at = 1_000)
        val device = decisionDevice(listOf(record), session = session)
        decisionOf(device, 15_999).check(DecisionRule.R10, SafetyStatus.MONITORING, ReasonCode.OCCUPANCY_OBSERVED)
        val d = decisionOf(device, 16_000)
        d.check(DecisionRule.R7, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.OBSERVATION_STALE)
        assertTrue(d.evidences.any { it.kind == EvidenceKind.SEAT_LOAD_PRESENT && it.validity == EvidenceValidity.STALE })
    }

    @Test
    fun `R7 DEVICE_FAULT on the primary uses the fault evidence`() {
        val fault = SignalFault(SignalFaultKind.FAULT, FaultCode.SENSOR_ERROR, ingressSequence = 9)
        val device = decisionDevice(listOf(seatOn), session = session, faults = mapOf(PhysicalSignal.SEAT_OCCUPANCY to fault))
        val d = decisionOf(device, 2_000)
        d.check(DecisionRule.R7, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.DEVICE_FAULT)
        assertTrue(EvidenceId("DEVICE_FAULT:dev1:f9") in d.assessment.evidenceIds)
    }

    @Test
    fun `OBS-T44 R7 FIRMWARE_UNSUPPORTED and PROFILE_RESEARCH_ONLY keep the session open when connected`() {
        val a = decisionOf(decisionDevice(listOf(seatOn), session = session, firmwareSupported = false), 2_000)
        a.check(DecisionRule.R7, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.FIRMWARE_UNSUPPORTED)
        assertEquals(session.sessionId, a.assessment.sessionId)
        val b = decisionOf(
            decisionDevice(listOf(seatOn), session = session, profile = decisionProfile(firmwareKnown = false)), 2_000,
        )
        b.check(DecisionRule.R7, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.PROFILE_RESEARCH_ONLY)
        // alla perdita del collegamento vale di nuovo R5/R6
        val lost = decisionOf(
            decisionDevice(
                listOf(seatOn), link = decisionLostLink(10_000), session = session, firmwareSupported = false,
                gap = PrimaryGap(decisionAt(10_000), decisionAt(18_000)),
            ),
            20_000,
        )
        lost.check(DecisionRule.R6, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY)
    }

    // ---- R8, R9 ----
    @Test
    fun `R8 current unknown state is SENSOR_STATE_UNKNOWN`() {
        val unknown = decisionRecord(2, decisionLoad(LoadState.UNKNOWN), at = 1_500)
        val d = decisionOf(decisionDevice(listOf(unknown), session = session), 2_000)
        d.check(DecisionRule.R8, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.SENSOR_STATE_UNKNOWN)
        assertFalse(d.assessment.primaryCanReduceRisk)
    }

    @Test
    fun `OBS-T24 R9 inferred no load is NEGATIVE_EVIDENCE_UNVERIFIED and precedes R10`() {
        val noLoad = decisionRecord(2, decisionLoad(LoadState.NO_LOAD), at = 1_500, quality = ObservationQuality.INFERRED)
        val d = decisionOf(decisionDevice(listOf(noLoad), session = session), 2_000)
        d.check(DecisionRule.R9, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.NEGATIVE_EVIDENCE_UNVERIFIED)
        assertFalse(d.assessment.primaryCanReduceRisk)
    }

    @Test
    fun `OBS-T42 R9 for a no load connect sample of an unproven profile, then confirmation in R10`() {
        val profile = decisionProfile(connectSampleFresh = false)
        val sample = decisionRecord(2, decisionLoad(LoadState.NO_LOAD), at = 1_500, connectSample = true)
        decisionOf(decisionDevice(listOf(sample), session = session, profile = profile), 2_000)
            .check(DecisionRule.R9, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.NEGATIVE_EVIDENCE_UNVERIFIED)
        val notified = decisionRecord(3, decisionLoad(LoadState.NO_LOAD), at = 1_800)
        val pending = session.copy(endCandidate = EndCandidate(notified.recordId, notified.receivedAt))
        decisionOf(decisionDevice(listOf(notified), session = pending, profile = profile), 2_000)
            .check(DecisionRule.R10, SafetyStatus.MONITORING, ReasonCode.SESSION_END_PENDING)
    }

    // ---- R10 ----
    @Test
    fun `OBS-T01 R10 positive shows OCCUPANCY_OBSERVED`() {
        val d = decisionOf(decisionDevice(listOf(seatOn), session = session), 2_000)
        d.check(DecisionRule.R10, SafetyStatus.MONITORING, ReasonCode.OCCUPANCY_OBSERVED)
        assertTrue(d.assessment.primaryCanReduceRisk)
        assertEquals(session.sessionId, d.assessment.sessionId)
        assertEquals(setOf(EvidenceId("SEAT_LOAD_PRESENT:dev1:r1")), d.assessment.evidenceIds)
    }

    @Test
    fun `OBS-T03 clip closed is MONITORING with RESTRAINT_CLOSED_ONLY, never a seat evidence`() {
        val clip = decisionProfile(clip = true)
        val closed = decisionRecord(1, decisionClosure(ClosureState.CLOSED), at = 1_000, profileId = decisionClipProfileId)
        val d = decisionOf(decisionDevice(listOf(closed), profile = clip, session = session), 2_000)
        d.check(DecisionRule.R10, SafetyStatus.MONITORING, ReasonCode.RESTRAINT_CLOSED_ONLY)
        assertTrue(d.evidences.none { it.kind == EvidenceKind.SEAT_LOAD_PRESENT })
        assertEquals(MonitoringClass.RESTRAINT, d.assessment.monitoringClass)
        // la clip chiusa non è presenza: senza sessione non produce mai EMPTY_OBSERVED né altro stato rassicurante
        val noSession = decisionOf(decisionDevice(listOf(closed), profile = clip), 2_000)
        assertTrue(noSession.assessment.status != SafetyStatus.EMPTY_OBSERVED)
    }

    @Test
    fun `OBS-T02 R10 SESSION_END_PENDING while the end confirmation runs`() {
        val noLoad = decisionRecord(2, decisionLoad(LoadState.NO_LOAD), at = 1_500)
        val pending = session.copy(endCandidate = EndCandidate(noLoad.recordId, noLoad.receivedAt))
        decisionOf(decisionDevice(listOf(noLoad), session = pending), 2_000)
            .check(DecisionRule.R10, SafetyStatus.MONITORING, ReasonCode.SESSION_END_PENDING)
    }

    // ---- R11, R12, R13, R14 ----
    @Test
    fun `OBS-T31 R11 blind since recovery is MONITORING_LOST with RECOVERY_GAP`() {
        val d = decisionOf(decisionDevice(link = decisionLostLink(10_000), blind = true), 20_000)
        d.check(DecisionRule.R11, SafetyStatus.MONITORING_LOST, ReasonCode.RECOVERY_GAP)
        assertTrue(d.assessment.evidenceIds.isEmpty())
    }

    @Test
    fun `R11 does not apply with a session in progress, R6 does`() {
        val device = lostSession().copy(blindSinceRecovery = true)
        assertEquals(DecisionRule.R6, decisionOf(device, 20_000).rule)
    }

    @Test
    fun `OBS-T29 R12 connected without session and unreadable state after syncTimeoutMs`() {
        val device = decisionDevice(link = decisionConnectedLink(since = 10_000))
        decisionOf(device, 14_999).check(DecisionRule.R14, SafetyStatus.NOT_MONITORING, ReasonCode.NO_ACTIVE_SESSION)
        decisionOf(device, 15_000).check(DecisionRule.R12, SafetyStatus.MONITORING_LOST, ReasonCode.SENSOR_STATE_UNKNOWN)
    }

    @Test
    fun `R12 with a fault on the primary adds DEVICE_FAULT as secondary`() {
        val fault = SignalFault(SignalFaultKind.UNAVAILABLE, null, ingressSequence = 3)
        val device = decisionDevice(
            link = decisionConnectedLink(since = 0), faults = mapOf(PhysicalSignal.SEAT_OCCUPANCY to fault),
        )
        val d = decisionOf(device, 20_000)
        d.check(DecisionRule.R12, SafetyStatus.MONITORING_LOST, ReasonCode.SENSOR_STATE_UNKNOWN)
        assertTrue(ReasonCode.DEVICE_FAULT in d.assessment.reasons)
        assertTrue(EvidenceId("DEVICE_FAULT:dev1:f3") in d.assessment.evidenceIds)
    }

    @Test
    fun `R12 does not apply when the primary is current and readable`() {
        val d = decisionOf(decisionDevice(listOf(seatOn)), 2_000)
        assertEquals(DecisionRule.R14, d.rule)
    }

    @Test
    fun `OBS-T02 R13 no load direct and fresh without session is EMPTY_OBSERVED`() {
        val noLoad = decisionRecord(2, decisionLoad(LoadState.NO_LOAD), at = 1_500)
        val d = decisionOf(
            decisionDevice(listOf(noLoad)), 3_000,
            SessionTransition(started = false, endedReason = ReasonCode.SESSION_ENDED_EMPTY),
        )
        d.check(DecisionRule.R13, SafetyStatus.EMPTY_OBSERVED, ReasonCode.EMPTY_SEAT_OBSERVED)
        assertTrue(ReasonCode.SESSION_ENDED_EMPTY in d.assessment.reasons)
        assertTrue(d.assessment.primaryCanReduceRisk)
    }

    @Test
    fun `R13 is never produced by inferred no load, unknown, historical or a clip`() {
        val inferred = decisionRecord(2, decisionLoad(LoadState.NO_LOAD), at = 1_500, quality = ObservationQuality.INFERRED)
        assertEquals(DecisionRule.R14, decisionOf(decisionDevice(listOf(inferred)), 2_000).rule)
        val unknown = decisionRecord(2, decisionLoad(LoadState.UNKNOWN), at = 1_500)
        assertTrue(decisionOf(decisionDevice(listOf(unknown)), 2_000).assessment.status != SafetyStatus.EMPTY_OBSERVED)
        val historical = decisionRecord(2, decisionLoad(LoadState.NO_LOAD), at = 1_500, serial = 1)
        val device = decisionDevice(listOf(historical), link = decisionConnectedLink(serial = 2, since = 1_600))
        assertTrue(decisionOf(device, 2_000).assessment.status != SafetyStatus.EMPTY_OBSERVED)
        // OBS-T22: dopo EMPTY_OBSERVED la perdita del collegamento non lo mantiene
        val lost = decisionDevice(listOf(historical), link = decisionLostLink(2_000))
        assertEquals(SafetyStatus.NOT_MONITORING, decisionOf(lost, 3_000).assessment.status)
        val clip = decisionRecord(2, decisionClosure(ClosureState.OPEN), at = 1_500, profileId = decisionClipProfileId)
        val clipDecision = decisionOf(decisionDevice(listOf(clip), profile = decisionProfile(clip = true)), 2_000)
        assertEquals(DecisionRule.R14, clipDecision.rule)
    }

    @Test
    fun `OBS-T05 R14 default and ended-session reason as primary`() {
        decisionOf(decisionDevice(), 1_000).check(DecisionRule.R14, SafetyStatus.NOT_MONITORING, ReasonCode.NO_ACTIVE_SESSION)
        val clip = decisionProfile(clip = true)
        val open = decisionRecord(2, decisionClosure(ClosureState.OPEN), at = 1_000, profileId = decisionClipProfileId)
        val d = decisionOf(
            decisionDevice(listOf(open), profile = clip), 3_000,
            SessionTransition(started = false, endedReason = ReasonCode.SESSION_ENDED_RESTRAINT_OPEN),
        )
        d.check(DecisionRule.R14, SafetyStatus.NOT_MONITORING, ReasonCode.SESSION_ENDED_RESTRAINT_OPEN)
        assertEquals(null, d.assessment.sessionId)
    }

    // ---- Motivi secondari ed evidenze ----
    @Test
    fun `secondary SESSION_STARTED, STATE_LOST, BATTERY_LOW and ALERT_PATH_BLOCKED`() {
        val battery = decisionRecord(6, SignalValue.Battery(low = true, percent = 5), at = 1_200)
        val lossSession = decisionSession(lastPositive = null, origin = org.opennest.core.api.SessionOrigin.STATE_LOSS)
        val platform = mapOf(PlatformCondition.ALERT_CHANNEL_BLOCKED to decisionAt(500))
        val d = decisionOf(
            decisionDevice(listOf(seatOn, battery), session = lossSession), 2_000,
            SessionTransition(started = true, endedReason = null), platform = platform,
        )
        d.check(DecisionRule.R10, SafetyStatus.MONITORING, ReasonCode.OCCUPANCY_OBSERVED)
        assertEquals(
            setOf(
                ReasonCode.OCCUPANCY_OBSERVED, ReasonCode.SESSION_STARTED, ReasonCode.STATE_LOST,
                ReasonCode.BATTERY_LOW, ReasonCode.ALERT_PATH_BLOCKED,
            ),
            d.assessment.reasons,
        )
        assertTrue(EvidenceId("BATTERY_LOW:dev1:r6") in d.assessment.evidenceIds)
        assertTrue(EvidenceId("PLATFORM_BLOCKED:dev1@boot-a/500") in d.assessment.evidenceIds)
    }

    @Test
    fun `ALERT_PATH_BLOCKED only applies with an open session`() {
        val platform = mapOf(PlatformCondition.ALERT_PERMISSION_MISSING to decisionAt(500))
        val d = decisionOf(decisionDevice(listOf(seatOn)), 2_000, platform = platform)
        assertFalse(ReasonCode.ALERT_PATH_BLOCKED in d.assessment.reasons)
    }

    @Test
    fun `DEVICE_FAULT on a non primary signal is a secondary reason`() {
        val fault = SignalFault(SignalFaultKind.FAULT, FaultCode.SENSOR_ERROR, ingressSequence = 8)
        val device = decisionDevice(
            listOf(seatOn), session = session, faults = mapOf(PhysicalSignal.DEVICE_BATTERY to fault),
        )
        val d = decisionOf(device, 2_000)
        d.check(DecisionRule.R10, SafetyStatus.MONITORING, ReasonCode.OCCUPANCY_OBSERVED)
        assertTrue(ReasonCode.DEVICE_FAULT in d.assessment.reasons)
    }

    @Test
    fun `evidence ids are deterministic and lexicographically ordered, the id format follows RFC-003 section 6`() {
        val platform = mapOf(PlatformCondition.RADIO_OFF to decisionAt(10_000))
        val d = decisionOf(lostSession(), 12_000, platform = platform)
        val ids = d.assessment.evidenceIds.map { it.value }
        assertEquals(ids.sorted(), ids)
        assertEquals(
            listOf("PLATFORM_BLOCKED:dev1@boot-a/10000", "SEAT_LOAD_PRESENT:dev1:r1"),
            ids,
        )
        val lost = decisionOf(lostSession(), 20_000)
        assertTrue("LINK_LOST:dev1@boot-a/10000" in lost.assessment.evidenceIds.map { it.value })
    }

    @Test
    fun `revision zero and evaluatedAt equal to now, maturity and class from the profile`() {
        val d = decisionOf(decisionDevice(listOf(seatOn), session = session), 2_000)
        assertEquals(0, d.assessment.revision)
        assertEquals(decisionAt(2_000), d.assessment.evaluatedAt)
        assertEquals(org.opennest.core.api.MaturityLevel.SIMULATED, d.assessment.maturity)
    }

    @Test
    fun `cross boot positive history is HISTORICAL and a session without current primary is never reassuring`() {
        val old = decisionRecord(1, decisionLoad(LoadState.LOAD_DETECTED), at = 1_000, boot = decisionOtherBoot)
        val device = decisionDevice(
            listOf(old), link = decisionLostLink(100), session = session,
            gap = PrimaryGap(decisionAt(100), decisionAt(8_100)),
        )
        val d = decisionOf(device, 200)
        d.check(DecisionRule.R5, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_INTERRUPTED)
        val later = decisionOf(device, 9_000)
        later.check(DecisionRule.R6, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY)
    }
}
