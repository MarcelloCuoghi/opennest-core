package org.opennest.integration

import org.opennest.core.alarm.AlarmUserAction
import org.opennest.core.alarm.IncidentLifecycle
import org.opennest.core.alarm.ResolutionKind
import org.opennest.core.alarm.RiskFamily
import org.opennest.core.api.AdapterEvent
import org.opennest.core.api.ClosureState
import org.opennest.core.api.DeviceObservation
import org.opennest.core.api.LinkState
import org.opennest.core.api.LoadState
import org.opennest.core.api.ObservationQuality
import org.opennest.core.api.PhoneMotion
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.PlatformCondition
import org.opennest.core.api.PlatformEvent
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.RuntimeAvailability
import org.opennest.core.api.SafetyStatus
import org.opennest.core.api.SignalValue
import org.opennest.core.engine.EngineInput

// Modello di riferimento scritto dal testo di RFC-003 e RFC-004, senza chiamare i reducer né le loro funzioni.
// Dei moduli di produzione usa solo i tipi del contratto (input, enum). Gli istanti sono millisecondi del boot
// corrente: al cambio di boot il ripristino li normalizza tutti (RFC-003 §10.3, RFC-004 §10).

/** Significato di un valore: positivo (carico, clip chiusa, allarme attivo), di fine (vuoto, aperta, inattivo). */
internal enum class Tri { POSITIVE, END, UNKNOWN }

internal data class Rec(
    val tri: Tri,
    val direct: Boolean,
    val at: Long,
    /** `null` = arrivato senza collegamento. */
    val conn: Long?,
    val connectSample: Boolean,
    val profile: String,
)

internal enum class Grace { LOSS, RECOVERY, CLEARED }

internal data class Ses(val id: String, val presumed: Boolean, val endSince: Long? = null)

/** Da quando il primario non è utilizzabile, e fino a quando i motivi restano transitori (§7.1). */
internal data class Gap(val since: Long, val until: Long)

internal data class Mark(val sequence: Long, val conn: Long?)

/** Incidente critico atteso (separazione o allarme hardware). */
internal data class Inc(
    val family: RiskFamily,
    /** Sessione dell'identità; per `HARDWARE_ALARM` non fa parte dell'identità (RFC-004 §5). */
    val session: String?,
    val lifecycle: IncidentLifecycle,
    val criticalAt: Long,
    val armedAt: Long,
    val ackAt: Long? = null,
    val emergency: Boolean = false,
) {
    fun ackValid(t: Long): Boolean = ackAt != null && t < ackAt + Limits.ACK_HOLD
    fun shouldSound(t: Long): Boolean = lifecycle == IncidentLifecycle.ACTIVE && !ackValid(t)
}

internal data class Dev(
    val id: String,
    val kind: Kind,
    val profile: String,
    val enabled: Boolean,
    val firmware: Boolean,
    val link: LinkState = LinkState.DISCONNECTED,
    val runtimeConn: Long? = null,
    val conn: Long = 0,
    val connectedSince: Long? = null,
    val lostSince: Long,
    val graceFrom: Long,
    val grace: Grace = Grace.LOSS,
    val transit: Boolean = false,
    val primary: Rec? = null,
    val alarm: Rec? = null,
    val batteryLow: Boolean = false,
    val faults: Set<PhysicalSignal> = emptySet(),
    val degraded: Set<PhysicalSignal> = emptySet(),
    val epoch: String? = null,
    val retiredEpochs: Set<String> = emptySet(),
    val marks: Map<PhysicalSignal, Mark> = emptyMap(),
    val keys: Set<String> = emptySet(),
    val session: Ses? = null,
    val nextSession: Long = 1,
    val gap: Gap? = null,
    val blind: Boolean = false,
    // allarme
    val incidents: List<Inc> = emptyList(),
    val alarmAttested: Boolean = false,
    val awaiting: Boolean = false,
    val batteryIncident: Boolean = false,
    /** Motivo di degrado già attestato: finché non cambia non c'è una nuova valutazione da segnalare (§7). */
    val attestedReason: ReasonCode? = null,
    /** Esito dell'ultima valutazione. */
    val lastVerdict: Verdict? = null,

    /** Esito non transitorio che un ripristino ha lasciato invariato: serve solo a riconoscere un difetto noto. */
    val unchangedByRecovery: Verdict? = null,
) {
    val connected: Boolean get() = link == LinkState.CONNECTED
    val research: Boolean get() = !firmware
    val primarySignal: PhysicalSignal
        get() = if (kind == Kind.PAD) PhysicalSignal.SEAT_OCCUPANCY else PhysicalSignal.RESTRAINT_CLOSURE
    val signals: Set<PhysicalSignal>
        get() = when (kind) {
            Kind.PAD -> setOf(primarySignal, PhysicalSignal.DEVICE_LOCAL_ALARM, PhysicalSignal.DEVICE_BATTERY)
            Kind.CLIP -> setOf(primarySignal)
        }
}

