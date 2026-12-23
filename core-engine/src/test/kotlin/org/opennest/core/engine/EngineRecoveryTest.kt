package org.opennest.core.engine

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.opennest.core.alarm.AlarmAuditKind
import org.opennest.core.alarm.IncidentLifecycle
import org.opennest.core.alarm.RiskFamily
import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.DeliveryStatus
import org.opennest.core.api.IntentKind
import org.opennest.core.api.LinkState
import org.opennest.core.api.LoadState
import org.opennest.core.api.ProfileId
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.RecoveryGap
import org.opennest.core.api.SafetyStatus
import org.opennest.core.api.SessionEvent
import org.opennest.core.api.SessionOrigin
import org.opennest.core.api.TerminationCause
import org.opennest.core.safety.RejectReason
import org.opennest.core.safety.SafetyAuditKind
import org.opennest.testfixtures.Synthetic
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Crash, ripristino e stato illeggibile (RFC-007 §5). */
@OptIn(ExperimentalCoroutinesApi::class)
class EngineRecoveryTest {
    private val crash = RecoveryGap(TerminationCause.CRASH, null)
    private val unreadable = LoadResult.Unreadable(99, "quarantine-1")

    // --- ENG-T01, ENG-T02 ---

    @Test
    fun `ENG-T01 crash after commit replays non obsolete entries with the same key`() = runTest {
        val host = TestHost(this)
        val first = host.started()
        first.at(0, Synthetic.configure(DEV))
        first.at(0, Synthetic.link(DEV, LinkState.CONNECTED, 1))
        host.store.afterCommit = { first.kill() }
        first.at(0, Synthetic.load(DEV, LoadState.LOAD_DETECTED, 1))
        host.store.afterCommit = {}
        assertTrue(first.executed.isEmpty())
        val queued = first.outbox.filter { it.status == DeliveryStatus.QUEUED }.map { it.intent }
        assertEquals(setOf(IntentKind.SESSION_CONFIRMATION), queued.map { it.kind }.toSet())
        assertEquals(2, queued.size)

        val second = host.newProcess()
        second.start(crash)
        assertEquals(queued.keys().toSet(), second.executed.of(IntentKind.SESSION_CONFIRMATION).keys().toSet())
        assertEquals(second.executed.keys().distinct(), second.executed.keys())
    }

    @Test
    fun `ENG-T01 a pending warning that does not rearm is replayed with the same key`() = runTest {
        val host = TestHost(this)
        val first = host.started()
        first.openSession()
        val before = first.executed.size
        host.store.afterCommit = { first.kill() }
        first.at(LOST_AT, conditions(org.opennest.core.api.PlatformCondition.RADIO_OFF))
        host.store.afterCommit = {}
        assertEquals(before, first.executed.size)
        val queued = first.outbox.filter { it.status == DeliveryStatus.QUEUED }.map { it.intent }
        assertEquals(setOf(IntentKind.ALERT), queued.map { it.kind }.toSet())

        val second = host.newProcess()
        second.start(crash)
        assertEquals(queued.keys().toSet(), second.executed.of(IntentKind.ALERT).keys().toSet())
    }

    @Test
    fun `ENG-T01 entries of a revision older than the rearm are not executed`() = runTest {
        val host = TestHost(this)
        val first = host.started()
        first.openSession()
        first.loseLink()
        val before = first.executed.size
        host.store.afterCommit = { first.kill() }
        first.fireAt(R6_AT)
        host.store.afterCommit = {}
        assertEquals(before, first.executed.size)
        val old = first.outbox.filter { it.status == DeliveryStatus.QUEUED }.map { it.intent }
        assertEquals(4, old.size)
        assertEquals(setOf(1L), old.map { it.actionRevision }.toSet())

        val second = host.newProcess()
        second.start(crash)
        val replayed = second.executed.filter { it.incidentId != null }
        assertTrue(replayed.keys().none { it in old.keys() })
        // Il riarmo riemette comunque l'allarme, visivo e sonoro: il rischio non resta in silenzio.
        assertEquals(old.map { it.channel }.toSet(), replayed.of(IntentKind.ALERT).map { it.channel }.toSet())
        assertEquals(setOf(2L), replayed.map { it.actionRevision }.toSet())
        assertTrue(second.outbox.filter { it.intent.idempotencyKey in old.keys() }.all { it.obsolete })
    }

