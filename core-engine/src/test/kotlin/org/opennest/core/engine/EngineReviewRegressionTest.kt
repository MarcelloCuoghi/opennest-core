package org.opennest.core.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.opennest.core.api.AdapterEvent
import org.opennest.core.api.AlarmIntent
import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.CapabilityAccess
import org.opennest.core.api.CapabilityDescriptor
import org.opennest.core.api.DeadlineUrgency
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeliveryOutcome
import org.opennest.core.api.DeliveryStatus
import org.opennest.core.api.DeviceId
import org.opennest.core.api.DeviceObservation
import org.opennest.core.api.LinkCause
import org.opennest.core.api.LinkState
import org.opennest.core.api.LoadState
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.ObservationQuality
import org.opennest.core.api.ObservationSemantics
import org.opennest.core.api.OrderingGuarantee
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.SignalValue
import org.opennest.core.api.StateOnConnect
import org.opennest.core.api.UpdateMode
import org.opennest.testfixtures.FixedWallClock
import org.opennest.testfixtures.InMemoryStateStore
import org.opennest.testfixtures.RecordingDelivery
import org.opennest.testfixtures.Synthetic
import org.opennest.testfixtures.VirtualClock
import org.opennest.testfixtures.VirtualScheduler
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Difetti trovati dalla review indipendente di `core-engine`: un test per ciascuno. */
@OptIn(ExperimentalCoroutinesApi::class)
class EngineReviewRegressionTest {
    private val pad = DeviceId("pad")

    private inner class Host(private val test: TestScope, val clock: VirtualClock = VirtualClock()) {
        val scheduler = VirtualScheduler(clock)
        val delivery = RecordingDelivery()
        val events = mutableListOf<EngineDiagnostic>()

        fun engine(
            store: StateStore,
            scheduler: DeadlineScheduler = this.scheduler,
            delivery: AlertDelivery = this.delivery,
            wallClock: WallClock = FixedWallClock(),
            diagnostics: EngineDiagnostics = EngineDiagnostics { events += it },
            scope: CoroutineScope = test.backgroundScope,
        ) = OpenNestEngine(
            scope, clock, wallClock, scheduler, store, delivery, Synthetic.safetyPolicy, Synthetic.alarmPolicy,
            AuditIdentity("p1", "test"), diagnostics,
        )

        fun send(engine: OpenNestEngine, input: EngineInput) {
            engine.submit(input)
            test.runCurrent()
        }

        /** Sessione aperta, collegamento perso, `Tick` oltre la grazia: `POSSIBLE_SEPARATION` critico. */
        fun separate(engine: OpenNestEngine) {
            send(engine, Synthetic.configure(pad))
            send(engine, Synthetic.link(pad, LinkState.CONNECTED, 1))
            send(engine, Synthetic.load(pad, LoadState.LOAD_DETECTED, 1))
            send(engine, Synthetic.link(pad, LinkState.DISCONNECTED, 1, LinkCause.TIMEOUT))
            clock.advance(10_000)
            send(engine, EngineInput.Tick)
        }
    }

    private fun RecordingDelivery.audible() = executed.filter { it.channel == DeliveryChannel.LOCAL_AUDIO }

    @Test
    fun `failing scheduler does not prevent the critical alert and escalation falls back to a timer`() = runTest {
        val host = Host(this)
        val broken = object : DeadlineScheduler {
            override fun scheduleAt(at: MonotonicInstant, urgency: DeadlineUrgency, onDeadline: () -> Unit) =
                throw SecurityException("iniettata")

            override fun cancel() = throw SecurityException("iniettata")
        }
        val engine = host.engine(InMemoryStateStore(), scheduler = broken)
        engine.start(null)
        host.separate(engine)

        assertEquals(EnginePhase.RUNNING, engine.snapshot.value.phase)
        assertEquals(AlarmLevel.CRITICAL, engine.snapshot.value.openIncidents.single().level)
        assertEquals(1, host.delivery.audible().size)
        assertTrue(EngineDiagnostic.SchedulerFailed("SecurityException") in host.events)

        host.clock.advance(10_000)
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals(2, host.delivery.audible().size, "lo step critical-1 parte dal timer di ripiego")
    }

