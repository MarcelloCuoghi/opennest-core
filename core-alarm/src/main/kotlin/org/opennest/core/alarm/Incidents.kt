package org.opennest.core.alarm

import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.IntentKind
import org.opennest.core.api.LocalAlarmView
import org.opennest.core.api.MonitoringClass
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.SafetyStatus
import org.opennest.core.api.SessionEvent

/** Risultato di un passo del reducer: nuovo stato, emissioni richieste e audit. */
internal data class AlarmStep(
    val state: AlarmState,
    val emissions: List<Emission> = emptyList(),
    val rejected: AlarmRejectReason? = null,
    val audit: List<AlarmAuditRecord> = emptyList(),
)

private val TRANSIENT_REASONS = setOf(ReasonCode.LINK_INTERRUPTED, ReasonCode.SYNC_PENDING)

/** Motivi scatenanti di `MONITORING_DEGRADED` (RFC-004 §4). */
private val DEGRADING_REASONS = setOf(
    ReasonCode.RADIO_OFF, ReasonCode.PERMISSION_MISSING, ReasonCode.SENSOR_STATE_UNKNOWN,
    ReasonCode.OBSERVATION_STALE, ReasonCode.DEVICE_FAULT, ReasonCode.NEGATIVE_EVIDENCE_UNVERIFIED,
    ReasonCode.FIRMWARE_UNSUPPORTED, ReasonCode.PROFILE_RESEARCH_ONLY, ReasonCode.LINK_LOST_IN_TRANSIT,
)

/** Motivi principali che riducono il rischio di una separazione (RFC-004 §6). */
private val SEPARATION_REDUCING_REASONS = setOf(
    ReasonCode.OCCUPANCY_OBSERVED, ReasonCode.RESTRAINT_CLOSED_ONLY, ReasonCode.SESSION_END_PENDING,
)

/**
 * Valutazione cambiata (RFC-004 §4–§6, §13 passo 1). In quest'ordine: risoluzioni per disattivazione;
 * aperture e ritorni ad `ACTIVE` (con la sostituzione dei `MONITORING_DEGRADED`, che prevale sulla loro
 * risoluzione per evidenza); aggiornamenti e altre transizioni di ciclo di vita. Gestisce anche
 * `SessionEvent` (conferma di sessione `SESSION_CONFIRMATION`, `openSessionId`, `confirmedSessions`),
 * `localAlarmAttested`, il contesto del dispositivo e le emissioni della tabella §9
 * (apertura/riarmo li emette l'escalation: qui `ALERT_UPDATE`, `ALERT_STOP`, `SESSION_CONFIRMATION`).
 *
 * Scelte prudenti (SAF-007) su punti non dettagliati dalla RFC:
 * - la sessione aperta è quella della valutazione, se non terminata da un `Ended` della stessa chiamata,
 *   altrimenti l'ultimo `Started` non terminato;
 * - un `Started` terminato nella stessa chiamata non produce `SESSION_CONFIRMATION`;
 * - una valutazione transitoria aggiorna solo il contesto: non apre né cambia il ciclo di vita.
 */
