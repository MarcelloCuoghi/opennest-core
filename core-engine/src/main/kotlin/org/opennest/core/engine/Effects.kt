package org.opennest.core.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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
 *
 * Un `execute` che non ritorna entro [timeoutMs] dà `UNKNOWN` e libera la corsia (ENG-018). Non si annulla
 * subito: un allarme lento a partire deve comunque suonare. Si annulla quando parte la voce successiva della
 * corsia, perché un vecchio `ALERT_STOP` non zittisca un allarme nuovo, né un vecchio `ALERT` riparta dopo lo stop.
 */
internal class EffectRunner(
    private val scope: CoroutineScope,
    private val delivery: AlertDelivery,
    private val timeoutMs: Long,
    private val onOutcome: (idempotencyKey: String, outcome: DeliveryOutcome) -> Unit,
) {
    private val lock = Any()
    private var alarm: AlarmState = AlarmState.EMPTY
    private var localOnly = false

    /** Stato in corso di commit: non autorizza nessuna voce, ma quelle che rende obsolete non partono più. */
    private var upcoming: AlarmState = AlarmState.EMPTY

    /** Chiavi da `execute` fino all'elaborazione della ricevuta; non si persiste. */
    private val inFlight = mutableSetOf<String>()
    private val busyLanes = mutableSetOf<Lane>()

    /** Prima del commit di [alarm]. */
    fun announce(alarm: AlarmState) = synchronized(lock) { upcoming = alarm }

    /**
     * Nuovo stato di riferimento, dopo il commit. Con [localOnly] (commit fallito, ENG-006) lo stato è
     * quello in memoria e non parte nessun invio remoto. [settledKey] è la chiave della ricevuta appena
     * elaborata, che esce da [inFlight].
     */
    fun update(alarm: AlarmState, localOnly: Boolean, settledKey: String?) {
        val idle = synchronized(lock) {
            this.alarm = alarm
            upcoming = alarm
            this.localOnly = localOnly
            if (settledKey != null) inFlight -= settledKey
            val lanes = alarm.outbox.values.filter(::isExecutable).mapTo(LinkedHashSet()) { it.intent.lane }
            lanes.filter { busyLanes.add(it) }
        }
        idle.forEach { lane -> scope.launch { runLane(lane) } }
    }

    /** `execute` scaduti e forse ancora in corso, al più uno per corsia. */
    private val overdue = mutableMapOf<Lane, Job>()

    private suspend fun runLane(lane: Lane) {
        while (true) {
            val intent = takeNext(lane) ?: return
            synchronized(lock) { overdue.remove(lane) }?.cancel()
            deliver(lane, intent)
        }
    }

    /** Sceglie la prossima voce sullo stato più recente; se non ce n'è, libera la corsia nello stesso lock. */
    private fun takeNext(lane: Lane): AlarmIntent? = synchronized(lock) {
        val intent = alarm.outbox.values.firstOrNull { it.intent.lane == lane && isExecutable(it) }?.intent
        if (intent == null) busyLanes -= lane else inFlight += intent.idempotencyKey
        intent
    }

    private fun isExecutable(entry: OutboxEntry): Boolean =
        entry.intent.idempotencyKey !in inFlight && isDue(entry)

    private fun isDue(entry: OutboxEntry): Boolean =
        entry.status == DeliveryStatus.QUEUED && !entry.obsolete &&
            upcoming.outbox[entry.intent.idempotencyKey]?.obsolete != true &&
            !(localOnly && entry.intent.channel == DeliveryChannel.REMOTE_MESSAGE)

    /** All'avvio effettivo: lo stato può essere cambiato dopo [takeNext]. Se la voce non è più dovuta la rilascia. */
    private fun confirm(intent: AlarmIntent): Boolean = synchronized(lock) {
        val key = intent.idempotencyKey
        val due = alarm.outbox[key]?.let(::isDue) == true
        if (!due) inFlight -= key
        due
    }

    private suspend fun deliver(lane: Lane, intent: AlarmIntent) {
        // In una coroutine propria: il limite vale anche se la porta ignora la cancellazione.
        // Esito nullo: voce non più dovuta, nessuna ricevuta.
        val attempt = scope.async { runCatching { if (confirm(intent)) delivery.execute(intent) else null } }
        val result = withTimeoutOrNull(timeoutMs) { attempt.await() }
        currentCoroutineContext().ensureActive()
        if (result != null) {
            val outcome = result.getOrElse { DeliveryOutcome(DeliveryStatus.UNKNOWN, "exception:${typeName(it)}") }
            if (outcome != null) onOutcome(intent.idempotencyKey, outcome)
            return
        }
        synchronized(lock) { overdue[lane] = attempt }
        onOutcome(intent.idempotencyKey, DeliveryOutcome(DeliveryStatus.UNKNOWN, "timeout"))
        // Un esito in ritardo vale come uno successivo (ENG-015); un errore non aggiunge nulla a `UNKNOWN`.
        scope.launch { attempt.await().getOrNull()?.let { onOutcome(intent.idempotencyKey, it) } }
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