    @Test
    fun `ENG-T02 crash before the commit executes no effect of that input`() = runTest {
        val host = TestHost(this)
        val first = host.started()
        first.openSession()
        first.loseLink()
        val executed = first.executed
        val saved = first.saved
        host.memory.beforeCommit = { awaitCancellation() }
        first.fireAt(R6_AT)
        // Commit ancora in corso: nessun effetto è partito.
        assertEquals(executed, first.executed)
        first.kill()
        first.settle()
        host.memory.restoreCommits()
        assertEquals(executed, first.executed)
        assertEquals(saved, first.saved)
        assertFalse(first.hasIncident(RiskFamily.POSSIBLE_SEPARATION))

        // Il processo successivo riparte dallo stato salvato e non perde il rischio.
        val second = host.newProcess()
        second.start(crash)
        assertNotNull(second.session)
    }

    // --- ENG-T07 ---

    @Test
    fun `ENG-T07 recovery is one commit that precedes inputs sent before start`() = runTest {
        val host = TestHost(this)
        val first = host.started()
        first.openCritical()
        first.kill()
        val before = host.memory.commits.size

        val second = host.newProcess()
        second.at(5_000, Synthetic.link(DEV, LinkState.CONNECTED, 2))
        second.at(5_100, Synthetic.load(DEV, LoadState.LOAD_DETECTED, 2))
        assertEquals(before, host.memory.commits.size)
        assertEquals(EnginePhase.STARTING, second.snapshot.phase)
        host.clock.setMs(5_200)
        second.start(crash)

        val commits = host.memory.inputsAfter(before)
        assertEquals(3, commits.size)
        val recovery = commits[0].audit.single()
        assertEquals("ProcessRecovered:CRASH", recovery.safety.single { it.kind == SafetyAuditKind.PROCESS_RECOVERED }.inputKind)
        assertTrue(recovery.alarm.any { it.kind == AlarmAuditKind.REARMED })
        assertEquals(LinkState.DISCONNECTED, commits[0].state.safety.devices.getValue(DEV).link.state)
        assertEquals(2, commits[0].state.alarm.incidents.values.single().actionRevision)
        assertEquals(listOf("Platform.LinkChanged", "Adapter.Observation"), commits.drop(1).kinds())
        // La riconnessione non risolve l'incidente critico (INV-009).
        assertTrue(second.incident(RiskFamily.POSSIBLE_SEPARATION).lifecycle != IncidentLifecycle.RESOLVED)
        assertEquals(EnginePhase.RUNNING, second.snapshot.phase)
    }

    @Test
    fun `ENG-T07 the runtime recovery precedes the assessments it produces`() = runTest {
        val host = TestHost(this)
        val first = host.started()
        first.openCritical()
        first.kill()
        host.clock.reboot("boot-2")
        val before = host.memory.commits.size
        val second = host.newProcess()
        second.start(null)
        val recovery = host.memory.commits[before].audit.single()
        // Causa ignota se il runtime non la fornisce.
        assertTrue(recovery.safety.any { it.inputKind == "ProcessRecovered:UNKNOWN" })
        assertEquals("boot-2", recovery.boot.value)
        // La nuova valutazione è transitoria (R5): se fosse arrivata prima, il riarmo non ne saprebbe nulla.
        assertEquals(ReasonCode.LINK_INTERRUPTED, second.assessment.primaryReason)
        assertTrue(second.saved.alarm.devices.getValue(DEV).awaitingNonTransient)
        assertEquals(AlarmAuditKind.REARMED, recovery.alarm.first().kind)
        assertEquals(IncidentLifecycle.ACTIVE, second.incident(RiskFamily.POSSIBLE_SEPARATION).lifecycle)
    }

    @Test
    fun `ENG-T07 start returns only after the recovery commit`() = runTest {
        val host = TestHost(this)
        val p = host.newProcess()
        val gate = host.memory.holdCommits()
        val starting = async { p.engine.start(null) }
        runCurrent()
        assertFalse(starting.isCompleted)
        assertEquals(EnginePhase.STARTING, p.snapshot.phase)
        gate.complete(Unit)
        starting.await()
        assertEquals(1, host.memory.commits.size)
        assertEquals(EnginePhase.RUNNING, p.snapshot.phase)
    }

    // --- ENG-T10, ENG-T14 ---

