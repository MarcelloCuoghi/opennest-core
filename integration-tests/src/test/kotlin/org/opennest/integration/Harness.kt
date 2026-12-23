package org.opennest.integration

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.opennest.core.alarm.AlarmUserAction
import org.opennest.core.api.AdapterEvent
import org.opennest.core.api.AlarmIntent
import org.opennest.core.api.AlertIntensity
import org.opennest.core.api.ClosureState
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeliveryOutcome
import org.opennest.core.api.DeliveryStatus
import org.opennest.core.api.DeviceId
import org.opennest.core.api.DeviceObservation
import org.opennest.core.api.FaultCode
import org.opennest.core.api.IncidentId
import org.opennest.core.api.IntentKind
import org.opennest.core.api.LoadState
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.PlatformEvent
import org.opennest.core.api.RecoveryGap
import org.opennest.core.api.SignalValue
import org.opennest.core.api.TerminationCause
import org.opennest.core.engine.AuditIdentity
import org.opennest.core.engine.EngineInput
import org.opennest.core.engine.EnginePhase
import org.opennest.core.engine.EngineSnapshot
import org.opennest.core.engine.LoadResult
import org.opennest.core.engine.OpenNestEngine
import org.opennest.core.engine.PersistedState
import org.opennest.core.engine.PersistedStateCodec
import org.opennest.core.engine.StateCommit
import org.opennest.testfixtures.FixedWallClock
import org.opennest.testfixtures.InMemoryStateStore
import org.opennest.testfixtures.RecordingDelivery
import org.opennest.testfixtures.VirtualClock
import org.opennest.testfixtures.VirtualScheduler

/** Violazione di un oracolo: [oracle] identifica l'invariante, [step] il passo della sequenza. */
internal class OracleViolation(val oracle: String, val step: Int, val detail: String) :
    AssertionError("[$oracle] passo $step: $detail")

/** `ALERT` richiesto su un canale e non ancora fermato, come lo vede la piattaforma finta. */
internal data class Playing(
    val key: String,
    val continuous: Boolean,
    val intensity: AlertIntensity,
    val revision: Long,
    val failedAt: Long? = null,
)

/** Stato dell'host osservabile dagli oracoli in [Oracles]. */
internal class Observed {
    lateinit var snapshot: EngineSnapshot
    var saved: PersistedState? = null
    var commitsFail = false
    var now = 0L
    val playing = mutableMapOf<Pair<String, DeliveryChannel>, Playing>()

    /** Corsie con un `execute` che non è ancora ritornato. */
    val hung = mutableSetOf<Pair<String, DeliveryChannel>>()
    val coverage = sortedMapOf<String, Int>()

    fun count(name: String, by: Int = 1) {
        coverage.merge(name, by, Int::plus)
    }
}

