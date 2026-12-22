package org.opennest.core.alarm

import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.AlertIntensity
import org.opennest.core.api.BootSessionId
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeviceId
import org.opennest.core.api.EvidenceId
import org.opennest.core.api.IncidentId
import org.opennest.core.api.LocalAlarmView
import org.opennest.core.api.MaturityLevel
import org.opennest.core.api.MonitoringClass
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.RecordId
import org.opennest.core.api.SafetyAssessment
import org.opennest.core.api.SafetyStatus
import org.opennest.core.api.SessionEvent
import org.opennest.core.api.SessionId
import org.opennest.core.api.SessionOrigin

// Fixture dei test sugli incidenti. Identificatori fittizi, nessun dato reale.

internal val incidentBoot = BootSessionId("boot-1")
internal val incidentDevice = DeviceId("devA")
internal val incidentDevice2 = DeviceId("devB")
internal val incidentSession = SessionId("devA:s1")
internal val incidentSession2 = SessionId("devA:s2")
internal val incidentPolicy = alarmTestPolicy()

internal fun incidentAt(ms: Long) = MonotonicInstant(incidentBoot, ms)

internal fun incidentAssessment(
    primary: ReasonCode,
    reasons: Set<ReasonCode> = setOf(primary),
    status: SafetyStatus = SafetyStatus.ATTENTION_REQUIRED,
    localAlarm: LocalAlarmView = LocalAlarmView.NOT_CURRENT,
    sessionId: SessionId? = incidentSession,
    canReduceRisk: Boolean = false,
    revision: Long = 1,
    monitoringClass: MonitoringClass = MonitoringClass.OCCUPANCY,
    device: DeviceId = incidentDevice,
    evidence: Set<EvidenceId> = setOf(EvidenceId("obs:1")),
    recordId: RecordId? = null,
): SafetyAssessment = SafetyAssessment(
    deviceId = device,
    revision = revision,
    status = status,
    primaryReason = primary,
    reasons = reasons + primary,
    localAlarm = localAlarm,
    localAlarmRecordId = recordId,
    primaryCanReduceRisk = canReduceRisk,
    evidenceIds = evidence,
    sessionId = sessionId,
    monitoringClass = monitoringClass,
    maturity = MaturityLevel.SIMULATED,
    evaluatedAt = incidentAt(0),
)

internal fun incidentStarted(session: SessionId = incidentSession, device: DeviceId = incidentDevice, ms: Long = 0) =
    SessionEvent.Started(device, session, incidentAt(ms), SessionOrigin.EVIDENCE, null)

internal fun incidentEnded(
    reason: ReasonCode,
    session: SessionId = incidentSession,
    device: DeviceId = incidentDevice,
    ms: Long = 0,
) = SessionEvent.Ended(device, session, incidentAt(ms), reason)

internal fun incidentAssess(
    state: AlarmState,
    assessment: SafetyAssessment,
    events: List<SessionEvent> = emptyList(),
    ms: Long = 0,
): AlarmStep = applyAssessment(state, AlarmInput.AssessmentChanged(assessment, events), incidentAt(ms), 1_000 + ms, incidentPolicy)

internal fun incidentAction(state: AlarmState, action: AlarmUserAction, ms: Long = 0): AlarmStep =
    applyUserAction(state, AlarmInput.UserAction(action), incidentAt(ms), 1_000 + ms, incidentPolicy)

/** Stato con un incidente `POSSIBLE_SEPARATION` aperto (sessione 1) e canali attivi come dopo gli step critici. */
internal fun incidentPossibleSeparationState(withActiveAlerts: Boolean = true): AlarmState {
    val s = incidentAssess(
        AlarmState.EMPTY,
        incidentAssessment(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY),
        listOf(incidentStarted()),
    ).state
    return if (withActiveAlerts) incidentWithActiveAlerts(s, incidentId(incidentDevice, 1)) else s
}

internal fun incidentId(device: DeviceId, n: Long) = IncidentId("${device.value}:i$n")

internal fun incidentWithActiveAlerts(state: AlarmState, id: IncidentId): AlarmState {
    val inc = state.incidents.getValue(id)
    val channels = DeliveryChannel.entries.filter { it != DeliveryChannel.REMOTE_MESSAGE }
        .associateWith { ActiveAlert(1, AlertIntensity.NORMAL, it == DeliveryChannel.LOCAL_AUDIO || it == DeliveryChannel.VIBRATION) }
    return state.copy(incidents = state.incidents + (id to inc.copy(activeChannels = channels, intentSeq = 2)))
}

internal fun AlarmState.incidentOf(family: RiskFamily, device: DeviceId = incidentDevice): List<AlarmIncident> =
    incidents.values.filter { it.family == family && it.deviceId == device }

internal fun AlarmIncident.withLevel(level: AlarmLevel): AlarmIncident = copy(level = level, levelReachedAt = levelReachedAt + (level to armedAt))