    private suspend fun TestHost.assertPresumedSession(p: TestProcess) {
        assertTrue(p.snapshot.stateLost)
        assertTrue(memory.audit.single().inputKind.contains("Unreadable"), "la perdita va registrata nell'audit")
        p.at(0, Synthetic.configure(DEV))
        p.at(0, Synthetic.configure(DEV2, enabled = false))
        assertEquals(SessionOrigin.STATE_LOSS, p.session?.origin)
        assertNull(p.session?.lastPositive)
        assertNull(p.saved.safety.devices.getValue(DEV2).session)
        assertTrue(ReasonCode.STATE_LOST in p.assessment.reasons)
        assertEquals(SafetyStatus.ATTENTION_REQUIRED, p.assessment.status)
        // Senza letture, la grazia di ripristino finisce e il rischio è critico.
        p.fireAt(10_000)
        assertEquals(AlarmLevel.CRITICAL, p.incident(RiskFamily.POSSIBLE_SEPARATION).level)
        assertTrue(p.snapshot.stateLost)
    }

    @Test
    fun `ENG-T10 unreadable state restarts explicitly and Configure opens presumed sessions`() = runTest {
        val host = TestHost(this, unreadable)
        host.assertPresumedSession(host.started())
    }

    @Test
    fun `an exception from load is treated as unreadable and never as a first start`() = runTest {
        val host = TestHost(this)
        host.store.onLoad = { error("lettura fallita (iniettata)") }
        val p = host.started()
        assertTrue(p.diagnostics.any { it is EngineDiagnostic.LoadFailed })
        assertTrue(p.snapshot.stateLost)
        // I dati non letti potrebbero essere validi: nessun commit li sovrascrive, e lo snapshot lo dichiara.
        p.at(0, Synthetic.configure(DEV))
        assertTrue(p.snapshot.persistenceDegraded)
        p.at(0, EngineInput.ConfigurationCompleted)
        assertTrue(p.snapshot.stateLost, "nulla è stato salvato: la perdita non si chiude")
        assertTrue(host.memory.commits.isEmpty())
        assertEquals(SessionOrigin.STATE_LOSS, p.snapshot.sessions.getValue(DEV).origin)
        assertTrue(ReasonCode.STATE_LOST in p.snapshot.assessments.getValue(DEV).reasons)
        p.fireAt(10_000)
        assertEquals(AlarmLevel.CRITICAL, p.snapshot.openIncidents.single { it.family == RiskFamily.POSSIBLE_SEPARATION }.level)
    }

    @Test
    fun `a timeout inside load is treated as unreadable`() = runTest {
        val host = TestHost(this)
        host.store.onLoad = { withTimeout(100) { awaitCancellation() } }
        val p = host.started()
        assertEquals(EnginePhase.RUNNING, p.snapshot.phase)
        assertTrue(p.snapshot.stateLost)
    }

