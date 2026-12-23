package org.opennest.core.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.opennest.core.alarm.IncidentLifecycle
import org.opennest.core.alarm.RiskFamily
import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeliveryStatus
import org.opennest.core.api.LinkState
import org.opennest.testfixtures.Synthetic
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Commit fallito, snapshot e chiusura (RFC-007 §4.4, §6, §7). */
@OptIn(ExperimentalCoroutinesApi::class)
class EnginePersistenceTest {
    private val localChannels = setOf(
        DeliveryChannel.LOCAL_AUDIO, DeliveryChannel.VIBRATION, DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.IN_APP,
    )

    @Test
    fun `ENG-T03 a failed commit with a CRITICAL incident still runs local alarms`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        p.openSession()
        p.loseLink()
        val before = p.executed.size
        host.memory.failCommits()
        p.fireAt(R6_AT)
        assertEquals(localChannels, p.executed.drop(before).map { it.channel }.toSet())
        assertTrue(p.snapshot.persistenceDegraded)
        assertEquals(AlarmLevel.CRITICAL, p.snapshot.openIncidents.single().level)
        assertFalse(p.hasIncident(RiskFamily.POSSIBLE_SEPARATION))
        assertTrue(p.diagnostics.any { it is EngineDiagnostic.CommitFailed })
    }

    /** La serie 0.x non emette mai `REMOTE_MESSAGE`: la voce remota si inserisce nello stato salvato. */
    @Test
    fun `ENG-T03 remote entries wait for a successful commit`() = runTest {
        val source = TestHost(this)
        val first = source.started()
        first.openCritical()
        first.kill()
        val template = first.outbox.last { it.intent.incidentId != null }
        val remote = template.copy(
            intent = template.intent.copy(
                idempotencyKey = "v1/I:dev1:i1/99/REMOTE_MESSAGE/r1", channel = DeliveryChannel.REMOTE_MESSAGE,
                actionRevision = 99, intentSeq = 99, recipientId = "r1",
            ),
            status = DeliveryStatus.QUEUED, receipts = emptyList(),
        )
        val state = first.saved.copy(
            alarm = first.saved.alarm.copy(outbox = first.saved.alarm.outbox + (remote.intent.idempotencyKey to remote)),
        )

        val host = TestHost(this, LoadResult.Loaded(state))
        host.clock.setMs(5_000)
        host.memory.failCommits()
        val p = host.newProcess()
        p.start()
        assertTrue(p.snapshot.persistenceDegraded)
        assertTrue(p.executed.on(DeliveryChannel.LOCAL_AUDIO).isNotEmpty())
        p.at(5_100, EngineInput.Tick)
        assertTrue(p.executed.on(DeliveryChannel.REMOTE_MESSAGE).isEmpty())

        // Controprova: con lo stato salvato la stessa voce parte.
        host.memory.restoreCommits()
        p.at(5_200, EngineInput.Tick)
        assertEquals(listOf(remote.intent), p.executed.on(DeliveryChannel.REMOTE_MESSAGE))
    }

    @Test
    fun `ENG-T15 in-memory state survives a failed commit and the full commit is retried at the next input`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        p.openSession()
        p.loseLink()
        val commits = host.memory.commits.size
        val lastSaved = p.snapshot.lastCommitAt
        host.memory.failCommits()
        p.fireAt(R6_AT)
        assertEquals(commits, host.memory.commits.size)
        assertEquals(lastSaved, p.snapshot.lastCommitAt)
        val executed = p.executed

        host.memory.restoreCommits()
        p.at(5_000, EngineInput.Tick)
        val commit = host.memory.commits.drop(commits).single()
        // L'incidente nato durante il guasto non si è perso e non se ne apre un secondo.
        val incident = commit.state.alarm.incidents.values.single()
        assertEquals(R6_AT, incident.openedAt.elapsedMs)
        // Le ricevute intermedie e tutto l'audit arrivano con il primo commit riuscito.
        val alerts = commit.state.alarm.outbox.values.filter { it.intent.incidentId == incident.id }
        assertEquals(4, alerts.size)
        assertTrue(alerts.all { it.status == DeliveryStatus.ACCEPTED_BY_PLATFORM && it.receipts.single().observedAt.elapsedMs == R6_AT })
        assertEquals(listOf("Tick", "Receipt", "Receipt", "Receipt", "Receipt", "Tick"), commit.audit.map { it.inputKind })
        assertFalse(p.snapshot.persistenceDegraded)
        assertEquals(5_000, p.snapshot.lastCommitAt?.elapsedMs)
        // Gli effetti già eseguiti dallo stato in memoria non si ripetono.
        assertEquals(executed, p.executed)
    }

    @Test
    fun `ENG-T15 every input retries the commit while persistence is failing`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        var attempts = 0
        host.memory.beforeCommit = {
            attempts += 1
            withTimeout(1) { kotlinx.coroutines.awaitCancellation() }
        }
        // Anche un timeout dello store è un commit fallito, non una cancellazione dell'engine.
        for (n in 1L..3L) {
            p.at(n, EngineInput.Tick)
            testScheduler.advanceTimeBy(2)
            p.settle()
            assertTrue(p.snapshot.persistenceDegraded)
        }
        assertEquals(3, attempts)
        assertEquals(EnginePhase.RUNNING, p.snapshot.phase)
    }

    // --- ENG-T09 ---

    private fun assertReflects(expected: PersistedState, actual: EngineSnapshot) {
        assertEquals(expected.safety.devices.mapValues { it.value.assessment }, actual.assessments.toMap())
        assertEquals(expected.safety.devices.mapValues { it.value.session }.filterValues { it != null }, actual.sessions.toMap())
        val open = expected.alarm.incidents.values.filter { it.lifecycle != IncidentLifecycle.RESOLVED }
        assertEquals(open.toSet(), actual.openIncidents.toSet())
        assertEquals(expected.lastCommitAt, actual.lastCommitAt)
    }

    @Test
    fun `ENG-T09 during a cycle the snapshot shows only the last saved state`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        var checked = 0
        host.memory.beforeCommit = {
            assertReflects(checkNotNull(host.memory.saved), p.snapshot)
            assertFalse(p.snapshot.persistenceDegraded)
            checked += 1
        }
        p.openCritical()
        p.at(5_000, confirmCheck())
        assertTrue(checked > 5)
        assertFalse(p.snapshot.persistenceDegraded)
        assertReflects(p.saved, p.snapshot)

        // Con il commit in corso l'interfaccia vede ancora lo stato precedente.
        val gate = host.memory.holdCommits()
        p.at(6_000, Synthetic.configure(DEV2))
        assertFalse(DEV2 in p.snapshot.assessments)
        gate.complete(Unit)
        p.settle()
        assertTrue(DEV2 in p.snapshot.assessments)
    }

    @Test
    fun `ENG-T09 unsaved state is published only as persistenceDegraded`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        host.memory.failCommits()
        p.at(0, Synthetic.configure(DEV))
        assertTrue(DEV in p.snapshot.assessments)
        assertTrue(p.snapshot.persistenceDegraded)
        assertTrue(p.saved.safety.devices.isEmpty())
    }

    // --- close() ---

    @Test
    fun `close before start neither hangs nor loads and later inputs are ignored and reported`() = runTest {
        val host = TestHost(this)
        val p = host.newProcess()
        p.engine.submit(Synthetic.configure(DEV))
        p.engine.close()
        assertEquals(EnginePhase.CLOSED, p.snapshot.phase)
        p.at(0, EngineInput.Tick)
        assertEquals(listOf<EngineDiagnostic>(EngineDiagnostic.InputIgnored("Tick")), p.diagnostics)

        // Un avvio successivo fallisce subito, senza fingersi una cancellazione del chiamante.
        val failure = assertNotNull(runCatching { withTimeout(1_000) { p.engine.start(null) } }.exceptionOrNull())
        assertFalse(failure is CancellationException, "$failure")
        assertEquals(EnginePhase.CLOSED, p.snapshot.phase)
        assertEquals(0, host.store.loads)
        assertNull(host.memory.saved)
    }

    @Test
    fun `close with a full queue waits for the current input and drops no accepted input`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        val before = host.memory.commits.size
        val gate = host.memory.holdCommits()
        p.at(0, Synthetic.configure(DEV))
        p.at(0, Synthetic.link(DEV, LinkState.CONNECTED, 1))
        p.at(0, Synthetic.configure(DEV2))
        val closing = launch { p.engine.close() }
        p.settle()
        assertFalse(closing.isCompleted)
        p.at(0, confirmCheck())
        assertEquals(listOf<EngineDiagnostic>(EngineDiagnostic.InputIgnored("User.ConfirmPhysicalCheck")), p.diagnostics)

        gate.complete(Unit)
        closing.join()
        assertEquals(listOf("Configure", "Platform.LinkChanged", "Configure"), host.memory.commits.drop(before).kinds())
        assertEquals(EnginePhase.CLOSED, p.snapshot.phase)
        assertNull(p.scheduler.scheduled)
    }
}
