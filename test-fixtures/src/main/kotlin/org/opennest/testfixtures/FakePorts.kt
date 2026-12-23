package org.opennest.testfixtures

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.opennest.core.api.AlarmIntent
import org.opennest.core.api.BootSessionId
import org.opennest.core.api.DeadlineUrgency
import org.opennest.core.api.Deadline
import org.opennest.core.api.DeliveryOutcome
import org.opennest.core.api.DeliveryStatus
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.elapsedSince
import org.opennest.core.engine.AlertDelivery
import org.opennest.core.engine.AuditEnvelope
import org.opennest.core.engine.DeadlineScheduler
import org.opennest.core.engine.DeliveryUpdate
import org.opennest.core.engine.LoadResult
import org.opennest.core.engine.MonotonicClock
import org.opennest.core.engine.PersistedState
import org.opennest.core.engine.StateCommit
import org.opennest.core.engine.StateStore
import org.opennest.core.engine.WallClock

// Porte finte di RFC-007 §3. Tutte thread-safe.

/** Clock virtuale: avanza solo su richiesta. [reboot] cambia l'identità del boot e azzera il tempo. */
class VirtualClock(boot: String = "boot-1", startMs: Long = 0) : MonotonicClock {
    private var instant = MonotonicInstant(BootSessionId(boot), startMs)

    @Synchronized
    override fun now(): MonotonicInstant = instant

    /** Può anche tornare indietro, per provocare un `CLOCK_VIOLATION`. */
    @Synchronized
    fun setMs(elapsedMs: Long) {
        instant = instant.copy(elapsedMs = elapsedMs)
    }

    @Synchronized
    fun advance(ms: Long) = setMs(instant.elapsedMs + ms)

    @Synchronized
    fun reboot(boot: String) {
        instant = MonotonicInstant(BootSessionId(boot), 0)
    }
}

class FixedWallClock(@Volatile var valueMs: Long = 1_000_000) : WallClock {
    override fun nowMs(): Long = valueMs
}

/** Scheduler virtuale: la scadenza scatta solo con [fireIfDue]. Non chiamarlo simula un `Tick` mancato. */
class VirtualScheduler(private val clock: MonotonicClock) : DeadlineScheduler {
    private var callback: (() -> Unit)? = null
    private var pending: Deadline? = null

    val scheduled: Deadline? @Synchronized get() = pending

    @Synchronized
    override fun scheduleAt(at: MonotonicInstant, urgency: DeadlineUrgency, onDeadline: () -> Unit) {
        pending = Deadline(at, urgency)
        callback = onDeadline
    }

    @Synchronized
    override fun cancel() {
        pending = null
        callback = null
    }

    /** Invoca la scadenza, una volta, se è passata. */
    fun fireIfDue(): Boolean {
        val run = synchronized(this) {
            val at = pending?.at ?: return false
            if ((clock.now().elapsedSince(at) ?: 0L) < 0L) return false
            callback.also { cancel() }
        } ?: return false
        run()
        return true
    }
}

/** Store in memoria. Sopravvive ai «processi»: si passa a un nuovo engine per simulare un riavvio. */
class InMemoryStateStore(initial: LoadResult = LoadResult.Empty) : StateStore {
    private var result = initial
    private val history = mutableListOf<StateCommit>()

    /** Chiamata prima di ogni commit: se lancia, il commit fallisce e nulla è salvato. Può sospendere. */
    @Volatile
    var beforeCommit: suspend (StateCommit) -> Unit = {}

    /** Commit riusciti, in ordine. */
    val commits: List<StateCommit> @Synchronized get() = history.toList()

    val saved: PersistedState? @Synchronized get() = (result as? LoadResult.Loaded)?.state

    val audit: List<AuditEnvelope> get() = commits.flatMap { it.audit }

    @Synchronized
    private fun current(): LoadResult = result

    override suspend fun load(): LoadResult = current()

    override suspend fun commit(change: StateCommit) {
        beforeCommit(change)
        synchronized(this) {
            history += change
            result = LoadResult.Loaded(change.state)
        }
    }

    fun failCommits() {
        beforeCommit = { throw IllegalStateException("commit fallito (iniettato)") }
    }

    fun restoreCommits() {
        beforeCommit = {}
    }
}

/** Consegna finta: registra gli intenti nell'ordine di avvio e restituisce esiti programmabili. */
class RecordingDelivery : AlertDelivery {
    private val log = mutableListOf<AlarmIntent>()
    private val updateFlow = MutableSharedFlow<DeliveryUpdate>(extraBufferCapacity = 64)

    /** Esito di ogni esecuzione. Può sospendere o lanciare. */
    @Volatile
    var onExecute: suspend (AlarmIntent) -> DeliveryOutcome = { ACCEPTED }

    val executed: List<AlarmIntent> get() = synchronized(log) { log.toList() }

    override val updates: Flow<DeliveryUpdate> get() = updateFlow

    override suspend fun execute(intent: AlarmIntent): DeliveryOutcome {
        synchronized(log) { log += intent }
        return onExecute(intent)
    }

    fun emitUpdate(idempotencyKey: String, outcome: DeliveryOutcome) {
        check(updateFlow.tryEmit(DeliveryUpdate(idempotencyKey, outcome))) { "buffer degli esiti pieno" }
    }

    companion object {
        val ACCEPTED: DeliveryOutcome = DeliveryOutcome(DeliveryStatus.ACCEPTED_BY_PLATFORM, null)
    }
}
