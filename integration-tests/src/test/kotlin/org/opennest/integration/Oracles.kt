package org.opennest.integration

import org.opennest.core.alarm.AlarmIncident
import org.opennest.core.alarm.IncidentLifecycle
import org.opennest.core.alarm.RiskFamily
import org.opennest.core.api.AlarmIntent
import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.AlertIntensity
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeliveryStatus
import org.opennest.core.api.IntentKind
import org.opennest.core.api.PlatformCondition
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.SafetyStatus
import org.opennest.core.engine.PersistedState
import org.opennest.core.engine.StateCommit

/**
 * Oracoli sugli output osservabili: snapshot, commit nello store, intenti eseguiti. Il nome dell'oracolo compare
 * nel messaggio di errore; tra parentesi, nei commenti, l'invariante o il requisito verificato.
 */
internal class Oracles(private val model: ReferenceModel, private val observed: Observed) {
    private var last: PersistedState? = null
    private var lastCommitFailed = false
    private var previousCritical = emptySet<String>()
    private var previousEnded = emptyMap<String, ReasonCode>()
    private val maxIntensity = mutableMapOf<Triple<String, DeliveryChannel, Long>, AlertIntensity>()

    /**
     * Violazioni rilevate dentro le porte: lì un'eccezione diventerebbe un guasto della porta, che l'engine
     * gestisce. Si rilanciano alla verifica successiva.
     */
    private var deferred: OracleViolation? = null

    /** Commit riusciti dall'ultima chiamata a [takeCommitted]. */
    private var committed = false

    fun takeCommitted(): Boolean = committed.also { committed = false }

    fun require(condition: Boolean, oracle: String, step: Int, detail: () -> String) {
        if (!condition) throw OracleViolation(oracle, step, detail())
    }

    private fun defer(condition: Boolean, oracle: String, step: Int, detail: () -> String) {
        if (!condition && deferred == null) deferred = OracleViolation(oracle, step, detail())
    }

    /** Con il processo finisce ogni suono: l'intensità riparte. */
    fun processStarted() = maxIntensity.clear()

    /** Lo store è stato sostituito da uno illeggibile: la storia precedente non è più confrontabile. */
    fun forgetHistory() {
        last = null
        previousCritical = emptySet()
    }

    // --- Dopo ogni passo ---

    /** [afterInput] falso = solo il tempo è avanzato, senza input: non ci sono transizioni da cercare. */
    fun check(step: Int, afterInput: Boolean) {
        deferred?.let { throw it }
        val snapshot = observed.snapshot
        persistence(step)
        require(snapshot.assessments.keys.map { it.value }.toSet() == model.world.devices.keys, "DISPOSITIVI", step) {
            "engine ${snapshot.assessments.keys}, attesi ${model.world.devices.keys}"
        }
        model.world.devices.values.forEach { device(it, step) }
        criticalIncidents(step)
        if (afterInput) transitions(step)
        sound(step)
        otherIncidents(step)
        if (!lastCommitFailed && observed.hung.isEmpty()) {
            // Ogni voce eseguibile è stata eseguita e la sua ricevuta è salvata (ENG-004, ENG-012).
            val waiting = observed.saved?.alarm?.outbox?.values.orEmpty()
                .filter { it.status == DeliveryStatus.QUEUED && !it.obsolete }
            require(waiting.isEmpty(), "EFFETTO_MANCANTE", step) { "in attesa ${waiting.map { it.intent.idempotencyKey }}" }
        }
        if (!model.events.reviewRequired) previousEnded = model.events.ended.toMap()
        coverage()
    }

    /** INV-005/OBS-006: subito dopo un ripristino nulla è rassicurante. */
    fun afterRecovery(step: Int) {
        val reassuring = observed.snapshot.assessments.values.filter {
            it.status == SafetyStatus.EMPTY_OBSERVED || it.status == SafetyStatus.MONITORING || it.primaryCanReduceRisk
        }
        require(reassuring.isEmpty(), "RIPRISTINO_RASSICURANTE", step) { "$reassuring" }
    }

    /** ENG-008, ENG-013. */
    private fun persistence(step: Int) {
        val snapshot = observed.snapshot
        require(snapshot.persistenceDegraded == lastCommitFailed, "PERSISTENZA_DEGRADATA", step) {
            "persistenceDegraded = ${snapshot.persistenceDegraded}, ultimo commit fallito = $lastCommitFailed"
        }
        if (lastCommitFailed) return
        val saved = observed.saved ?: return
        val assessments = saved.safety.devices.mapValues { it.value.assessment }
        val sessions = saved.safety.devices.mapNotNull { (id, d) -> d.session?.let { id to it } }.toMap()
        val open = saved.alarm.incidents.values.filter { it.lifecycle != IncidentLifecycle.RESOLVED }.toSet()
        require(
            snapshot.assessments == assessments && snapshot.sessions == sessions &&
                snapshot.openIncidents.toSet() == open && snapshot.lastCommitAt == saved.lastCommitAt,
            "SNAPSHOT_NON_SALVATO", step,
        ) { "lo snapshot non coincide con lo stato salvato" }
    }

