package org.opennest.core.safety

import org.opennest.core.api.MonotonicInstant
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
 */
internal fun applySessionRules(state: SafetyState, now: MonotonicInstant, policy: SafetyPolicy): SessionStep =
    TODO("assegnato: sessione")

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
): SafetyAssessment = TODO("assegnato: decisione")
