package org.opennest.core.safety

import org.opennest.core.api.Deadline
import org.opennest.core.api.MonotonicInstant

/**
 * Prossima valutazione per timer (RFC-003 §11): minimo dei candidati dell'elenco chiuso, solo se
 * strettamente successivi a [now] e dello stesso boot. Urgenza `CRITICAL_WINDOW` se almeno un
 * candidato pendente appartiene a un dispositivo in sessione, altrimenti `NORMAL`.
 */
internal fun nextEvaluation(state: SafetyState, now: MonotonicInstant, policy: SafetyPolicy): Deadline? =
    TODO("assegnato: scadenze")
