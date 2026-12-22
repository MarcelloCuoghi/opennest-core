package org.opennest.core.alarm

import org.opennest.core.api.AlarmIntent
import org.opennest.core.api.MonotonicInstant

/**
 * Reducer puro dell'allarme (RFC-004 §13): `(stato, input, now, policy) -> (nuovo stato, intenti, audit)`.
 * Nessuna lettura di Bluetooth, ora civile, rete o UI: [wallClockMs] serve solo ad audit e visualizzazione.
 *
 * Ordine canonico: effetti dell'input; transizioni temporali dovute a [now] per ogni incidente; emissione
 * degli intenti; obsolescenza dell'outbox; calcolo di `nextDeadlineAt`.
 */
fun reduceAlarm(
    state: AlarmState,
    input: AlarmInput,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
): AlarmReduction {
    val audit = mutableListOf<AlarmAuditRecord>()
    val emissions = mutableListOf<Emission>()
    var current = state
    var rejected: AlarmRejectReason? = null

    fun absorb(step: AlarmStep) {
        current = step.state
        emissions += step.emissions
        audit += step.audit
        if (step.rejected != null && rejected == null) rejected = step.rejected
    }

    // 1. effetti dell'input
    when (input) {
        is AlarmInput.AssessmentChanged -> absorb(applyAssessment(current, input, now, wallClockMs, policy))
        is AlarmInput.DeviceRemoved -> absorb(applyDeviceRemoved(current, input, now, wallClockMs, policy))
        is AlarmInput.PlatformChanged -> absorb(applyPlatformChanged(current, input, now, wallClockMs, policy))
        is AlarmInput.UserAction -> absorb(applyUserAction(current, input, now, wallClockMs, policy))
        is AlarmInput.RuntimeRecovered -> absorb(applyRecovery(current, input, now, wallClockMs, policy))
        is AlarmInput.DeliveryResult -> {
            val receipt = applyReceipt(current, input.receipt, now, wallClockMs, policy)
            current = receipt.state
            audit += receipt.audit
            rejected = receipt.rejected
            receipt.pathEvent?.let { absorb(applyPathEvent(current, it, now, wallClockMs, policy)) }
        }
        AlarmInput.Tick -> Unit
    }

    // 2. transizioni temporali per tutti gli incidenti non risolti
    absorb(applyTimeTransitions(current, now, wallClockMs, policy))

    // 3. emissione degli intenti
    val delivery = emitIntents(current, emissions, now, wallClockMs, policy)
    current = delivery.state
    audit += delivery.audit
    val intents: List<AlarmIntent> = delivery.intents

    // 4. obsolescenza e retention dell'outbox
    current = updateOutbox(current, now, policy)

    // 5. prossima scadenza
    return AlarmReduction(
        state = current,
        rejected = rejected,
        intents = intents,
        nextDeadlineAt = nextDeadline(current, now, policy),
        audit = audit,
    )
}