internal fun applyAssessment(
    state: AlarmState,
    input: AlarmInput.AssessmentChanged,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
): AlarmStep {
    val w = IncidentWork(state, now, wallClockMs, policy)
    val a = input.assessment
    val dev = a.deviceId
    val events = input.sessionEvents.filter { it.deviceId == dev }
    val prev = state.devices[dev]
    val transient = a.primaryReason in TRANSIENT_REASONS

    // --- contesto del dispositivo e conferma di sessione ---
    val ended = events.filterIsInstance<SessionEvent.Ended>()
    val endedIds = ended.map { it.sessionId }.toSet()
    val started = events.filterIsInstance<SessionEvent.Started>().filter { it.sessionId !in endedIds }
    val openSession = a.sessionId?.takeIf { it !in endedIds } ?: started.lastOrNull()?.sessionId
    val alreadyConfirmed = prev?.confirmedSessions ?: emptySet()
    val toConfirm = started.map { it.sessionId }.distinct().filter { it !in alreadyConfirmed }
    for (sid in toConfirm) {
        w.emissions += Emission(
            kind = IntentKind.SESSION_CONFIRMATION,
            incidentId = null,
            deviceId = dev,
            sessionId = sid,
            channels = SESSION_CONFIRMATION_CHANNELS,
        )
    }
    val attested = if (a.localAlarm == LocalAlarmView.INACTIVE_CURRENT) false else prev?.localAlarmAttested ?: false
    w.devices[dev] = AlarmDeviceContext(
        lastAssessment = a,
        openSessionId = openSession,
        confirmedSessions = (alreadyConfirmed + toConfirm) - endedIds,
        awaitingNonTransient = if (transient) prev?.awaitingNonTransient ?: false else false,
        localAlarmAttested = attested,
        nextIncidentNumber = prev?.nextIncidentNumber ?: 1,
    )

    // Valutazione transitoria: nessuna apertura, nessun cambio di ciclo di vita (§4).
    if (transient) return w.finish()

    // 1. risoluzioni per disattivazione
    if (a.primaryReason == ReasonCode.MONITORING_DISABLED) {
        for (inc in w.unresolvedOf(dev)) w.resolve(inc, ResolutionKind.MONITORING_DISABLED)
        w.reconcileAlertPath()
        return w.finish()
    }

    val sid = a.sessionId
    val researchOnly = a.monitoringClass == MonitoringClass.RESEARCH_ONLY

    // 2. aperture e ritorni ad ACTIVE
    val criticals = mutableListOf<AlarmIncident>()
    val separationFamily = when (a.primaryReason) {
        ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY -> RiskFamily.POSSIBLE_SEPARATION
        ReasonCode.SEPARATION_CONFIRMED -> RiskFamily.CONFIRMED_SEPARATION
        else -> null
    }.takeIf { sid != null }
    if (separationFamily != null) {
        val existing = w.find(dev, separationFamily, sid)
        if (existing == null) {
            criticals += w.open(dev, sid, separationFamily, AlarmLevel.CRITICAL, a.reasons, a.evidenceIds, a.revision)
        } else if (existing.lifecycle == IncidentLifecycle.RESOLUTION_PENDING) {
            criticals += w.rearm(existing, a.reasons, a.evidenceIds, a.revision)
        }
    }
    val hardwareTrigger = a.localAlarm == LocalAlarmView.ACTIVE_CURRENT && !attested
    if (hardwareTrigger) {
        val existing = w.find(dev, RiskFamily.HARDWARE_ALARM, null)
        if (existing == null) {
            // La classe limita solo l'apertura (§4): un incidente già aperto torna `ACTIVE` comunque (§6).
            if (!researchOnly) criticals += w.open(
                dev, openSession, RiskFamily.HARDWARE_ALARM, AlarmLevel.CRITICAL, a.reasons, a.evidenceIds,
                a.revision, triggerRecordId = a.localAlarmRecordId,
            )
        } else if (existing.lifecycle == IncidentLifecycle.RESOLUTION_PENDING) {
            criticals += w.rearm(existing, a.reasons, a.evidenceIds, a.revision, a.localAlarmRecordId)
        }
    }
    // Priorità (§4): il critico sostituisce i MONITORING_DEGRADED, prevalendo sulla risoluzione per evidenza.
    val superseder = criticals.firstOrNull()
    if (superseder != null) {
        for (inc in w.unresolvedOf(dev)) {
            if (inc.family == RiskFamily.MONITORING_DEGRADED) {
                w.resolve(inc, ResolutionKind.SUPERSEDED, supersededBy = superseder.id)
            }
        }
    }
    fun openDegradedIfDue() {
        val criticalActive = w.unresolvedOf(dev).any {
            it.lifecycle == IncidentLifecycle.ACTIVE && it.level >= AlarmLevel.CRITICAL
        }
        if (sid != null && a.status == SafetyStatus.ATTENTION_REQUIRED && a.primaryReason in DEGRADING_REASONS &&
            !criticalActive && w.find(dev, RiskFamily.MONITORING_DEGRADED, sid) == null
        ) {
            w.open(dev, sid, RiskFamily.MONITORING_DEGRADED, AlarmLevel.WARNING, a.reasons, a.evidenceIds, a.revision)
        }
    }
    openDegradedIfDue()
    if (ReasonCode.BATTERY_LOW in a.reasons && !researchOnly &&
        w.find(dev, RiskFamily.DEVICE_BATTERY_LOW, null) == null
    ) {
        w.open(dev, openSession, RiskFamily.DEVICE_BATTERY_LOW, AlarmLevel.WARNING, a.reasons, a.evidenceIds, a.revision)
    }

    // 3. aggiornamenti e altre transizioni
    for (inc in w.unresolvedOf(dev)) {
        if (inc.id in w.touched) continue
        when (inc.family) {
            RiskFamily.POSSIBLE_SEPARATION, RiskFamily.CONFIRMED_SEPARATION ->
                transitionSeparation(w, inc, a, separationFamily, ended)
            RiskFamily.HARDWARE_ALARM -> transitionHardware(w, inc, a, openSession != null, ended)
            RiskFamily.MONITORING_DEGRADED -> {
                val sessionOver = inc.sessionId in endedIds || sid != inc.sessionId
                if (sessionOver || a.primaryReason !in DEGRADING_REASONS) {
                    w.resolve(inc, ResolutionKind.EVIDENCE, a.evidenceIds)
                } else {
                    w.update(inc, a.reasons, a.evidenceIds, a.revision)
                }
            }
            RiskFamily.DEVICE_BATTERY_LOW ->
                if (ReasonCode.BATTERY_LOW in a.reasons) {
                    w.update(inc, a.reasons, a.evidenceIds, a.revision)
                } else {
                    w.resolve(inc, ResolutionKind.EVIDENCE, a.evidenceIds)
                }
            RiskFamily.ALERT_PATH_COMPROMISED -> Unit
        }
    }
    // Il critico che nascondeva il degrado può aver appena lasciato `ACTIVE`: nessuna soppressione in sessione (§14).
    openDegradedIfDue()
    w.reconcileAlertPath()
    return w.finish()
}

