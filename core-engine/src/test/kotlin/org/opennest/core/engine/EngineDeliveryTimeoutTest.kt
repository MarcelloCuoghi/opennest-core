package org.opennest.core.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import org.opennest.core.api.AlarmIntent
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeliveryOutcome
import org.opennest.core.api.DeliveryStatus
import org.opennest.core.api.IntentKind
import org.opennest.testfixtures.RecordingDelivery
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `AlertDelivery.execute` che non ritorna (RFC-007 §4.2, ENG-018). */
@OptIn(ExperimentalCoroutinesApi::class)
class EngineDeliveryTimeoutTest {
    private val audio = DeliveryChannel.LOCAL_AUDIO
    private val limitMs = 5_000L

    private fun TestScope.pass(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun TestProcess.onAudio() = executed.on(audio)
    private fun TestProcess.receipts(intent: AlarmIntent) = saved.alarm.outbox.getValue(intent.idempotencyKey).receipts

    @Test
    fun `ENG-T29 an alert that never returns is UNKNOWN and is emitted again`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        p.delivery.onExecute = { if (it.channel == audio && it.kind == IntentKind.ALERT) awaitCancellation() else RecordingDelivery.ACCEPTED }
        p.openCritical()
        val hung = p.onAudio().single()
        assertTrue(p.receipts(hung).isEmpty())

        host.clock.setMs(R6_AT + limitMs)
        pass(limitMs)
        val receipt = p.receipts(hung).single()
        assertEquals(DeliveryStatus.UNKNOWN to "timeout", receipt.status to receipt.failureCode)

        // Ora la piattaforma risponde: la riemissione parte sulla corsia liberata (ALM-020).
        p.delivery.onExecute = { RecordingDelivery.ACCEPTED }
        p.fireAt(R6_AT + limitMs + 5_000)
        val again = p.onAudio().last()
        assertTrue(again.intentSeq > hung.intentSeq && again.continuous)
        assertEquals(DeliveryStatus.ACCEPTED_BY_PLATFORM, p.receipts(again).single().status)
    }

    @Test
    fun `ENG-T29 the stop runs after the timeout and cancels the overdue alert`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        var cancelled = false
        p.delivery.onExecute = {
            if (it.channel == audio && it.kind == IntentKind.ALERT) {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
            RecordingDelivery.ACCEPTED
        }
        p.openCritical()
        p.at(R6_AT + 100, confirmCheck())
        assertEquals(listOf(IntentKind.ALERT), p.onAudio().map { it.kind }, "entro il limite la corsia è occupata")

        pass(limitMs)
        assertEquals(listOf(IntentKind.ALERT, IntentKind.ALERT_STOP), p.onAudio().map { it.kind })
        assertTrue(cancelled)
        val statuses = p.onAudio().map { intent -> p.receipts(intent).map { it.status } }
        assertEquals(listOf(listOf(DeliveryStatus.UNKNOWN), listOf(DeliveryStatus.ACCEPTED_BY_PLATFORM)), statuses)
    }

    @Test
    fun `ENG-T30 a slow alert is not cancelled and its late outcome is recorded`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        val gate = CompletableDeferred<DeliveryOutcome>()
        p.delivery.onExecute = { if (it.channel == audio) gate.await() else RecordingDelivery.ACCEPTED }
        p.openCritical()
        pass(limitMs)
        gate.complete(RecordingDelivery.ACCEPTED)
        p.settle()
        assertEquals(
            listOf(DeliveryStatus.UNKNOWN, DeliveryStatus.ACCEPTED_BY_PLATFORM),
            p.receipts(p.onAudio().single()).map { it.status },
        )
    }

    @Test
    fun `ENG-T30 a delivery that ignores cancellation does not block the lane`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        val gate = CompletableDeferred<Unit>()
        p.delivery.onExecute = {
            if (it.channel == audio && it.kind == IntentKind.ALERT) withContext(NonCancellable) { gate.await() }
            RecordingDelivery.ACCEPTED
        }
        p.openCritical()
        pass(limitMs)
        p.at(R6_AT + 100, confirmCheck())
        // L'intento vecchio può concludersi dopo lo stop: la porta lo riconosce da `intentSeq`.
        val (alert, stop) = p.onAudio()
        assertEquals(IntentKind.ALERT_STOP, stop.kind)
        assertTrue(alert.intentSeq < stop.intentSeq)
        gate.complete(Unit)
        p.settle()
        assertEquals(EnginePhase.RUNNING, p.snapshot.phase)
        assertTrue(p.snapshot.openIncidents.isEmpty())
        assertEquals(p.executed.keys().distinct(), p.executed.keys(), "nessuna chiave rieseguita")
    }

    @Test
    fun `a delivery within the limit has only its own receipt`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        val gate = CompletableDeferred<DeliveryOutcome>()
        p.delivery.onExecute = { if (it.channel == audio) gate.await() else RecordingDelivery.ACCEPTED }
        p.openCritical()
        pass(limitMs - 1)
        gate.complete(RecordingDelivery.ACCEPTED)
        pass(limitMs)
        assertEquals(listOf(DeliveryStatus.ACCEPTED_BY_PLATFORM), p.receipts(p.onAudio().single()).map { it.status })
    }
}
