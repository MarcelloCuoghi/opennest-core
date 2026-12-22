package org.opennest.core.alarm

import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.BootSessionId
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeliveryReceipt
import org.opennest.core.api.DeliveryStatus
import org.opennest.core.api.DeviceId
import org.opennest.core.api.IncidentId
import org.opennest.core.api.LocalAlarmView
import org.opennest.core.api.MaturityLevel
import org.opennest.core.api.MonitoringClass
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.SafetyAssessment
import org.opennest.core.api.SafetyStatus
import org.opennest.core.api.SessionId

internal val deliveryBoot = BootSessionId("boot-1")
internal val deliveryDevice = DeviceId("dev1")
internal val deliverySession = SessionId("dev1:s1")

internal fun deliveryAt(ms: Long, boot: BootSessionId = deliveryBoot) = MonotonicInstant(boot, ms)

internal fun deliveryIncident(
    n: Long = 1,
    family: RiskFamily = RiskFamily.POSSIBLE_SEPARATION,
    level: AlarmLevel = AlarmLevel.CRITICAL,
    lifecycle: IncidentLifecycle = IncidentLifecycle.ACTIVE,
    actionRevision: Long = 1,
    intentSeq: Long = 0,
    deviceId: DeviceId? = deliveryDevice,
    acknowledgement: Acknowledgement? = null,
    activeChannels: Map<DeliveryChannel, ActiveAlert> = emptyMap(),
    retryAt: Map<DeliveryChannel, MonotonicInstant> = emptyMap(),
) = AlarmIncident(
    id = IncidentId("dev1:i$n"),
    deviceId = deviceId,
    sessionId = deliverySession,
    family = family,
    level = level,
    lifecycle = lifecycle,
    openedAt = deliveryAt(0),
    openedWallClockMs = 0,
    levelReachedAt = mapOf(level to deliveryAt(0)),
    armedAt = deliveryAt(0),
    acknowledgement = acknowledgement,
    actionRevision = actionRevision,
    executedSteps = emptySet(),
    intentSeq = intentSeq,
    activeChannels = activeChannels,
    retryAt = retryAt,
    blockedChannels = emptySet(),
    triggerRecordId = null,
    resolution = null,
    reasons = setOf(ReasonCode.SESSION_STARTED),
    evidenceIds = emptySet(),
    firstAssessmentRevision = 1,
    latestAssessmentRevision = 1,
    policyVersion = "alarm-test",
)

internal fun deliveryState(
    vararg incidents: AlarmIncident,
    outbox: Map<String, OutboxEntry> = emptyMap(),
    devices: Map<DeviceId, AlarmDeviceContext> = emptyMap(),
) = AlarmState.EMPTY.copy(incidents = incidents.associateBy { it.id }, outbox = outbox, devices = devices)

internal fun deliveryDeviceContext(openSession: SessionId?) = AlarmDeviceContext(
    lastAssessment = SafetyAssessment(
        deviceId = deliveryDevice, revision = 1, status = SafetyStatus.MONITORING,
        primaryReason = ReasonCode.OCCUPANCY_OBSERVED, reasons = setOf(ReasonCode.OCCUPANCY_OBSERVED),
        localAlarm = LocalAlarmView.NOT_CURRENT, localAlarmRecordId = null, primaryCanReduceRisk = false,
        evidenceIds = emptySet(), sessionId = openSession, monitoringClass = MonitoringClass.OCCUPANCY,
        maturity = MaturityLevel.SIMULATED, evaluatedAt = deliveryAt(0),
    ),
    openSessionId = openSession,
    confirmedSessions = emptySet(),
    awaitingNonTransient = false,
    localAlarmAttested = false,
    nextIncidentNumber = 2,
)

internal fun deliveryReceipt(key: String, status: DeliveryStatus, at: Long = 1_000, code: String? = null) =
    DeliveryReceipt(key, status, code, deliveryAt(at))
