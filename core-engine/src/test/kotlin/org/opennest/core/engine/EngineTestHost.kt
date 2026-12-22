package org.opennest.core.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.opennest.core.alarm.AlarmIncident
import org.opennest.core.alarm.AlarmPolicyConfig
import org.opennest.core.alarm.AlarmUserAction
import org.opennest.core.alarm.OutboxEntry
import org.opennest.core.alarm.RiskFamily
import org.opennest.core.api.AlarmIntent
import org.opennest.core.api.Deadline
import org.opennest.core.api.DeadlineUrgency
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeviceId
import org.opennest.core.api.IntentKind
import org.opennest.core.api.LinkCause
import org.opennest.core.api.LinkState
import org.opennest.core.api.LoadState
import org.opennest.core.api.PlatformCondition
import org.opennest.core.api.PlatformEvent
import org.opennest.core.api.RecoveryGap
import org.opennest.core.api.SafetyAssessment
import org.opennest.core.safety.MonitoringSession
import org.opennest.testfixtures.FixedWallClock
import org.opennest.testfixtures.InMemoryStateStore
import org.opennest.testfixtures.RecordingDelivery
import org.opennest.testfixtures.Synthetic
import org.opennest.testfixtures.VirtualClock
import org.opennest.testfixtures.VirtualScheduler
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal val DEV = DeviceId("dev1")
internal val DEV2 = DeviceId("dev2")

/** Con le soglie di [Synthetic]: collegamento perso a 1 s e grazia di 3 s, quindi R6 a 4 s. */
internal const val LOST_AT = 1_000L
internal const val R6_AT = 4_000L

/** Store con punti di arresto: [afterCommit] scatta a commit riuscito, prima che l'engine riprenda. */
internal class HookedStore(val memory: InMemoryStateStore) : StateStore {
    var onLoad: suspend () -> LoadResult = { memory.load() }
    var afterCommit: () -> Unit = {}
    var loads = 0

    override suspend fun load(): LoadResult {
        loads += 1
        return onLoad()
    }

    override suspend fun commit(change: StateCommit) {
        memory.commit(change)
        afterCommit()
    }
}

