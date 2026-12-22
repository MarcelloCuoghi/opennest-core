package org.opennest.core.alarm

import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.AlertIntensity
import org.opennest.core.api.BootSessionId
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeviceId
import org.opennest.core.api.IncidentId
import org.opennest.core.api.LocalAlarmView
import org.opennest.core.api.MaturityLevel
import org.opennest.core.api.MonitoringClass
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.SafetyAssessment
import org.opennest.core.api.SafetyStatus

internal val escalationBoot = BootSessionId("boot-1")
internal val escalationOtherBoot = BootSessionId("boot-2")
internal val escalationDevice = DeviceId("dev-1")

/** Istante in secondi dal boot indicato. */
internal fun escalationT(seconds: Long, boot: BootSessionId = escalationBoot) = MonotonicInstant(boot, seconds * 1000)

internal fun escalationAssessment(device: DeviceId = escalationDevice) = SafetyAssessment(
    deviceId = device,
    revision = 1,
    status = SafetyStatus.DANGER,
    primaryReason = ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY,
    reasons = setOf(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY),
    localAlarm = LocalAlarmView.NOT_CURRENT,
    localAlarmRecordId = null,
    primaryCanReduceRisk = false,
    evidenceIds = emptySet(),
    sessionId = null,
    monitoringClass = MonitoringClass.OCCUPANCY,
    maturity = MaturityLevel.SIMULATED,
    evaluatedAt = escalationT(0),
)

internal fun escalationIncident(
    id: String = "dev-1:i1",
    level: AlarmLevel = AlarmLevel.CRITICAL,
    lifecycle: IncidentLifecycle = IncidentLifecycle.ACTIVE,
    family: RiskFamily = RiskFamily.POSSIBLE_SEPARATION,
    deviceId: DeviceId? = escalationDevice,
    armedAt: MonotonicInstant = escalationT(0),
    reachedAt: MonotonicInstant = armedAt,
    acknowledgement: Acknowledgement? = null,
    actionRevision: Long = 1,
    executedSteps: Set<String> = emptySet(),
    activeChannels: Map<DeliveryChannel, ActiveAlert> = emptyMap(),
    retryAt: Map<DeliveryChannel, MonotonicInstant> = emptyMap(),
): AlarmIncident {
    val reached = buildMap {
        put(level, reachedAt)
        if (level == AlarmLevel.EMERGENCY) put(AlarmLevel.CRITICAL, reachedAt)
    }
    return AlarmIncident(
        id = IncidentId(id),
        deviceId = deviceId,
        sessionId = null,
        family = family,
        level = level,
        lifecycle = lifecycle,
        openedAt = armedAt,
        openedWallClockMs = 0,
        levelReachedAt = reached,
        armedAt = armedAt,
        acknowledgement = acknowledgement,
        actionRevision = actionRevision,
        executedSteps = executedSteps,
        intentSeq = 0,
        activeChannels = activeChannels,
        retryAt = retryAt,
        blockedChannels = emptySet(),
        triggerRecordId = null,
        resolution = null,
        reasons = setOf(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY),
        evidenceIds = emptySet(),
        firstAssessmentRevision = 1,
        latestAssessmentRevision = 1,
        policyVersion = "alarm-test",
    )
}

internal fun escalationState(
    vararg incidents: AlarmIncident,
    awaiting: Boolean = false,
): AlarmState = AlarmState.EMPTY.copy(
    incidents = incidents.associateBy { it.id },
    devices = mapOf(
        escalationDevice to AlarmDeviceContext(
            lastAssessment = escalationAssessment(),
            openSessionId = null,
            confirmedSessions = emptySet(),
            awaitingNonTransient = awaiting,
            localAlarmAttested = false,
            nextIncidentNumber = 2,
        ),
    ),
)

internal fun escalationAlert(intensity: AlertIntensity, continuous: Boolean = true) =
    ActiveAlert(intentSeq = 1, intensity = intensity, continuous = continuous)

internal fun escalationAck(atSeconds: Long, boot: BootSessionId = escalationBoot) =
    Acknowledgement(escalationT(atSeconds, boot), 0)

internal val escalationRecovered = AlarmInput.RuntimeRecovered(
    org.opennest.core.api.RecoveryGap(org.opennest.core.api.TerminationCause.UNKNOWN, null),
)

internal fun AlarmStep.incident(id: String = "dev-1:i1"): AlarmIncident = state.incidents.getValue(IncidentId(id))

/** Emissioni `ALERT` che toccano [channel]. */
internal fun List<Emission>.alertsOn(channel: DeliveryChannel): List<Emission> =
    filter { it.kind == org.opennest.core.api.IntentKind.ALERT && channel in it.channels }