private fun transitionSeparation(
    w: IncidentWork,
    inc: AlarmIncident,
    a: org.opennest.core.api.SafetyAssessment,
    triggerFamily: RiskFamily?,
    ended: List<SessionEvent.Ended>,
) {
    val own = ended.filter { it.sessionId == inc.sessionId }.map { it.reason }
    when {
        ReasonCode.SESSION_ENDED_EMPTY in own -> w.resolve(inc, ResolutionKind.EVIDENCE, a.evidenceIds)
        ReasonCode.SESSION_ENDED_RESTRAINT_OPEN in own ->
            // Clip OPEN non prova che il bambino sia stato tolto: mai RESOLVED senza attestazione (ALM-T24).
            if (inc.lifecycle == IncidentLifecycle.ACTIVE) w.enterPending(inc, a.reasons, a.evidenceIds, a.revision)
        triggerFamily == inc.family && a.sessionId == inc.sessionId ->
            w.update(inc, a.reasons, a.evidenceIds, a.revision)
        inc.lifecycle == IncidentLifecycle.ACTIVE && a.sessionId == inc.sessionId &&
            a.primaryReason in SEPARATION_REDUCING_REASONS && a.primaryCanReduceRisk ->
            // Riconnessione con dato fresco e diretto: al massimo RESOLUTION_PENDING (ALM-003, ALM-T28/T55).
            w.enterPending(inc, a.reasons, a.evidenceIds, a.revision)
    }
}

private fun transitionHardware(
    w: IncidentWork,
    inc: AlarmIncident,
    a: org.opennest.core.api.SafetyAssessment,
    sessionOpen: Boolean,
    ended: List<SessionEvent.Ended>,
) {
    val inactive = a.localAlarm == LocalAlarmView.INACTIVE_CURRENT
    val endedEmpty = ended.any { it.reason == ReasonCode.SESSION_ENDED_EMPTY }
    when (inc.lifecycle) {
        IncidentLifecycle.ACTIVE -> when {
            inactive && sessionOpen -> w.enterPending(inc, a.reasons, a.evidenceIds, a.revision)
            inactive -> w.resolve(inc, ResolutionKind.EVIDENCE, a.evidenceIds)
            a.localAlarm == LocalAlarmView.ACTIVE_CURRENT -> w.update(inc, a.reasons, a.evidenceIds, a.revision)
        }
        IncidentLifecycle.RESOLUTION_PENDING ->
            if ((inactive && !sessionOpen) || endedEmpty) w.resolve(inc, ResolutionKind.EVIDENCE, a.evidenceIds)
        IncidentLifecycle.RESOLVED -> Unit
    }
}

/** Rimozione di un dispositivo: incidenti `RESOLVED` con `DEVICE_REMOVED` (§6). */
internal fun applyDeviceRemoved(
    state: AlarmState,
    input: AlarmInput.DeviceRemoved,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
): AlarmStep {
    val w = IncidentWork(state, now, wallClockMs, policy)
    for (inc in w.unresolvedOf(input.deviceId)) w.resolve(inc, ResolutionKind.DEVICE_REMOVED)
    w.devices.remove(input.deviceId)
    w.reconcileAlertPath()
    return w.finish()
}