internal data class World(
    val devices: Map<String, Dev> = emptyMap(),
    val retired: Set<String> = emptySet(),
    val conditions: Map<PlatformCondition, Long> = emptyMap(),
    val motion: PhoneMotion = PhoneMotion.UNKNOWN,
    val motionSince: Long? = null,
    val motionConfirmedAt: Long? = null,
    val travelSince: Long? = null,
)

internal data class Verdict(val status: SafetyStatus, val reason: ReasonCode)

internal data class IncKey(val device: String, val family: RiskFamily, val session: String?)

/** Che cosa è successo nel modello durante un passo, per gli oracoli sulle transizioni. */
internal class StepEvents {
    val started = mutableListOf<String>()
    val ended = mutableMapOf<String, ReasonCode>()
    val opened = mutableListOf<IncKey>()
    val resolved = mutableMapOf<IncKey, ResolutionKind>()

    /** `Configure` rifiutato: se lo rifiuta l'engine c'è solo l'audit, senza rivalutazione (RFC-007 §4.1 punto 3). */
    var reviewRequired = false
}

internal class ReferenceModel {
    var world = World()
    var events = StepEvents()
        private set

    /** Perdita di stato in questo processo, e dispositivi il cui primo `Configure` è già stato accettato. */
    private var stateLost = false
    private var configuredSinceLoss = emptySet<String>()

    fun beginStep() {
        events = StepEvents()
    }

    // --- Avvio del processo ---

    fun startUnreadable() {
        world = World()
        stateLost = true
        configuredSinceLoss = emptySet()
    }

    /** RFC-003 §10.2–10.3 e RFC-004 §10, sullo stato [saved]; `null` = store vuoto. */
    fun startFrom(saved: World?, t: Long, sameBoot: Boolean) {
        stateLost = false
        configuredSinceLoss = emptySet()
        if (saved == null) {
            world = World()
            return
        }
        world = saved.copy(
            conditions = if (sameBoot) saved.conditions else saved.conditions.mapValues { t },
            motion = PhoneMotion.UNKNOWN,
            motionSince = null,
            motionConfirmedAt = null,
            travelSince = null,
            devices = saved.devices.mapValues { (_, d) ->
                val gap = when {
                    d.session == null -> null
                    d.gap != null && sameBoot -> d.gap
                    else -> Gap(t, t + Limits.RECOVERY_GRACE + Limits.SYNC)
                }
                d.copy(
                    link = LinkState.DISCONNECTED,
                    runtimeConn = null,
                    connectedSince = null,
                    lostSince = if (!d.connected && sameBoot) d.lostSince else t,
                    graceFrom = t,
                    grace = Grace.RECOVERY,
                    transit = false,
                    faults = emptySet(),
                    degraded = emptySet(),
                    keys = emptySet(),
                    session = d.session?.copy(endSince = null),
                    gap = gap,
                    // RFC-003 §10.2 non dice che cosa vale per un dispositivo disabilitato già «cieco»: qui il ripristino
                    // ricalcola la marcatura. Fuori sessione non apre incidenti in nessuna delle due letture.
                    blind = d.session == null && d.enabled && !d.research,
                    awaiting = true,
                    incidents = d.incidents.map { recoverIncident(it, t, sameBoot) },
                )
            },
        )
        settle(t)
        world = world.copy(
            devices = world.devices.mapValues { (id, d) ->
                val before = saved.devices.getValue(id).lastVerdict
                d.copy(unchangedByRecovery = d.lastVerdict.takeIf { it == before && !d.awaiting })
            },
        )
    }

