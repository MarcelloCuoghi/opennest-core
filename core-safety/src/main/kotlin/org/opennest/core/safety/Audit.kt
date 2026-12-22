package org.opennest.core.safety

import org.opennest.core.api.AdapterEvent
import org.opennest.core.api.DeviceId
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.PlatformEvent
import org.opennest.core.api.RecordId
import org.opennest.core.api.SafetyAssessment
import org.opennest.core.api.SessionEvent

// Record di audit calcolabili dal reducer (RFC-003 §13). Niente dati personali né payload grezzi:
// solo identificativi pseudonimi, motivi, versioni e istanti. Il `detail` libero di `RecoveryGap`
// non entra mai nell'audit.

/** Tipo dell'input per l'audit, per esempio `"Adapter.Observation"`, `"Platform.LinkChanged"`, `"Tick"`. */
internal fun inputKind(input: SafetyInput): String = when (input) {
    is SafetyInput.Adapter -> when (input.event) {
        is AdapterEvent.Observation -> "Adapter.Observation"
        is AdapterEvent.CapabilityChanged -> "Adapter.CapabilityChanged"
        is AdapterEvent.Fault -> "Adapter.Fault"
    }
    is SafetyInput.Platform -> when (input.event) {
        is PlatformEvent.LinkChanged -> "Platform.LinkChanged"
        is PlatformEvent.ConditionsChanged -> "Platform.ConditionsChanged"
        is PlatformEvent.MotionChanged -> "Platform.MotionChanged"
    }
    is SafetyInput.Configure -> "Configure"
    is SafetyInput.Attestation -> "Attestation"
    is SafetyInput.ProcessRecovered -> "ProcessRecovered"
    SafetyInput.Tick -> "Tick"
}

/** Dispositivo a cui si riferisce l'input, se l'input ne ha uno (identificativo pseudonimo). */
private fun inputDeviceId(input: SafetyInput): DeviceId? = when (input) {
    is SafetyInput.Adapter -> when (val event = input.event) {
        is AdapterEvent.Observation -> event.data.deviceId
        is AdapterEvent.CapabilityChanged -> event.deviceId
        is AdapterEvent.Fault -> event.deviceId
    }
    is SafetyInput.Platform -> when (val event = input.event) {
        is PlatformEvent.LinkChanged -> event.deviceId
        is PlatformEvent.ConditionsChanged, is PlatformEvent.MotionChanged -> null
    }
    is SafetyInput.Configure -> input.deviceId
    is SafetyInput.Attestation -> input.deviceId
    is SafetyInput.ProcessRecovered, SafetyInput.Tick -> null
}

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
): SafetyAuditRecord = SafetyAuditRecord(
    at = at,
    wallClockMs = wallClockMs,
    kind = SafetyAuditKind.ASSESSMENT_CHANGED,
    inputKind = inputKind,
    deviceId = current.deviceId,
    previousRevision = previous?.revision,
    revision = current.revision,
    previousStatus = previous?.status,
    status = current.status,
    previousPrimaryReason = previous?.primaryReason,
    primaryReason = current.primaryReason,
    reasons = current.reasons,
    evidenceIds = current.evidenceIds,
    recordIds = recordIds,
    sessionEvent = null,
    rejected = null,
    policyVersion = policy.version,
    profileId = device.config.profile.profileId,
    adapterVersion = device.config.profile.adapterVersion,
)