    @Test
    fun `failing diagnostics and wall clock do not stop the alarm`() = runTest {
        val host = Host(this)
        val store = InMemoryStateStore()
        val engine = host.engine(
            store,
            wallClock = object : WallClock {
                override fun nowMs(): Long = error("iniettata")
            },
            diagnostics = { error("iniettata") },
        )
        engine.start(null)
        store.failCommits()
        host.separate(engine)
        assertEquals(1, host.delivery.audible().size)
        assertTrue(engine.snapshot.value.persistenceDegraded)
    }

    private class FlakyLoad(private val inner: InMemoryStateStore, private var failures: Int) : StateStore {
        override suspend fun load(): LoadResult {
            if (failures-- > 0) throw IOException("iniettata")
            return inner.load()
        }

        override suspend fun commit(change: StateCommit) = inner.commit(change)
    }

    @Test
    fun `transient load failure is retried and recovers the open incident`() = runTest {
        val host = Host(this)
        val store = InMemoryStateStore()
        host.engine(store).also { it.start(null); host.separate(it); it.close() }

        val second = host.engine(FlakyLoad(store, failures = 1))
        second.start(null)
        assertEquals(1, second.snapshot.value.openIncidents.size)
        assertFalse(second.snapshot.value.stateLost)
    }

    @Test
    fun `persistent load failure never overwrites the saved state`() = runTest {
        val host = Host(this)
        val store = InMemoryStateStore()
        host.engine(store).also { it.start(null); host.separate(it); it.close() }
        val before = assertNotNull(store.saved)
        val alertsBefore = host.delivery.audible().size

        val blind = host.engine(FlakyLoad(store, failures = Int.MAX_VALUE))
        blind.start(null)
        assertTrue(blind.snapshot.value.stateLost)
        assertTrue(blind.snapshot.value.persistenceDegraded)
        host.send(blind, Synthetic.configure(pad))
        assertEquals(1, blind.snapshot.value.sessions.size, "sessione presunta")
        host.clock.advance(20_000)
        host.send(blind, EngineInput.Tick)
        assertTrue(host.delivery.audible().size > alertsBefore, "gli allarmi locali partono dalla memoria")
        blind.close()

        assertEquals(before, store.saved)
        val third = host.engine(store)
        third.start(null)
        assertEquals(1, third.snapshot.value.openIncidents.size)
    }

    @Test
    fun `hardware alarm still escalates to EMERGENCY after two restarts with an unchanged assessment`() = runTest {
        val host = Host(this)
        val store = InMemoryStateStore()
        val profile = Synthetic.padProfile.copy(
            capabilities = Synthetic.padProfile.capabilities + (
                PhysicalSignal.DEVICE_LOCAL_ALARM to CapabilityDescriptor(
                    CapabilityAccess.READABLE,
                    ObservationSemantics(
                        UpdateMode.ON_CHANGE, null, StateOnConnect.READ_AVAILABLE, OrderingGuarantee.CONNECTION_ORDER, true,
                    ),
                )
                ),
        )
        val first = host.engine(store)
        first.start(null)
        host.send(first, Synthetic.configure(pad, profile))
        host.send(first, Synthetic.link(pad, LinkState.CONNECTED, 1))
        host.send(
            first,
            EngineInput.FromAdapter(
                AdapterEvent.Observation(
                    DeviceObservation(pad, SignalValue.LocalAlarm(true), ObservationQuality.DIRECT, null, null, "a1", null),
                ),
            ),
        )
        assertEquals(1, first.snapshot.value.openIncidents.size)
        first.close()

        host.clock.advance(1_000)
        host.engine(store).also { it.start(null); it.close() }
        host.clock.advance(1_000)
        val third = host.engine(store)
        third.start(null)
        assertNotNull(host.scheduler.scheduled, "l'escalation resta pianificata")
        repeat(20) {
            host.clock.advance(5_000)
            host.scheduler.fireIfDue()
            runCurrent()
        }
        assertEquals(AlarmLevel.EMERGENCY, third.snapshot.value.openIncidents.single().level)
    }