    private fun device(d: Dev, step: Int) {
        val t = observed.now
        val assessment = observed.snapshot.assessments.entries.single { it.key.value == d.id }.value
        val session = observed.snapshot.sessions.entries.firstOrNull { it.key.value == d.id }?.value

        // INV-001…004: vuoto osservato solo con NO_LOAD diretto e corrente sulla connessione attuale.
        if (assessment.status == SafetyStatus.EMPTY_OBSERVED) {
            require(
                d.kind == Kind.PAD && d.connected && d.session == null && d.primary?.tri == Tri.END &&
                    model.canReduceRisk(d, d.primarySignal, t),
                "EMPTY_SENZA_EVIDENZA", step,
            ) { "$d" }
        }
        // INV-008, INV-010, OBS-012: la sessione c'è se e solo se è iniziata e non è finita per una causa ammessa.
        require(session?.sessionId?.value == d.session?.id, if (session == null) "SESSIONE_CHIUSA" else "SESSIONE_INATTESA", step) {
            "${d.id}: engine ${session?.sessionId}, attesa ${d.session}"
        }
        require(assessment.sessionId == session?.sessionId, "SESSIONE_VALUTAZIONE", step) { "$assessment" }
        if (session != null) {
            require(
                assessment.status == SafetyStatus.ATTENTION_REQUIRED || assessment.status == SafetyStatus.MONITORING,
                "SESSIONE_NON_SORVEGLIATA", step,
            ) { "$assessment" }
        }
        // Tabella R0…R14. Il motivo di fine sessione vale solo nell'input che la chiude (R14).
        val expected = model.verdict(d, t)
        val ended = model.events.ended + if (model.events.reviewRequired) previousEnded else emptyMap()
        val endedNow = ended.any { (s, r) -> s.startsWith("${d.id}:") && r == assessment.primaryReason }
        val justEnded = endedNow && expected.reason == ReasonCode.NO_ACTIVE_SESSION
        val reason = if (justEnded) expected.reason else assessment.primaryReason
        require(assessment.status == expected.status && reason == expected.reason, "VERDETTO", step) {
            "${d.id}: engine ${assessment.status}/${assessment.primaryReason}, atteso ${expected.status}/${expected.reason}; $d"
        }
        require(assessment.primaryReason in assessment.reasons, "MOTIVI", step) { "$assessment" }
        // Uno stato UNKNOWN non riduce mai il rischio: lettura prudente di §4.2, che non lo esclude in modo esplicito.
        val canReduce = d.primary?.tri != Tri.UNKNOWN && model.canReduceRisk(d, d.primarySignal, t)
        require(assessment.primaryCanReduceRisk == canReduce, "RIDUZIONE_RISCHIO", step) {
            "$assessment; $d"
        }
    }

    // --- Incidenti ---

    private fun critical(i: AlarmIncident) = i.family == RiskFamily.POSSIBLE_SEPARATION ||
        i.family == RiskFamily.HARDWARE_ALARM || i.family == RiskFamily.CONFIRMED_SEPARATION

    private fun criticalIncidents(step: Int) {
        val actual = observed.snapshot.openIncidents.filter(::critical)
            .associateBy { IncKey(it.deviceId!!.value, it.family, it.sessionId?.value) }
        val expected = model.world.devices.values.flatMap { d -> d.incidents.map { model.keyOf(d, it) to it } }.toMap()
        // SAF-007, INV-009: nessun incidente critico manca o si risolve senza una causa ammessa.
        require(actual.keys.containsAll(expected.keys), "CRITICO_MANCANTE", step) {
            "mancano ${expected - actual.keys}; aperti ${actual.keys}"
        }
        require(expected.keys.containsAll(actual.keys), "CRITICO_INATTESO", step) { "inattesi ${actual.keys - expected.keys}" }
        for ((key, incident) in actual) {
            val i = expected.getValue(key)
            // §6 riporta ad ACTIVE un allarme hardware di nuovo attivo senza condizioni sulla classe.
            val research = key.family == RiskFamily.HARDWARE_ALARM && model.world.devices.getValue(key.device).research &&
                i.lifecycle == IncidentLifecycle.ACTIVE
            val oracle = if (research) KnownViolation.SILENT_HARDWARE_RETURN else "CICLO_DI_VITA"
            require(incident.lifecycle == i.lifecycle, oracle, step) { "$key: ${incident.lifecycle}, atteso $i" }
            val level = if (i.emergency) AlarmLevel.EMERGENCY else AlarmLevel.CRITICAL
            val stuck = model.world.devices.getValue(key.device).unchangedByRecovery != null
            require(incident.level == level, if (stuck) KnownViolation.STUCK_AFTER_RECOVERY else "LIVELLO", step) {
                "$key: ${incident.level}, atteso $level a ${observed.now}; $i; ${model.world.devices[key.device]}"
            }
        }
    }