    private fun recoverIncident(i: Inc, t: Long, sameBoot: Boolean): Inc {
        val normalized = if (sameBoot) i else i.copy(criticalAt = t, armedAt = t, ackAt = null)
        val keepsAck = normalized.lifecycle != IncidentLifecycle.ACTIVE || normalized.ackValid(t)
        return if (keepsAck) normalized else normalized.copy(armedAt = t, ackAt = null)
    }

    // --- Input ---

    fun tick(t: Long) = settle(t)

    /** Un `Tick` allo stesso istante precede l'input: se nulla era dovuto non cambia nulla (ENG-011). */
    fun accept(input: EngineInput, t: Long) {
        settle(t)
        when (input) {
            is EngineInput.FromAdapter -> when (val e = input.event) {
                is AdapterEvent.Observation -> observe(e.data, t)
                is AdapterEvent.Fault -> edit(e.deviceId.value) { d ->
                    val hit = if (e.affectedSignals.isEmpty()) d.signals else e.affectedSignals intersect d.signals
                    d.copy(faults = d.faults + hit)
                }
                is AdapterEvent.CapabilityChanged -> edit(e.deviceId.value) { d ->
                    when (e.availability) {
                        RuntimeAvailability.AVAILABLE ->
                            d.copy(faults = d.faults - e.signal, degraded = d.degraded - e.signal)
                        RuntimeAvailability.UNAVAILABLE -> d.copy(faults = d.faults + e.signal)
                        RuntimeAvailability.DEGRADED -> d.copy(degraded = d.degraded + e.signal)
                    }
                }
            }
            is EngineInput.FromPlatform -> when (val e = input.event) {
                is PlatformEvent.LinkChanged -> edit(e.deviceId.value) { linkChanged(it, e, t) }
                is PlatformEvent.ConditionsChanged -> conditionsChanged(e.conditions, t)
                is PlatformEvent.MotionChanged -> motionChanged(e.motion, t)
            }
            is EngineInput.Configure -> configure(input, t)
            is EngineInput.User -> (input.action as? AlarmUserAction.ConfirmPhysicalCheck)?.let { attest(it, t) }
            is EngineInput.Receipt, EngineInput.Tick -> Unit
        }
        settle(t)
    }

    /** Presa visione di un incidente critico, identificato dalla chiave perché il modello non numera incidenti. */
    fun acknowledge(key: IncKey, t: Long) {
        settle(t)
        edit(key.device) { d ->
            d.copy(incidents = d.incidents.map { if (keyOf(d, it) == key) it.copy(ackAt = t) else it })
        }
        settle(t)
    }

    private fun edit(id: String, change: (Dev) -> Dev) {
        val d = world.devices[id] ?: return
        world = world.copy(devices = world.devices + (id to change(d)))
    }

    /** RFC-003 §5.1. */
    private fun observe(o: DeviceObservation, t: Long) = edit(o.deviceId.value) { d ->
        val signal = o.value.signal
        if (signal !in d.signals) return@edit d
        val conn = if (d.connected) d.conn else null
        if (o.dedupKey != null && o.dedupKey in d.keys) return@edit d
        val previous = recordOf(d, signal)
        val tri = triOf(o.value)

        var ordered = d
        val bySequence = d.kind == Kind.PAD && signal != PhysicalSignal.DEVICE_BATTERY
        if (bySequence) {
            val epoch = o.deviceEpoch.orEmpty()
            val q = o.deviceSequence ?: return@edit d
            if (epoch in d.retiredEpochs) return@edit d
            if (d.epoch != null && epoch != d.epoch) {
                ordered = d.copy(retiredEpochs = d.retiredEpochs + d.epoch, marks = emptyMap())
            }
            val last = ordered.marks[signal]
            if (last != null) {
                if (q < last.sequence) return@edit d
                if (q == last.sequence && (last.conn == conn || previous?.tri != tri)) return@edit d
            }
            ordered = ordered.copy(epoch = epoch, marks = ordered.marks + (signal to Mark(q, conn)))
        }
        val record = Rec(
            tri = tri,
            direct = o.quality == ObservationQuality.DIRECT,
            at = t,
            conn = conn,
            connectSample = previous == null || previous.conn != conn,
            profile = d.profile,
        )
        val stored = when (signal) {
            d.primarySignal -> ordered.copy(primary = record)
            PhysicalSignal.DEVICE_LOCAL_ALARM -> ordered.copy(alarm = record)
            else -> ordered.copy(batteryLow = tri == Tri.POSITIVE)
        }
        stored.copy(faults = stored.faults - signal, keys = stored.keys + setOfNotNull(o.dedupKey))
    }

