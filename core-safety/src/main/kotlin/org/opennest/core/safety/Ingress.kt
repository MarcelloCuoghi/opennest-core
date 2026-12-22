package org.opennest.core.safety

import org.opennest.core.api.DeviceId
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.SessionEvent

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

/**
 * Applica un input allo stato (RFC-003 §5, §10, §12), senza valutazione né regole S3/S4.
 * Responsabilità: validazione, ordinamento e deduplica, collegamento, condizioni, fault, movimento,
 * `Configure`, `Attestation`, `ProcessRecovered`, `Tick`; manutenzione di `primaryGap` (§7.1) e chiusura
 * delle perdite in viaggio interrotte (§5.5) a ogni input, compreso il `Tick`.
 * `lastInputAt` e `CLOCK_VIOLATION` sono dell'orchestrazione, non di questa funzione.
 */
internal fun applyInput(state: SafetyState, input: SafetyInput, now: MonotonicInstant, policy: SafetyPolicy): IngressResult =
    TODO("assegnato: ingresso")
