package org.opennest.core.safety

import org.opennest.core.api.ClosureState
import org.opennest.core.api.DeviceId
import org.opennest.core.api.EvidenceId
import org.opennest.core.api.LoadState
import org.opennest.core.api.MonitoringClass
import org.opennest.core.api.ObservationQuality
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.PlatformCondition
import org.opennest.core.api.SignalValue

// Costruzione delle evidenze di RFC-003 §6: interpretazioni tipizzate con identificativo deterministico
// `<kind>:<ref>`. Funzioni pure; nessuna valutazione di sicurezza (quella sta in `DecisionRules.kt`).

/** `<deviceId>@<boot>/<elapsedMs>`: riferimento di §6 per collegamento, piattaforma e attestazione. */
internal fun instantRef(deviceId: DeviceId, at: MonotonicInstant): String =
    "${deviceId.value}@${at.boot.value}/${at.elapsedMs}"

/** Tipo di evidenza che corrisponde allo stato di un valore (§6); `null` se il valore non genera evidenza. */
internal fun evidenceKindOf(value: SignalValue): EvidenceKind? = when (value) {
    is SignalValue.SeatLoad -> when (value.state) {
        LoadState.LOAD_DETECTED -> EvidenceKind.SEAT_LOAD_PRESENT
        LoadState.NO_LOAD -> EvidenceKind.SEAT_LOAD_ABSENT
        LoadState.UNKNOWN -> EvidenceKind.SEAT_STATE_UNKNOWN
    }
    is SignalValue.Restraint -> when (value.state) {
        ClosureState.CLOSED -> EvidenceKind.RESTRAINT_CLOSED
        ClosureState.OPEN -> EvidenceKind.RESTRAINT_OPEN
        ClosureState.UNKNOWN -> EvidenceKind.RESTRAINT_STATE_UNKNOWN
    }
    is SignalValue.LocalAlarm -> if (value.active) EvidenceKind.HARDWARE_ALARM else null
    is SignalValue.Battery -> if (value.low) EvidenceKind.BATTERY_LOW else null
    is SignalValue.SelfTest, is SignalValue.TemperatureCelsius -> null
}

private fun evidenceId(kind: EvidenceKind, ref: String): EvidenceId = EvidenceId("${kind.name}:$ref")

/** Evidenza di un record (`ref` = `recordId`); è l'ultimo record del suo segnale, quindi la validità è quella corrente. */
internal fun recordEvidence(
    device: DeviceSafetyMemory,
    record: IngressRecord,
    now: MonotonicInstant,
    policy: SafetyPolicy,
): Evidence? {
    val value = record.observation.value
    val kind = evidenceKindOf(value) ?: return null
    val signal = value.signal
    val limitations = buildSet {
        if (record.connectSample) add("CONNECT_SAMPLE")
        if (record.observation.quality != ObservationQuality.DIRECT) add("QUALITY_NOT_DIRECT")
    }
    return Evidence(
        id = evidenceId(kind, record.recordId.value),
        deviceId = device.deviceId,
        kind = kind,
        validity = recordValidity(device, signal, now, policy) ?: EvidenceValidity.HISTORICAL,
        canReduceRisk = canReduceRisk(device, signal, now, policy),
        sourceRecordIds = setOf(record.recordId),
        limitations = limitations,
    )
}

/** Evidenza dell'ultimo record del segnale primario, se esiste (qualunque validità). */
internal fun primaryEvidence(device: DeviceSafetyMemory, now: MonotonicInstant, policy: SafetyPolicy): Evidence? {
    val primary = device.config.profile.primarySignal ?: return null
    val record = device.latestBySignal[primary] ?: return null
    return recordEvidence(device, record, now, policy)
}

/**
 * Evidenza positiva di `lastPositive`, se la sessione ne ha una. Se il record non è più l'ultimo del
 * segnale primario l'evidenza resta, ma `HISTORICAL` e senza capacità di ridurre il rischio.
 */
internal fun lastPositiveEvidence(device: DeviceSafetyMemory, now: MonotonicInstant, policy: SafetyPolicy): Evidence? {
    val lastPositive = device.session?.lastPositive ?: return null
    val primary = device.config.profile.primarySignal
    val latest = primary?.let { device.latestBySignal[it] }
    if (latest != null && latest.recordId == lastPositive) return recordEvidence(device, latest, now, policy)
    val kind = if (device.config.monitoringClass == MonitoringClass.RESTRAINT) {
        EvidenceKind.RESTRAINT_CLOSED
    } else {
        EvidenceKind.SEAT_LOAD_PRESENT
    }
    return Evidence(
        id = evidenceId(kind, lastPositive.value),
        deviceId = device.deviceId,
        kind = kind,
        validity = EvidenceValidity.HISTORICAL,
        canReduceRisk = false,
        sourceRecordIds = setOf(lastPositive),
    )
}

/** `LINK_INTERRUPTED` / `LINK_LOST`, con `ref` = istante di `graceFrom` (in mancanza, `notConnectedSince`). */
internal fun linkEvidence(device: DeviceSafetyMemory, kind: EvidenceKind): Evidence? {
    val at = device.link.graceFrom ?: device.link.notConnectedSince ?: return null
    return Evidence(
        id = evidenceId(kind, instantRef(device.deviceId, at)),
        deviceId = device.deviceId,
        kind = kind,
        validity = EvidenceValidity.CURRENT,
        canReduceRisk = false,
        sourceRecordIds = emptySet(),
    )
}

/** `PLATFORM_BLOCKED`, con `ref` = istante da cui la condizione è presente. */
internal fun platformEvidence(
    device: DeviceSafetyMemory,
    platform: Map<PlatformCondition, MonotonicInstant>,
    condition: PlatformCondition,
): Evidence? {
    val since = platform[condition] ?: return null
    return Evidence(
        id = evidenceId(EvidenceKind.PLATFORM_BLOCKED, instantRef(device.deviceId, since)),
        deviceId = device.deviceId,
        kind = EvidenceKind.PLATFORM_BLOCKED,
        validity = EvidenceValidity.CURRENT,
        canReduceRisk = false,
        sourceRecordIds = emptySet(),
        limitations = setOf(condition.name),
    )
}

/** `DEVICE_FAULT`, con `ref` = `<deviceId>:f<ingressSequence>`. */
internal fun faultEvidence(device: DeviceSafetyMemory, fault: SignalFault): Evidence =
    Evidence(
        id = evidenceId(EvidenceKind.DEVICE_FAULT, "${device.deviceId.value}:f${fault.ingressSequence}"),
        deviceId = device.deviceId,
        kind = EvidenceKind.DEVICE_FAULT,
        validity = EvidenceValidity.CURRENT,
        canReduceRisk = false,
        sourceRecordIds = emptySet(),
    )

/** Fault `FAULT` o `UNAVAILABLE` (non `DEGRADED`) del segnale. */
internal fun blockingFault(device: DeviceSafetyMemory, signal: PhysicalSignal): SignalFault? =
    device.faults[signal]?.takeIf { it.kind != SignalFaultKind.DEGRADED }
