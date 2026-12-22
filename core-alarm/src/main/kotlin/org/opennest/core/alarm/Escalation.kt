package org.opennest.core.alarm

import org.opennest.core.api.Deadline
import org.opennest.core.api.MonotonicInstant

/**
 * Ripristino dopo un crash o un riavvio (RFC-004 §10): normalizzazione (audio e vibrazione fuori da
 * `activeChannels`, `retryAt` vuoto, con boot cambiato `levelReachedAt`/`armedAt` a `now` e presa visione
 * annullata), riarmo ed esecuzione immediata degli step con `afterMs = 0` per i critici, `ALERT_UPDATE` per
 * gli altri, `awaitingNonTransient = true` per ogni dispositivo.
 */
internal fun applyRecovery(
    state: AlarmState,
    input: AlarmInput.RuntimeRecovered,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
): AlarmStep = TODO("assegnato: escalation")

/**
 * Transizioni dovute a `now` per ogni incidente non risolto, in ordine di `IncidentId` (RFC-004 §13 passo 2):
 * scadenza della presa visione e riarmo, passaggio a `EMERGENCY`, riemissioni dovute (`retryAt`), step dovuti
 * (§8: condizioni 1–8, intensità non decrescente, step segnati eseguiti).
 */
internal fun applyTimeTransitions(
    state: AlarmState,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
): AlarmStep = TODO("assegnato: escalation")

/**
 * Prossima scadenza (RFC-004 §8, «Scadenze»): minimo dell'elenco chiuso di candidati, solo strettamente
 * successivi a [now] e dello stesso boot; `CRITICAL_WINDOW` se almeno un candidato pendente è di un incidente
 * ≥ `CRITICAL`.
 */
internal fun nextDeadline(state: AlarmState, now: MonotonicInstant, policy: AlarmPolicyConfig): Deadline? =
    TODO("assegnato: escalation")

/**
 * Policy valida (RFC-004 §14): almeno uno step `CRITICAL` con `afterMs = 0` e `families = null` su un canale
 * visivo e uno su un canale sonoro o aptico; `localAlertRetryMs > 0`. L'engine rifiuta di partire altrimenti.
 */
fun isAlarmPolicyValid(policy: AlarmPolicyConfig): Boolean = TODO("assegnato: escalation")