    @Test
    fun `an empty store does not declare a loss nor presume sessions`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        p.at(0, Synthetic.configure(DEV))
        assertFalse(p.snapshot.stateLost)
        assertNull(p.session)
        assertEquals(ReasonCode.NO_ACTIVE_SESSION, p.assessment.primaryReason)
    }

    private fun TestHost.startedEvents() = memory.audit.flatMap { it.safety }.mapNotNull { it.sessionEvent as? SessionEvent.Started }

    /**
     * Il flag della seconda chiamata non è osservabile dallo stato: il reducer lo ignora su un dispositivo già
     * noto. Qui si verificano le conseguenze richieste, compresa la mancata riapertura dopo un'attestazione.
     */
    @Test
    fun `ENG-T14 only the first Configure of each device presumes a session`() = runTest {
        val host = TestHost(this, unreadable)
        val p = host.started()
        p.at(0, Synthetic.configure(DEV))
        val session = assertNotNull(p.session)
        p.at(100, Synthetic.configure(DEV))
        assertEquals(session, p.session)
        assertEquals(1, host.startedEvents().size)

        p.at(200, confirmCheck())
        assertNull(p.session)
        p.at(300, Synthetic.configure(DEV))
        assertNull(p.session)
        assertEquals(1, host.startedEvents().size)

        // Il conteggio è per dispositivo.
        p.at(400, Synthetic.configure(DEV2))
        assertEquals(SessionOrigin.STATE_LOSS, p.saved.safety.devices.getValue(DEV2).session?.origin)
    }

    @Test
    fun `a rejected first Configure does not consume stateLost`() = runTest {
        val host = TestHost(this, unreadable)
        val p = host.started()
        p.at(0, Synthetic.configure(DEV, profile = Synthetic.padProfile.copy(profileId = ProfileId("no-policy/1"))))
        assertEquals(RejectReason.POLICY_MISSING, host.memory.audit.last().safety.first { it.rejected != null }.rejected)
        assertTrue(p.saved.safety.devices.isEmpty())
        // Finché manca quel dispositivo la riconfigurazione non è conclusa.
        p.at(50, EngineInput.ConfigurationCompleted)
        assertTrue(p.saved.stateLost)
        p.at(100, Synthetic.configure(DEV))
        assertEquals(SessionOrigin.STATE_LOSS, p.session?.origin)
        p.at(150, EngineInput.ConfigurationCompleted)
        assertFalse(p.saved.stateLost)
    }

    @Test
    fun `ENG-T10 a critical incident lost on an unsupported firmware alarms again`() = runTest {
        val host = TestHost(this, unreadable)
        val p = host.started()
        p.at(0, Synthetic.configure(DEV, firmwareSupported = false))
        p.at(0, EngineInput.ConfigurationCompleted)
        assertEquals(SessionOrigin.STATE_LOSS, p.session?.origin)
        p.fireAt(10_000)
        assertEquals(AlarmLevel.CRITICAL, p.incident(RiskFamily.POSSIBLE_SEPARATION).level)
        p.at(11_000, confirmCheck())
        assertNull(p.session)
        assertTrue(p.snapshot.openIncidents.isEmpty())
    }

    // --- ENG-T24, ENG-T25 ---

    @Test
    fun `ENG-T24 a crash before the first Configure does not forget the loss`() = runTest {
        val host = TestHost(this, unreadable)
        host.started().kill()
        val p = host.started()
        assertTrue(p.snapshot.stateLost)
        p.at(0, Synthetic.configure(DEV))
        assertEquals(SessionOrigin.STATE_LOSS, p.session?.origin)
        p.fireAt(10_000)
        assertEquals(AlarmLevel.CRITICAL, p.incident(RiskFamily.POSSIBLE_SEPARATION).level)
    }

    @Test
    fun `ENG-T24 a crash with the first commit failed does not forget the loss`() = runTest {
        val host = TestHost(this, unreadable)
        host.memory.beforeCommit = { error("commit fallito (iniettato)") }
        val first = host.started()
        assertTrue(EngineDiagnostic.StateUnreadable(99, "quarantine-1") in first.diagnostics)
        first.kill()
        host.memory.beforeCommit = {}

        val p = host.started()
        p.at(0, Synthetic.configure(DEV))
        assertEquals(SessionOrigin.STATE_LOSS, p.session?.origin)
    }

    @Test
    fun `ENG-T24 a crash between two Configure keeps the loss for the missing device only`() = runTest {
        val host = TestHost(this, unreadable)
        val first = host.started()
        first.at(0, Synthetic.configure(DEV))
        first.at(100, confirmCheck())
        first.kill()

        val p = host.started()
        p.at(200, Synthetic.configure(DEV))
        assertNull(p.session, "la sessione già chiusa non si riapre")
        p.at(200, Synthetic.configure(DEV2))
        assertEquals(SessionOrigin.STATE_LOSS, p.saved.safety.devices.getValue(DEV2).session?.origin)
    }

    @Test
    fun `ENG-T25 ConfigurationCompleted ends the loss and a device added later presumes no session`() = runTest {
        val host = TestHost(this, unreadable)
        val first = host.started()
        first.at(0, Synthetic.configure(DEV))
        val session = assertNotNull(first.session)
        first.at(0, EngineInput.ConfigurationCompleted)
        assertFalse(first.snapshot.stateLost)
        assertEquals(session, first.session, "la sessione presunta resta aperta")
        first.kill()

        val p = host.started()
        assertFalse(p.snapshot.stateLost)
        p.at(100, Synthetic.configure(DEV2))
        assertNull(p.saved.safety.devices.getValue(DEV2).session)
    }

    @Test
    fun `ENG-T25 a crash with ConfigurationCompleted not saved keeps the loss`() = runTest {
        val host = TestHost(this, unreadable)
        val first = host.started()
        host.memory.beforeCommit = { error("commit fallito (iniettato)") }
        first.at(0, EngineInput.ConfigurationCompleted)
        assertTrue(first.snapshot.persistenceDegraded)
        first.kill()
        host.memory.beforeCommit = {}

        val p = host.started()
        assertTrue(p.snapshot.stateLost)
        p.at(100, Synthetic.configure(DEV))
        assertEquals(SessionOrigin.STATE_LOSS, p.session?.origin)
    }
}
