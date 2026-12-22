package org.opennest.core.alarm

import org.opennest.core.api.AlarmIntent
import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.AlertIntensity
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeliveryReceipt
import org.opennest.core.api.DeliveryStatus
import org.opennest.core.api.DeviceId
import org.opennest.core.api.EvidenceId
import org.opennest.core.api.IncidentId
import org.opennest.core.api.IntentKind
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.PlatformCondition
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.RecordId
import org.opennest.core.api.RecoveryGap
import org.opennest.core.api.SafetyAssessment
import org.opennest.core.api.SessionEvent
import org.opennest.core.api.SessionId
import org.opennest.core.api.Deadline

// Tipi di RFC-004 §3, §5, §7, §8, §10, §13–§15. Sono dati: la logica sta nelle altre unità del modulo.
// `AlarmLevel`, `DeliveryChannel`, `AlertIntensity`, `IntentKind`, `DeliveryStatus`, `AlarmIntent`,
// `DeliveryReceipt`, `IncidentId` stanno in core-api.

enum class RiskFamily {
    /** Riservato: nessuna fonte nella serie 0.x. */
    CONFIRMED_SEPARATION,
    POSSIBLE_SEPARATION,
    HARDWARE_ALARM,
    MONITORING_DEGRADED,
    DEVICE_BATTERY_LOW,
    ALERT_PATH_COMPROMISED,
}

enum class IncidentLifecycle { ACTIVE, RESOLUTION_PENDING, RESOLVED }

enum class ResolutionKind { EVIDENCE, USER_ATTESTATION, SUPERSEDED, DEVICE_REMOVED, MONITORING_DISABLED }

data class Acknowledgement(val at: MonotonicInstant, val wallClockMs: Long)

/** Ultimo `ALERT` emesso su un canale e non ancora fermato. */
data class ActiveAlert(val intentSeq: Long, val intensity: AlertIntensity, val continuous: Boolean)

data class Resolution(
    val kind: ResolutionKind,
    val at: MonotonicInstant,
    val wallClockMs: Long,
    val evidenceIds: Set<EvidenceId>,
    val supersededBy: IncidentId?,
)

data class AlarmIncident(
    val id: IncidentId,
    /** `null` solo per `ALERT_PATH_COMPROMISED`. */
    val deviceId: DeviceId?,
    /** Sessione aperta all'apertura, se esiste. */
    val sessionId: SessionId?,
    val family: RiskFamily,
    val level: AlarmLevel,
    val lifecycle: IncidentLifecycle,
    /** Solo audit. */
    val openedAt: MonotonicInstant,
    /** Solo visualizzazione. */
    val openedWallClockMs: Long,
    val levelReachedAt: Map<AlarmLevel, MonotonicInstant>,
    /** Apertura o ultimo riarmo. */
    val armedAt: MonotonicInstant,
    /** Valida finché `now < at + ackHoldMs`. */
    val acknowledgement: Acknowledgement?,
    /** Da 1; +1 a ogni riarmo. */
    val actionRevision: Long,
    /** Per la `actionRevision` corrente. */
    val executedSteps: Set<String>,
    /** Ultima sequenza d'emissione usata. */
    val intentSeq: Long,
    /** Canali con un `ALERT` non ancora fermato. */
    val activeChannels: Map<DeliveryChannel, ActiveAlert>,
    /** Riemissione di un `ALERT` continuo (§8). */
    val retryAt: Map<DeliveryChannel, MonotonicInstant>,
    /** Solo `ALERT_PATH_COMPROMISED`. */
    val blockedChannels: Set<DeliveryChannel>,
    /** `HARDWARE_ALARM`: record `LocalAlarm` d'apertura. */
    val triggerRecordId: RecordId?,
    val resolution: Resolution?,
    val reasons: Set<ReasonCode>,
    val evidenceIds: Set<EvidenceId>,
    val firstAssessmentRevision: Long,
    val latestAssessmentRevision: Long,
    val policyVersion: String,
)

sealed interface AlarmUserAction {
    data class Acknowledge(val incidentId: IncidentId) : AlarmUserAction

    data class ConfirmPhysicalCheck(val deviceId: DeviceId) : AlarmUserAction

    /** Riservato: rifiutato `NOT_SUPPORTED` nella serie 0.x. */
    data class SnoozeWarning(val incidentId: IncidentId, val durationMs: Long) : AlarmUserAction
}