/** Condizioni del percorso d'avviso (§4 `ALERT_PATH_COMPROMISED`, §6). */
internal fun applyPlatformChanged(
    state: AlarmState,
    input: AlarmInput.PlatformChanged,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
): AlarmStep {
    val w = IncidentWork(state, now, wallClockMs, policy)
    // Si conservano solo le condizioni del percorso d'avviso (RADIO_OFF e permessi di trasporto sono altro).
    w.alertPathConditions = input.conditions.intersect(ALERT_PATH_CONDITIONS)
    w.reconcileAlertPath()
    return w.finish()
}

/** Presa visione, attestazione, snooze riservato (§7). */
internal fun applyUserAction(
    state: AlarmState,
    input: AlarmInput.UserAction,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
): AlarmStep {
    val w = IncidentWork(state, now, wallClockMs, policy)
    fun reject(reason: AlarmRejectReason, inc: AlarmIncident?): AlarmStep {
        w.audit += w.record(AlarmAuditKind.INPUT_REJECTED, inc, rejected = reason)
        return w.finish(reason)
    }
    when (val action = input.action) {
        is AlarmUserAction.Acknowledge -> {
            val inc = w.incidents[action.incidentId] ?: return reject(AlarmRejectReason.UNKNOWN_INCIDENT, null)
            if (!inc.isUnresolved()) return reject(AlarmRejectReason.ALREADY_RESOLVED, inc)
            val acked = inc.copy(acknowledgement = Acknowledgement(now, wallClockMs))
            w.incidents[inc.id] = acked
            w.audit += w.record(AlarmAuditKind.ACKNOWLEDGED, acked)
            // Presa visione: ferma solo audio e vibrazione di un ACTIVE critico; non risolve né abbassa il livello.
            if (inc.lifecycle == IncidentLifecycle.ACTIVE && inc.level >= AlarmLevel.CRITICAL) {
                val stop = stopChannels(inc, StopScope.AUDIO_AND_VIBRATION)
                if (stop.isNotEmpty()) w.emissions += Emission(IntentKind.ALERT_STOP, inc.id, channels = stop)
            }
        }
        is AlarmUserAction.ConfirmPhysicalCheck -> {
            val ctx = w.devices[action.deviceId]
            val targets = w.unresolvedOf(action.deviceId).filter { it.family in ATTESTABLE_FAMILIES }
            // Dispositivo del tutto sconosciuto: nessuna attestazione da registrare.
            if (ctx == null && w.unresolvedOf(action.deviceId).isEmpty()) {
                return reject(AlarmRejectReason.UNKNOWN_INCIDENT, null)
            }
            for (inc in targets) w.resolve(inc, ResolutionKind.USER_ATTESTATION, auditKind = AlarmAuditKind.ATTESTED)
            if (targets.isEmpty()) {
                w.audit += w.record(AlarmAuditKind.ATTESTED, null, deviceId = action.deviceId)
            }
            if (ctx != null && ctx.lastAssessment.localAlarm == LocalAlarmView.ACTIVE_CURRENT) {
                w.devices[action.deviceId] = ctx.copy(localAlarmAttested = true)
            }
        }
        is AlarmUserAction.SnoozeWarning -> {
            val inc = w.incidents[action.incidentId] ?: return reject(AlarmRejectReason.UNKNOWN_INCIDENT, null)
            return reject(AlarmRejectReason.NOT_SUPPORTED, inc)
        }
    }
    return w.finish()
}

/** Effetto di una ricevuta `BLOCKED`/`FAILED`/`ACCEPTED` su `ALERT_PATH_COMPROMISED` (§4, §6, §9). */
internal fun applyPathEvent(
    state: AlarmState,
    event: PathEvent,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
): AlarmStep {
    val w = IncidentWork(state, now, wallClockMs, policy)
    when (event) {
        is PathEvent.Failed -> {
            // Nessuna ricorsione: le ricevute degli intenti dello stesso ALERT_PATH_COMPROMISED non contano.
            if (event.family == RiskFamily.ALERT_PATH_COMPROMISED) return w.finish()
            val existing = w.pathIncident()
            if (existing == null) {
                w.open(
                    null, null, RiskFamily.ALERT_PATH_COMPROMISED, AlarmLevel.WARNING,
                    setOf(ReasonCode.ALERT_PATH_BLOCKED), emptySet(), 0,
                    blockedChannels = setOf<DeliveryChannel>(event.channel),
                )
            } else {
                w.incidents[existing.id] = existing.copy(blockedChannels = existing.blockedChannels + event.channel)
            }
        }
        is PathEvent.Accepted -> {
            val existing = w.pathIncident()
            if (existing != null) {
                w.incidents[existing.id] = existing.copy(blockedChannels = existing.blockedChannels - event.channel)
                w.reconcileAlertPath()
            }
        }
    }
    return w.finish()
}
