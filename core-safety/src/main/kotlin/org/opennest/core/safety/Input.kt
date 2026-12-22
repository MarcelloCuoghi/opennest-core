package org.opennest.core.safety

import org.opennest.core.api.AdapterEvent
import org.opennest.core.api.DeviceId
import org.opennest.core.api.DeviceProfile
import org.opennest.core.api.Deadline
import org.opennest.core.api.EvidenceId
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.PlatformEvent
import org.opennest.core.api.ProfileId
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.RecordId
import org.opennest.core.api.RecoveryGap
import org.opennest.core.api.SafetyAssessment
import org.opennest.core.api.SafetyStatus
import org.opennest.core.api.SessionEvent

/** Input del reducer (RFC-003 §12). */
sealed interface SafetyInput {
    data class Adapter(val event: AdapterEvent, val receivedAt: MonotonicInstant) : SafetyInput

    data class Platform(val event: PlatformEvent, val receivedAt: MonotonicInstant) : SafetyInput

    data class Configure(
        val deviceId: DeviceId,
        /** `null` = rimozione. */
        val profile: DeviceProfile?,
        val monitoringEnabled: Boolean,
        /** Da `Identification` (RFC-002 §7.1). */
        val firmwareSupported: Boolean,
        /** Revisione del rischio fatta dall'utente (RFC-005 §11). */
        val riskReviewConfirmed: Boolean,
        /** Impostato dall'engine (RFC-003 §10.4). */
        val stateLost: Boolean,
        val receivedAt: MonotonicInstant,
    ) : SafetyInput

    data class Attestation(val deviceId: DeviceId, val receivedAt: MonotonicInstant) : SafetyInput

    data class ProcessRecovered(
        val gap: RecoveryGap,
        val lastCommitAt: MonotonicInstant?,
        val receivedAt: MonotonicInstant,
    ) : SafetyInput

    data object Tick : SafetyInput
}

enum class SafetyAuditKind { ASSESSMENT_CHANGED, SESSION_EVENT, INPUT_REJECTED, DEVICE_CONFIGURED, PROCESS_RECOVERED }

/** Audit calcolabile dal reducer (RFC-003 §13). Niente dati personali né payload grezzi. */
data class SafetyAuditRecord(
    val at: MonotonicInstant,
    val wallClockMs: Long,
    val kind: SafetyAuditKind,
    /** Tipo dell'input, per esempio `"Adapter.Observation"`. */
    val inputKind: String,
    val deviceId: DeviceId?,
    val previousRevision: Long?,
    val revision: Long?,
    val previousStatus: SafetyStatus?,
    val status: SafetyStatus?,
    val previousPrimaryReason: ReasonCode?,
    val primaryReason: ReasonCode?,
    val reasons: Set<ReasonCode>,
    val evidenceIds: Set<EvidenceId>,
    val recordIds: Set<RecordId>,
    val sessionEvent: SessionEvent?,
    val rejected: RejectReason?,
    val policyVersion: String,
    val profileId: ProfileId?,
    val adapterVersion: String?,
)

data class SafetyReduction(
    val state: SafetyState,
    val rejected: RejectReason?,
    /** In ordine di `DeviceId`. */
    val changedAssessments: List<SafetyAssessment>,
    /** In ordine di `DeviceId`. */
    val sessionEvents: List<SessionEvent>,
    val removedDevices: List<DeviceId>,
    val nextEvaluationAt: Deadline?,
    val audit: List<SafetyAuditRecord>,
)