    private fun recordOf(d: Dev, signal: PhysicalSignal): Rec? = when (signal) {
        d.primarySignal -> d.primary
        PhysicalSignal.DEVICE_LOCAL_ALARM -> d.alarm
        else -> null
    }

    private fun triOf(value: SignalValue): Tri = when (value) {
        is SignalValue.SeatLoad -> when (value.state) {
            LoadState.LOAD_DETECTED -> Tri.POSITIVE
            LoadState.NO_LOAD -> Tri.END
            LoadState.UNKNOWN -> Tri.UNKNOWN
        }
        is SignalValue.Restraint -> when (value.state) {
            ClosureState.CLOSED -> Tri.POSITIVE
            ClosureState.OPEN -> Tri.END
            ClosureState.UNKNOWN -> Tri.UNKNOWN
        }
        is SignalValue.LocalAlarm -> if (value.active) Tri.POSITIVE else Tri.END
        is SignalValue.Battery -> if (value.low) Tri.POSITIVE else Tri.END
        else -> error("segnale non generato")
    }

    // --- Collegamento, condizioni, movimento (RFC-003 §5.2, §5.3, §5.5) ---

    private fun phase(s: LinkState): Int = when (s) {
        LinkState.CONNECTING -> 0
        LinkState.CONNECTED -> 1
        LinkState.DISCONNECTED, LinkState.UNAVAILABLE -> 2
    }

    private fun linkChanged(d: Dev, e: PlatformEvent.LinkChanged, t: Long): Dev {
        val current = d.runtimeConn
        if (current != null) {
            if (e.connectionId < current) return d
            // Stesso tentativo: conta solo un avanzamento; ripetizioni e ritorni indietro non hanno effetto.
            if (e.connectionId == current && phase(e.state) <= phase(d.link)) return d
        }
        val dropped = if (d.connected) lose(d, t) else d
        val moved = dropped.copy(link = e.state, runtimeConn = e.connectionId)
        return if (e.state == LinkState.CONNECTED) {
            moved.copy(
                conn = d.conn + 1,
                connectedSince = t,
                transit = false,
                faults = emptySet(),
                degraded = emptySet(),
                keys = emptySet(),
            )
        } else {
            moved
        }
    }

    private fun lose(d: Dev, t: Long): Dev {
        val travel = world.travelSince
        val since = d.connectedSince
        val together = contextFresh(t) && world.motion == PhoneMotion.VEHICLE_MOVING &&
            travel != null && since != null && since <= travel && t - travel >= Limits.CO_TRAVEL
        return d.copy(
            link = LinkState.DISCONNECTED, connectedSince = null, lostSince = t, graceFrom = t, grace = Grace.LOSS,
            transit = together,
        )
    }

    private fun conditionsChanged(next: Set<PlatformCondition>, t: Long) {
        val before = world
        val appeared = next - before.conditions.keys
        val localBefore = before.conditions.keys intersect LOCAL
        world = before.copy(conditions = next.associateWith { before.conditions[it] ?: t })
        world = world.copy(
            devices = world.devices.mapValues { (_, d) ->
                when {
                    d.connected && (appeared intersect LOCAL).isNotEmpty() -> lose(d, t)
                    !d.connected && localBefore.isNotEmpty() && (next intersect LOCAL).isEmpty() &&
                        isLocalLoss(d, before.conditions) -> {
                        val cleared = d.copy(graceFrom = t, grace = Grace.CLEARED)
                        cleared.copy(gap = d.gap?.copy(until = graceEnd(cleared) + Limits.SYNC))
                    }
                    else -> d
                }
            },
        )
    }