/**
 * Esegue una sequenza su un [OpenNestEngine] vero con le porte finte, in parallelo al [ReferenceModel], e
 * verifica gli oracoli dopo ogni passo. Tutto gira su un solo dispatcher virtuale, quindi è deterministico.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class Harness(private val ops: List<Op>) {
    private val coroutines = TestCoroutineScheduler()
    private val clock = VirtualClock("boot-1", 0)
    private val wallClock = FixedWallClock()
    private val model = ReferenceModel()
    private val observed = Observed()
    private val oracles = Oracles(model, observed)
    val trace = mutableListOf<String>()

    private var store = InMemoryStateStore()
    private lateinit var scheduler: VirtualScheduler
    private lateinit var delivery: RecordingDelivery
    private lateinit var engine: OpenNestEngine
    private lateinit var scope: CoroutineScope
    private var process = 0
    private var boot = 1
    private var step = -1
    private var hangCommit = false
    private var commits = 0

    /** Stato del modello all'ultimo commit riuscito; [savedUnreadable] finché lo store resta illeggibile. */
    private var savedWorld: World? = null
    private var savedUnreadable = false
    private var savedBoot = 0
    private var engineError: Throwable? = null
    private val executedKeys = mutableSetOf<String>()
    private var outcomes = Target.entries.associateWith { Outcome.ACCEPT }
    private val gates = mutableListOf<CompletableDeferred<Unit>>()

    // Mondo dell'host: identità, configurazione voluta, contatori dei dispositivi.
    private class Slot(val kind: Kind) {
        var generation = 1
        var setup: Setup? = null
        var connection = 0L
        var epoch = 1
        val counters = mutableMapOf<Sig, Long>()
        val last = mutableMapOf<Sig, DeviceObservation>()
        val id: String get() = "${kind.name.lowercase()}$generation"
    }

    private val slots = listOf(Slot(Kind.PAD), Slot(Kind.CLIP))
    private var keyCounter = 0L

    data class Result(val coverage: Map<String, Int>)

    val savedState: PersistedState? get() = store.saved

    private val t: Long get() = clock.now().elapsedMs

    fun run(): Result {
        startProcess(early = emptyList())
        ops.forEachIndexed { index, op ->
            step = index
            execute(op)
            trace += "$index $op ${observed.snapshot.hashCode()}"
        }
        step = ops.size
        val result = Result(observed.coverage)
        scope.cancel()
        coroutines.runCurrent()
        return result
    }

    private fun execute(op: Op) {
        observed.count("op:${op::class.simpleName}")
        when (op) {
            is Op.Advance -> advance(op)
            is Op.Commits -> {
                observed.commitsFail = op.fail
            }
            is Op.Delivery -> setOutcome(op)
            is Op.AlarmStopsByItself -> alarmStops(op.index)
            is Op.Crash -> crash(op)
            is Op.Acknowledge -> acknowledge(op.index)
            else -> submit(toInput(op), op)
        }
    }

    // --- Processo ---

    private fun startProcess(early: List<EngineInput>) {
        process++
        executedKeys.clear()
        oracles.processStarted()
        observed.playing.clear()
        observed.hung.clear()
        gates.clear()
        scheduler = VirtualScheduler(clock)
        delivery = RecordingDelivery().apply { onExecute = ::deliver }
        store.beforeCommit = ::beforeCommit
        val errors = CoroutineExceptionHandler { _, e -> engineError = e }
        scope = CoroutineScope(StandardTestDispatcher(coroutines) + Job() + errors)
        engine = OpenNestEngine(
            scope, clock, wallClock, scheduler, store, delivery, Devices.safetyPolicy, Devices.alarmPolicy,
            AuditIdentity("process-$process", "test"),
        )
        early.forEach(engine::submit)
        model.beginStep()
        if (savedUnreadable) model.startUnreadable() else model.startFrom(savedWorld, t, sameBoot = savedBoot == boot)
        val recovered = model.world
        val engine = engine
        scope.launch { engine.start(RecoveryGap(TerminationCause.CRASH, null)) }
        early.forEach { model.accept(it, t) }
        settleAndCheck(afterInput = true)
        if (early.isEmpty()) oracles.afterRecovery(step)
        observed.count("ripristini", if (recovered.devices.isEmpty()) 0 else 1)
    }

    private fun crash(op: Op.Crash) {
        op.during?.let { inner ->
            // Muore con il commit in corso: nessun effetto di quell'input (ENG-T02).
            hangCommit = true
            val before = delivery.executed.size
            if (inner is Op.Acknowledge) engine.submit(ackInput(inner.index)) else engine.submit(toInput(inner))
            coroutines.runCurrent()
            oracles.require(delivery.executed.size == before, "EFFETTO_PRIMA_DEL_COMMIT", step) {
                "eseguiti ${delivery.executed.drop(before).map { it.idempotencyKey }} con il commit in corso"
            }
            hangCommit = false
            observed.count("crash durante il commit")
        }
        scope.cancel()
        coroutines.runCurrent()
        checkEngineError()
        store.saved?.let(::checkFormat)
        if (observed.commitsFail) observed.count("crash con stato non salvato")
        if (observed.hung.isNotEmpty()) observed.count("crash con consegna in corso")
        if (op.newBoot) {
            boot++
            clock.reboot("boot-$boot")
        }
        clock.advance(op.downMs)
        if (op.unreadable) {
            store = InMemoryStateStore(LoadResult.Unreadable(schemaVersion = null, diagnosticRef = "test"))
            savedUnreadable = true
            savedWorld = null
            observed.saved = null
            oracles.forgetHistory()
            observed.count("stato illeggibile")
        }
        observed.count(if (op.newBoot) "ripristino con boot nuovo" else "ripristino nello stesso boot")
        slots.forEach { slot ->
            slot.connection = 0
            // Una rimozione non salvata è persa: il runtime ritrova il dispositivo salvato.
            val saved = savedWorld?.devices?.values?.firstOrNull { it.kind == slot.kind }
            if (saved != null) slot.generation = saved.id.drop(saved.kind.name.length).toInt()
        }
        // A ogni avvio il runtime invia un Configure per ogni dispositivo associato (RFC-007 §3).
        val configures = slots.mapIndexedNotNull { i, slot ->
            slot.setup?.let { toInput(Op.Configure(i, it, confirmed = false)) as EngineInput.Configure }
        }
        op.interruptedAfter?.let { count ->
            startProcess(early = emptyList())
            configures.take(count).forEach { submit(it, null) }
            if (model.world.stateLost) observed.count("crash con perdita di stato aperta")
            scope.cancel()
            coroutines.runCurrent()
            checkEngineError()
            clock.advance(100)
        }
        val inputs = configures + EngineInput.ConfigurationCompleted
        startProcess(early = if (op.early) inputs else emptyList())
        if (!op.early) inputs.forEach { submit(it, null) }
    }

    /** Porta l'engine a riposo, allinea il modello salvato e verifica. */
    private fun settleAndCheck(afterInput: Boolean) {
        coroutines.runCurrent()
        checkEngineError()
        observed.snapshot = engine.snapshot.value
        observed.saved = store.saved
        observed.now = t
        oracles.require(observed.snapshot.phase == EnginePhase.RUNNING, "ENGINE", step) {
            "fase ${observed.snapshot.phase}"
        }
        oracles.check(step, afterInput)
        if (oracles.takeCommitted()) {
            savedWorld = model.world
            savedBoot = boot
            savedUnreadable = false
        }
    }

    private fun checkEngineError() {
        engineError?.let { throw OracleViolation("ENGINE", step, "eccezione nell'engine: ${it.stackTraceToString()}") }
    }

    private fun submit(input: EngineInput, op: Op?) {
        model.beginStep()
        engine.submit(input)
        model.accept(input, t)
        settleAndCheck(afterInput = true)
        if (op is Op.Configure) {
            val slot = slots[op.slot]
            when {
                op.setup == Setup.REMOVED -> if (slot.id in model.world.retired) {
                    // Un DeviceId rimosso non si riusa (RFC-003 §7.1).
                    slot.generation++
                    slot.setup = null
                    slot.last.clear()
                    slot.counters.clear()
                    observed.count("rimozioni")
                }
                model.world.devices[slot.id]?.enabled == (op.setup != Setup.DISABLED) -> slot.setup = op.setup
            }
        }
    }

    // --- Tempo ---

    private fun advance(op: Op.Advance) {
        val target = t + op.ms
        if (!op.ticks) {
            clock.advance(op.ms)
            observed.count("tick mancati")
            return
        }
        var fired = 0
        while (true) {
            val at = scheduler.scheduled?.at?.elapsedMs ?: break
            if (at > target) break
            if (at > t) clock.setMs(at)
            oracles.require(++fired < 200, "SCADENZA", step) { "la scadenza $at non avanza" }
            model.beginStep()
            scheduler.fireIfDue()
            model.tick(t)
            settleAndCheck(afterInput = true)
        }
        clock.setMs(target)
        // Nessun Tick qui: se lo stato atteso è cambiato, manca una scadenza (RFC-003 §11, RFC-004 §8).
        model.tick(t)
        settleAndCheck(afterInput = false)
    }

    // --- Consegna ---

    private suspend fun deliver(intent: AlarmIntent): DeliveryOutcome {
        val key = intent.idempotencyKey
        val lane = (intent.incidentId?.value ?: intent.sessionId!!.value) to intent.channel
        val first = executedKeys.add(key)
        oracles.onExecute(intent, first, step)
        // La violazione è registrata: senza questa sospensione una riesecuzione ripetuta non finirebbe mai.
        if (!first) awaitCancellation()
        observed.count("eseguiti:${intent.kind}")
        trace += "exec $t $key"
        if (intent.kind == IntentKind.ALERT) {
            observed.playing[lane] = Playing(key, intent.continuous, intent.intensity, intent.actionRevision)
        } else if (intent.kind == IntentKind.ALERT_STOP) {
            observed.playing -= lane
        }
        val specific = when (intent.channel) {
            DeliveryChannel.LOCAL_AUDIO -> Target.AUDIO
            DeliveryChannel.SYSTEM_NOTIFICATION -> Target.NOTIFICATION
            else -> Target.ALL
        }
        val outcome = outcomes.getValue(specific)
        observed.count("consegna:$outcome")
        fun failed() {
            observed.playing[lane]?.takeIf { it.key == key }?.let { observed.playing[lane] = it.copy(failedAt = t) }
        }
        return when (outcome) {
            Outcome.ACCEPT -> RecordingDelivery.ACCEPTED
            Outcome.FAIL -> DeliveryOutcome(DeliveryStatus.FAILED, "test").also { failed() }
            Outcome.BLOCK -> DeliveryOutcome(DeliveryStatus.BLOCKED, "test").also { failed() }
            Outcome.THROW -> {
                failed()
                error("consegna fallita (iniettata)")
            }
            Outcome.HANG -> {
                val gate = CompletableDeferred<Unit>().also { gates += it }
                observed.hung += lane
                gate.await()
                observed.hung -= lane
                RecordingDelivery.ACCEPTED
            }
        }
    }

    private fun setOutcome(op: Op.Delivery) {
        outcomes = outcomes.mapValues { (target, old) ->
            if (op.target == Target.ALL || op.target == target) op.outcome else old
        }
        if (op.outcome != Outcome.HANG && gates.isNotEmpty()) {
            model.beginStep()
            gates.toList().also { gates.clear() }.forEach { it.complete(Unit) }
            coroutines.runCurrent()
            submit(EngineInput.Tick, null)
        }
    }

    private fun alarmStops(index: Int) {
        val lanes = observed.playing.filter {
            it.value.continuous && it.value.failedAt == null && it.key !in observed.hung
        }
        val lane = lanes.keys.elementAtOrNull(index % maxOf(1, lanes.size)) ?: return
        val playing = lanes.getValue(lane)
        observed.playing[lane] = playing.copy(failedAt = t)
        observed.count("allarmi interrotti da soli")
        delivery.emitUpdate(playing.key, DeliveryOutcome(DeliveryStatus.FAILED, "ended"))
        coroutines.runCurrent()
        submit(EngineInput.Tick, null)
    }

    // --- Commit ---

    private suspend fun beforeCommit(change: StateCommit) {
        if (hangCommit) awaitCancellation()
        if (observed.commitsFail) {
            observed.count("commit falliti")
            oracles.onFailedCommit()
            error("commit fallito (iniettato)")
        }
        if (commits++ % FORMAT_CHECK_EVERY == 0) checkFormat(change.state)
        oracles.onCommit(change, step)
    }

    /** Lo stato riletto dal formato salvato è identico, anche nell'ordine (RFC-007 §3). */
    private fun checkFormat(state: PersistedState) {
        val bytes = PersistedStateCodec.encode(state)
        val read = (PersistedStateCodec.decode(bytes) as? PersistedStateCodec.Decoded.Success)?.state
        oracles.require(read == state && PersistedStateCodec.encode(read).contentEquals(bytes), "FORMATO", step) {
            "lo stato riletto è diverso da quello salvato"
        }
    }

    // --- Traduzione dei passi in input ---

    private fun ackInput(index: Int): EngineInput {
        val open = observed.snapshot.openIncidents
        val id = if (open.isEmpty()) IncidentId("pad1:i999") else open[index % open.size].id
        return EngineInput.User(AlarmUserAction.Acknowledge(id))
    }

    private fun acknowledge(index: Int) {
        val open = observed.snapshot.openIncidents
        val incident = if (open.isEmpty()) null else open[index % open.size]
        val input = ackInput(index)
        model.beginStep()
        engine.submit(input)
        if (incident?.deviceId != null) {
            model.acknowledge(IncKey(incident.deviceId!!.value, incident.family, incident.sessionId?.value), t)
            observed.count("prese visione")
        } else {
            model.tick(t)
        }
        settleAndCheck(afterInput = true)
    }

    private fun toInput(op: Op): EngineInput = when (op) {
        is Op.Configure -> {
            val slot = slots[op.slot]
            EngineInput.Configure(
                deviceId = DeviceId(slot.id),
                profile = when {
                    op.setup == Setup.REMOVED -> null
                    slot.kind == Kind.CLIP -> Devices.clip
                    op.setup == Setup.ALT_PROFILE -> Devices.padAlt
                    else -> Devices.pad
                },
                monitoringEnabled = op.setup != Setup.DISABLED && op.setup != Setup.REMOVED,
                firmwareSupported = op.setup != Setup.FIRMWARE_UNSUPPORTED,
                riskReviewConfirmed = op.confirmed,
            )
        }
        is Op.Link -> {
            val slot = slots[op.slot]
            val id = when (op.id) {
                ConnId.NEW -> ++slot.connection
                ConnId.SAME -> slot.connection
                ConnId.OLD -> slot.connection - 1
            }
            EngineInput.FromPlatform(PlatformEvent.LinkChanged(DeviceId(slot.id), op.state, op.cause, id))
        }
        is Op.Observe -> EngineInput.FromAdapter(AdapterEvent.Observation(observation(op)))
        is Op.Fault -> EngineInput.FromAdapter(
            AdapterEvent.Fault(
                DeviceId(slots[op.slot].id), FaultCode.SENSOR_ERROR,
                setOfNotNull(op.signal?.let { signalOf(slots[op.slot], it) }), recoverable = true,
            ),
        )
        is Op.Capability -> EngineInput.FromAdapter(
            AdapterEvent.CapabilityChanged(
                DeviceId(slots[op.slot].id), signalOf(slots[op.slot], op.signal), op.availability,
            ),
        )
        is Op.Conditions -> EngineInput.FromPlatform(PlatformEvent.ConditionsChanged(op.present))
        is Op.Motion -> EngineInput.FromPlatform(PlatformEvent.MotionChanged(op.motion))
        is Op.ConfirmPhysicalCheck ->
            EngineInput.User(AlarmUserAction.ConfirmPhysicalCheck(DeviceId(slots[op.slot].id)))
        else -> error("$op non è un input")
    }

    /** La clip ha solo il primario. */
    private fun signalOf(slot: Slot, signal: Sig): PhysicalSignal = when {
        slot.kind == Kind.CLIP -> PhysicalSignal.RESTRAINT_CLOSURE
        signal == Sig.PRIMARY -> PhysicalSignal.SEAT_OCCUPANCY
        signal == Sig.ALARM -> PhysicalSignal.DEVICE_LOCAL_ALARM
        else -> PhysicalSignal.DEVICE_BATTERY
    }

    private fun observation(op: Op.Observe): DeviceObservation {
        val slot = slots[op.slot]
        val signal = if (slot.kind == Kind.CLIP) Sig.PRIMARY else op.signal
        val last = slot.last[signal]
        if (op.seq == Seq.DUPLICATE && last != null) {
            observed.count("duplicati")
            return last
        }
        val value = when {
            slot.kind == Kind.CLIP -> SignalValue.Restraint(
                when (op.value) {
                    Tri.POSITIVE -> ClosureState.CLOSED
                    Tri.END -> ClosureState.OPEN
                    Tri.UNKNOWN -> ClosureState.UNKNOWN
                },
            )
            signal == Sig.PRIMARY -> SignalValue.SeatLoad(
                when (op.value) {
                    Tri.POSITIVE -> LoadState.LOAD_DETECTED
                    Tri.END -> LoadState.NO_LOAD
                    Tri.UNKNOWN -> LoadState.UNKNOWN
                },
            )
            signal == Sig.ALARM -> SignalValue.LocalAlarm(op.value == Tri.POSITIVE)
            else -> SignalValue.Battery(low = op.value == Tri.POSITIVE, percent = null)
        }
        val bySequence = slot.kind == Kind.PAD && signal != Sig.BATTERY
        val counter = slot.counters[signal] ?: 0L
        var epoch = slot.epoch
        val sequence = when (op.seq) {
            Seq.OLD -> (counter - 1).coerceAtLeast(0)
            Seq.SAME_SEQUENCE_NEW_KEY -> counter
            Seq.RETIRED_EPOCH -> (counter + 1).also { if (epoch > 1) epoch-- }
            Seq.NEW_EPOCH -> {
                if (bySequence) {
                    slot.epoch++
                    slot.counters.clear()
                }
                epoch = slot.epoch
                1L
            }
            Seq.NEXT, Seq.DUPLICATE -> counter + 1
        }
        observed.count("sequenza:${op.seq}")
        if (epoch == slot.epoch) slot.counters[signal] = maxOf(slot.counters[signal] ?: 0L, sequence)
        val observation = DeviceObservation(
            deviceId = DeviceId(slot.id),
            value = value,
            quality = op.quality,
            deviceSequence = sequence.takeIf { bySequence },
            deviceEpoch = "e$epoch".takeIf { bySequence },
            dedupKey = "k${++keyCounter}",
            deviceTimestamp = null,
        )
        if (epoch == slot.epoch) slot.last[signal] = observation
        return observation
    }

    private companion object {
        /** La conversione costa più del resto del passo: si controlla a campione, e sempre dopo un crash. */
        const val FORMAT_CHECK_EVERY = 10
    }
}
