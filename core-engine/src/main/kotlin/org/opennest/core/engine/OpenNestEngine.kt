package org.opennest.core.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import org.opennest.core.alarm.AlarmAuditRecord
import org.opennest.core.alarm.AlarmIncident
import org.opennest.core.alarm.AlarmPolicyConfig
import org.opennest.core.alarm.AlarmState
import org.opennest.core.alarm.INCIDENT_ORDER
import org.opennest.core.alarm.IncidentLifecycle
import org.opennest.core.alarm.isAlarmPolicyValid
import org.opennest.core.api.Deadline
import org.opennest.core.api.DeliveryOutcome
import org.opennest.core.api.DeliveryReceipt
import org.opennest.core.api.DeviceId
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.RecoveryGap
import org.opennest.core.api.TerminationCause
import org.opennest.core.api.elapsedSince
import org.opennest.core.safety.SafetyAuditRecord
import org.opennest.core.safety.SafetyPolicy
import org.opennest.core.safety.SafetyState
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Orchestrazione dei due reducer (RFC-007): un input alla volta, commit atomico prima di ogni effetto, una
 * sola scadenza pianificata, ripristino all'avvio.
 *
 * Tutto lo stato mutabile appartiene a un'unica coroutine, che esegue il ripristino e poi consuma la coda.
 * Un'eccezione dei reducer è un difetto del Core: non si nasconde, termina l'engine (`CLOSED`) e si propaga
 * allo [scope] dell'host.
 */