    /** Aperture, risoluzioni e conferme di sessione di questo passo, anche se già superate a fine passo. */
    private fun transitions(step: Int) {
        val events = model.events
        if (lastCommitFailed) return
        val alarm = observed.saved?.alarm ?: return
        fun find(key: IncKey) = alarm.incidents.values.filter {
            it.deviceId?.value == key.device && it.family == key.family && it.sessionId?.value == key.session
        }
        for (key in events.opened) {
            // ENG-011: una scadenza superata lascia comunque la sua transizione.
            require(find(key).any { it.openedAt.elapsedMs == observed.now }, "TRANSIZIONE_SALTATA", step) { "$key" }
        }
        for ((key, kind) in events.resolved) {
            require(
                find(key).any { it.resolution?.kind == kind && it.resolution?.at?.elapsedMs == observed.now },
                "RISOLUZIONE", step,
            ) { "$key: attesa $kind, trovate ${find(key).map { it.resolution }}" }
        }
        for (session in events.started) {
            // ALM-013.
            val keys = listOf("SYSTEM_NOTIFICATION", "VIBRATION").map { "v1/S:$session/1/$it/-" }
            require(alarm.outbox.keys.containsAll(keys), "CONFERMA_SESSIONE", step) { "manca una voce tra $keys" }
        }
    }

    /** INV-012, ALM-016, ALM-017, ALM-020: suono o vibrazione richiesti se e solo se servono. */
    private fun sound(step: Int) {
        val t = observed.now
        val open = observed.snapshot.openIncidents.associateBy { it.id.value }
        for (d in model.world.devices.values) {
            for (i in d.incidents) {
                val key = model.keyOf(d, i)
                val incident = open.values.single {
                    critical(it) && IncKey(it.deviceId!!.value, it.family, it.sessionId?.value) == key
                }
                for (channel in listOf(DeliveryChannel.LOCAL_AUDIO, DeliveryChannel.VIBRATION)) {
                    val lane = incident.id.value to channel
                    if (lane in observed.hung) continue
                    val playing = observed.playing[lane]
                    if (!i.shouldSound(t)) {
                        require(playing == null, "SUONO_NON_FERMATO", step) { "$lane: $playing; $i" }
                        continue
                    }
                    val alive = playing != null && playing.continuous && playing.revision == incident.actionRevision &&
                        (playing.failedAt == null || t < playing.failedAt + Limits.RETRY)
                    require(alive, "SILENZIO", step) { "$lane a $t: $playing; $i; revisione ${incident.actionRevision}" }
                    val base = maxOf(i.criticalAt, i.armedAt)
                    val minimum = when {
                        i.emergency -> AlertIntensity.MAX
                        channel == DeliveryChannel.LOCAL_AUDIO && !d.awaiting && t >= base + Limits.SECOND_STEP ->
                            AlertIntensity.HIGH
                        else -> AlertIntensity.NORMAL
                    }
                    val oracle = if (d.unchangedByRecovery != null) KnownViolation.STUCK_AFTER_RECOVERY else "INTENSITA"
                    require(playing!!.intensity >= minimum, oracle, step) { "$lane: $playing, attesa $minimum" }
                }
            }
        }
        // Un incidente risolto non lascia nulla in corso, nemmeno la notifica (RFC-004 §9).
        val orphan = observed.playing.filter { (lane, playing) ->
            // Una vibrazione breve finisce da sola: solo gli avvisi continui e le notifiche hanno uno stop.
            val stays = playing.continuous || lane.second !in SHORT
            stays && lane.first !in open && lane !in observed.hung
        }
        require(orphan.isEmpty(), "AVVISO_ORFANO", step) { "$orphan" }
    }

