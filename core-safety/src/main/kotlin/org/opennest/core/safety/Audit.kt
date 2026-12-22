package org.opennest.core.safety

import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.RecordId
import org.opennest.core.api.SafetyAssessment
import org.opennest.core.api.SessionEvent

/** Tipo dell'input per l'audit, per esempio `"Adapter.Observation"`, `"Platform.LinkChanged"`, `"Tick"`. */
internal fun inputKind(input: SafetyInput): String = TODO("assegnato: audit")

/** Record `ASSESSMENT_CHANGED` (RFC-003 §13). [previous] è `null` alla prima valutazione. */
internal fun auditAssessmentChanged(
    at: MonotonicInstant,
    wallClockMs: Long,
    inputKind: String,
    previous: SafetyAssessment?,
    current: SafetyAssessment,
    device: DeviceSafetyMemory,
    recordIds: Set<RecordId>,
    policy: SafetyPolicy,
): SafetyAuditRecord = TODO("assegnato: audit")

/** Record `SESSION_EVENT`. */
internal fun auditSessionEvent(
    at: MonotonicInstant,
    wallClockMs: Long,
    inputKind: String,
    event: SessionEvent,
    device: DeviceSafetyMemory?,
    policy: SafetyPolicy,
): SafetyAuditRecord = TODO("assegnato: audit")

/** Record `INPUT_REJECTED`; [device] può mancare (dispositivo sconosciuto). */
internal fun auditRejected(
    at: MonotonicInstant,
    wallClockMs: Long,
    input: SafetyInput,
    reason: RejectReason,
    device: DeviceSafetyMemory?,
    policy: SafetyPolicy,
): SafetyAuditRecord = TODO("assegnato: audit")

/** Record `DEVICE_CONFIGURED` per un `Configure` accettato. */
internal fun auditDeviceConfigured(
    at: MonotonicInstant,
    wallClockMs: Long,
    device: DeviceSafetyMemory,
    policy: SafetyPolicy,
): SafetyAuditRecord = TODO("assegnato: audit")

/** Record `PROCESS_RECOVERED`, con la causa di terminazione nell'`inputKind`. */
internal fun auditProcessRecovered(
    at: MonotonicInstant,
    wallClockMs: Long,
    input: SafetyInput.ProcessRecovered,
    policy: SafetyPolicy,
): SafetyAuditRecord = TODO("assegnato: audit")
