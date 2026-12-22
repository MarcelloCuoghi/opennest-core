package org.opennest.core.safety

import org.opennest.core.api.AdapterEvent
import org.opennest.core.api.DeviceObservation
import org.opennest.core.api.DeviceProfile
import org.opennest.core.api.LinkState
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.OrderingGuarantee
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.RecordId
import org.opennest.core.api.RuntimeAvailability
import org.opennest.core.api.SignalValue

// Ingresso delle osservazioni, dei fault e dei cambi di disponibilità (RFC-003 §5.1, §5.4).

private const val MAX_RETIRED_EPOCHS = 16
private const val MAX_DEDUP_KEYS = 256

/** Valida l'intervallo del valore (RFC-002 §5); `null` se valido. */
private fun rangeViolation(value: SignalValue, profile: DeviceProfile): RejectReason? = when (value) {
    is SignalValue.Battery -> if (value.percent != null && value.percent !in 0..100) RejectReason.OUT_OF_RANGE else null
    is SignalValue.TemperatureCelsius -> {
        val range = profile.temperatureRangeCelsius
        // Nessun intervallo dichiarato: esito prudente, il valore non è verificabile.
        if (!value.value.isFinite() || range == null || value.value < range.minCelsius || value.value > range.maxCelsius) {
            RejectReason.OUT_OF_RANGE
        } else {
            null
        }
    }
    else -> null
}

internal fun ingestObservation(state: SafetyState, observation: DeviceObservation, receivedAt: MonotonicInstant): IngressStep {
    val device = state.devices[observation.deviceId] ?: return IngressStep.Reject(RejectReason.UNKNOWN_DEVICE)
    val signal = observation.value.signal
    val capability = device.config.profile.capabilities[signal]
        ?: return IngressStep.Reject(RejectReason.SIGNAL_NOT_IN_PROFILE)
    val ordering = capability.semantics.ordering
    if (ordering == OrderingGuarantee.DEVICE_SEQUENCE && observation.deviceSequence == null) {
        return IngressStep.Reject(RejectReason.SCHEMA)
    }
    rangeViolation(observation.value, device.config.profile)?.let { return IngressStep.Reject(it) }

    // §5.1.3: il record prende la connessione corrente solo se il collegamento è CONNECTED.
    val serial = if (device.link.state == LinkState.CONNECTED) device.link.connectionSerial else null
    val memory = device.ordering

    // §5.1.4: duplicati sulla connessione corrente.
    val dedupKey = observation.dedupKey
    if (dedupKey != null && dedupKey in memory.dedupKeysThisConnection) return IngressStep.Reject(RejectReason.DUPLICATE)

    // §5.1.5: ordinamento.
    var newMemory = memory
    if (ordering == OrderingGuarantee.DEVICE_SEQUENCE) {
        val sequence = observation.deviceSequence ?: return IngressStep.Reject(RejectReason.SCHEMA)
        val epoch = observation.deviceEpoch ?: ""
        if (epoch in memory.retiredEpochs) return IngressStep.Reject(RejectReason.OBSOLETE_SEQUENCE)
        var currentEpoch = memory.currentEpoch
        var retired = memory.retiredEpochs
        var marks = memory.lastSequenceBySignal
        if (currentEpoch != epoch) {
            // Nuova epoca: la precedente si ritira e le ultime sequenze si azzerano.
            if (currentEpoch != null) retired = (retired + currentEpoch).takeLast(MAX_RETIRED_EPOCHS)
            currentEpoch = epoch
            marks = emptyMap()
        }
        val mark = marks[signal]
        if (mark != null) {
            if (sequence < mark.sequence) return IngressStep.Reject(RejectReason.OBSOLETE_SEQUENCE)
            if (sequence == mark.sequence) {
                if (mark.connectionSerial == serial) return IngressStep.Reject(RejectReason.DUPLICATE)
                // Rinnovo (H-28): ammesso solo se il valore coincide con quello dell'ultimo record di `s`.
                val last = device.latestBySignal[signal]
                if (last == null || last.observation.value != observation.value) {
                    return IngressStep.Reject(RejectReason.SEQUENCE_CONFLICT)
                }
            }
        }
        newMemory = newMemory.copy(
            currentEpoch = currentEpoch,
            retiredEpochs = retired,
            lastSequenceBySignal = marks + (signal to SequenceMark(sequence, serial)),
        )
    }

    // §5.1.6: il record accettato.
    val sequenceNo = device.nextIngressSequence
    val previous = device.latestBySignal[signal]
    val record = IngressRecord(
        recordId = RecordId("${device.deviceId.value}:r$sequenceNo"),
        ingressSequence = sequenceNo,
        receivedAt = receivedAt,
        connectionSerial = serial,
        connectSample = serial != null && (previous == null || previous.connectionSerial != serial),
        profileId = device.config.profile.profileId,
        observation = observation,
    )
    if (dedupKey != null) {
        newMemory = newMemory.copy(dedupKeysThisConnection = (newMemory.dedupKeysThisConnection + dedupKey).takeLast(MAX_DEDUP_KEYS))
    }
    val updated = device.copy(
        nextIngressSequence = sequenceNo + 1,
        ordering = newMemory,
        latestBySignal = device.latestBySignal + (signal to record),
        // Un record più recente cancella FAULT e UNAVAILABLE del segnale, non DEGRADED (§5.4).
        faults = device.faults.filterNot { (s, f) -> s == signal && f.kind != SignalFaultKind.DEGRADED },
    )
    return IngressStep.Ok(state.withDevice(updated))
}

internal fun ingestFault(state: SafetyState, event: AdapterEvent.Fault): IngressStep {
    val device = state.devices[event.deviceId] ?: return IngressStep.Reject(RejectReason.UNKNOWN_DEVICE)
    val profileSignals = profileSignals(device)
    val signals = event.affectedSignals.ifEmpty { profileSignals }
    if (!profileSignals.containsAll(signals)) return IngressStep.Reject(RejectReason.SIGNAL_NOT_IN_PROFILE)
    val sequenceNo = device.nextIngressSequence
    val fault = SignalFault(SignalFaultKind.FAULT, event.code, sequenceNo)
    val updated = device.copy(
        nextIngressSequence = sequenceNo + 1,
        faults = device.faults + signals.associateWith { fault },
    )
    return IngressStep.Ok(state.withDevice(updated))
}

internal fun ingestCapabilityChanged(state: SafetyState, event: AdapterEvent.CapabilityChanged): IngressStep {
    val device = state.devices[event.deviceId] ?: return IngressStep.Reject(RejectReason.UNKNOWN_DEVICE)
    if (event.signal !in profileSignals(device)) return IngressStep.Reject(RejectReason.SIGNAL_NOT_IN_PROFILE)
    val sequenceNo = device.nextIngressSequence
    val existing = device.faults[event.signal]
    val faults = when (event.availability) {
        RuntimeAvailability.AVAILABLE -> device.faults - event.signal
        RuntimeAvailability.UNAVAILABLE ->
            device.faults + (event.signal to SignalFault(SignalFaultKind.UNAVAILABLE, null, sequenceNo))
        // Un fault più grave già presente non si declassa a DEGRADED (esito prudente).
        RuntimeAvailability.DEGRADED ->
            if (existing != null && existing.kind != SignalFaultKind.DEGRADED) {
                device.faults
            } else {
                device.faults + (event.signal to SignalFault(SignalFaultKind.DEGRADED, null, sequenceNo))
            }
    }
    return IngressStep.Ok(state.withDevice(device.copy(nextIngressSequence = sequenceNo + 1, faults = faults)))
}