    private fun otherIncidents(step: Int) {
        val open = observed.snapshot.openIncidents
        for (d in model.world.devices.values) {
            val mine = open.filter { it.deviceId?.value == d.id }
            val degraded = mine.filter { it.family == RiskFamily.MONITORING_DEGRADED }
            val activeCritical = mine.any { critical(it) && it.lifecycle == IncidentLifecycle.ACTIVE }
            val reason = model.verdict(d, observed.now).reason
            if (d.session != null && reason in DEGRADED && reason != d.attestedReason) {
                // SAF-007: durante una sessione il monitoraggio compromesso è sempre dichiarato.
                val afterHardware = d.incidents.any { it.lifecycle == IncidentLifecycle.RESOLUTION_PENDING }
                val oracle = if (afterHardware) KnownViolation.DEGRADED_AFTER_HARDWARE else "DEGRADO_NON_DICHIARATO"
                require(degraded.isNotEmpty() || activeCritical, oracle, step) { "${d.id}: $reason, $mine" }
            }
            require(degraded.isEmpty() || (d.session != null && !activeCritical), "DEGRADO_INATTESO", step) { "${d.id}: $mine" }
            require(mine.any { it.family == RiskFamily.DEVICE_BATTERY_LOW } == d.batteryIncident, "BATTERIA", step) {
                "${d.id}: $mine; $d"
            }
        }
        val path = open.filter { it.family == RiskFamily.ALERT_PATH_COMPROMISED }
        val blocked = model.world.conditions.keys.any { it in ALERT_PATH }
        // Una valutazione transitoria non apre incidenti (RFC-004 §4): una sessione presunta che nasce con
        // LINK_INTERRUPTED segnala il percorso bloccato solo alla fine della grazia.
        val inSession = model.world.devices.values.any {
            it.session != null && model.verdict(it, observed.now).reason !in TRANSIENT
        }
        require(!(blocked && inSession) || path.size == 1, "PERCORSO_AVVISI", step) { "$path" }
        require(path.all { it.level == AlarmLevel.WARNING }, "PERCORSO_AVVISI", step) { "$path" }
        // Identità uniche (RFC-004 §5).
        val identities = open.map { i ->
            val anySession = i.family == RiskFamily.HARDWARE_ALARM || i.family == RiskFamily.DEVICE_BATTERY_LOW
            Triple(i.deviceId, i.family, i.sessionId.takeUnless { anySession })
        }
        require(identities.toSet().size == identities.size, "IDENTITA_DOPPIA", step) { "$identities" }
    }

    // --- Dentro le porte ---

    fun onFailedCommit() {
        lastCommitFailed = true
    }

    /** Continuità tra due commit riusciti: revisioni, incidenti e outbox (INV-006, ALM-001…005, RFC-004 §10). */
    fun onCommit(change: StateCommit, step: Int) {
        val previous = last
        val next = change.state
        lastCommitFailed = false
        committed = true
        last = next
        outboxRules(next, step)
        if (previous == null) return
        val single = change.audit.size == 1
        for ((id, before) in previous.safety.devices) {
            val a = before.assessment ?: continue
            val b = next.safety.devices[id]?.assessment ?: continue
            val same = a.copy(revision = b.revision, evaluatedAt = b.evaluatedAt) == b
            val delta = b.revision - a.revision
            val coherent = if (single) delta == (if (same) 0L else 1L) else delta >= 0 && (same || delta > 0)
            defer(coherent && (delta != 0L || a.evaluatedAt == b.evaluatedAt), "REVISIONE", step) { "$a -> $b" }
        }
        for ((id, a) in previous.alarm.incidents) {
            val b = next.alarm.incidents[id]
            if (b == null) {
                defer(a.lifecycle == IncidentLifecycle.RESOLVED, "INCIDENTE_PERSO", step) { "$a" }
                continue
            }
            val resolvedForever = a.lifecycle != IncidentLifecycle.RESOLVED || b == a
            defer(resolvedForever && b.level >= a.level, "INCIDENTE_REGREDITO", step) { "$a -> $b" }
            defer(b.actionRevision >= a.actionRevision && b.intentSeq >= a.intentSeq, "SEQUENZA_INCIDENTE", step) { "$a -> $b" }
        }
        val kept = next.alarm.outbox.keys.filter { it in previous.alarm.outbox }
        defer(kept == previous.alarm.outbox.keys.filter { it in next.alarm.outbox }, "OUTBOX_ORDINE", step) { "$kept" }
        for ((key, a) in previous.alarm.outbox) {
            val b = next.alarm.outbox[key]
            if (b == null) {
                val owner = a.intent.incidentId?.let { next.alarm.incidents[it] }
                val open = owner != null && owner.lifecycle != IncidentLifecycle.RESOLVED
                defer(!(a.status == DeliveryStatus.QUEUED && open), "OUTBOX_PERSA", step) { "$a" }
                continue
            }
            val forward = (a.status == DeliveryStatus.QUEUED || b.status != DeliveryStatus.QUEUED) &&
                (!a.obsolete || b.obsolete) && a.intent == b.intent && b.receipts.size >= a.receipts.size
            defer(forward, "OUTBOX_REGREDITA", step) { "$a -> $b" }
        }
    }