    private fun motionChanged(m: PhoneMotion, t: Long) {
        val w = world
        val wasTravelling = travelling(t)
        val travel = when (m) {
            PhoneMotion.VEHICLE_MOVING -> if (wasTravelling) w.travelSince else t
            PhoneMotion.STATIONARY -> w.travelSince
            PhoneMotion.ON_FOOT, PhoneMotion.UNKNOWN -> null
        }
        world = w.copy(
            motion = m,
            motionSince = if (m == w.motion && w.motionSince != null) w.motionSince else t,
            motionConfirmedAt = t,
            travelSince = travel,
        )
    }

    private fun contextFresh(t: Long): Boolean = world.motionConfirmedAt.let { it != null && t < it + Limits.MOTION_AGE }

    private fun travelling(t: Long): Boolean {
        if (!contextFresh(t) || world.travelSince == null) return false
        val since = world.motionSince ?: return false
        return world.motion == PhoneMotion.VEHICLE_MOVING ||
            (world.motion == PhoneMotion.STATIONARY && t < since + Limits.STOP_TOLERANCE)
    }

    // --- Configurazione e attestazione ---

    private fun configure(c: EngineInput.Configure, t: Long) {
        val id = c.deviceId.value
        val old = world.devices[id]
        val profile = c.profile
        val stops = profile == null || !c.monitoringEnabled
        if (stops && !c.riskReviewConfirmed && old != null && (old.session != null || hasOpenIncident(old))) {
            events.reviewRequired = true
            return
        }
        if (profile == null) {
            if (old == null) return
            old.session?.let { events.ended[it.id] = ReasonCode.MONITORING_DISABLED }
            old.incidents.forEach { events.resolved[keyOf(old, it)] = ResolutionKind.DEVICE_REMOVED }
            world = world.copy(devices = world.devices - id, retired = world.retired + id)
            return
        }
        if (id in world.retired) return
        val firstSinceLoss = stateLost && id !in configuredSinceLoss
        if (stateLost) configuredSinceLoss = configuredSinceLoss + id
        val kind = if (profile.primarySignal == PhysicalSignal.SEAT_OCCUPANCY) Kind.PAD else Kind.CLIP
        var d = (old ?: Dev(id, kind, "", enabled = true, firmware = true, lostSince = t, graceFrom = t)).copy(
            profile = profile.profileId.value,
            enabled = c.monitoringEnabled,
            firmware = c.firmwareSupported,
        )
        if (!d.enabled && d.session != null) {
            events.ended[d.session!!.id] = ReasonCode.MONITORING_DISABLED
            d = d.copy(session = null, gap = null)
        }
        // Stato perso: sessione presunta (§10.4).
        if (old == null && firstSinceLoss && d.enabled && !d.research) {
            d = startSession(d, presumed = true).copy(
                grace = Grace.RECOVERY,
                gap = Gap(t, t + Limits.RECOVERY_GRACE + Limits.SYNC),
            )
        }
        world = world.copy(devices = world.devices + (id to d))
    }

    /** `MONITORING_DEGRADED` esiste solo in sessione, che da sola richiede già la revisione del rischio. */
    private fun hasOpenIncident(d: Dev): Boolean = d.incidents.isNotEmpty() || d.batteryIncident

    private fun startSession(d: Dev, presumed: Boolean): Dev {
        val id = "${d.id}:s${d.nextSession}"
        events.started += id
        return d.copy(session = Ses(id, presumed), nextSession = d.nextSession + 1, blind = false, gap = null)
    }

    private fun attest(a: AlarmUserAction.ConfirmPhysicalCheck, t: Long) = edit(a.deviceId.value) { d ->
        val nearby = current(d, d.primarySignal, t) && d.primary?.tri == Tri.POSITIVE
        d.incidents.forEach { events.resolved[keyOf(d, it)] = ResolutionKind.USER_ATTESTATION }
        val attested = d.copy(
            incidents = emptyList(),
            attestedReason = verdict(d, t).reason,
            alarmAttested = d.alarmAttested || alarmActive(d, t),
        )
        if (d.session == null || nearby) {
            attested
        } else {
            events.ended[d.session.id] = ReasonCode.SESSION_ENDED_BY_ATTESTATION
            attested.copy(session = null, gap = null)
        }
    }

    // --- Validità (RFC-003 §4) ---

    private fun expires(d: Dev, signal: PhysicalSignal) = d.kind == Kind.PAD && signal != PhysicalSignal.DEVICE_BATTERY

    private fun onCurrentConnection(d: Dev, r: Rec) = d.connected && r.conn == d.conn && r.profile == d.profile

