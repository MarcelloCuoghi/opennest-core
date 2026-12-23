package org.opennest.core.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.opennest.core.alarm.RiskFamily
import org.opennest.core.api.AlarmIntent
import org.opennest.core.api.AlertIntensity
import org.opennest.core.api.DeadlineUrgency
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeliveryOutcome
import org.opennest.core.api.DeliveryStatus
import org.opennest.core.api.IntentKind
import org.opennest.testfixtures.RecordingDelivery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Corsie, ricevute ed esiti successivi (RFC-007 §4.2, ENG-012, ENG-015). */
@OptIn(ExperimentalCoroutinesApi::class)
class EngineEffectsTest {
    private val audio = DeliveryChannel.LOCAL_AUDIO

    /** `execute` dell'`ALERT` audio resta in corso finché il risultato non è completato. */
    private fun TestProcess.holdAudioAlert(): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        delivery.onExecute = {
            if (it.channel == audio && it.kind == IntentKind.ALERT) gate.await()
            RecordingDelivery.ACCEPTED
        }
        return gate
    }

    private fun TestProcess.audioAlert(): AlarmIntent = executed.on(audio).of(IntentKind.ALERT).last()

    private fun TestProcess.entry(key: String) = saved.alarm.outbox.getValue(key)

    @Test
    fun `ENG-T13 a lane runs in outbox order while other lanes proceed`() = runTest {
        val p = TestHost(this).started()
        val gate = p.holdAudioAlert()
        p.openCritical()
        p.fireAt(14_000)
        p.acknowledge(14_500)
        val lane = p.outbox.map { it.intent }.on(audio)
        assertEquals(listOf(IntentKind.ALERT, IntentKind.ALERT, IntentKind.ALERT_STOP), lane.map { it.kind })
        assertEquals(listOf(AlertIntensity.NORMAL, AlertIntensity.HIGH), lane.take(2).map { it.intensity })
        // Lo stop non sorpassa l'allarme che deve fermare; la vibrazione è un'altra corsia e si ferma subito.
        assertEquals(lane.take(1), p.executed.on(audio))
        assertEquals(listOf(IntentKind.ALERT, IntentKind.ALERT_STOP), p.executed.on(DeliveryChannel.VIBRATION).map { it.kind })
        gate.complete(Unit)
        p.settle()
        assertEquals(lane, p.executed.on(audio))
    }

    @Test
    fun `ENG-T13 an entry that became obsolete in the lane is not executed`() = runTest {
        val p = TestHost(this).started()
        val gate = p.holdAudioAlert()
        p.openCritical()
        p.acknowledge(5_000)
        val stop = p.outbox.map { it.intent }.on(audio).single { it.kind == IntentKind.ALERT_STOP }
        // La presa visione scade: il riarmo rende obsoleto lo stop della revisione precedente.
        p.at(65_000, EngineInput.Tick)
        assertEquals(2, p.incident(RiskFamily.POSSIBLE_SEPARATION).actionRevision)
        assertTrue(p.entry(stop.idempotencyKey).obsolete)
        gate.complete(Unit)
        p.settle()
        assertEquals(listOf(1L to IntentKind.ALERT, 2L to IntentKind.ALERT), p.executed.on(audio).map { it.actionRevision to it.kind })
        assertEquals(DeliveryStatus.QUEUED, p.entry(stop.idempotencyKey).status)
    }

    @Test
    fun `ENG-T17 an exception from execute becomes an UNKNOWN receipt`() = runTest {
        val p = TestHost(this).started()
        p.delivery.onExecute = { if (it.channel == audio) error("dato da non registrare") else RecordingDelivery.ACCEPTED }
        p.openCritical()
        val receipt = p.entry(p.audioAlert().idempotencyKey).receipts.single()
        assertEquals(DeliveryStatus.UNKNOWN, receipt.status)
        assertEquals("exception:IllegalStateException", receipt.failureCode)
        assertEquals(R6_AT, receipt.observedAt.elapsedMs)
        // Gli altri canali non ne risentono e l'allarme continuo si riemette.
        assertTrue(p.outbox.filter { it.intent.channel != audio }.all { it.status == DeliveryStatus.ACCEPTED_BY_PLATFORM })
        p.delivery.onExecute = { RecordingDelivery.ACCEPTED }
        p.fireAt(9_000)
        assertEquals(2, p.executed.on(audio).size)
    }

    @Test
    fun `ENG-T17 a timeout inside execute is an UNKNOWN receipt and not a cancellation`() = runTest {
        val p = TestHost(this).started()
        p.delivery.onExecute = { if (it.channel == audio) withTimeout(100) { awaitCancellation() } else RecordingDelivery.ACCEPTED }
        p.openCritical()
        val key = p.audioAlert().idempotencyKey
        assertEquals(DeliveryStatus.QUEUED, p.entry(key).status)
        advanceTimeBy(101)
        p.settle()
        val receipt = p.entry(key).receipts.single()
        assertEquals(DeliveryStatus.UNKNOWN, receipt.status)
        assertTrue(receipt.failureCode.orEmpty().startsWith("exception:"))
        // La corsia non è morta: accetta ancora voci.
        p.delivery.onExecute = { RecordingDelivery.ACCEPTED }
        p.acknowledge(5_000)
        assertEquals(IntentKind.ALERT_STOP, p.executed.on(audio).last().kind)
    }

    @Test
    fun `ENG-T17 close during an effect leaves the entry QUEUED and the next start replays it`() = runTest {
        val host = TestHost(this)
        val first = host.started()
        var cancelled = 0
        first.delivery.onExecute = {
            try {
                awaitCancellation()
            } finally {
                cancelled += 1
            }
        }
        first.openSession()
        val pending = first.executed
        assertEquals(2, pending.size)
        first.engine.close()
        assertEquals(2, cancelled)
        assertEquals(EnginePhase.CLOSED, first.snapshot.phase)
        assertTrue(pending.all { first.entry(it.idempotencyKey).status == DeliveryStatus.QUEUED })
        assertTrue(pending.all { first.entry(it.idempotencyKey).receipts.isEmpty() })
        assertTrue(host.memory.audit.none { it.inputKind == "Receipt" })

        val second = host.started()
        assertEquals(pending.keys().toSet(), second.executed.of(IntentKind.SESSION_CONFIRMATION).keys().toSet())
        assertTrue(pending.all { second.entry(it.idempotencyKey).status == DeliveryStatus.ACCEPTED_BY_PLATFORM })
    }

    @Test
    fun `ENG-T21 a later FAILED update of a continuous alert schedules the re-emission`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        p.openCritical()
        val alert = p.audioAlert()
        assertTrue(alert.continuous)
        assertEquals(DeliveryStatus.ACCEPTED_BY_PLATFORM, p.entry(alert.idempotencyKey).status)

        host.clock.setMs(5_000)
        p.delivery.emitUpdate(alert.idempotencyKey, DeliveryOutcome(DeliveryStatus.FAILED, "playback-stopped"))
        p.settle()
        val entry = p.entry(alert.idempotencyKey)
        assertEquals(DeliveryStatus.FAILED, entry.status)
        assertEquals(listOf(R6_AT, 5_000L), entry.receipts.map { it.observedAt.elapsedMs })
        assertEquals(10_000, p.incident(RiskFamily.POSSIBLE_SEPARATION).retryAt.getValue(audio).elapsedMs)
        // Prima passa la scadenza di sicurezza (9 s), poi la riemissione.
        p.fireAt(9_000)
        assertEquals(1, p.executed.on(audio).size)
        assertEquals(host.deadline(10_000, DeadlineUrgency.CRITICAL_WINDOW), p.scheduler.scheduled)
        p.fireAt(10_000)
        val again = p.executed.on(audio)
        assertEquals(listOf(IntentKind.ALERT, IntentKind.ALERT), again.map { it.kind })
        assertTrue(again.last().continuous && again.last().idempotencyKey != alert.idempotencyKey)
    }

    @Test
    fun `ENG-T21 the stop starts as soon as execute has returned while the audio is still playing`() = runTest {
        val p = TestHost(this).started()
        val gate = p.holdAudioAlert()
        p.openCritical()
        p.acknowledge(5_000)
        assertEquals(listOf(IntentKind.ALERT), p.executed.on(audio).map { it.kind })
        // `execute` ritorna all'avvio della riproduzione: nessun esito successivo è necessario.
        gate.complete(Unit)
        p.settle()
        assertEquals(listOf(IntentKind.ALERT, IntentKind.ALERT_STOP), p.executed.on(audio).map { it.kind })
    }

    @Test
    fun `ENG-T22 an entry is not executed again until its receipt is saved`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        val gate = p.holdAudioAlert()
        p.openCritical()
        val key = p.audioAlert().idempotencyKey

        // Un altro input è fermo nel commit; intanto `execute` ritorna e la ricevuta si accoda dietro.
        val first = CompletableDeferred<Unit>()
        val receipt = CompletableDeferred<Unit>()
        host.memory.beforeCommit = { change -> if (change.audit.last().inputKind == "Receipt") receipt.await() else first.await() }
        p.at(5_000, EngineInput.Tick)
        gate.complete(Unit)
        p.settle()
        first.complete(Unit)
        p.settle()
        // Gli effetti sono ripartiti con la voce ancora QUEUED nello stato salvato.
        assertEquals("Tick", host.memory.audit.last().inputKind)
        assertEquals(DeliveryStatus.QUEUED, p.entry(key).status)
        assertEquals(1, p.executed.count { it.idempotencyKey == key })

        receipt.complete(Unit)
        p.settle()
        assertEquals(DeliveryStatus.ACCEPTED_BY_PLATFORM, p.entry(key).status)
        p.at(5_500, EngineInput.Tick)
        assertEquals(1, p.executed.count { it.idempotencyKey == key })
    }

    @Test
    fun `a slow effect does not delay the evaluation of later inputs`() = runTest {
        val p = TestHost(this).started()
        p.delivery.onExecute = { awaitCancellation() }
        p.openCritical()
        assertTrue(p.hasIncident(RiskFamily.POSSIBLE_SEPARATION))
        p.at(5_000, confirmCheck())
        assertNull(p.session)
    }

    @Test
    fun `a failing updates flow is reported and does not stop the engine`() = runTest {
        val recording = RecordingDelivery()
        val broken = object : AlertDelivery {
            override suspend fun execute(intent: AlarmIntent): DeliveryOutcome = recording.execute(intent)
            override val updates: Flow<DeliveryUpdate> = flow { error("flusso interrotto (iniettato)") }
        }
        val p = TestHost(this).newProcess(broken)
        p.start()
        assertEquals(listOf<EngineDiagnostic>(EngineDiagnostic.UpdatesFailed("IllegalStateException")), p.diagnostics)
        p.openCritical()
        assertEquals(EnginePhase.RUNNING, p.snapshot.phase)
        assertTrue(recording.executed.on(audio).isNotEmpty())
        assertTrue(p.outbox.all { it.status == DeliveryStatus.ACCEPTED_BY_PLATFORM })
    }
}
