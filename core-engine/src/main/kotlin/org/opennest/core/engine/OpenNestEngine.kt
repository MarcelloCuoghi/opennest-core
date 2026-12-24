package org.opennest.core.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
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
import org.opennest.core.api.DeliveryStatus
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
    store: StateStore,
    private val delivery: AlertDelivery,
    private val safetyPolicy: SafetyPolicy,
    private val alarmPolicy: AlarmPolicyConfig,
    private val auditIdentity: AuditIdentity,
    private val diagnostics: EngineDiagnostics = EngineDiagnostics.NONE,
    storeTimeouts: StoreTimeouts = StoreTimeouts(),
    /** Limite di `AlertDelivery.execute` (§4.2). Valore di partenza, da confermare con misure su telefoni reali. */
    deliveryTimeoutMs: Long = 5_000,
) {
    init {
        require(isAlarmPolicyValid(alarmPolicy)) {
            "policy di allarme non valida (RFC-004 §14): servono step CRITICAL immediati, visivo e sonoro o aptico"
        }
        require(deliveryTimeoutMs > 0) { "il limite di tempo della consegna deve essere positivo" }
    }

    private val job = Job(scope.coroutineContext[Job])
    private val engineScope = scope + job
    private val queue = InputQueue(clock)
    private val effects = EffectRunner(engineScope, delivery, deliveryTimeoutMs, ::submitReceipt)
    private val storeAccess = StoreAccess(engineScope, store, clock, storeTimeouts, ::report)
    private val commitRetryMs = storeTimeouts.commitRetryMs
    private val mutableSnapshot = MutableStateFlow(EngineSnapshot.STARTING)
    private val startCalled = AtomicBoolean(false)
    private val started = CompletableDeferred<Unit>()

    // Stato della coroutine dell'engine: nessun altro lo legge o lo scrive.
    private var safety: SafetyState = SafetyState.EMPTY
    private var alarm: AlarmState = AlarmState.EMPTY
    private var lastCommitAt: MonotonicInstant? = null
    private var deadline: Deadline? = null
    private val unsavedAudit = ArrayDeque<AuditEnvelope>()
    private var discardedAudit = 0L
    private var stateLost = false

    /** `load()` non è riuscita: i dati salvati potrebbero essere validi e non si sovrascrivono (ENG-014). */
    private var storeProtected = false

    /** Dopo un commit scaduto: senza altri input lo stato resterebbe non salvato. */
    private var commitRetryTimer: Job? = null

    /** Ripiego quando `scheduleAt` lancia. */
    private var fallbackTimer: Job? = null

    /** Dopo una perdita: dispositivi il cui primo `Configure` è stato rifiutato. Finché ce ne sono, la perdita resta aperta. */
    private val rejectedSinceLoss = mutableSetOf<DeviceId>()

    val snapshot: StateFlow<EngineSnapshot> = mutableSnapshot.asStateFlow()

    init {
        // Vale anche se lo scope dell'host è cancellato o l'engine termina per un errore.
        job.invokeOnCompletion {
            markClosed(it)
            val _ = runCatching { scheduler.cancel() }
        }
    }

    /** L'engine non elabora più input: lo dichiara subito, anche se un effetto non cooperativo è ancora in volo. */
    private fun markClosed(failure: Throwable?) {
        queue.close()
        mutableSnapshot.update { it.copy(phase = EnginePhase.CLOSED) }
        if (!started.isCompleted) {
            // Mai una `CancellationException`: chi attende `start` la scambierebbe per la propria cancellazione.
            val cause = failure.takeUnless { it is CancellationException }
            started.completeExceptionally(cause ?: IllegalStateException("engine chiuso prima della fine dell'avvio"))
        }
    }

    /** Thread-safe, non blocca. Ammesso anche prima di [start]; dopo [close] l'input è ignorato. */
    fun submit(input: EngineInput) {
        if (!queue.submit(input)) report(EngineDiagnostic.InputIgnored(kindOf(input)))
    }

    /** Carica lo stato, esegue il ripristino (§5) e ritorna dopo il commit di ripristino. Una sola volta. */
    suspend fun start(previous: RecoveryGap?) {
        check(startCalled.compareAndSet(false, true)) { "engine già avviato" }
        // Prima di ogni effetto e senza dispatch: un esito emesso subito dopo `execute` non va perso (ENG-015).
        engineScope.launch(start = CoroutineStart.UNDISPATCHED) { collectUpdates() }
        val main = engineScope.launch(start = CoroutineStart.LAZY) { run(previous) }
        consumer = main // prima dell'avvio: `close()` deve sempre poterla attendere
        main.start()
        started.await()
    }

    private suspend fun run(previous: RecoveryGap?) {
        var failure: Throwable? = null
        try {
            recover(previous)
            mutableSnapshot.update { it.copy(phase = EnginePhase.RUNNING) }
            started.complete(Unit)
            while (true) {
                val item = queue.next() ?: break
                process(item)
            }
        } catch (e: Throwable) {
            failure = e
            // Un host con `supervisorScope` non vedrebbe l'eccezione: la terminazione anomala si segnala qui.
            if (e !is CancellationException) report(EngineDiagnostic.EngineTerminated(typeName(e)))
            throw e
        } finally {
            markClosed(failure)
        }
    }

    @Volatile
    private var consumer: Job? = null

    /**
     * Smette di accettare input, elabora quelli già accettati (ENG-009) e cancella gli effetti in volo: le
     * loro voci restano `QUEUED` e si rieseguono al prossimo avvio.
     */
    suspend fun close() {
        queue.close()
        try {
            consumer?.join()
        } finally {
            job.cancel() // anche se chi chiama è annullato: mai un engine che ignora gli input ma risulta attivo
        }
        job.join()
    }

    private suspend fun collectUpdates() {
        var retryMs = UPDATES_RETRY_MIN_MS
        while (true) {
            try {
                delivery.updates.collect {
                    retryMs = UPDATES_RETRY_MIN_MS
                    submitReceipt(it.idempotencyKey, it.outcome)
                }
                report(EngineDiagnostic.UpdatesFailed("completed"))
                return
            } catch (e: Throwable) {
                rethrowIfCancelled(e)
                report(EngineDiagnostic.UpdatesFailed(typeName(e)))
            }
            // Senza esiti successivi un allarme interrotto non si riemette (ENG-015): ci si iscrive di nuovo.
            delay(retryMs)
            retryMs = (retryMs * 2).coerceAtMost(UPDATES_RETRY_MAX_MS)
        }
    }

    private fun submitReceipt(idempotencyKey: String, outcome: DeliveryOutcome) {
        // `QUEUED` non è un esito: la voce tornerebbe eseguibile e ripartirebbe senza fine.
        val valid = if (outcome.status == DeliveryStatus.QUEUED) {
            DeliveryOutcome(DeliveryStatus.UNKNOWN, "invalid-outcome:QUEUED")
        } else {
            outcome
        }
        submit(EngineInput.Receipt(DeliveryReceipt(idempotencyKey, valid.status, valid.failureCode, clock.now())))
    }

    /** La diagnostica non deve mai fermare l'allarme. */
    private fun report(event: EngineDiagnostic) {
        val _ = runCatching { diagnostics.report(event) }
    }

    /** Solo audit e visualizzazione: un guasto dell'ora civile non ferma la valutazione. */
    private fun wallClockMs(): Long = try {
        wallClock.nowMs()
    } catch (e: Exception) {
        report(EngineDiagnostic.WallClockFailed(typeName(e)))
        0L
    }

    // --- Ripristino (§5) ---

    private suspend fun recover(previous: RecoveryGap?) {
        val loaded = load()
        val now = clock.now()
        val wallClockMs = wallClockMs()
        when (loaded) {
            LoadResult.Empty -> finishCycle(envelope("Recovery.Empty", now, wallClockMs))
            is LoadResult.Unreadable -> {
                stateLost = true
                report(EngineDiagnostic.StateUnreadable(loaded.schemaVersion, loaded.diagnosticRef))
                finishCycle(envelope("Recovery.Unreadable", now, wallClockMs))
            }
            is LoadResult.Loaded -> {
                safety = loaded.state.safety
                alarm = loaded.state.alarm
                lastCommitAt = loaded.state.lastCommitAt
                stateLost = loaded.state.stateLost
                val gap = previous ?: RecoveryGap(TerminationCause.UNKNOWN, null)
                runCycle(CycleInput.Recovery(gap, lastCommitAt), now, now, wallClockMs)
            }
        }
    }

    /**
     * Uno stato che non si riesce a leggere non vale mai come primo avvio. Se `load()` continua a lanciare o a
     * scadere si riparte come con `Unreadable`, ma senza commit per tutto il processo (`persistenceDegraded`): i dati
     * salvati potrebbero essere validi e contenere incidenti aperti, da ripristinare al prossimo avvio.
     */
    private suspend fun load(): LoadResult {
        repeat(LOAD_ATTEMPTS) { attempt ->
            storeAccess.load()?.let { return it }
            if (attempt < LOAD_ATTEMPTS - 1) delay(LOAD_RETRY_MS)
        }
        storeProtected = true
        return LoadResult.Unreadable(schemaVersion = null, diagnosticRef = "load-exception")
    }

    // --- Ciclo per input (§4.1) ---

    private suspend fun process(item: QueuedInput) {
        // 2. Scadenza superata: confronto con `receivedAt`, non con `now` (ENG-011, ENG-T20).
        if (item.input != EngineInput.Tick && isDeadlinePassed(item.receivedAt)) {
            runCycle(CycleInput.External(EngineInput.Tick), item.receivedAt, clock.now(), wallClockMs())
        }
        runCycle(CycleInput.External(item.input), item.receivedAt, clock.now(), wallClockMs())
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
        // Un dispositivo già configurato dopo la perdita è nello stato (ENG-T14), anche se il processo è cambiato.
        val firstSinceLoss = configure != null && stateLost &&
            configure.deviceId !in safety.devices && configure.deviceId !in safety.retiredDevices

        // 4–5. Reducer, nell'ordine canonico.
        val result = reduceCycle(safety, alarm, input, receivedAt, now, wallClockMs, firstSinceLoss, safetyPolicy, alarmPolicy)
        val audit = envelope(input.kind, now, wallClockMs, result.safetyAudit, result.alarmAudit)
        if (configure != null && firstSinceLoss) {
            // La rimozione di un dispositivo sconosciuto è rifiutata, ma non lascia nulla da monitorare.
            if (result.safetyRejected && configure.profile != null) rejectedSinceLoss += configure.deviceId
            else rejectedSinceLoss -= configure.deviceId
        }
        if (result.clockViolation) {
            report(EngineDiagnostic.ClockViolation(input.kind))
            finishCycle(audit)
            return
        }
        safety = result.safety
        alarm = result.alarm
        deadline = result.deadline
        // Nello stesso commit dell'input: un crash prima lascia la perdita aperta, mai il contrario.
        val completed = (input as? CycleInput.External)?.input == EngineInput.ConfigurationCompleted
        // Senza commit possibili (`storeProtected`) la chiusura non sarebbe mai salvata: la perdita resta dichiarata.
        if (completed && rejectedSinceLoss.isEmpty() && !storeProtected) stateLost = false

        val receiptKey = ((input as? CycleInput.External)?.input as? EngineInput.Receipt)?.receipt?.idempotencyKey
        finishCycle(audit, receiptKey)
    }

    /** Punti 6–9: commit, scadenza, effetti, snapshot. */
    private suspend fun finishCycle(audit: AuditEnvelope, settledKey: String? = null) {
        unsavedAudit += audit
        if (unsavedAudit.size > MAX_UNSAVED_AUDIT) {
            // Guasto lungo: la memoria del processo che deve suonare vale più dell'audit più vecchio.
            unsavedAudit.removeFirst()
            discardedAudit += 1
        }
        effects.announce(alarm)
        val saved = !storeProtected && commit(audit)
        if (saved) {
            lastCommitAt = audit.at
            unsavedAudit.clear()
            discardedAudit = 0
        }
        schedule(audit.at)
        effects.update(alarm, localOnly = !saved, settledKey = settledKey)
        publish(degraded = !saved)
    }

    private suspend fun commit(audit: AuditEnvelope): Boolean {
        val truncated = if (discardedAudit == 0L) emptyList() else {
            listOf(audit.copy(inputKind = "Audit.Truncated:$discardedAudit", safety = emptyList(), alarm = emptyList()))
        }
        val state = PersistedState(PersistedState.CURRENT_SCHEMA_VERSION, safety, alarm, audit.at, stateLost)
        val result = storeAccess.commit(StateCommit(state, truncated + unsavedAudit))
        commitRetryTimer?.cancel()
        if (result == CommitResult.STALLED) {
            commitRetryTimer = engineScope.launch {
                delay(commitRetryMs)
                submit(EngineInput.Tick)
            }
        }
        return result == CommitResult.SAVED
    }

    /**
     * Si ripianifica sempre, anche se la scadenza non è cambiata: quella precedente può essere già scattata.
     * Un guasto dello scheduler non deve impedire gli effetti che seguono: si ripiega su un timer del processo,
     * meno affidabile (non tiene sveglio il telefono) ma sufficiente a non perdere l'escalation in primo piano.
     */
    private fun schedule(now: MonotonicInstant) {
        fallbackTimer?.cancel()
        fallbackTimer = null
        val next = deadline
        try {
            if (next == null) scheduler.cancel() else scheduler.scheduleAt(next.at, next.urgency) { submit(EngineInput.Tick) }
        } catch (e: Exception) {
            report(EngineDiagnostic.SchedulerFailed(typeName(e)))
            if (next == null) return
            val waitMs = (next.at.elapsedSince(now) ?: 0L).coerceAtLeast(0L)
            fallbackTimer = engineScope.launch {
                delay(waitMs)
                submit(EngineInput.Tick)
            }
        }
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

    /** Parametri tecnici, non soglie di sicurezza. */
    private companion object {
        const val LOAD_ATTEMPTS = 3
        const val LOAD_RETRY_MS = 200L
        const val UPDATES_RETRY_MIN_MS = 1_000L
        const val UPDATES_RETRY_MAX_MS = 60_000L
        const val MAX_UNSAVED_AUDIT = 1_000
    }
}