    fun current(d: Dev, signal: PhysicalSignal, t: Long): Boolean {
        val r = recordOf(d, signal) ?: return false
        return onCurrentConnection(d, r) && signal !in d.faults &&
            !(expires(d, signal) && t - r.at >= Limits.MAX_AGE)
    }

    /** §4.2. L'ordinamento dei profili sintetici è sempre verificato; la clip non ha il campione fresco. */
    fun canReduceRisk(d: Dev, signal: PhysicalSignal, t: Long): Boolean {
        val r = recordOf(d, signal) ?: return false
        return current(d, signal, t) && r.direct && signal !in d.degraded && !d.research &&
            !(r.connectSample && d.kind == Kind.CLIP)
    }

    private fun alarmActive(d: Dev, t: Long) =
        current(d, PhysicalSignal.DEVICE_LOCAL_ALARM, t) && d.alarm?.tri == Tri.POSITIVE

    private fun alarmInactive(d: Dev, t: Long) =
        canReduceRisk(d, PhysicalSignal.DEVICE_LOCAL_ALARM, t) && d.alarm?.tri == Tri.END

    private fun usable(d: Dev, t: Long) = current(d, d.primarySignal, t) && d.primary?.tri != Tri.UNKNOWN

    // --- Perdita del collegamento (RFC-003 §8.2) ---

    private fun isLocalLoss(d: Dev, conditions: Map<PlatformCondition, Long>): Boolean =
        !d.connected && conditions.any { (c, since) -> c in LOCAL && since <= d.lostSince + Limits.LINK_GRACE }

    private fun graceEnd(d: Dev): Long = when (d.grace) {
        Grace.LOSS -> d.graceFrom + Limits.LINK_GRACE
        Grace.RECOVERY -> d.graceFrom + Limits.RECOVERY_GRACE
        Grace.CLEARED -> minOf(d.graceFrom + Limits.RECOVERY_GRACE, d.lostSince + Limits.LOCAL_LOSS)
    }

    /** Stato e motivo principale attesi (tabella R0…R14). */
    fun verdict(d: Dev, t: Long): Verdict {
        fun attention(reason: ReasonCode) = Verdict(SafetyStatus.ATTENTION_REQUIRED, reason)
        val p = d.primary
        val isCurrent = current(d, d.primarySignal, t)
        if (!d.enabled) return Verdict(SafetyStatus.NOT_MONITORING, ReasonCode.MONITORING_DISABLED)
        if (d.session == null && d.research) {
            return Verdict(SafetyStatus.NOT_MONITORING, ReasonCode.PROFILE_RESEARCH_ONLY)
        }
        if (alarmActive(d, t)) return attention(ReasonCode.HARDWARE_ALARM)
        if (d.session == null) {
            return when {
                d.blind -> Verdict(SafetyStatus.MONITORING_LOST, ReasonCode.RECOVERY_GAP)
                d.connected && t - d.connectedSince!! >= Limits.SYNC && !usable(d, t) ->
                    Verdict(SafetyStatus.MONITORING_LOST, ReasonCode.SENSOR_STATE_UNKNOWN)
                d.kind == Kind.PAD && p?.tri == Tri.END && canReduceRisk(d, d.primarySignal, t) ->
                    Verdict(SafetyStatus.EMPTY_OBSERVED, ReasonCode.EMPTY_SEAT_OBSERVED)
                else -> Verdict(SafetyStatus.NOT_MONITORING, ReasonCode.NO_ACTIVE_SESSION)
            }
        }
        val beforeCap = d.gap != null && t < d.gap.until
        if (!d.connected) {
            return attention(
                when {
                    isLocalLoss(d, world.conditions) && t - d.lostSince < Limits.LOCAL_LOSS ->
                        if (PlatformCondition.TRANSPORT_PERMISSION_MISSING in localCauses(d)) {
                            ReasonCode.PERMISSION_MISSING
                        } else {
                            ReasonCode.RADIO_OFF
                        }
                    t < graceEnd(d) && beforeCap -> ReasonCode.LINK_INTERRUPTED
                    d.transit && travelling(t) -> ReasonCode.LINK_LOST_IN_TRANSIT
                    else -> ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY
                },
            )
        }
        if (d.research) return attention(ReasonCode.FIRMWARE_UNSUPPORTED)
        if (!isCurrent) {
            return attention(
                when {
                    d.primarySignal in d.faults -> ReasonCode.DEVICE_FAULT
                    p != null && onCurrentConnection(d, p) -> ReasonCode.OBSERVATION_STALE
                    t < d.connectedSince!! + Limits.SYNC && beforeCap -> ReasonCode.SYNC_PENDING
                    else -> ReasonCode.SENSOR_STATE_UNKNOWN
                },
            )
        }
        return when (p!!.tri) {
            Tri.UNKNOWN -> attention(ReasonCode.SENSOR_STATE_UNKNOWN)
            Tri.POSITIVE -> Verdict(
                SafetyStatus.MONITORING,
                if (d.kind == Kind.PAD) ReasonCode.OCCUPANCY_OBSERVED else ReasonCode.RESTRAINT_CLOSED_ONLY,
            )
            Tri.END ->
                if (canReduceRisk(d, d.primarySignal, t)) {
                    Verdict(SafetyStatus.MONITORING, ReasonCode.SESSION_END_PENDING)
                } else {
                    attention(ReasonCode.NEGATIVE_EVIDENCE_UNVERIFIED)
                }
        }
    }

