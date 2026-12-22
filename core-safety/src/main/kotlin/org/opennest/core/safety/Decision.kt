package org.opennest.core.safety

import org.opennest.core.api.DeviceId
import org.opennest.core.api.MonitoringClass
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.SessionId
import org.opennest.core.api.SignalValue
import org.opennest.core.api.SessionOrigin
import org.opennest.core.api.elapsedSince
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.SafetyAssessment
import org.opennest.core.api.SessionEvent

data class SessionStep(val state: SafetyState, val events: List<SessionEvent>)

/** Cosa è successo alla sessione di un dispositivo in questo input; serve ai motivi secondari (§8.3). */
data class SessionTransition(val started: Boolean, val endedReason: ReasonCode?) {
    companion object {
        val NONE: SessionTransition = SessionTransition(started = false, endedReason = null)
    }
}

/**
 * Regole di sessione S3 (conferma della fine) e S4 (avvio) per ogni dispositivo, in ordine di
 * `DeviceId` (RFC-003 §7.2). A fine sessione azzera `primaryGap` e `endCandidate`. S1 e S2 sono
 * dell'ingresso. Aggiorna `lastPositive` e annulla `endCandidate` con un nuovo primario positivo.
 *
 * Una fine sessione si produce solo da un primario `CURRENT` che può ridurre il rischio (INV-008):
 * un record storico o non corrente non chiude mai la sessione e annulla la conferma in corso.
 */
internal fun applySessionRules(state: SafetyState, now: MonotonicInstant, policy: SafetyPolicy): SessionStep {
    val events = mutableListOf<SessionEvent>()
    val devices = LinkedHashMap<DeviceId, DeviceSafetyMemory>()
    for ((id, device) in state.devices.entries.sortedBy { it.key.value }) {
        val result = applyToDevice(device, now, policy)
        devices[id] = result.first
        result.second?.let { events += it }
    }
    return SessionStep(state.copy(devices = devices), events)
}

private fun applyToDevice(
    device: DeviceSafetyMemory,
    now: MonotonicInstant,
    policy: SafetyPolicy,
): Pair<DeviceSafetyMemory, SessionEvent?> {
    val config = device.config
    val primary = config.profile.primarySignal
    val record = primary?.let { device.latestBySignal[it] }
    val kind = if (primary != null && record != null &&
        recordValidity(device, primary, now, policy) == EvidenceValidity.CURRENT
    ) {
        classifyPrimary(record.observation.value)
    } else {
        PrimaryKind.OTHER
    }
    val session = device.session

    if (session == null) {
        // S4: un positivo CURRENT di qualunque qualità basta.
        if (config.monitoringEnabled && config.monitoringClass != MonitoringClass.RESEARCH_ONLY &&
            kind == PrimaryKind.POSITIVE && record != null
        ) {
            val sessionId = SessionId("${device.deviceId.value}:s${device.nextSessionNumber}")
            val started = MonitoringSession(
                sessionId = sessionId,
                origin = SessionOrigin.EVIDENCE,
                startedAt = now,
                lastPositive = record.recordId,
                endCandidate = null,
            )
            val updated = device.copy(
                session = started,
                nextSessionNumber = device.nextSessionNumber + 1,
                blindSinceRecovery = false,
                primaryGap = null,
            )
            val event = SessionEvent.Started(device.deviceId, sessionId, now, SessionOrigin.EVIDENCE, record.recordId)
            return updated to event
        }
        return device to null
    }

    if (kind == PrimaryKind.POSITIVE && record != null) {
        val updated = session.copy(lastPositive = record.recordId, endCandidate = null)
        return (if (updated == session) device else device.copy(session = updated)) to null
    }

    if (kind == PrimaryKind.END && primary != null && record != null && canReduceRisk(device, primary, now, policy)) {
        // S3: se manca (o è di un altro boot) la conferma riparte dal record corrente.
        var candidate = session.endCandidate
        if (candidate == null || now.elapsedSince(candidate.since) == null) {
            candidate = EndCandidate(record.recordId, record.receivedAt)
        }
        val confirmMs = policy.byProfile[config.profile.profileId]?.sessionEndConfirmMs
        val elapsed = now.elapsedSince(candidate.since)
        if (confirmMs != null && elapsed != null && elapsed >= confirmMs) {
            val reason = if (record.observation.value is SignalValue.Restraint) {
                ReasonCode.SESSION_ENDED_RESTRAINT_OPEN
            } else {
                ReasonCode.SESSION_ENDED_EMPTY
            }
            val updated = device.copy(session = null, primaryGap = null)
            return updated to SessionEvent.Ended(device.deviceId, session.sessionId, now, reason)
        }
        val updated = session.copy(endCandidate = candidate)
        return (if (updated == session) device else device.copy(session = updated)) to null
    }

    // La condizione di fine non vale più (record non corrente, qualità, stato UNKNOWN...): conferma annullata.
    if (session.endCandidate != null) {
        return device.copy(session = session.copy(endCandidate = null)) to null
    }
    return device to null
}

/**
 * Procedura di decisione R0–R14 con motivi secondari ed evidenze (RFC-003 §6, §8.2, §8.3) per un
 * dispositivo. Restituisce una valutazione con `revision = 0` e `evaluatedAt = now`: revisione e
 * istante li assegna l'orchestrazione confrontando con la valutazione precedente.
 */
internal fun evaluateDevice(
    state: SafetyState,
    device: DeviceSafetyMemory,
    now: MonotonicInstant,
    policy: SafetyPolicy,
    transition: SessionTransition,
    separationConfirmed: Boolean = false,
): SafetyAssessment = decideDevice(state, device, now, policy, transition, separationConfirmed).assessment
