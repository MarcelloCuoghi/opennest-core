package org.opennest.core.safety

import org.opennest.core.api.DeviceId
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.SafetyAssessment
import org.opennest.core.api.SessionEvent
import org.opennest.core.api.elapsedSince

/**
 * Reducer puro della sicurezza (RFC-003 §12): `(stato, input, now, policy) -> (nuovo stato, effetti, audit)`.
 *
 * Nessuna lettura di Bluetooth, ora civile, rete o UI: [wallClockMs] serve solo all'audit. Ogni chiamata
 * rivaluta **tutti** i dispositivi a [now], anche quando l'input è rifiutato (salvo `CLOCK_VIOLATION`).
 */
fun reduceSafety(
    state: SafetyState,
    input: SafetyInput,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: SafetyPolicy,
): SafetyReduction = reduceSafetyWith(state, input, now, wallClockMs, policy, separationConfirmed = emptySet())

/**
 * Come [reduceSafety], con l'evidenza riservata `SEPARATION_CONFIRMED` iniettata per i dispositivi indicati.
 * Solo `internal`: serve a OBS-T16 (RFC-003 §14); nessun input della serie 0.x può produrla.
 */
internal fun reduceSafetyWith(
    state: SafetyState,
    input: SafetyInput,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: SafetyPolicy,
    separationConfirmed: Set<DeviceId>,
): SafetyReduction {
    // CLOCK_VIOLATION: unico punto di controllo (RFC-003 §2). Lo stato resta invariato, `lastInputAt` compreso.
    if (violatesClock(state, input, now)) {
        return SafetyReduction(
            state = state,
            rejected = RejectReason.CLOCK_VIOLATION,
            changedAssessments = emptyList(),
            sessionEvents = emptyList(),
            removedDevices = emptyList(),
            nextEvaluationAt = nextEvaluation(state, now, policy),
            audit = listOf(auditRejected(now, wallClockMs, input, RejectReason.CLOCK_VIOLATION, deviceOf(state, input), policy)),
        )
    }

    val audit = mutableListOf<SafetyAuditRecord>()
    val kind = inputKind(input)

    val ingress = applyInput(state, input, now, policy)
    val rejected: RejectReason? = (ingress as? IngressResult.Rejected)?.reason
    if (rejected != null) {
        audit += auditRejected(now, wallClockMs, input, rejected, deviceOf(state, input), policy)
    }

    // Un input rifiutato non cambia lo stato, salvo `lastInputAt`; la chiamata rivaluta come un `Tick`.
    val afterIngress = if (rejected != null) {
        (applyInput(ingress.state, SafetyInput.Tick, now, policy) as? IngressResult.Accepted)
            ?: IngressResult.Accepted(ingress.state)
    } else {
        ingress as IngressResult.Accepted
    }

    val session = applySessionRules(afterIngress.state, now, policy)
    val sessionEvents = afterIngress.sessionEvents + session.events

    val (evaluated, changed) = evaluateAll(session.state, sessionEvents, now, policy, kind, wallClockMs, audit, separationConfirmed)

    sessionEvents.forEach { event ->
        audit += auditSessionEvent(now, wallClockMs, kind, event, evaluated.devices[event.deviceId], policy)
    }
    if (rejected == null) {
        when (input) {
            is SafetyInput.Configure ->
                evaluated.devices[input.deviceId]?.let { audit += auditDeviceConfigured(now, wallClockMs, it, policy) }
            is SafetyInput.ProcessRecovered -> audit += auditProcessRecovered(now, wallClockMs, input, policy)
            else -> Unit
        }
    }

    val finalState = evaluated.copy(lastInputAt = now)
    return SafetyReduction(
        state = finalState,
        rejected = rejected,
        changedAssessments = changed,
        sessionEvents = sessionEvents.sortedBy { it.deviceId.value },
        removedDevices = afterIngress.removedDevices,
        nextEvaluationAt = nextEvaluation(finalState, now, policy),
        audit = audit,
    )
}