    private fun localCauses(d: Dev) =
        world.conditions.filter { (c, since) -> c in LOCAL && since <= d.lostSince + Limits.LINK_GRACE }.keys

    // --- Regole temporali e di sessione, poi incidenti ---

    private fun settle(t: Long) {
        val stillTravelling = travelling(t)
        world = world.copy(
            devices = world.devices.mapValues { (_, d) ->
                val moved = if (d.transit && !stillTravelling) d.copy(transit = false) else d
                settleAlarm(settleSession(moved, t), t)
            },
        )
    }

    /** RFC-003 §7.1 (`PrimaryGap`) e §7.2 (S3, S4). */
    private fun settleSession(start: Dev, t: Long): Dev {
        var d = start
        val p = d.primary
        d.session?.let { s ->
            val ends = p?.tri == Tri.END && canReduceRisk(d, d.primarySignal, t)
            val since = if (ends) s.endSince ?: p!!.at else null
            if (since != null && t - since >= Limits.END_CONFIRM) {
                events.ended[s.id] =
                    if (d.kind == Kind.PAD) ReasonCode.SESSION_ENDED_EMPTY else ReasonCode.SESSION_ENDED_RESTRAINT_OPEN
                d = d.copy(session = null, gap = null)
            } else {
                val gap = when {
                    usable(d, t) -> null
                    d.gap != null -> d.gap
                    else -> {
                        val expired = p != null && onCurrentConnection(d, p) && d.primarySignal !in d.faults &&
                            p.tri != Tri.UNKNOWN
                        val from = if (expired) p!!.at + Limits.MAX_AGE else t
                        Gap(from, from + Limits.LINK_GRACE + Limits.SYNC)
                    }
                }
                d = d.copy(session = s.copy(endSince = since), gap = gap)
            }
        }
        val positive = p?.tri == Tri.POSITIVE && current(d, d.primarySignal, t)
        if (d.session == null && d.enabled && !d.research && positive) d = startSession(d, presumed = false)
        if (d.blind && current(d, d.primarySignal, t)) d = d.copy(blind = false)
        return d
    }

    fun keyOf(d: Dev, i: Inc) = IncKey(d.id, i.family, i.session)