/** Il telefono: clock e store sopravvivono ai processi, il resto nasce con ogni [TestProcess]. */
internal class TestHost(
    private val test: TestScope,
    initial: LoadResult = LoadResult.Empty,
    private val alarmPolicy: AlarmPolicyConfig = Synthetic.alarmPolicy,
) {
    val clock = VirtualClock()
    val memory = InMemoryStateStore(initial)
    val store = HookedStore(memory)
    private var processes = 0

    fun newProcess(delivery: AlertDelivery? = null): TestProcess {
        processes += 1
        return TestProcess(this, test, "p$processes", alarmPolicy, delivery)
    }

    suspend fun started(): TestProcess = newProcess().also { it.start() }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class TestProcess(
    private val host: TestHost,
    private val test: TestScope,
    id: String,
    alarmPolicy: AlarmPolicyConfig,
    customDelivery: AlertDelivery?,
) {
    private val scope = CoroutineScope(
        test.backgroundScope.coroutineContext + SupervisorJob(test.backgroundScope.coroutineContext.job),
    )
    val scheduler = VirtualScheduler(host.clock)
    val delivery = RecordingDelivery()
    val diagnostics = mutableListOf<EngineDiagnostic>()
    val engine = OpenNestEngine(
        scope = scope,
        clock = host.clock,
        wallClock = FixedWallClock(),
        scheduler = scheduler,
        store = host.store,
        delivery = customDelivery ?: delivery,
        safetyPolicy = Synthetic.safetyPolicy,
        alarmPolicy = alarmPolicy,
        auditIdentity = AuditIdentity(id, "test"),
        diagnostics = { diagnostics += it },
    )

    val snapshot: EngineSnapshot get() = engine.snapshot.value
    val saved: PersistedState get() = checkNotNull(host.memory.saved) { "nessuno stato salvato" }
    val executed: List<AlarmIntent> get() = delivery.executed
    val outbox: Collection<OutboxEntry> get() = saved.alarm.outbox.values
    val session: MonitoringSession? get() = saved.safety.devices[DEV]?.session
    val assessment: SafetyAssessment get() = checkNotNull(saved.safety.devices.getValue(DEV).assessment)

    fun settle() = test.runCurrent()

    suspend fun start(previous: RecoveryGap? = null) {
        engine.start(previous)
        settle()
    }

    /** Invia [input] all'istante [ms] ed esegue tutto ciò che può procedere. */
    fun at(ms: Long, input: EngineInput) {
        host.clock.setMs(ms)
        engine.submit(input)
        settle()
    }

    /** Il timer scatta all'istante [ms]: la scadenza deve essere davvero passata. */
    fun fireAt(ms: Long) {
        host.clock.setMs(ms)
        assertTrue(scheduler.fireIfDue(), "nessuna scadenza passata a $ms ms: ${scheduler.scheduled}")
        settle()
    }

    /** Il processo muore: tutto si interrompe, senza `close()`. */
    fun kill() = scope.cancel()

    fun openSession() {
        at(0, Synthetic.configure(DEV))
        at(0, Synthetic.link(DEV, LinkState.CONNECTED, 1))
        at(0, Synthetic.load(DEV, LoadState.LOAD_DETECTED, 1))
        assertEquals("dev1:s1", session?.sessionId?.value)
    }

    fun loseLink() = at(LOST_AT, Synthetic.link(DEV, LinkState.DISCONNECTED, 1, LinkCause.TIMEOUT))

    /** Sessione aperta, collegamento perso e grazia scaduta: incidente `POSSIBLE_SEPARATION` critico. */
    fun openCritical() {
        openSession()
        loseLink()
        fireAt(R6_AT)
    }

    /** Sessione aperta e radio spenta: incidente `MONITORING_DEGRADED` di livello `WARNING`. */
    fun openDegraded() {
        openSession()
        at(LOST_AT, conditions(PlatformCondition.RADIO_OFF))
    }

    fun incident(family: RiskFamily): AlarmIncident = saved.alarm.incidents.values.single { it.family == family }

    fun hasIncident(family: RiskFamily): Boolean = saved.alarm.incidents.values.any { it.family == family }

    fun acknowledge(ms: Long) =
        at(ms, EngineInput.User(AlarmUserAction.Acknowledge(incident(RiskFamily.POSSIBLE_SEPARATION).id)))
}

internal fun conditions(vararg present: PlatformCondition): EngineInput =
    EngineInput.FromPlatform(PlatformEvent.ConditionsChanged(present.toSet()))

internal fun confirmCheck(device: DeviceId = DEV): EngineInput =
    EngineInput.User(AlarmUserAction.ConfirmPhysicalCheck(device))

/** Commit successivi ai primi [count], senza le ricevute: il loro ordine rispetto agli input non è fissato. */
internal fun InMemoryStateStore.inputsAfter(count: Int): List<StateCommit> =
    commits.drop(count).filter { commit -> commit.audit.any { it.inputKind != "Receipt" } }

internal fun List<StateCommit>.kinds(): List<String> = flatMap { it.audit }.map { it.inputKind }.filter { it != "Receipt" }

internal fun List<AlarmIntent>.on(channel: DeliveryChannel, incidentOnly: Boolean = true): List<AlarmIntent> =
    filter { it.channel == channel && (!incidentOnly || it.incidentId != null) }

internal fun List<AlarmIntent>.keys(): List<String> = map { it.idempotencyKey }

internal fun List<AlarmIntent>.of(kind: IntentKind): List<AlarmIntent> = filter { it.kind == kind }

internal fun TestHost.deadline(ms: Long, urgency: DeadlineUrgency): Deadline =
    Deadline(clock.now().copy(elapsedMs = ms), urgency)

/** Blocca i commit finché il chiamante non completa il risultato. */
internal fun InMemoryStateStore.holdCommits(): CompletableDeferred<Unit> {
    val gate = CompletableDeferred<Unit>()
    beforeCommit = { gate.await() }
    return gate
}