class OpenNestEngine(
    scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val wallClock: WallClock,
    private val scheduler: DeadlineScheduler,
    private val store: StateStore,
    private val delivery: AlertDelivery,
    private val safetyPolicy: SafetyPolicy,
    private val alarmPolicy: AlarmPolicyConfig,
    private val auditIdentity: AuditIdentity,
    private val diagnostics: EngineDiagnostics = EngineDiagnostics.NONE,
) {
    init {
        require(isAlarmPolicyValid(alarmPolicy)) {
            "policy di allarme non valida (RFC-004 §14): servono step CRITICAL immediati, visivo e sonoro o aptico"
        }
    }

    private val job = Job(scope.coroutineContext[Job])
    private val engineScope = scope + job
    private val queue = InputQueue(clock)
    private val effects = EffectRunner(engineScope, delivery, ::submitReceipt)
    private val mutableSnapshot = MutableStateFlow(EngineSnapshot.STARTING)
    private val startCalled = AtomicBoolean(false)
    private val started = CompletableDeferred<Unit>()

    // Stato della coroutine dell'engine: nessun altro lo legge o lo scrive.
    private var safety: SafetyState = SafetyState.EMPTY
    private var alarm: AlarmState = AlarmState.EMPTY
    private var lastCommitAt: MonotonicInstant? = null
    private var deadline: Deadline? = null
    private var unsavedAudit: List<AuditEnvelope> = emptyList()
    private var stateLost = false

    /** Dopo `Unreadable`: dispositivi il cui primo `Configure` è già stato accettato (ENG-T14). */
    private val configuredSinceLoss = mutableSetOf<DeviceId>()

    val snapshot: StateFlow<EngineSnapshot> = mutableSnapshot.asStateFlow()

    init {
        // Vale anche se lo scope dell'host è cancellato o l'engine termina per un errore.
        job.invokeOnCompletion {
            queue.close()
            scheduler.cancel()
            mutableSnapshot.update { it.copy(phase = EnginePhase.CLOSED) }
            // Mai una `CancellationException`: chi attende `start` la scambierebbe per la propria cancellazione.
            val cause = it.takeUnless { e -> e is CancellationException }
            started.completeExceptionally(cause ?: IllegalStateException("engine chiuso prima della fine dell'avvio"))
        }
    }

    /** Thread-safe, non blocca. Ammesso anche prima di [start]; dopo [close] l'input è ignorato. */
    fun submit(input: EngineInput) {
        if (!queue.submit(input)) diagnostics.report(EngineDiagnostic.InputIgnored(kindOf(input)))
    }

    /** Carica lo stato, esegue il ripristino (§5) e ritorna dopo il commit di ripristino. Una sola volta. */
    suspend fun start(previous: RecoveryGap?) {
        check(startCalled.compareAndSet(false, true)) { "engine già avviato" }
        // Prima di ogni effetto e senza dispatch: un esito emesso subito dopo `execute` non va perso (ENG-015).
        engineScope.launch(start = CoroutineStart.UNDISPATCHED) { collectUpdates() }
        engineScope.launch {
            recover(previous)
            mutableSnapshot.update { it.copy(phase = EnginePhase.RUNNING) }
            started.complete(Unit)
            while (true) {
                val item = queue.next() ?: break
                process(item)
            }
        }.also { consumer = it }
        started.await()
    }

    @Volatile
    private var consumer: Job? = null

    /**
     * Smette di accettare input, elabora quelli già accettati (ENG-009) e cancella gli effetti in volo: le
     * loro voci restano `QUEUED` e si rieseguono al prossimo avvio.
     */
    suspend fun close() {
        queue.close()
        consumer?.join()
        job.cancelAndJoin()
    }

    private suspend fun collectUpdates() {
        try {
            delivery.updates.collect { submitReceipt(it.idempotencyKey, it.outcome) }
        } catch (e: Throwable) {
            rethrowIfCancelled(e)
            diagnostics.report(EngineDiagnostic.UpdatesFailed(typeName(e)))
        }
    }

    private fun submitReceipt(idempotencyKey: String, outcome: DeliveryOutcome) {
        submit(EngineInput.Receipt(DeliveryReceipt(idempotencyKey, outcome.status, outcome.failureCode, clock.now())))
    }

    // --- Ripristino (§5) ---

    private suspend fun recover(previous: RecoveryGap?) {
        val loaded = try {
            store.load()
        } catch (e: Throwable) {
            rethrowIfCancelled(e)
            // Esito prudente: uno stato che non si riesce a leggere vale come illeggibile, mai come primo avvio.
            diagnostics.report(EngineDiagnostic.LoadFailed(typeName(e)))
            LoadResult.Unreadable(schemaVersion = null, diagnosticRef = "load-exception")
        }
        val now = clock.now()
        val wallClockMs = wallClock.nowMs()
        when (loaded) {
            LoadResult.Empty -> finishCycle(envelope("Recovery.Empty", now, wallClockMs))
            is LoadResult.Unreadable -> {
                stateLost = true
                finishCycle(envelope("Recovery.Unreadable", now, wallClockMs))
            }
            is LoadResult.Loaded -> {
                safety = loaded.state.safety
                alarm = loaded.state.alarm
                lastCommitAt = loaded.state.lastCommitAt
                val gap = previous ?: RecoveryGap(TerminationCause.UNKNOWN, null)
                runCycle(CycleInput.Recovery(gap, lastCommitAt), now, now, wallClockMs)
            }
        }
    }

    // --- Ciclo per input (§4.1) ---

    private suspend fun process(item: QueuedInput) {
        // 2. Scadenza superata: confronto con `receivedAt`, non con `now` (ENG-011, ENG-T20).
        if (item.input != EngineInput.Tick && isDeadlinePassed(item.receivedAt)) {
            runCycle(CycleInput.External(EngineInput.Tick), item.receivedAt, clock.now(), wallClock.nowMs())
        }
        runCycle(CycleInput.External(item.input), item.receivedAt, clock.now(), wallClock.nowMs())
    }

    private fun isDeadlinePassed(receivedAt: MonotonicInstant): Boolean {
        val at = deadline?.at ?: return false
        return (receivedAt.elapsedSince(at) ?: 0L) >= 0L
    }

    private suspend fun runCycle(input: CycleInput, receivedAt: MonotonicInstant, now: MonotonicInstant, wallClockMs: Long) {
        // 3. Controlli dell'engine su `Configure`.
        val configure = (input as? CycleInput.External)?.input as? EngineInput.Configure
        if (configure != null && needsRiskReview(configure, alarm)) {
            val record = riskReviewRejection(configure, safety, now, wallClockMs, safetyPolicy)
            finishCycle(envelope(input.kind, now, wallClockMs, safety = listOf(record)))
            return
        }
        val firstSinceLoss = configure != null && stateLost && configure.deviceId !in configuredSinceLoss

        // 4–5. Reducer, nell'ordine canonico.
        val result = reduceCycle(safety, alarm, input, receivedAt, now, wallClockMs, firstSinceLoss, safetyPolicy, alarmPolicy)
        val audit = envelope(input.kind, now, wallClockMs, result.safetyAudit, result.alarmAudit)
        if (result.clockViolation) {
            diagnostics.report(EngineDiagnostic.ClockViolation(input.kind))
            finishCycle(audit)
            return
        }
        safety = result.safety
        alarm = result.alarm
        deadline = result.deadline
        // Un primo `Configure` rifiutato non consuma `stateLost`: il successivo deve ancora aprire la sessione presunta.
        if (configure != null && firstSinceLoss && !result.safetyRejected) configuredSinceLoss += configure.deviceId

        val receiptKey = ((input as? CycleInput.External)?.input as? EngineInput.Receipt)?.receipt?.idempotencyKey
        finishCycle(audit, receiptKey)
    }

    /** Punti 6–9: commit, scadenza, effetti, snapshot. */
    private suspend fun finishCycle(audit: AuditEnvelope, settledKey: String? = null) {
        val pending = unsavedAudit + audit
        val saved = commit(StateCommit(PersistedState(PersistedState.CURRENT_SCHEMA_VERSION, safety, alarm, audit.at), pending))
        if (saved) {
            lastCommitAt = audit.at
            unsavedAudit = emptyList()
        } else {
            unsavedAudit = pending
        }
        // Si ripianifica sempre, anche se la scadenza non è cambiata: quella precedente può essere già scattata.
        val next = deadline
        if (next == null) scheduler.cancel() else scheduler.scheduleAt(next.at, next.urgency) { submit(EngineInput.Tick) }
        effects.update(alarm, localOnly = !saved, settledKey = settledKey)
        publish(degraded = !saved)
    }

    private suspend fun commit(change: StateCommit): Boolean = try {
        store.commit(change)
        true
    } catch (e: Throwable) {
        rethrowIfCancelled(e)
        diagnostics.report(EngineDiagnostic.CommitFailed(typeName(e)))
        false
    }

    private fun publish(degraded: Boolean) {
        mutableSnapshot.update { current ->
            EngineSnapshot(
                phase = current.phase,
                assessments = safety.devices.mapNotNull { (id, d) -> d.assessment?.let { id to it } }.toMap(),
                sessions = safety.devices.mapNotNull { (id, d) -> d.session?.let { id to it } }.toMap(),
                openIncidents = alarm.incidents.values
                    .filter { it.lifecycle != IncidentLifecycle.RESOLVED }
                    .sortedWith(compareByDescending<AlarmIncident> { it.level }.thenBy(INCIDENT_ORDER) { it.id }),
                persistenceDegraded = degraded,
                stateLost = stateLost,
                lastCommitAt = lastCommitAt,
            )
        }
    }

    private fun envelope(
        kind: String,
        now: MonotonicInstant,
        wallClockMs: Long,
        safety: List<SafetyAuditRecord> = emptyList(),
        alarm: List<AlarmAuditRecord> = emptyList(),
    ) = AuditEnvelope(
        processId = auditIdentity.processId,
        boot = now.boot,
        at = now,
        wallClockMs = wallClockMs,
        appVersion = auditIdentity.appVersion,
        inputKind = kind,
        safety = safety,
        alarm = alarm,
    )
}