    /** RFC-004 §4, §6, §8 per le famiglie critiche e per la batteria. */
    private fun settleAlarm(start: Dev, t: Long): Dev {
        var d = start
        fun resolve(kind: ResolutionKind, which: (Inc) -> Boolean) {
            d.incidents.filter(which).forEach { events.resolved[keyOf(d, it)] = kind }
            d = d.copy(incidents = d.incidents.filterNot(which))
        }
        fun change(which: (Inc) -> Boolean, how: (Inc) -> Inc) {
            d = d.copy(incidents = d.incidents.map { if (which(it)) how(it) else it })
        }
        fun raise(family: RiskFamily, session: String?, mayOpen: Boolean) {
            val same = { i: Inc -> i.family == family && (family == RiskFamily.HARDWARE_ALARM || i.session == session) }
            if (d.incidents.any(same)) {
                change({ same(it) && it.lifecycle == IncidentLifecycle.RESOLUTION_PENDING }) {
                    it.copy(lifecycle = IncidentLifecycle.ACTIVE, armedAt = t, ackAt = null)
                }
            } else if (mayOpen) {
                val i = Inc(family, session, IncidentLifecycle.ACTIVE, criticalAt = t, armedAt = t)
                events.opened += keyOf(d, i)
                d = d.copy(incidents = d.incidents + i)
            }
        }
        fun pending(which: (Inc) -> Boolean) =
            change({ which(it) && it.lifecycle == IncidentLifecycle.ACTIVE }) {
                it.copy(lifecycle = IncidentLifecycle.RESOLUTION_PENDING)
            }

        if (!d.enabled) {
            resolve(ResolutionKind.MONITORING_DISABLED) { true }
            return d.copy(batteryIncident = false, awaiting = false, lastVerdict = verdict(d, t))
        }
        val separation = { i: Inc -> i.family == RiskFamily.POSSIBLE_SEPARATION }
        val hardware = { i: Inc -> i.family == RiskFamily.HARDWARE_ALARM }

        // Fine della sessione dell'incidente.
        resolve(ResolutionKind.EVIDENCE) {
            separation(it) && events.ended[it.session] == ReasonCode.SESSION_ENDED_EMPTY
        }
        if (start.session == null && events.ended.any { (s, r) ->
                s.startsWith("${d.id}:") && r == ReasonCode.SESSION_ENDED_EMPTY
            }
        ) {
            resolve(ResolutionKind.EVIDENCE) { hardware(it) && it.lifecycle == IncidentLifecycle.RESOLUTION_PENDING }
        }
        pending { separation(it) && events.ended[it.session] == ReasonCode.SESSION_ENDED_RESTRAINT_OPEN }

        val reason = verdict(d, t).reason
        val session = d.session?.id
        // Motivi transitori: nessuna apertura e nessun cambio di ciclo di vita (RFC-004 §4).
        val transient = reason == ReasonCode.LINK_INTERRUPTED || reason == ReasonCode.SYNC_PENDING
        if (session != null) {
            if (reason == ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY) {
                raise(RiskFamily.POSSIBLE_SEPARATION, session, mayOpen = true)
            } else if (reason in BACK_AT_SEAT && canReduceRisk(d, d.primarySignal, t)) {
                pending { separation(it) && it.session == session }
            }
        }
        if (alarmActive(d, t)) {
            if (!d.alarmAttested) raise(RiskFamily.HARDWARE_ALARM, session, mayOpen = !d.research)
        } else if (alarmInactive(d, t)) {
            d = d.copy(alarmAttested = false)
            if (!transient) {
                if (session != null) pending(hardware) else resolve(ResolutionKind.EVIDENCE, hardware)
            }
        }
        if (!transient) {
            d = d.copy(awaiting = false, batteryIncident = d.batteryLow && (d.batteryIncident || !d.research))
        }

        if (d.attestedReason != null && d.attestedReason != reason) d = d.copy(attestedReason = null)
        // Il difetto noto finisce solo con un esito nuovo e non transitorio.
        if (!transient && d.unchangedByRecovery != verdict(d, t)) d = d.copy(unchangedByRecovery = null)

        // Tempo: presa visione scaduta, poi passaggio a EMERGENCY.
        change({ it.lifecycle == IncidentLifecycle.ACTIVE && it.ackAt != null && !it.ackValid(t) }) {
            it.copy(armedAt = t, ackAt = null)
        }
        change({
            it.shouldSound(t) && !d.awaiting && t >= maxOf(it.criticalAt, it.armedAt) + Limits.EMERGENCY_AFTER
        }) { it.copy(emergency = true) }
        return d.copy(lastVerdict = verdict(d, t))
    }

    companion object {
        val LOCAL = setOf(PlatformCondition.RADIO_OFF, PlatformCondition.TRANSPORT_PERMISSION_MISSING)
        private val BACK_AT_SEAT = setOf(
            ReasonCode.OCCUPANCY_OBSERVED, ReasonCode.RESTRAINT_CLOSED_ONLY, ReasonCode.SESSION_END_PENDING,
        )
    }
}
