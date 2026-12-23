package org.opennest.core.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.elapsedSince

/**
 * Limiti di tempo dello store (RFC-007 §4.4). I default sono valori di partenza, da confermare con misure su
 * telefoni reali: non sono costanti di sicurezza.
 */
data class StoreTimeouts(
    val commitMs: Long = 2_000,
    /** Per ogni tentativo di `load()`. */
    val loadMs: Long = 5_000,
    /** Dopo un commit scaduto: attesa prima del successivo, perché ogni input non aspetti di nuovo [commitMs]. */
    val commitRetryMs: Long = 10_000,
) {
    init {
        require(commitMs > 0 && loadMs > 0 && commitRetryMs > 0) { "i limiti di tempo dello store devono essere positivi" }
    }
}

internal enum class CommitResult {
    SAVED, FAILED,

    /** Scaduto, ancora in corso o in attesa del nuovo tentativo: nessuno sa se il commit scaduto è riuscito. */
    STALLED,
}

/**
 * Accesso allo store che ritorna sempre, anche se la porta non lo fa. Lo usa solo la coroutine dell'engine.
 *
 * Mai due commit insieme: uno scaduto si annulla, ma può concludersi in ritardo. Finché non è terminato non ne
 * parte un altro, così uno stato vecchio non ne sovrascrive uno più recente.
 */
internal class StoreAccess(
    private val scope: CoroutineScope,
    private val store: StateStore,
    private val clock: MonotonicClock,
    private val timeouts: StoreTimeouts,
    private val report: (EngineDiagnostic) -> Unit,
) {
    private var stalled: Job? = null
    private var stalledAt: MonotonicInstant? = null

    /** `null` se la lettura è fallita o scaduta. */
    suspend fun load(): LoadResult? {
        val attempt = start { store.load() }
        val outcome = withTimeoutOrNull(timeouts.loadMs) { attempt.await() }
        currentCoroutineContext().ensureActive()
        if (outcome == null) attempt.cancel()
        val failure = if (outcome == null) TIMEOUT else outcome.exceptionOrNull()?.let(::typeName)
        failure?.let { report(EngineDiagnostic.LoadFailed(it)) }
        return outcome?.getOrNull()
    }

    suspend fun commit(change: StateCommit): CommitResult {
        if (stalled?.isCompleted == false) return CommitResult.STALLED
        // Con un boot diverso l'intervallo non si può calcolare: si ritenta.
        val waited = stalledAt?.let { clock.now().elapsedSince(it) }
        if (waited != null && waited < timeouts.commitRetryMs) return CommitResult.STALLED
        stalled = null
        stalledAt = null

        val attempt = start { store.commit(change) }
        val outcome = withTimeoutOrNull(timeouts.commitMs) { attempt.await() }
        currentCoroutineContext().ensureActive()
        if (outcome == null) {
            attempt.cancel()
            stalled = attempt
            stalledAt = clock.now()
            report(EngineDiagnostic.CommitFailed(TIMEOUT))
            return CommitResult.STALLED
        }
        val failure = outcome.exceptionOrNull() ?: return CommitResult.SAVED
        report(EngineDiagnostic.CommitFailed(typeName(failure)))
        return CommitResult.FAILED
    }

    /** In una coroutine propria: il limite vale anche se la porta ignora la cancellazione. L'errore è un valore. */
    private fun <T> start(call: suspend () -> T): Deferred<Result<T>> = scope.async { runCatching { call() } }

    private companion object {
        const val TIMEOUT = "timeout"
    }
}