    @Test
    fun `engine killed by an unexpected failure is CLOSED at once and reported even under supervisorScope`() = runTest {
        val host = Host(this)
        val blocked = CompletableDeferred<Unit>()
        host.delivery.onExecute = {
            withContext(NonCancellable) { blocked.await() }
            RecordingDelivery.ACCEPTED
        }
        var failClock = false
        val clock = object : MonotonicClock {
            override fun now(): MonotonicInstant = host.clock.now()
        }
        val wallClock = object : WallClock {
            // Un `Error` non è un guasto della porta: attraversa l'engine come un difetto del Core.
            override fun nowMs(): Long = if (failClock) throw AssertionError("iniettata") else 0
        }
        supervisorScope {
            val engine = OpenNestEngine(
                this, clock, wallClock, host.scheduler, InMemoryStateStore(), host.delivery, Synthetic.safetyPolicy,
                Synthetic.alarmPolicy, AuditIdentity("p1", "test"), { host.events += it },
            )
            engine.start(null)
            host.separate(engine)
            failClock = true
            host.send(engine, EngineInput.Tick)

            assertEquals(EnginePhase.CLOSED, engine.snapshot.value.phase)
            assertTrue(EngineDiagnostic.EngineTerminated("AssertionError") in host.events)
            engine.submit(EngineInput.Tick)
            assertTrue(EngineDiagnostic.InputIgnored("Tick") in host.events)
            blocked.complete(Unit)
        }
    }

    @Test
    fun `updates flow is collected again after a failure`() = runTest {
        val host = Host(this)
        var subscriptions = 0
        val delivery = object : AlertDelivery {
            override suspend fun execute(intent: AlarmIntent) = host.delivery.execute(intent)
            override val updates: Flow<DeliveryUpdate> = flow {
                if (subscriptions++ == 0) throw IOException("iniettata")
                host.delivery.updates.collect { emit(it) }
            }
        }
        val engine = host.engine(InMemoryStateStore(), delivery = delivery)
        engine.start(null)
        advanceTimeBy(1_001)
        host.separate(engine)
        val key = host.delivery.audible().single().idempotencyKey
        host.delivery.emitUpdate(key, DeliveryOutcome(DeliveryStatus.FAILED, "interrotto"))
        runCurrent()
        host.clock.advance(5_000)
        host.send(engine, EngineInput.Tick)
        assertEquals(2, host.delivery.audible().size, "l'allarme interrotto si riemette")
    }

    @Test
    fun `QUEUED update is not an outcome and never re-executes the entry`() = runTest {
        val host = Host(this)
        val engine = host.engine(InMemoryStateStore())
        engine.start(null)
        host.separate(engine)
        val alert = host.delivery.audible().single()
        host.delivery.emitUpdate(alert.idempotencyKey, DeliveryOutcome(DeliveryStatus.QUEUED, null))
        runCurrent()
        assertEquals(1, host.delivery.executed.count { it.idempotencyKey == alert.idempotencyKey })
    }

    @Test
    fun `unsaved audit is bounded and the gap is declared`() = runTest {
        val host = Host(this)
        val store = InMemoryStateStore()
        val engine = host.engine(store)
        engine.start(null)
        store.failCommits()
        repeat(1_500) { host.send(engine, EngineInput.Tick) }
        store.restoreCommits()
        host.send(engine, EngineInput.Tick)
        val audit = store.commits.last().audit
        assertEquals("Audit.Truncated:501", audit.first().inputKind)
        assertEquals(1_001, audit.size)
        assertFalse(engine.snapshot.value.persistenceDegraded)
    }

    @Test
    fun `cancelled close still terminates the engine`() = runTest {
        val host = Host(this)
        val store = InMemoryStateStore()
        val engine = host.engine(store)
        engine.start(null)
        store.beforeCommit = { CompletableDeferred<Unit>().await() }
        host.send(engine, EngineInput.Tick)
        withTimeoutOrNull(1_000) { engine.close() }
        runCurrent()
        assertEquals(EnginePhase.CLOSED, engine.snapshot.value.phase)
    }

    @Test
    fun `start after close fails with an explicit error and not with a cancellation`() = runTest {
        val engine = Host(this).engine(InMemoryStateStore())
        engine.close()
        assertFailsWith<IllegalStateException> { engine.start(null) }.also {
            assertFalse(it is kotlinx.coroutines.CancellationException)
        }
    }

    @Test
    fun `cancelling the host scope closes the engine`() = runTest {
        val host = Host(this)
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        val engine = host.engine(InMemoryStateStore(), scope = scope)
        launch { engine.start(null) }
        runCurrent()
        scope.coroutineContext[Job]!!.cancel()
        runCurrent()
        assertEquals(EnginePhase.CLOSED, engine.snapshot.value.phase)
    }
}
