package org.opennest.core.safety

import org.opennest.core.api.AdapterEvent
import org.opennest.core.api.DeviceId
import org.opennest.core.api.LinkState
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.PlatformEvent
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.SessionEvent
import org.opennest.core.api.elapsedSince

/** Esito dell'ingresso di un input (RFC-003 §5, §10, §12). */
sealed interface IngressResult {
    val state: SafetyState

    /** [sessionEvents]: eventi causati dall'input stesso (S1, S2, sessione presunta di §10.4). */
    data class Accepted(
        override val state: SafetyState,
        val sessionEvents: List<SessionEvent> = emptyList(),
        val removedDevices: List<DeviceId> = emptyList(),
    ) : IngressResult

    /** Lo [state] restituito è quello **invariato**. */
    data class Rejected(val reason: RejectReason, override val state: SafetyState) : IngressResult
}

/** Esito interno di un gestore d'ingresso: rifiuto oppure nuovo stato con gli eventi che ha causato. */
internal sealed interface IngressStep {
    data class Reject(val reason: RejectReason) : IngressStep

    data class Ok(
        val state: SafetyState,
        val sessionEvents: List<SessionEvent> = emptyList(),
        val removed: List<DeviceId> = emptyList(),
    ) : IngressStep
}

/**
 * Applica un input allo stato (RFC-003 §5, §10, §12), senza valutazione né regole S3/S4.
 * Responsabilità: validazione, ordinamento e deduplica, collegamento, condizioni, fault, movimento,
 * `Configure`, `Attestation`, `ProcessRecovered`, `Tick`; manutenzione di `primaryGap` (§7.1) e chiusura
 * delle perdite in viaggio interrotte (§5.5) a ogni input, compreso il `Tick`.
 * `lastInputAt` e `CLOCK_VIOLATION` sono dell'orchestrazione, non di questa funzione.
 *
 * Un input rifiutato restituisce lo stato invariato: la rivalutazione «come un Tick» che l'RFC-003 §3
 * prevede dopo un rifiuto spetta all'orchestrazione (che può chiamare questa funzione con [SafetyInput.Tick]).
 */
internal fun applyInput(state: SafetyState, input: SafetyInput, now: MonotonicInstant, policy: SafetyPolicy): IngressResult {
    val step = when (input) {
        is SafetyInput.Adapter -> when (val event = input.event) {
            is AdapterEvent.Observation -> ingestObservation(state, event.data, input.receivedAt)
            is AdapterEvent.CapabilityChanged -> ingestCapabilityChanged(state, event)
            is AdapterEvent.Fault -> ingestFault(state, event)
        }
        is SafetyInput.Platform -> when (val event = input.event) {
            is PlatformEvent.LinkChanged -> ingestLinkChanged(state, event, input.receivedAt, policy)
            is PlatformEvent.ConditionsChanged -> ingestConditionsChanged(state, event, input.receivedAt, policy)
            is PlatformEvent.MotionChanged -> ingestMotionChanged(state, event, input.receivedAt, policy)
        }
        is SafetyInput.Configure -> ingestConfigure(state, input, policy)
        is SafetyInput.Attestation -> ingestAttestation(state, input, policy)
        is SafetyInput.ProcessRecovered -> ingestProcessRecovered(state, now, policy)
        SafetyInput.Tick -> IngressStep.Ok(state)
    }
    return when (step) {
        is IngressStep.Reject -> IngressResult.Rejected(step.reason, state)
        is IngressStep.Ok -> IngressResult.Accepted(
            state = maintainState(step.state, now, ingressEventAt(input, now), policy),
            sessionEvents = step.sessionEvents,
            removedDevices = step.removed,
        )
    }
}

/** Istante dell'evento che ha causato l'input: serve a datare l'apertura di `primaryGap` (§7.1). */
private fun ingressEventAt(input: SafetyInput, now: MonotonicInstant): MonotonicInstant = when (input) {
    is SafetyInput.Adapter -> input.receivedAt
    is SafetyInput.Platform -> input.receivedAt
    is SafetyInput.Configure -> input.receivedAt
    is SafetyInput.Attestation -> input.receivedAt
    is SafetyInput.ProcessRecovered -> input.receivedAt
    SafetyInput.Tick -> now
}