/** Rivaluta ogni dispositivo in ordine di `DeviceId`; assegna `revision` ed `evaluatedAt` (RFC-003 §12). */
private fun evaluateAll(
    state: SafetyState,
    sessionEvents: List<SessionEvent>,
    now: MonotonicInstant,
    policy: SafetyPolicy,
    inputKind: String,
    wallClockMs: Long,
    audit: MutableList<SafetyAuditRecord>,
    separationConfirmed: Set<DeviceId>,
): Pair<SafetyState, List<SafetyAssessment>> {
    val changed = mutableListOf<SafetyAssessment>()
    val devices = LinkedHashMap<DeviceId, DeviceSafetyMemory>()
    for (id in state.devices.keys.sortedBy { it.value }) {
        val device = state.devices.getValue(id)
        val transition = transitionOf(id, sessionEvents)
        val draft = evaluateDevice(state, device, now, policy, transition, id in separationConfirmed)
        val previous = device.assessment
        val assessment = if (previous != null && sameContent(previous, draft)) {
            previous
        } else {
            draft.copy(revision = (previous?.revision ?: 0L) + 1L, evaluatedAt = now)
        }
        if (assessment !== previous) {
            changed += assessment
            val updated = device.copy(assessment = assessment)
            audit += auditAssessmentChanged(
                at = now,
                wallClockMs = wallClockMs,
                inputKind = inputKind,
                previous = previous,
                current = assessment,
                device = updated,
                recordIds = device.latestBySignal.values.map { it.recordId }.toSet(),
                policy = policy,
            )
            devices[id] = updated
        } else {
            devices[id] = device
        }
    }
    return state.copy(devices = devices) to changed
}

/** Contenuto che fa aumentare `revision` (RFC-003 §12): tutto tranne `revision` ed `evaluatedAt`. */
private fun sameContent(a: SafetyAssessment, b: SafetyAssessment): Boolean =
    a.copy(revision = 0L, evaluatedAt = b.evaluatedAt) == b.copy(revision = 0L)

private fun transitionOf(deviceId: DeviceId, events: List<SessionEvent>): SessionTransition {
    val mine = events.filter { it.deviceId == deviceId }
    return SessionTransition(
        started = mine.any { it is SessionEvent.Started },
        endedReason = mine.filterIsInstance<SessionEvent.Ended>().lastOrNull()?.reason,
    )
}

/** `receivedAt` successivo a `now`, oppure `now` precedente a `lastInputAt` nello stesso boot. */
private fun violatesClock(state: SafetyState, input: SafetyInput, now: MonotonicInstant): Boolean {
    val receivedAt = receivedAtOf(input)
    if (receivedAt != null) {
        val ahead = receivedAt.elapsedSince(now) // positivo se receivedAt è dopo now (stesso boot)
        if (ahead != null && ahead > 0) return true
    }
    val last = state.lastInputAt ?: return false
    val back = now.elapsedSince(last) ?: return false
    return back < 0
}

private fun receivedAtOf(input: SafetyInput): MonotonicInstant? = when (input) {
    is SafetyInput.Adapter -> input.receivedAt
    is SafetyInput.Platform -> input.receivedAt
    is SafetyInput.Configure -> input.receivedAt
    is SafetyInput.Attestation -> input.receivedAt
    is SafetyInput.ProcessRecovered -> input.receivedAt
    SafetyInput.Tick -> null
}

private fun deviceOf(state: SafetyState, input: SafetyInput): DeviceSafetyMemory? {
    val id: DeviceId? = when (input) {
        is SafetyInput.Adapter -> when (val e = input.event) {
            is org.opennest.core.api.AdapterEvent.Observation -> e.data.deviceId
            is org.opennest.core.api.AdapterEvent.CapabilityChanged -> e.deviceId
            is org.opennest.core.api.AdapterEvent.Fault -> e.deviceId
        }
        is SafetyInput.Platform -> (input.event as? org.opennest.core.api.PlatformEvent.LinkChanged)?.deviceId
        is SafetyInput.Configure -> input.deviceId
        is SafetyInput.Attestation -> input.deviceId
        is SafetyInput.ProcessRecovered, SafetyInput.Tick -> null
    }
    return id?.let { state.devices[it] }
}
