package org.opennest.core.alarm

import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.EvidenceId
import org.opennest.core.api.IntentKind
import org.opennest.core.api.LocalAlarmView
import org.opennest.core.api.MonitoringClass
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.RecordId
import org.opennest.core.api.SafetyStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IncidentClassificationTest {
    @Test
    fun `ALM-T02 link lost with positive history opens critical possible separation without initial intents`() {
        val step = incidentAssess(
            AlarmState.EMPTY,
            incidentAssessment(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, setOf(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, ReasonCode.RADIO_OFF)),
            ms = 500,
        )
        val inc = step.state.incidents.getValue(incidentId(incidentDevice, 1))
        assertEquals(RiskFamily.POSSIBLE_SEPARATION, inc.family)
        assertEquals(AlarmLevel.CRITICAL, inc.level)
        assertEquals(IncidentLifecycle.ACTIVE, inc.lifecycle)
        assertEquals(1, inc.actionRevision)
        assertEquals(incidentAt(500), inc.armedAt)
        assertEquals(mapOf(AlarmLevel.CRITICAL to incidentAt(500)), inc.levelReachedAt)
        assertEquals(emptySet(), inc.executedSteps)
        assertEquals(0, inc.intentSeq)
        assertEquals(setOf(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, ReasonCode.RADIO_OFF), inc.reasons)
        // Gli step iniziali li esegue applyTimeTransitions, non l'apertura.
        assertTrue(step.emissions.isEmpty())
        assertTrue(step.audit.any { it.kind == AlarmAuditKind.INCIDENT_OPENED && it.policyVersion == incidentPolicy.version })
    }

    @Test
    fun `ALM-T03 no session means no incident for link loss recovery gap or unknown sensor state`() {
        var s = AlarmState.EMPTY
        for (reason in listOf(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, ReasonCode.RECOVERY_GAP, ReasonCode.SENSOR_STATE_UNKNOWN, ReasonCode.RADIO_OFF)) {
            s = incidentAssess(s, incidentAssessment(reason, sessionId = null)).state
        }
        assertTrue(s.incidents.isEmpty())
    }

    @Test
    fun `ALM-T09 two identical assessments create nothing new`() {
        val a = incidentAssessment(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY)
        val first = incidentAssess(AlarmState.EMPTY, a)
        val second = incidentAssess(first.state, a, ms = 100)
        assertEquals(first.state.incidents, second.state.incidents)
        assertTrue(second.emissions.isEmpty())
        assertEquals(1, second.state.incidents.size)
    }

    @Test
    fun `ALM-T59 new assessment of the same family updates reasons evidence and revision with ALERT_UPDATE`() {
        val first = incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY))
        val second = incidentAssess(
            first.state,
            incidentAssessment(
                ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY,
                setOf(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, ReasonCode.PERMISSION_MISSING),
                revision = 2, evidence = setOf(EvidenceId("obs:2")),
            ),
        )
        val inc = second.state.incidents.values.single()
        assertEquals(1, inc.firstAssessmentRevision)
        assertEquals(2, inc.latestAssessmentRevision)
        assertTrue(ReasonCode.PERMISSION_MISSING in inc.reasons)
        assertEquals(setOf(EvidenceId("obs:2")), inc.evidenceIds)
        val update = second.emissions.single()
        assertEquals(IntentKind.ALERT_UPDATE, update.kind)
        assertEquals(setOf(DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.IN_APP), update.channels)
        // Solo evidenze o revisione diverse, stessi motivi: nessun ALERT_UPDATE.
        val third = incidentAssess(
            second.state,
            incidentAssessment(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, inc.reasons, revision = 3, evidence = setOf(EvidenceId("obs:3"))),
        )
        assertTrue(third.emissions.isEmpty())
        assertEquals(3, third.state.incidents.values.single().latestAssessmentRevision)
    }

    @Test
    fun `ALM-T33 radio off in session opens monitoring degraded warning not critical`() {
        val s = incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.RADIO_OFF)).state
        val inc = s.incidents.values.single()
        assertEquals(RiskFamily.MONITORING_DEGRADED, inc.family)
        assertEquals(AlarmLevel.WARNING, inc.level)
        assertTrue(s.incidentOf(RiskFamily.POSSIBLE_SEPARATION).isEmpty())
    }

    @Test
    fun `ALM-T34 transient assessments open nothing and leave lifecycle unchanged`() {
        val open = incidentPossibleSeparationState()
        for (reason in listOf(ReasonCode.LINK_INTERRUPTED, ReasonCode.SYNC_PENDING)) {
            val step = incidentAssess(open, incidentAssessment(reason, canReduceRisk = true, revision = 5))
            assertEquals(open.incidents, step.state.incidents)
            assertTrue(step.emissions.isEmpty())
            val fresh = incidentAssess(AlarmState.EMPTY, incidentAssessment(reason))
            assertTrue(fresh.state.incidents.isEmpty())
        }
    }

    @Test
    fun `ALM-T34 transient assessment keeps awaitingNonTransient and a non transient one clears it`() {
        val base = incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.OCCUPANCY_OBSERVED, status = SafetyStatus.MONITORING)).state
        val awaiting = base.copy(devices = base.devices.mapValues { it.value.copy(awaitingNonTransient = true) })
        val transient = incidentAssess(awaiting, incidentAssessment(ReasonCode.LINK_INTERRUPTED)).state
        assertTrue(transient.devices.getValue(incidentDevice).awaitingNonTransient)
        val cleared = incidentAssess(transient, incidentAssessment(ReasonCode.OCCUPANCY_OBSERVED, status = SafetyStatus.MONITORING)).state
        assertTrue(!cleared.devices.getValue(incidentDevice).awaitingNonTransient)
    }

    @Test
    fun `ALM-T32 hardware alarm opens critical immediately even without session`() {
        val s = incidentAssess(
            AlarmState.EMPTY,
            incidentAssessment(ReasonCode.HARDWARE_ALARM, localAlarm = LocalAlarmView.ACTIVE_CURRENT, sessionId = null, recordId = RecordId("devA:r7")),
        ).state
        val inc = s.incidents.values.single()
        assertEquals(RiskFamily.HARDWARE_ALARM, inc.family)
        assertEquals(AlarmLevel.CRITICAL, inc.level)
        assertEquals(RecordId("devA:r7"), inc.triggerRecordId)
        assertNull(inc.sessionId)
    }

    @Test
    fun `ALM-T53 disabled monitoring or research only never open hardware or battery incidents`() {
        val disabled = incidentAssess(
            AlarmState.EMPTY,
            incidentAssessment(
                ReasonCode.MONITORING_DISABLED, setOf(ReasonCode.BATTERY_LOW),
                localAlarm = LocalAlarmView.ACTIVE_CURRENT, sessionId = null, status = SafetyStatus.NOT_MONITORING,
            ),
        )
        assertTrue(disabled.state.incidents.isEmpty())
        val research = incidentAssess(
            AlarmState.EMPTY,
            incidentAssessment(
                ReasonCode.HARDWARE_ALARM, setOf(ReasonCode.BATTERY_LOW),
                localAlarm = LocalAlarmView.ACTIVE_CURRENT, sessionId = null, monitoringClass = MonitoringClass.RESEARCH_ONLY,
            ),
        )
        assertTrue(research.state.incidents.isEmpty())
        // Ripetere la valutazione non apre né chiude nulla.
        assertTrue(incidentAssess(research.state, incidentAssessment(ReasonCode.HARDWARE_ALARM, localAlarm = LocalAlarmView.ACTIVE_CURRENT, sessionId = null, monitoringClass = MonitoringClass.RESEARCH_ONLY, revision = 2)).state.incidents.isEmpty())
    }

    @Test
    fun `ALM-T46 battery low opens one incident per device even across sessions`() {
        val battery = setOf(ReasonCode.BATTERY_LOW)
        var s = incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.OCCUPANCY_OBSERVED, battery, SafetyStatus.MONITORING, sessionId = null)).state
        s = incidentAssess(s, incidentAssessment(ReasonCode.OCCUPANCY_OBSERVED, battery, SafetyStatus.MONITORING, revision = 2), listOf(incidentStarted())).state
        s = incidentAssess(s, incidentAssessment(ReasonCode.OCCUPANCY_OBSERVED, battery, SafetyStatus.MONITORING, revision = 3, sessionId = incidentSession2), listOf(incidentStarted(incidentSession2))).state
        assertEquals(1, s.incidentOf(RiskFamily.DEVICE_BATTERY_LOW).size)
        val second = incidentAssess(s, incidentAssessment(ReasonCode.OCCUPANCY_OBSERVED, battery, SafetyStatus.MONITORING, device = incidentDevice2, sessionId = null)).state
        assertEquals(1, second.incidentOf(RiskFamily.DEVICE_BATTERY_LOW, incidentDevice2).size)
    }

    @Test
    fun `ALM-T20 battery and critical risk in the same call give two incidents`() {
        val s = incidentAssess(
            AlarmState.EMPTY,
            incidentAssessment(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, setOf(ReasonCode.BATTERY_LOW)),
        ).state
        assertEquals(setOf(RiskFamily.POSSIBLE_SEPARATION, RiskFamily.DEVICE_BATTERY_LOW), s.incidents.values.map { it.family }.toSet())
    }

    @Test
    fun `ALM-T17 two child seats keep isolated incidents and counters`() {
        var s = incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY)).state
        s = incidentAssess(s, incidentAssessment(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, device = incidentDevice2)).state
        assertEquals(setOf(incidentId(incidentDevice, 1), incidentId(incidentDevice2, 1)), s.incidents.keys)
        // La risoluzione del primo non tocca il secondo.
        val removed = applyDeviceRemoved(s, AlarmInput.DeviceRemoved(incidentDevice), incidentAt(10), 1, incidentPolicy).state
        assertEquals(IncidentLifecycle.RESOLVED, removed.incidents.getValue(incidentId(incidentDevice, 1)).lifecycle)
        assertEquals(IncidentLifecycle.ACTIVE, removed.incidents.getValue(incidentId(incidentDevice2, 1)).lifecycle)
    }

    @Test
    fun `ALM-T23 reserved temperature-like reasons open no incident`() {
        // Nessuna famiglia ha come sorgente un motivo non previsto: MONITORING senza motivi scatenanti.
        val s = incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.OCCUPANCY_OBSERVED, status = SafetyStatus.MONITORING)).state
        assertTrue(s.incidents.isEmpty())
    }

    @Test
    fun `ALM-T25 session confirmation emitted once per session on notification and vibration`() {
        val a = incidentAssessment(ReasonCode.OCCUPANCY_OBSERVED, status = SafetyStatus.MONITORING)
        val first = incidentAssess(AlarmState.EMPTY, a, listOf(incidentStarted()))
        val e = first.emissions.single()
        assertEquals(IntentKind.SESSION_CONFIRMATION, e.kind)
        assertNull(e.incidentId)
        assertEquals(incidentDevice, e.deviceId)
        assertEquals(incidentSession, e.sessionId)
        assertEquals(setOf(DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.VIBRATION), e.channels)
        // Stesso Started ripetuto: nessuna seconda conferma.
        val again = incidentAssess(first.state, a, listOf(incidentStarted()))
        assertTrue(again.emissions.isEmpty())
        // Alla fine della sessione la marcatura si toglie.
        val ended = incidentAssess(first.state, incidentAssessment(ReasonCode.SESSION_ENDED_EMPTY, status = SafetyStatus.EMPTY_OBSERVED, sessionId = null), listOf(incidentEnded(ReasonCode.SESSION_ENDED_EMPTY)))
        assertTrue(ended.state.devices.getValue(incidentDevice).confirmedSessions.isEmpty())
    }

    @Test
    fun `ALM-T60 link lost in transit opens only a monitoring degraded warning`() {
        val s = incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.LINK_LOST_IN_TRANSIT)).state
        val inc = s.incidents.values.single()
        assertEquals(RiskFamily.MONITORING_DEGRADED, inc.family)
        assertEquals(AlarmLevel.WARNING, inc.level)
        assertTrue(s.incidentOf(RiskFamily.POSSIBLE_SEPARATION).isEmpty())
    }

    @Test
    fun `ALM-T60 link lost in transit without session opens nothing`() {
        assertTrue(incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.LINK_LOST_IN_TRANSIT, sessionId = null)).state.incidents.isEmpty())
    }

    @Test
    fun `ALM-T61 end of trip opens critical possible separation and supersedes the warning with new step clock`() {
        val warn = incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.LINK_LOST_IN_TRANSIT), ms = 0).state
        val step = incidentAssess(warn, incidentAssessment(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, revision = 2), ms = 600_000)
        val degraded = step.state.incidents.getValue(incidentId(incidentDevice, 1))
        val critical = step.state.incidents.getValue(incidentId(incidentDevice, 2))
        assertEquals(IncidentLifecycle.RESOLVED, degraded.lifecycle)
        assertEquals(ResolutionKind.SUPERSEDED, degraded.resolution?.kind)
        assertEquals(critical.id, degraded.resolution?.supersededBy)
        assertEquals(RiskFamily.POSSIBLE_SEPARATION, critical.family)
        assertEquals(incidentAt(600_000), critical.armedAt)
        assertEquals(incidentAt(600_000), critical.levelReachedAt[AlarmLevel.CRITICAL])
    }

    @Test
    fun `ALM-T18 and ALM-T27 degraded is superseded and never resolved by evidence`() {
        val warn = incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.RADIO_OFF), ms = 0).state
        val step = incidentAssess(warn, incidentAssessment(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, setOf(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, ReasonCode.RADIO_OFF), revision = 2), ms = 90_000)
        val degraded = step.state.incidents.getValue(incidentId(incidentDevice, 1))
        assertEquals(ResolutionKind.SUPERSEDED, degraded.resolution?.kind)
        assertTrue(step.state.incidents.values.none { it.resolution?.kind == ResolutionKind.EVIDENCE })
        assertTrue(step.emissions.none { it.kind == IntentKind.ALERT && it.incidentId == degraded.id })
    }

    @Test
    fun `ALM-T62 radio off becoming link lost in transit updates the same degraded incident`() {
        val warn = incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.RADIO_OFF)).state
        val step = incidentAssess(warn, incidentAssessment(ReasonCode.LINK_LOST_IN_TRANSIT, revision = 2), ms = 100_000)
        val inc = step.state.incidents.values.single()
        assertEquals(IncidentLifecycle.ACTIVE, inc.lifecycle)
        assertEquals(AlarmLevel.WARNING, inc.level)
        assertEquals(setOf(ReasonCode.LINK_LOST_IN_TRANSIT), inc.reasons)
        assertEquals(IntentKind.ALERT_UPDATE, step.emissions.single().kind)
    }

    @Test
    fun `ALM-T37 radio off escalated to link lost opens critical and supersedes degraded`() {
        val warn = incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.RADIO_OFF)).state
        val step = incidentAssess(warn, incidentAssessment(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, setOf(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, ReasonCode.RADIO_OFF), revision = 2), ms = 30_000)
        val critical = step.state.incidentOf(RiskFamily.POSSIBLE_SEPARATION).single()
        assertTrue(ReasonCode.RADIO_OFF in critical.reasons)
        assertEquals(ResolutionKind.SUPERSEDED, step.state.incidentOf(RiskFamily.MONITORING_DEGRADED).single().resolution?.kind)
    }

    @Test
    fun `ALM-T19 risk reappearing after resolution opens a new incident id`() {
        val s = incidentPossibleSeparationState()
        val resolved = incidentAssess(
            s, incidentAssessment(ReasonCode.SESSION_ENDED_EMPTY, status = SafetyStatus.EMPTY_OBSERVED, revision = 2),
            listOf(incidentEnded(ReasonCode.SESSION_ENDED_EMPTY)), ms = 1000,
        ).state
        assertEquals(IncidentLifecycle.RESOLVED, resolved.incidents.getValue(incidentId(incidentDevice, 1)).lifecycle)
        val again = incidentAssess(resolved, incidentAssessment(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, sessionId = incidentSession2, revision = 3), ms = 2000).state
        assertNotNull(again.incidents[incidentId(incidentDevice, 2)])
    }

    @Test
    fun `ALM-T31 monitoring degraded resolves by evidence when monitoring returns`() {
        val warn = incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.RADIO_OFF)).state
        val step = incidentAssess(warn, incidentAssessment(ReasonCode.OCCUPANCY_OBSERVED, status = SafetyStatus.MONITORING, canReduceRisk = true, revision = 2), ms = 5000)
        val inc = step.state.incidents.values.single()
        assertEquals(IncidentLifecycle.RESOLVED, inc.lifecycle)
        assertEquals(ResolutionKind.EVIDENCE, inc.resolution?.kind)
    }

    @Test
    fun `ALM-T54 degraded opens in a new session while clip separation stays pending from the old one`() {
        val s0 = incidentPossibleSeparationState()
        val pending = incidentAssess(
            s0, incidentAssessment(ReasonCode.SESSION_ENDED_RESTRAINT_OPEN, status = SafetyStatus.EMPTY_OBSERVED, revision = 2, monitoringClass = MonitoringClass.RESTRAINT),
            listOf(incidentEnded(ReasonCode.SESSION_ENDED_RESTRAINT_OPEN)), ms = 1000,
        ).state
        assertEquals(IncidentLifecycle.RESOLUTION_PENDING, pending.incidents.getValue(incidentId(incidentDevice, 1)).lifecycle)
        val next = incidentAssess(pending, incidentAssessment(ReasonCode.RADIO_OFF, sessionId = incidentSession2, revision = 3), listOf(incidentStarted(incidentSession2)), ms = 2000).state
        assertEquals(AlarmLevel.WARNING, next.incidentOf(RiskFamily.MONITORING_DEGRADED).single().level)
        assertEquals(IncidentLifecycle.RESOLUTION_PENDING, next.incidents.getValue(incidentId(incidentDevice, 1)).lifecycle)
    }
}