internal fun Map<DeviceId, DeviceSafetyMemory>.sortedById(): Map<DeviceId, DeviceSafetyMemory> =
    entries.sortedBy { it.key.value }.associate { it.key to it.value }

internal fun SafetyState.withDevice(device: DeviceSafetyMemory): SafetyState =
    copy(devices = (devices + (device.deviceId to device)).sortedById())

/**
 * Manutenzione a ogni input: interrompe `lostInTransit` se il telefono non è in viaggio (§5.5),
 * azzera `blindSinceRecovery` al primo primario utilizzabile (§10.2) e mantiene `primaryGap` (§7.1).
 */
internal fun maintainState(
    state: SafetyState,
    now: MonotonicInstant,
    eventAt: MonotonicInstant,
    policy: SafetyPolicy,
): SafetyState = state.copy(
    devices = state.devices.mapValues { (_, device) -> maintainDevice(device, state.motion, now, eventAt, policy) },
)

private fun maintainDevice(
    device: DeviceSafetyMemory,
    motion: MotionStatus,
    now: MonotonicInstant,
    eventAt: MonotonicInstant,
    policy: SafetyPolicy,
): DeviceSafetyMemory {
    var d = device
    if (d.link.lostInTransit && !isPhoneInTravel(motion, now, policy)) {
        d = d.copy(link = d.link.copy(lostInTransit = false))
    }
    val usable = isPrimaryUsable(d, now, policy)
    // RFC-003 §8.3: si azzera al primo primario corrente (anche con stato UNKNOWN) o all'avvio di una sessione.
    val primary = d.config.profile.primarySignal
    val primaryCurrent = primary != null && recordValidity(d, primary, now, policy) == EvidenceValidity.CURRENT
    if (d.blindSinceRecovery && primaryCurrent) d = d.copy(blindSinceRecovery = false)
    val gap = when {
        d.session == null || usable -> null
        else -> d.primaryGap ?: openPrimaryGap(d, now, eventAt, policy)
    }
    return if (gap == d.primaryGap) d else d.copy(primaryGap = gap)
}

/**
 * Apre `primaryGap` (§7.1). Per la scadenza d'età `since = receivedAt + maxObservationAgeMs` del record;
 * altrimenti `since` è l'istante dell'evento che ha reso inutilizzabile il primario.
 */
private fun openPrimaryGap(
    device: DeviceSafetyMemory,
    now: MonotonicInstant,
    eventAt: MonotonicInstant,
    policy: SafetyPolicy,
): PrimaryGap {
    val since = ageExpiry(device, now, policy) ?: eventAt
    return PrimaryGap(since, since.plusMs(linkLossGraceMs(device, policy) + syncTimeoutMs(device, policy)))
}

/** Istante di scadenza d'età del primario, solo se la scadenza è l'**unica** causa dell'inutilizzabilità. */
private fun ageExpiry(device: DeviceSafetyMemory, now: MonotonicInstant, policy: SafetyPolicy): MonotonicInstant? {
    val primary = device.config.profile.primarySignal ?: return null
    val record = device.latestBySignal[primary] ?: return null
    val link = device.link
    if (link.state != LinkState.CONNECTED || record.receivedAt.boot != now.boot ||
        record.connectionSerial != link.connectionSerial || record.profileId != device.config.profile.profileId
    ) {
        return null
    }
    val fault = device.faults[primary]
    if (fault != null && fault.kind != SignalFaultKind.DEGRADED && fault.ingressSequence > record.ingressSequence) return null
    val maxAge = policy.byProfile[record.profileId]?.maxObservationAgeMs?.get(primary) ?: return null
    val expiry = record.receivedAt.plusMs(maxAge)
    return if ((now.elapsedSince(expiry) ?: return null) >= 0) expiry else null
}

internal fun linkLossGraceMs(device: DeviceSafetyMemory, policy: SafetyPolicy): Long =
    policy.byProfile[device.config.profile.profileId]?.linkLossGraceMs ?: 0L

internal fun syncTimeoutMs(device: DeviceSafetyMemory, policy: SafetyPolicy): Long =
    policy.byProfile[device.config.profile.profileId]?.syncTimeoutMs ?: 0L

/** Segnali del profilo; usato dai fault con `affectedSignals` vuoto. */
internal fun profileSignals(device: DeviceSafetyMemory): Set<PhysicalSignal> = device.config.profile.capabilities.keys