    private fun outboxRules(state: PersistedState, step: Int) {
        for ((key, entry) in state.alarm.outbox) {
            val i = entry.intent
            val scope = i.incidentId?.let { "I:${it.value}" } ?: "S:${i.sessionId?.value}"
            defer(key == "v1/$scope/${i.intentSeq}/${i.channel}/-", "CHIAVE", step) { "$key per $i" }
            val owner = i.incidentId?.let { state.alarm.incidents[it] } ?: continue
            defer(i.intentSeq <= owner.intentSeq && i.actionRevision <= owner.actionRevision, "OUTBOX_INCOERENTE", step) {
                "$entry; $owner"
            }
            if (entry.status == DeliveryStatus.QUEUED && !entry.obsolete) {
                val stale = i.actionRevision < owner.actionRevision ||
                    (owner.lifecycle == IncidentLifecycle.RESOLVED && i.kind != IntentKind.ALERT_STOP)
                defer(!stale, "OBSOLESCENZA", step) { "$entry; $owner" }
            }
        }
    }

    /** ENG-003, ENG-004, ENG-006, ALM-021. */
    fun onExecute(intent: AlarmIntent, firstInProcess: Boolean, step: Int) {
        val key = intent.idempotencyKey
        defer(firstInProcess, "ESECUZIONE_DOPPIA", step) { key }
        defer(intent.channel != DeliveryChannel.REMOTE_MESSAGE, "INVIO_REMOTO", step) { key }
        if (!lastCommitFailed) {
            val entry = last?.alarm?.outbox?.get(key)
            defer(entry != null && entry.status == DeliveryStatus.QUEUED && !entry.obsolete, "EFFETTO_NON_SALVATO", step) {
                "$key: nello store $entry"
            }
        }
        val incident = intent.incidentId
        if (intent.kind == IntentKind.ALERT && intent.continuous && incident != null) {
            val slot = Triple(incident.value, intent.channel, intent.actionRevision)
            val before = maxIntensity[slot]
            defer(before == null || intent.intensity >= before, "INTENSITA_DECRESCENTE", step) { "$key: $before -> $intent" }
            maxIntensity[slot] = intent.intensity
        }
    }

    // --- Copertura ---

    private fun coverage() {
        observed.snapshot.assessments.values.forEach { observed.count("motivo:${it.primaryReason}") }
        val critical = observed.snapshot.openIncidents.filter(::critical)
        val keys = critical.map { "${it.id.value}/${it.level}/${it.lifecycle}" }.toSet()
        (keys - previousCritical).forEach { observed.count("critico:${it.substringAfter('/')}") }
        previousCritical = keys
        observed.count("sessioni aperte", model.events.started.size)
        model.events.ended.values.forEach { observed.count("fine:$it") }
        model.events.resolved.values.forEach { observed.count("risoluzione:$it") }
        if (lastCommitFailed && critical.isNotEmpty()) observed.count("critico con persistenza degradata")
    }

    private companion object {
        /** Motivi scatenanti di `MONITORING_DEGRADED` (RFC-004 §4). */
        val DEGRADED = setOf(
            ReasonCode.RADIO_OFF, ReasonCode.PERMISSION_MISSING, ReasonCode.SENSOR_STATE_UNKNOWN,
            ReasonCode.OBSERVATION_STALE, ReasonCode.DEVICE_FAULT, ReasonCode.NEGATIVE_EVIDENCE_UNVERIFIED,
            ReasonCode.FIRMWARE_UNSUPPORTED, ReasonCode.PROFILE_RESEARCH_ONLY, ReasonCode.LINK_LOST_IN_TRANSIT,
        )
        val TRANSIENT = setOf(ReasonCode.LINK_INTERRUPTED, ReasonCode.SYNC_PENDING)
        val SHORT = setOf(DeliveryChannel.LOCAL_AUDIO, DeliveryChannel.VIBRATION)
        val ALERT_PATH = setOf(
            PlatformCondition.ALERT_PERMISSION_MISSING, PlatformCondition.ALERT_CHANNEL_BLOCKED,
            PlatformCondition.BACKGROUND_EXECUTION_RESTRICTED,
        )
    }
}
