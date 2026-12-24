package org.opennest.core.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.opennest.core.api.BootSessionId
import org.opennest.core.api.DeviceId
import org.opennest.core.api.LinkState
import org.opennest.core.api.MonotonicInstant
import org.opennest.testfixtures.FixedWallClock
import org.opennest.testfixtures.InMemoryStateStore
import org.opennest.testfixtures.RecordingDelivery
import org.opennest.testfixtures.Synthetic
import org.opennest.testfixtures.VirtualClock
import org.opennest.testfixtures.VirtualScheduler
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Coda serializzata (RFC-007 §7, ENG-001, ENG-002, ENG-009). */
@OptIn(ExperimentalCoroutinesApi::class)
class InputQueueTest {
    private val clock = VirtualClock()
    private val queue = InputQueue(clock)

    private fun input(n: Long): EngineInput = Synthetic.link(DEV, LinkState.CONNECTED, n)

    /** Avanza a ogni lettura; `yield` allarga la finestra tra lettura del clock e accodamento. */
    private class CountingClock : MonotonicClock {
        private val counter = AtomicLong()

        override fun now(): MonotonicInstant {
            val value = counter.incrementAndGet()
            Thread.yield()
            return MonotonicInstant(BootSessionId("boot-1"), value)
        }
    }

    private fun fromThreads(threads: Int, body: (Int) -> Unit) {
        val go = CountDownLatch(1)
        val workers = List(threads) { t ->
            thread {
                go.await()
                body(t)
            }
        }
        go.countDown()
        workers.forEach { it.join() }
    }

    @Test
    fun `inputs leave in acceptance order with their acceptance instant`() = runTest {
        for (n in 1L..5L) {
            clock.setMs(n * 10)
            assertTrue(queue.submit(input(n)))
        }
        clock.setMs(1_000)
        val taken = List(5) { queue.next()!! }
        assertEquals((1L..5L).map(::input), taken.map { it.input })
        assertEquals((1L..5L).map { it * 10 }, taken.map { it.receivedAt.elapsedMs })
    }

    @Test
    fun `pending ticks coalesce without dropping or reordering other inputs`() = runTest {
        listOf(EngineInput.Tick, input(1), EngineInput.Tick, input(1), EngineInput.Tick).forEach(queue::submit)
        queue.close()
        val taken = generateSequence { runBlocking { queue.next() } }.map { it.input }.toList()
        // Due input di sicurezza uguali restano due: si accorpano solo i Tick.
        assertEquals(listOf(EngineInput.Tick, input(1), input(1)), taken)
    }

    @Test
    fun `a tick is accepted again once the previous one has been taken`() = runTest {
        queue.submit(EngineInput.Tick)
        assertEquals(EngineInput.Tick, queue.next()?.input)
        queue.submit(EngineInput.Tick)
        assertEquals(EngineInput.Tick, queue.next()?.input)
    }

    @Test
    fun `next waits for an input and close drains before ending`() = runTest {
        val waiting = async { queue.next() }
        runCurrent()
        assertFalse(waiting.isCompleted)
        queue.submit(input(1))
        assertEquals(input(1), waiting.await()?.input)

        queue.submit(input(2))
        queue.close()
        assertFalse(queue.submit(input(3)))
        assertEquals(input(2), queue.next()?.input)
        assertNull(queue.next())
    }

    @Test
    fun `ENG-T05 queue order equals receivedAt order with many real threads`() {
        val shared = InputQueue(CountingClock())
        val threads = 8
        val each = 2_000
        fromThreads(threads) { t -> repeat(each) { i -> shared.submit(Synthetic.link(DeviceId("t$t"), LinkState.CONNECTED, i.toLong())) } }
        shared.close()
        val taken = runBlocking { generateSequence { runBlocking { shared.next() } }.toList() }
        assertEquals(threads * each, taken.size)
        taken.zipWithNext().forEach { (a, b) -> assertTrue(a.receivedAt.elapsedMs < b.receivedAt.elapsedMs, "ordine invertito: $a, $b") }
        // L'ordine di invio di ciascun thread si conserva.
        repeat(threads) { t ->
            val mine = taken.map { it.input }.filterIsInstance<EngineInput.FromPlatform>()
                .map { it.event as org.opennest.core.api.PlatformEvent.LinkChanged }.filter { it.deviceId.value == "t$t" }
            assertEquals((0L until each).toList(), mine.map { it.connectionId })
        }
    }

    @Test
    fun `ENG-T05 engine processes concurrent inputs one at a time in receivedAt order`() = runBlocking<Unit> {
        val threads = 8
        val each = 25
        val clock = CountingClock()
        val store = InMemoryStateStore()
        val hostJob = Job()
        val engine = OpenNestEngine(
            CoroutineScope(Dispatchers.Default + hostJob), clock, FixedWallClock(), VirtualScheduler(clock), store,
            RecordingDelivery(), Synthetic.safetyPolicy, Synthetic.alarmPolicy, AuditIdentity("p1", "test"),
        )
        engine.start(null)
        fromThreads(threads) { t -> repeat(each) { i -> engine.submit(Synthetic.configure(DeviceId("t$t-$i"))) } }
        withTimeout(30_000) { engine.snapshot.first { it.assessments.size == threads * each } }
        engine.close()
        hostJob.cancel()

        // `notConnectedSince` di un dispositivo nuovo è il `receivedAt` del suo Configure (RFC-003 §12).
        val devices = store.saved!!.safety.devices
        val processed = store.audit.filter { it.inputKind == "Configure" }.map { envelope ->
            val id = envelope.safety.firstNotNullOf { it.deviceId }
            envelope.at to devices.getValue(id).link.notConnectedSince!!
        }
        assertEquals(threads * each, processed.size)
        processed.forEach { (now, receivedAt) -> assertTrue(receivedAt.elapsedMs <= now.elapsedMs, "receivedAt dopo now") }
        processed.zipWithNext().forEach { (a, b) ->
            assertTrue(a.second.elapsedMs < b.second.elapsedMs, "elaborati fuori ordine")
            assertTrue(a.first.elapsedMs < b.first.elapsedMs)
        }
    }

    @Test
    fun `ticks pending behind a slow commit become one cycle`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        val gate = host.memory.holdCommits()
        p.at(0, Synthetic.configure(DEV))
        val before = host.memory.commits.size
        repeat(5) { p.at(it.toLong(), EngineInput.Tick) }
        gate.complete(Unit)
        p.settle()
        assertEquals(listOf("Configure", "Tick"), host.memory.commits.drop(before).kinds())
    }
}
