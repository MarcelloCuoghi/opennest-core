package org.opennest.core.alarm

import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.IntentKind
import org.opennest.core.api.LocalAlarmView
import org.opennest.core.api.MonitoringClass
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.SafetyStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IncidentLifecycleTest {
    private val audioAndVibration = setOf(DeliveryChannel.LOCAL_AUDIO, DeliveryChannel.VIBRATION)

    private fun reconnect(canReduce: Boolean, primary: ReasonCode = ReasonCode.OCCUPANCY_OBSERVED) =
        incidentAssessment(primary, status = SafetyStatus.MONITORING, canReduceRisk = canReduce, revision = 2)

    @Test
    fun `ALM-T28 reconnection with fresh direct reading goes to RESOLUTION_PENDING and stops audio and vibration`() {
        val step = incidentAssess(incidentPossibleSeparationState(), reconnect(canReduce = true), ms = 40_000)
        val inc = step.state.incidents.values.single()
        assertEquals(IncidentLifecycle.RESOLUTION_PENDING, inc.lifecycle)
        assertNull(inc.resolution)
        assertEquals(listOf(IntentKind.ALERT_STOP, IntentKind.ALERT_UPDATE), step.emissions.map { it.kind })
        assertEquals(audioAndVibration, step.emissions[0].channels)
        assertEquals(setOf(DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.IN_APP), step.emissions[1].channels)
    }

    @Test
    fun `ALM-T55 and ALM-T07 reconnection without a reading that can reduce risk never changes the incident`() {
        val s = incidentPossibleSeparationState()
        val step = incidentAssess(s, reconnect(canReduce = false), ms = 40_000)
        assertEquals(IncidentLifecycle.ACTIVE, step.state.incidents.values.single().lifecycle)
        assertTrue(step.emissions.isEmpty())
        // Poi un record che puo' ridurre il rischio: RESOLUTION_PENDING, mai RESOLVED.
        val later = incidentAssess(step.state, reconnect(canReduce = true).copy(revision = 3), ms = 50_000)
        assertEquals(IncidentLifecycle.RESOLUTION_PENDING, later.state.incidents.values.single().lifecycle)
        assertTrue(later.state.incidents.values.none { it.lifecycle == IncidentLifecycle.RESOLVED })
    }

    @Test
    fun `ALM-T29 cushion session ended empty resolves with evidence and stops every active channel`() {
        val pending = incidentAssess(incidentPossibleSeparationState(), reconnect(true), ms = 40_000).state
        val withChannels = incidentWithActiveAlerts(pending, incidentId(incidentDevice, 1))
        val step = incidentAssess(
            withChannels,
            incidentAssessment(ReasonCode.SESSION_ENDED_EMPTY, status = SafetyStatus.EMPTY_OBSERVED, revision = 3),
            listOf(incidentEnded(ReasonCode.SESSION_ENDED_EMPTY)), ms = 302_000,
        )
        val inc = step.state.incidents.values.single()
        assertEquals(IncidentLifecycle.RESOLVED, inc.lifecycle)
        assertEquals(ResolutionKind.EVIDENCE, inc.resolution?.kind)
        val stop = step.emissions.single()
        assertEquals(IntentKind.ALERT_STOP, stop.kind)
        assertEquals(withChannels.incidents.values.single().activeChannels.keys, stop.channels)
    }

    @Test
    fun `ALM-T08 active separation goes straight to RESOLVED on session ended empty`() {
        val step = incidentAssess(
            incidentPossibleSeparationState(),
            incidentAssessment(ReasonCode.SESSION_ENDED_EMPTY, status = SafetyStatus.EMPTY_OBSERVED, revision = 2),
            listOf(incidentEnded(ReasonCode.SESSION_ENDED_EMPTY)),
        )
        assertEquals(IncidentLifecycle.RESOLVED, step.state.incidents.values.single().lifecycle)
    }

    @Test
    fun `ALM-T24 clip left open after session end gives RESOLUTION_PENDING never RESOLVED`() {
        val step = incidentAssess(
            incidentPossibleSeparationState(),
            incidentAssessment(ReasonCode.SESSION_ENDED_RESTRAINT_OPEN, status = SafetyStatus.EMPTY_OBSERVED, revision = 2, monitoringClass = MonitoringClass.RESTRAINT),
            listOf(incidentEnded(ReasonCode.SESSION_ENDED_RESTRAINT_OPEN)),
        )
        val inc = step.state.incidents.values.single()
        assertEquals(IncidentLifecycle.RESOLUTION_PENDING, inc.lifecycle)
        // Altra valutazione senza attestazione: resta in attesa.
        val again = incidentAssess(step.state, incidentAssessment(ReasonCode.NO_ACTIVE_SESSION, status = SafetyStatus.NOT_MONITORING, sessionId = null, revision = 3), ms = 10_000)
        assertEquals(IncidentLifecycle.RESOLUTION_PENDING, again.state.incidents.values.single().lifecycle)
    }

    @Test
    fun `ALM-T36 trigger reappearing in RESOLUTION_PENDING rearms the incident`() {
        val pending = incidentAssess(incidentPossibleSeparationState(), reconnect(true), ms = 40_000).state
        val acked = incidentAction(pending, AlarmUserAction.Acknowledge(incidentId(incidentDevice, 1)), 41_000).state
        val step = incidentAssess(acked, incidentAssessment(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, revision = 3), ms = 80_000)
        val inc = step.state.incidents.values.single()
        assertEquals(IncidentLifecycle.ACTIVE, inc.lifecycle)
        assertEquals(2, inc.actionRevision)
        assertEquals(emptySet(), inc.executedSteps)
        assertNull(inc.acknowledgement)
        assertEquals(incidentAt(80_000), inc.armedAt)
        assertEquals(1, step.state.incidents.size)
        // Il riarmo non emette intenti da solo: li emettono gli step.
        assertTrue(step.emissions.isEmpty())
        assertTrue(step.audit.any { it.kind == AlarmAuditKind.REARMED })
    }

    @Test
    fun `ALM-T36 rearm supersedes a degraded incident of the same device`() {
        val pending = incidentAssess(incidentPossibleSeparationState(), reconnect(true), ms = 40_000).state
        val withDegraded = incidentAssess(pending, incidentAssessment(ReasonCode.RADIO_OFF, revision = 3), ms = 50_000).state
        val step = incidentAssess(withDegraded, incidentAssessment(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, setOf(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, ReasonCode.RADIO_OFF), revision = 4), ms = 60_000)
        assertEquals(ResolutionKind.SUPERSEDED, step.state.incidentOf(RiskFamily.MONITORING_DEGRADED).single().resolution?.kind)
        assertEquals(IncidentLifecycle.ACTIVE, step.state.incidentOf(RiskFamily.POSSIBLE_SEPARATION).single().lifecycle)
    }

    @Test
    fun `ALM-T39 hardware alarm without session resolves by evidence when it goes inactive`() {
        val open = incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.HARDWARE_ALARM, localAlarm = LocalAlarmView.ACTIVE_CURRENT, sessionId = null)).state
        val step = incidentAssess(open, incidentAssessment(ReasonCode.NO_ACTIVE_SESSION, localAlarm = LocalAlarmView.INACTIVE_CURRENT, sessionId = null, status = SafetyStatus.NOT_MONITORING, revision = 2), ms = 1000)
        val inc = step.state.incidents.values.single()
        assertEquals(IncidentLifecycle.RESOLVED, inc.lifecycle)
        assertEquals(ResolutionKind.EVIDENCE, inc.resolution?.kind)
    }

    @Test
    fun `ALM-T08 hardware alarm inactive in session goes pending then resolves when the session ends empty`() {
        val open = incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.HARDWARE_ALARM, localAlarm = LocalAlarmView.ACTIVE_CURRENT), listOf(incidentStarted())).state
        val pending = incidentAssess(open, incidentAssessment(ReasonCode.OCCUPANCY_OBSERVED, localAlarm = LocalAlarmView.INACTIVE_CURRENT, status = SafetyStatus.MONITORING, revision = 2), ms = 1000).state
        assertEquals(IncidentLifecycle.RESOLUTION_PENDING, pending.incidents.values.single().lifecycle)
        val resolved = incidentAssess(
            pending, incidentAssessment(ReasonCode.SESSION_ENDED_EMPTY, status = SafetyStatus.EMPTY_OBSERVED, localAlarm = LocalAlarmView.INACTIVE_CURRENT, revision = 3),
            listOf(incidentEnded(ReasonCode.SESSION_ENDED_EMPTY)), ms = 2000,
        ).state
        assertEquals(ResolutionKind.EVIDENCE, resolved.incidents.values.single().resolution?.kind)
    }

    @Test
    fun `ALM-T08 hardware alarm pending returns to ACTIVE with a rearm when the alarm is active again`() {
        val open = incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.HARDWARE_ALARM, localAlarm = LocalAlarmView.ACTIVE_CURRENT), listOf(incidentStarted())).state
        val pending = incidentAssess(open, incidentAssessment(ReasonCode.OCCUPANCY_OBSERVED, localAlarm = LocalAlarmView.INACTIVE_CURRENT, status = SafetyStatus.MONITORING, revision = 2), ms = 1000).state
        val back = incidentAssess(pending, incidentAssessment(ReasonCode.HARDWARE_ALARM, localAlarm = LocalAlarmView.ACTIVE_CURRENT, revision = 3), ms = 2000).state
        val inc = back.incidents.values.single()
        assertEquals(IncidentLifecycle.ACTIVE, inc.lifecycle)
        assertEquals(2, inc.actionRevision)
    }

    @Test
    fun `ALM-T08 battery low resolves when BATTERY_LOW disappears`() {
        val low = incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.OCCUPANCY_OBSERVED, setOf(ReasonCode.BATTERY_LOW), SafetyStatus.MONITORING)).state
        val step = incidentAssess(low, incidentAssessment(ReasonCode.OCCUPANCY_OBSERVED, status = SafetyStatus.MONITORING, revision = 2), ms = 1000)
        assertEquals(ResolutionKind.EVIDENCE, step.state.incidents.values.single().resolution?.kind)
    }

    @Test
    fun `ALM-T45 warning acknowledged has no extra effect and the level never drops`() {
        val warn = incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.RADIO_OFF)).state
        val step = incidentAction(warn, AlarmUserAction.Acknowledge(incidentId(incidentDevice, 1)))
        assertTrue(step.emissions.isEmpty())
        val inc = step.state.incidents.values.single()
        assertEquals(IncidentLifecycle.ACTIVE, inc.lifecycle)
        assertEquals(AlarmLevel.WARNING, inc.level)
        assertTrue(inc.acknowledgement != null)
    }

    @Test
    fun `ALM-T49 disabling monitoring resolves device incidents with MONITORING_DISABLED`() {
        val s = incidentPossibleSeparationState()
        val step = incidentAssess(
            s,
            incidentAssessment(ReasonCode.MONITORING_DISABLED, status = SafetyStatus.NOT_MONITORING, sessionId = null, revision = 2),
            ms = 1000,
        )
        val inc = step.state.incidents.values.single()
        assertEquals(ResolutionKind.MONITORING_DISABLED, inc.resolution?.kind)
        assertEquals(IntentKind.ALERT_STOP, step.emissions.single().kind)
    }

    @Test
    fun `ALM-T49 device removal resolves incidents with DEVICE_REMOVED and drops the context`() {
        val s = incidentPossibleSeparationState()
        val step = applyDeviceRemoved(s, AlarmInput.DeviceRemoved(incidentDevice), incidentAt(1000), 2000, incidentPolicy)
        assertEquals(ResolutionKind.DEVICE_REMOVED, step.state.incidents.values.single().resolution?.kind)
        assertTrue(incidentDevice !in step.state.devices)
        // Rimuovere un dispositivo sconosciuto non cambia nulla.
        val none = applyDeviceRemoved(AlarmState.EMPTY, AlarmInput.DeviceRemoved(incidentDevice2), incidentAt(1), 1, incidentPolicy)
        assertEquals(AlarmState.EMPTY, none.state)
    }
}
