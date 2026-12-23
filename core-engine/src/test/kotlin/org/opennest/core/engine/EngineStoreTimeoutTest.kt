package org.opennest.core.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import org.opennest.core.alarm.RiskFamily
import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.PlatformCondition
import org.opennest.testfixtures.Synthetic
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Store che non risponde (RFC-007 §4.4, ENG-017). */
@OptIn(ExperimentalCoroutinesApi::class)
class EngineStoreTimeoutTest {
    private val limits = StoreTimeouts()
    private val timedOut = EngineDiagnostic.CommitFailed("timeout")

    private fun TestScope.pass(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    private fun TestProcess.critical() =
        snapshot.openIncidents.singleOrNull { it.family == RiskFamily.POSSIBLE_SEPARATION && it.level == AlarmLevel.CRITICAL }

    @Test
    fun `ENG-T26 a commit that never returns does not stop the local alarm nor the next inputs`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        p.openSession()
        p.loseLink()
        host.memory.beforeCommit = { awaitCancellation() }
        p.fireAt(R6_AT)
        assertTrue(p.executed.on(DeliveryChannel.LOCAL_AUDIO).isEmpty(), "entro il limite si attende il commit")

        pass(limits.commitMs)
        assertEquals(1, p.executed.on(DeliveryChannel.LOCAL_AUDIO).size)
        assertTrue(p.executed.on(DeliveryChannel.REMOTE_MESSAGE).isEmpty())
        assertNotNull(p.critical())
        assertTrue(p.snapshot.persistenceDegraded)
        assertTrue(timedOut in p.diagnostics)

        // Gli input successivi non aspettano di nuovo: nessun tempo passa.
        p.at(R6_AT + 100, conditions(PlatformCondition.ALERT_CHANNEL_BLOCKED))
        assertTrue(p.snapshot.openIncidents.any { it.family == RiskFamily.ALERT_PATH_COMPROMISED })
        assertEquals(1, p.diagnostics.count { it == timedOut })
    }

    @Test
    fun `ENG-T26 after a timeout the state is saved again without waiting for an input`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        host.memory.beforeCommit = { awaitCancellation() }
        p.at(0, Synthetic.configure(DEV))
        pass(limits.commitMs)
        assertTrue(p.snapshot.persistenceDegraded)

        host.memory.restoreCommits()
        host.clock.setMs(limits.commitRetryMs)
        pass(limits.commitRetryMs)
        assertFalse(p.snapshot.persistenceDegraded)
        assertTrue(DEV in p.saved.safety.devices)
        assertTrue(host.memory.audit.any { it.inputKind == "Configure" }, "l'audit non salvato segue il primo commit riuscito")
    }

    @Test
    fun `ENG-T27 a late commit never overwrites a newer state`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        val gate = CompletableDeferred<Unit>()
        host.memory.beforeCommit = { withContext(NonCancellable) { gate.await() } }
        p.at(0, Synthetic.configure(DEV))
        pass(limits.commitMs)
        host.memory.restoreCommits()

        // Il primo è ancora in corso: nessun altro commit parte, anche passata l'attesa.
        val before = host.memory.commits.size
        p.at(limits.commitRetryMs * 2, Synthetic.configure(DEV2))
        assertEquals(before, host.memory.commits.size)
        assertTrue(p.snapshot.persistenceDegraded)

        gate.complete(Unit)
        p.settle()
        p.at(limits.commitRetryMs * 2 + 1, EngineInput.Tick)
        assertFalse(p.snapshot.persistenceDegraded)
        assertEquals(setOf(DEV, DEV2), p.saved.safety.devices.keys)
        val saved = host.memory.commits.map { it.state.lastCommitAt!!.elapsedMs }
        assertEquals(saved.sorted(), saved)
    }

    @Test
    fun `ENG-T28 a load that never returns ends in a degraded start without overwriting the state`() = runTest {
        val host = TestHost(this)
        host.store.onLoad = { withContext(NonCancellable) { CompletableDeferred<LoadResult>().await() } }
        val p = host.started()
        assertTrue(currentTime < limits.loadMs * 4)
        assertEquals(EnginePhase.RUNNING, p.snapshot.phase)
        assertTrue(p.snapshot.stateLost)
        assertTrue(p.snapshot.persistenceDegraded)
        assertTrue(host.memory.commits.isEmpty())
        p.at(0, Synthetic.configure(DEV))
        p.fireAt(10_000)
        assertNotNull(p.critical())
        assertEquals(1, p.executed.on(DeliveryChannel.LOCAL_AUDIO).size)
    }

    @Test
    fun `ENG-T28 a single slow load is retried`() = runTest {
        val host = TestHost(this)
        host.store.onLoad = { if (host.store.loads == 1) awaitCancellation() else host.memory.load() }
        val p = host.started()
        assertFalse(p.snapshot.stateLost)
        assertTrue(EngineDiagnostic.LoadFailed("timeout") in p.diagnostics)
    }

    @Test
    fun `store timeouts must be positive`() {
        assertFailsWith<IllegalArgumentException> { StoreTimeouts(commitMs = 0) }
        assertFailsWith<IllegalArgumentException> { StoreTimeouts(loadMs = -1) }
        assertFailsWith<IllegalArgumentException> { StoreTimeouts(commitRetryMs = 0) }
    }
}
