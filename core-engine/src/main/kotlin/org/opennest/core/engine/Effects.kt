package org.opennest.core.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.opennest.core.alarm.AlarmState
import org.opennest.core.alarm.OutboxEntry
import org.opennest.core.api.AlarmIntent
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeliveryOutcome
import org.opennest.core.api.DeliveryStatus

/** Corsia: incidente oppure sessione, e canale (RFC-007 §4.2). */
private data class Lane(val owner: String, val channel: DeliveryChannel)

private val AlarmIntent.lane: Lane
    get() = Lane(incidentId?.let { "I:${it.value}" } ?: "S:${sessionId?.value}", channel)

/**
 * Esecuzione degli intenti a partire dall'outbox (RFC-007 §4.2, ENG-004, ENG-012): in serie per corsia e
 * nell'ordine dell'outbox, in parallelo tra corsie. Si saltano le voci obsolete e quelle in [inFlight].
 */
internal class EffectRunner(
    private val scope: CoroutineScope,
    private val delivery: AlertDelivery,
    private val onOutcome: (idempotencyKey: String, outcome: DeliveryOutcome) -> Unit,
) {
    private val lock = Any()
    private var alarm: AlarmState = AlarmState.EMPTY
    private var localOnly = false

    /** Chiavi da `execute` fino all'elaborazione della ricevuta; non si persiste. */
    private val inFlight = mutableSetOf<String>()
    private val busyLanes = mutableSetOf<Lane>()

    /**
     * Nuovo stato di riferimento, dopo il commit. Con [localOnly] (commit fallito, ENG-006) lo stato è
     * quello in memoria e non parte nessun invio remoto. [settledKey] è la chiave della ricevuta appena
     * elaborata, che esce da [inFlight].
     */
    fun update(alarm: AlarmState, localOnly: Boolean, settledKey: String?) {
        val idle = synchronized(lock) {
            this.alarm = alarm
            this.localOnly = localOnly
            if (settledKey != null) inFlight -= settledKey
            val lanes = alarm.outbox.values.filter(::isExecutable).mapTo(LinkedHashSet()) { it.intent.lane }
            lanes.filter { busyLanes.add(it) }
        }
        idle.forEach { lane -> scope.launch { runLane(lane) } }
    }

    private suspend fun runLane(lane: Lane) {
        while (true) {
            val intent = takeNext(lane) ?: return
            val outcome = deliver(intent)
            onOutcome(intent.idempotencyKey, outcome)
        }
    }

    /** Sceglie la prossima voce sullo stato più recente; se non ce n'è, libera la corsia nello stesso lock. */
    private fun takeNext(lane: Lane): AlarmIntent? = synchronized(lock) {
        val intent = alarm.outbox.values.firstOrNull { it.intent.lane == lane && isExecutable(it) }?.intent
        if (intent == null) busyLanes -= lane else inFlight += intent.idempotencyKey
        intent
    }

    private fun isExecutable(entry: OutboxEntry): Boolean =
        entry.status == DeliveryStatus.QUEUED && !entry.obsolete &&
            entry.intent.idempotencyKey !in inFlight &&
            !(localOnly && entry.intent.channel == DeliveryChannel.REMOTE_MESSAGE)

    private suspend fun deliver(intent: AlarmIntent): DeliveryOutcome {
        val outcome = try {
            delivery.execute(intent)
        } catch (e: Throwable) {
            rethrowIfCancelled(e)
            return DeliveryOutcome(DeliveryStatus.UNKNOWN, "exception:${typeName(e)}")
        }
        // `QUEUED` non è un esito: la voce resterebbe eseguibile e ripartirebbe senza fine.
        return if (outcome.status == DeliveryStatus.QUEUED) {
            DeliveryOutcome(DeliveryStatus.UNKNOWN, "invalid-outcome:QUEUED")
        } else {
            outcome
        }
    }
}

/**
 * Rilancia [e] solo se è cancellata la coroutine corrente. Una `CancellationException` nata dentro la porta
 * (per esempio un `withTimeout` scaduto) è un guasto della porta e va trattata come tale.
 */
internal suspend fun rethrowIfCancelled(e: Throwable) {
    if (e is CancellationException) currentCoroutineContext().ensureActive()
}

/** Solo il tipo: il messaggio potrebbe contenere dati personali. */
internal fun typeName(e: Throwable): String = e::class.java.simpleName.ifEmpty { e::class.java.name }
