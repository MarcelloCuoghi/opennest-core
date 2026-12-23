package org.opennest.core.engine

import kotlinx.coroutines.flow.Flow
import org.opennest.core.alarm.AlarmState
import org.opennest.core.api.AlarmIntent
import org.opennest.core.api.DeadlineUrgency
import org.opennest.core.api.DeliveryOutcome
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.safety.SafetyState

// Porte verso la piattaforma (RFC-007 §3): il Core non dipende da Android (ENG-007).

/** Tempo monotono, con l'identità del boot (RFC-003 §2). Thread-safe. */
interface MonotonicClock {
    fun now(): MonotonicInstant
}

/** Ora civile: solo visualizzazione e audit, mai per i timeout. */
interface WallClock {
    fun nowMs(): Long
}

interface DeadlineScheduler {
    /** Sostituisce la scadenza precedente; all'istante [at] o dopo invoca [onDeadline] una volta. */
    fun scheduleAt(at: MonotonicInstant, urgency: DeadlineUrgency, onDeadline: () -> Unit)

    fun cancel()
}

interface StateStore {
    suspend fun load(): LoadResult

    /**
     * Tutto o niente; in caso di errore lancia un'eccezione. Oltre [StoreTimeouts.commitMs] l'engine la annulla e
     * prosegue come dopo un commit fallito. Non deve bloccare il thread di chi chiama e deve rispettare la
     * cancellazione: finché non termina davvero non si salva più nulla, e `close()` la attende.
     */
    suspend fun commit(change: StateCommit)
}

interface AlertDelivery {
    /**
     * Ritorna quando la piattaforma ha accettato o rifiutato la richiesta; per un `ALERT` continuo,
     * all'avvio. Non sospende per la durata dell'allarme, altrimenti l'`ALERT_STOP` della stessa corsia
     * non partirebbe mai.
     *
     * Oltre il limite di tempo l'engine registra `UNKNOWN` e libera la corsia, ma la chiamata prosegue: si annulla
     * quando parte la voce successiva della corsia. Un intento con `intentSeq` minore dell'ultimo ricevuto per lo
     * stesso incidente e canale si ignora: può essere una chiamata vecchia che si conclude in ritardo.
     */
    suspend fun execute(intent: AlarmIntent): DeliveryOutcome

    /** Esiti successivi, per esempio `FAILED` quando un allarme continuo termina da solo (ENG-015). */
    val updates: Flow<DeliveryUpdate>
}

data class DeliveryUpdate(val idempotencyKey: String, val outcome: DeliveryOutcome)

sealed interface LoadResult {
    /** Primo avvio: non è mai esistito uno stato salvato. Mai dopo una quarantena o una cancellazione per errore. */
    data object Empty : LoadResult

    data class Loaded(val state: PersistedState) : LoadResult

    /**
     * Lo store conserva i dati illeggibili in [diagnosticRef] e non li sovrascrive (ENG-014). Ogni `load()` successiva,
     * anche in un altro processo, restituisce ancora `Unreadable` finché un commit non riesce (ENG-016).
     */
    data class Unreadable(val schemaVersion: Int?, val diagnosticRef: String) : LoadResult
}

/** Unica fonte dello stato di sicurezza e di allarme. */
data class PersistedState(
    val schemaVersion: Int,
    val safety: SafetyState,
    val alarm: AlarmState,
    val lastCommitAt: MonotonicInstant?,
    /** Perdita di stato non ancora chiusa da `ConfigurationCompleted` (§5): sopravvive alla morte del processo. */
    val stateLost: Boolean,
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION: Int = 1
    }
}

/**
 * Snapshot completo. [audit] contiene la voce dell'input e, dopo un commit fallito, anche quelle non ancora
 * salvate (§4.4), in ordine.
 */
data class StateCommit(val state: PersistedState, val audit: List<AuditEnvelope>)

/** Identità del processo e versione dell'app, riportate in ogni [AuditEnvelope]. */
data class AuditIdentity(val processId: String, val appVersion: String)

/**
 * Fault diagnostici dell'engine che non hanno posto nello stato salvato (§4.1 punto 4, §7).
 * Niente dati personali: solo tipi di input e di eccezione. Non deve bloccare; può essere chiamata da più thread.
 */
fun interface EngineDiagnostics {
    fun report(event: EngineDiagnostic)

    companion object {
        val NONE: EngineDiagnostics = EngineDiagnostics { }
    }
}

sealed interface EngineDiagnostic {
    /** Input arrivato dopo `close()`: ignorato. */
    data class InputIgnored(val inputKind: String) : EngineDiagnostic

    data class ClockViolation(val inputKind: String) : EngineDiagnostic

    /** L'engine è terminato per un'eccezione non prevista: nessun input sarà più elaborato. */
    data class EngineTerminated(val exceptionType: String) : EngineDiagnostic

    /** Scadenza affidata a un timer del processo: può arrivare in ritardo con il telefono in sospensione. */
    data class SchedulerFailed(val exceptionType: String) : EngineDiagnostic

    data class WallClockFailed(val exceptionType: String) : EngineDiagnostic

    /** [exceptionType] vale `"timeout"` se il tentativo è scaduto. */
    data class LoadFailed(val exceptionType: String) : EngineDiagnostic

    /** Perdita di stato all'avvio: lo snapshot può richiuderla prima che l'interfaccia la osservi. */
    data class StateUnreadable(val schemaVersion: Int?, val diagnosticRef: String) : EngineDiagnostic

    /** [exceptionType] vale `"timeout"` se il commit è scaduto: potrebbe concludersi in seguito. */
    data class CommitFailed(val exceptionType: String) : EngineDiagnostic

    /** `AlertDelivery.updates` è terminato: dopo un errore ci si iscrive di nuovo, dopo `"completed"` no. */
    data class UpdatesFailed(val exceptionType: String) : EngineDiagnostic
}