/** Record `SESSION_EVENT`. */
internal fun auditSessionEvent(
    at: MonotonicInstant,
    wallClockMs: Long,
    inputKind: String,
    event: SessionEvent,
    device: DeviceSafetyMemory?,
    policy: SafetyPolicy,
): SafetyAuditRecord = SafetyAuditRecord(
    at = at,
    wallClockMs = wallClockMs,
    kind = SafetyAuditKind.SESSION_EVENT,
    inputKind = inputKind,
    deviceId = event.deviceId,
    previousRevision = null,
    revision = null,
    previousStatus = null,
    status = null,
    previousPrimaryReason = null,
    primaryReason = null,
    reasons = emptySet(),
    evidenceIds = emptySet(),
    recordIds = when (event) {
        is SessionEvent.Started -> setOfNotNull(event.recordId)
        is SessionEvent.Ended -> emptySet()
    },
    sessionEvent = event,
    rejected = null,
    policyVersion = policy.version,
    profileId = device?.config?.profile?.profileId,
    adapterVersion = device?.config?.profile?.adapterVersion,
)

/** Record `INPUT_REJECTED`; [device] può mancare (dispositivo sconosciuto). */
internal fun auditRejected(
    at: MonotonicInstant,
    wallClockMs: Long,
    input: SafetyInput,
    reason: RejectReason,
    device: DeviceSafetyMemory?,
    policy: SafetyPolicy,
): SafetyAuditRecord {
    // Per un `Configure` rifiutato su un dispositivo ignoto il profilo proposto resta utile alla diagnosi.
    val profile = device?.config?.profile ?: (input as? SafetyInput.Configure)?.profile
    return SafetyAuditRecord(
        at = at,
        wallClockMs = wallClockMs,
        kind = SafetyAuditKind.INPUT_REJECTED,
        inputKind = inputKind(input),
        deviceId = device?.deviceId ?: inputDeviceId(input),
        previousRevision = null,
        revision = null,
        previousStatus = null,
        status = null,
        previousPrimaryReason = null,
        primaryReason = null,
        reasons = emptySet(),
        evidenceIds = emptySet(),
        recordIds = emptySet(),
        sessionEvent = null,
        rejected = reason,
        policyVersion = policy.version,
        profileId = profile?.profileId,
        adapterVersion = profile?.adapterVersion,
    )
}

/** Record `DEVICE_CONFIGURED` per un `Configure` accettato. */
internal fun auditDeviceConfigured(
    at: MonotonicInstant,
    wallClockMs: Long,
    device: DeviceSafetyMemory,
    policy: SafetyPolicy,
): SafetyAuditRecord = SafetyAuditRecord(
    at = at,
    wallClockMs = wallClockMs,
    kind = SafetyAuditKind.DEVICE_CONFIGURED,
    inputKind = "Configure",
    deviceId = device.deviceId,
    previousRevision = null,
    revision = null,
    previousStatus = null,
    status = null,
    previousPrimaryReason = null,
    primaryReason = null,
    reasons = emptySet(),
    evidenceIds = emptySet(),
    recordIds = emptySet(),
    sessionEvent = null,
    rejected = null,
    policyVersion = policy.version,
    profileId = device.config.profile.profileId,
    adapterVersion = device.config.profile.adapterVersion,
)

/**
 * Record `PROCESS_RECOVERED`. La causa di terminazione sta nell'`inputKind` come
 * `"ProcessRecovered:<CAUSE>"` (nome dell'enum `TerminationCause`); il dettaglio libero non si registra.
 */
internal fun auditProcessRecovered(
    at: MonotonicInstant,
    wallClockMs: Long,
    input: SafetyInput.ProcessRecovered,
    policy: SafetyPolicy,
): SafetyAuditRecord = SafetyAuditRecord(
    at = at,
    wallClockMs = wallClockMs,
    kind = SafetyAuditKind.PROCESS_RECOVERED,
    inputKind = "${inputKind(input)}:${input.gap.cause.name}",
    deviceId = null,
    previousRevision = null,
    revision = null,
    previousStatus = null,
    status = null,
    previousPrimaryReason = null,
    primaryReason = null,
    reasons = emptySet(),
    evidenceIds = emptySet(),
    recordIds = emptySet(),
    sessionEvent = null,
    rejected = null,
    policyVersion = policy.version,
    profileId = null,
    adapterVersion = null,
)