enum class AlarmRejectReason { UNKNOWN_INCIDENT, ALREADY_RESOLVED, NOT_SUPPORTED, UNKNOWN_RECEIPT }

data class EscalationStep(
    val stepId: String,
    val minimumLevel: AlarmLevel,
    /** `null` = tutte. */
    val families: Set<RiskFamily>?,
    /** Da `max(levelReachedAt[minimumLevel], armedAt)`. */
    val afterMs: Long,
    val channels: Set<DeliveryChannel>,
    val intensity: AlertIntensity,
    val suspendedByAck: Boolean,
)

data class AlarmPolicyConfig(
    val version: String,
    val steps: List<EscalationStep>,
    val ackHoldMs: Long,
    val emergencyAfterMs: Long,
    val outboxRetentionMs: Long,
    val localAlertRetryMs: Long,
    val remoteEscalationEnabled: Boolean = false,
)

data class OutboxEntry(
    val intent: AlarmIntent,
    val enqueuedAt: MonotonicInstant,
    val status: DeliveryStatus,
    val receipts: List<DeliveryReceipt>,
    val obsolete: Boolean,
)

data class AlarmDeviceContext(
    val lastAssessment: SafetyAssessment,
    val openSessionId: SessionId?,
    /** `SESSION_CONFIRMATION` già emessa; si toglie alla fine della sessione. */
    val confirmedSessions: Set<SessionId>,
    /** Dopo un ripristino (§10): fino a una valutazione non transitoria. */
    val awaitingNonTransient: Boolean,
    /** §7; falso dopo una valutazione con `INACTIVE_CURRENT`. */
    val localAlarmAttested: Boolean,
    /** Da 1. */
    val nextIncidentNumber: Long,
)

data class AlarmState(
    val incidents: Map<IncidentId, AlarmIncident>,
    /** Chiave = `idempotencyKey`, in ordine di inserimento. */
    val outbox: Map<String, OutboxEntry>,
    val devices: Map<DeviceId, AlarmDeviceContext>,
    val alertPathConditions: Set<PlatformCondition>,
    /** Da 1. */
    val nextPhoneIncidentNumber: Long,
) {
    companion object {
        val EMPTY: AlarmState = AlarmState(
            incidents = emptyMap(),
            outbox = emptyMap(),
            devices = emptyMap(),
            alertPathConditions = emptySet(),
            nextPhoneIncidentNumber = 1,
        )
    }
}

sealed interface AlarmInput {
    data class AssessmentChanged(
        val assessment: SafetyAssessment,
        /** Solo quelli dello stesso dispositivo. */
        val sessionEvents: List<SessionEvent>,
    ) : AlarmInput

    data class DeviceRemoved(val deviceId: DeviceId) : AlarmInput

    data class PlatformChanged(val conditions: Set<PlatformCondition>) : AlarmInput

    data class UserAction(val action: AlarmUserAction) : AlarmInput

    data class DeliveryResult(val receipt: DeliveryReceipt) : AlarmInput

    data class RuntimeRecovered(val gap: RecoveryGap) : AlarmInput

    data object Tick : AlarmInput
}

enum class AlarmAuditKind {
    INCIDENT_OPENED, LIFECYCLE_CHANGED, LEVEL_CHANGED, REARMED, ACKNOWLEDGED, ATTESTED,
    INTENT_EMITTED, RECEIPT_RECORDED, RETRY_SCHEDULED, INPUT_REJECTED,
}

/** Audit calcolabile dal reducer (RFC-004 §15). Niente dati personali. */
data class AlarmAuditRecord(
    val at: MonotonicInstant,
    val wallClockMs: Long,
    val kind: AlarmAuditKind,
    val incidentId: IncidentId?,
    val deviceId: DeviceId?,
    val family: RiskFamily?,
    /** Ciclo di vita o livello precedente. */
    val previous: String?,
    val current: String?,
    val actionRevision: Long?,
    val assessmentRevision: Long?,
    val reasons: Set<ReasonCode>,
    val evidenceIds: Set<EvidenceId>,
    val idempotencyKeys: List<String>,
    val status: DeliveryStatus?,
    val failureCode: String?,
    val rejected: AlarmRejectReason?,
    val policyVersion: String,
)

data class AlarmReduction(
    val state: AlarmState,
    val rejected: AlarmRejectReason?,
    /** Nuove voci dell'outbox, in ordine di inserimento. */
    val intents: List<AlarmIntent>,
    val nextDeadlineAt: Deadline?,
    val audit: List<AlarmAuditRecord>,
)
