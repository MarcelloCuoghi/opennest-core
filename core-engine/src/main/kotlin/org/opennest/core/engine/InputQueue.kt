package org.opennest.core.engine

import kotlinx.coroutines.channels.Channel
import org.opennest.core.api.MonotonicInstant

internal data class QueuedInput(val input: EngineInput, val receivedAt: MonotonicInstant)

/**
 * Coda FIFO illimitata (RFC-007 §7). Lettura del clock e accodamento avvengono sotto lo stesso lock, così
 * l'ordine della coda coincide con l'ordine di `receivedAt` (ENG-002). Non scarta mai input; i `Tick`
 * pendenti si accorpano (ENG-009): quello già in coda sarà elaborato con un `now` successivo.
 */
internal class InputQueue(private val clock: MonotonicClock) {
    private val lock = Any()
    private val items = ArrayDeque<QueuedInput>()
    private var tickPending = false
    private var closed = false

    // Il risveglio del consumatore avviene fuori dal lock: `submit` non esegue mai codice altrui sotto lock.
    private val signal = Channel<Unit>(Channel.CONFLATED)

    /** `false` se la coda è chiusa. */
    fun submit(input: EngineInput): Boolean {
        synchronized(lock) {
            if (closed) return false
            if (input == EngineInput.Tick) {
                if (tickPending) return true
                tickPending = true
            }
            items.addLast(QueuedInput(input, clock.now()))
        }
        signal.trySend(Unit)
        return true
    }

    /** Prossimo input, oppure `null` quando la coda è chiusa e svuotata. Un solo consumatore. */
    suspend fun next(): QueuedInput? {
        while (true) {
            synchronized(lock) {
                val item = items.removeFirstOrNull()
                if (item != null) {
                    if (item.input == EngineInput.Tick) tickPending = false
                    return item
                }
                if (closed) return null
            }
            signal.receive()
        }
    }

    fun close() {
        synchronized(lock) { closed = true }
        signal.trySend(Unit)
    }
}
