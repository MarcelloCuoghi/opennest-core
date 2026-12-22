package org.opennest.core.alarm

import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.Deadline
import org.opennest.core.api.DeadlineUrgency
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.AlertIntensity
import org.opennest.core.api.IntentKind
import org.opennest.core.api.MonotonicInstant

/**
 * Ripristino dopo un crash o un riavvio (RFC-004 §10): normalizzazione (audio e vibrazione fuori da
 * `activeChannels`, `retryAt` vuoto, con boot cambiato `levelReachedAt`/`armedAt` a `now` e presa visione
 * annullata), riarmo ed esecuzione immediata degli step con `afterMs = 0` per i critici, `ALERT_UPDATE` per
 * gli altri, `awaitingNonTransient = true` per ogni dispositivo. Il ripristino non risolve nulla.
 */
internal fun applyRecovery(
    state: AlarmState,
    input: AlarmInput.RuntimeRecovered,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
): AlarmStep {
    // Passo 4: ogni dispositivo resta in attesa di una valutazione non transitoria. Va fatto prima, così
    // la condizione 7 vale già per gli step del passo 2.
    val awaitingState = state.copy(
        devices = state.devices.mapValues { (_, context) -> context.copy(awaitingNonTransient = true) },
    )
    val emissions = mutableListOf<Emission>()
    val audit = mutableListOf<AlarmAuditRecord>()
    val incidents = awaitingState.incidents.toMutableMap()

    for (id in awaitingState.incidents.keys.sortedWith(INCIDENT_ORDER)) {
        val original = awaitingState.incidents.getValue(id)
        if (original.lifecycle == IncidentLifecycle.RESOLVED) continue

        // Passo 1: normalizzazione, sempre.
        var incident = original.copy(
            activeChannels = original.activeChannels.filterKeys { it !in CONTINUOUS_CAPABLE },
            retryAt = emptyMap(),
        )
        // Boot cambiato: nessun istante dell'incidente è confrontabile con `now`.
        val bootChanged = incident.armedAt.boot != now.boot ||
            incident.levelReachedAt.values.any { it.boot != now.boot } ||
            incident.acknowledgement?.at?.boot?.let { it != now.boot } == true
        if (bootChanged) {
            incident = incident.copy(
                levelReachedAt = incident.levelReachedAt.mapValues { now },
                armedAt = now,
                acknowledgement = null,
            )
        }

        if (incident.isActiveCritical() && !incident.hasValidAck(now, policy)) {
            // Passo 2: riarmo ed esecuzione immediata degli step con afterMs = 0 (condizione 7).
            incident = incident.rearmed(now)
            audit += auditOf(now, wallClockMs, AlarmAuditKind.REARMED, incident)
            val run = dueStepRun(incident, awaiting = true, now = now, policy = policy)
            incident = incident.copy(executedSteps = incident.executedSteps + run.executed)
            emissions += run.emissions
        } else {
            // Passo 3: la notifica può essere sparita con il processo.
            emissions += Emission(IntentKind.ALERT_UPDATE, incident.id, channels = NOTIFICATION_AND_IN_APP)
        }
        incidents[id] = incident
    }
    return AlarmStep(awaitingState.copy(incidents = incidents), emissions, audit = audit)
}

/** Riarmo (RFC-004 §8): `actionRevision + 1`, nessuno step eseguito, nessuna presa visione, `armedAt = now`. */
private fun AlarmIncident.rearmed(now: MonotonicInstant): AlarmIncident = copy(
    actionRevision = actionRevision + 1,
    executedSteps = emptySet(),
    acknowledgement = null,
    armedAt = now,
    retryAt = emptyMap(),
)

/**
 * Transizioni dovute a `now` per ogni incidente non risolto, in ordine di `IncidentId` (RFC-004 §13 passo 2):
 * scadenza della presa visione e riarmo, passaggio a `EMERGENCY`, riemissioni dovute (`retryAt`), step dovuti
 * (§8: condizioni 1–8, intensità non decrescente, step segnati eseguiti).
 */
internal fun applyTimeTransitions(
    state: AlarmState,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
): AlarmStep {
    val emissions = mutableListOf<Emission>()
    val audit = mutableListOf<AlarmAuditRecord>()
    val incidents = state.incidents.toMutableMap()

    for (id in state.incidents.keys.sortedWith(INCIDENT_ORDER)) {
        var incident = state.incidents.getValue(id)
        if (incident.lifecycle == IncidentLifecycle.RESOLVED) continue
        val awaiting = state.isAwaitingNonTransient(incident)

        // 1. Scadenza della presa visione. Riarma solo un incidente ACTIVE ≥ CRITICAL: per un WARNING o un
        //    RESOLUTION_PENDING la scadenza non riarma nulla (ALM-T45).
        if (incident.acknowledgement != null && !incident.hasValidAck(now, policy) && incident.isActiveCritical()) {
            incident = incident.rearmed(now)
            audit += auditOf(now, wallClockMs, AlarmAuditKind.REARMED, incident)
        }

        // 2. CRITICAL -> EMERGENCY: ACTIVE, nessuna presa visione valida, non in attesa (condizione 7).
        if (incident.isActiveCritical() && incident.level == AlarmLevel.CRITICAL && !awaiting &&
            !incident.hasValidAck(now, policy) && isEmergencyDue(incident, now, policy)
        ) {
            val previous = incident.level
            incident = incident.copy(
                level = AlarmLevel.EMERGENCY,
                levelReachedAt = incident.levelReachedAt + (AlarmLevel.EMERGENCY to now),
            )
            audit += auditOf(now, wallClockMs, AlarmAuditKind.LEVEL_CHANGED, incident, previous.name, incident.level.name)
        }

        // 3. Step dovuti (calcolati prima delle riemissioni: uno step sullo stesso canale le sostituisce).
        val run = dueStepRun(incident, awaiting, now, policy)

        // 4. Riemissioni dovute (ALM-020), solo per un ACTIVE ≥ CRITICAL senza presa visione valida.
        val retryAllowed = incident.isActiveCritical() && !incident.hasValidAck(now, policy)
        val stepChannels = run.emissions.flatMapTo(HashSet()) { it.channels }
        val dueRetries = if (retryAllowed) {
            incident.retryAt.filter { (_, at) -> at.boot != now.boot || at.elapsedMs <= now.elapsedMs }
        } else {
            emptyMap()
        }
        val retryEmissions = dueRetries.keys.sortedBy { it.ordinal }
            .filter { it !in stepChannels }
            .map { channel ->
                // Intensità registrata; senza traccia, il minimo: meglio un suono che il silenzio.
                val intensity = incident.activeChannels[channel]?.intensity ?: AlertIntensity.NORMAL
                Emission(IntentKind.ALERT, incident.id, channels = setOf(channel), intensity = intensity)
            }
        if (retryEmissions.isNotEmpty()) {
            audit += auditOf(
                now, wallClockMs, AlarmAuditKind.RETRY_SCHEDULED, incident,
                current = retryEmissions.flatMap { it.channels }.joinToString(",") { it.name },
            )
        }
        // Una riemissione dovuta o non più ammessa si cancella; le non ancora dovute restano.
        val remainingRetry = if (retryAllowed) incident.retryAt - dueRetries.keys else emptyMap()

        incident = incident.copy(
            executedSteps = incident.executedSteps + run.executed,
            retryAt = remainingRetry,
        )
        emissions += retryEmissions
        emissions += run.emissions
        if (incident != state.incidents.getValue(id)) incidents[id] = incident
    }
    return AlarmStep(state.copy(incidents = incidents), emissions, audit = audit)
}

/** `now ≥ max(levelReachedAt[CRITICAL], armedAt) + emergencyAfterMs`; senza base confrontabile = scaduto. */
private fun isEmergencyDue(incident: AlarmIncident, now: MonotonicInstant, policy: AlarmPolicyConfig): Boolean {
    val base = incident.baseInstant(AlarmLevel.CRITICAL, now) ?: return true
    return now.elapsedMs - base.elapsedMs >= policy.emergencyAfterMs
}

/**
 * Prossima scadenza (RFC-004 §8, «Scadenze»): minimo dell'elenco chiuso di candidati, solo strettamente
 * successivi a [now] e dello stesso boot; `CRITICAL_WINDOW` se almeno un candidato pendente è di un incidente
 * ≥ `CRITICAL`.
 */
internal fun nextDeadline(state: AlarmState, now: MonotonicInstant, policy: AlarmPolicyConfig): Deadline? {
    val candidates = mutableListOf<Pair<MonotonicInstant, Boolean>>()
    fun add(at: MonotonicInstant, critical: Boolean) {
        if (at.boot == now.boot && at.elapsedMs > now.elapsedMs) candidates += at to critical
    }

    for (incident in state.incidents.values) {
        if (incident.lifecycle == IncidentLifecycle.RESOLVED) continue
        val critical = incident.level >= AlarmLevel.CRITICAL
        val activeCritical = incident.isActiveCritical()
        val ackValid = incident.hasValidAck(now, policy)
        val awaiting = state.isAwaitingNonTransient(incident)

        // 1. Step applicabili non eseguiti, se non bloccati da presa visione valida o condizione 7.
        if (incident.lifecycle == IncidentLifecycle.ACTIVE) {
            for (step in policy.steps) {
                if (step.stepId in incident.executedSteps || !incident.isStepApplicable(step)) continue
                if (step.suspendedByAck && ackValid) continue
                if (awaiting && !incident.isStepAllowedWhileAwaiting(step)) continue
                val base = incident.baseInstant(step.minimumLevel, now) ?: continue
                add(MonotonicInstant(base.boot, base.elapsedMs + step.afterMs), critical)
            }
        }
        if (!activeCritical) continue

        // 2. Scadenza della presa visione.
        incident.acknowledgement?.let { ack ->
            add(MonotonicInstant(ack.at.boot, ack.at.elapsedMs + policy.ackHoldMs), critical)
        }
        // 3. Soglia di EMERGENCY, se non bloccata.
        if (incident.level == AlarmLevel.CRITICAL && !awaiting && !ackValid) {
            incident.baseInstant(AlarmLevel.CRITICAL, now)?.let { base ->
                add(MonotonicInstant(base.boot, base.elapsedMs + policy.emergencyAfterMs), critical)
            }
        }
        // 4. Riemissioni (annullate da una presa visione valida).
        if (!ackValid) incident.retryAt.values.forEach { add(it, critical) }
    }

    val earliest = candidates.minByOrNull { it.first.elapsedMs } ?: return null
    val urgency = if (candidates.any { it.second }) DeadlineUrgency.CRITICAL_WINDOW else DeadlineUrgency.NORMAL
    return Deadline(earliest.first, urgency)
}

private val VISUAL_CHANNELS = setOf(DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.IN_APP)
private val SOUND_OR_HAPTIC_CHANNELS = setOf(DeliveryChannel.LOCAL_AUDIO, DeliveryChannel.VIBRATION)

/**
 * Policy valida (RFC-004 §14): almeno uno step `CRITICAL` con `afterMs = 0` e `families = null` su un canale
 * visivo e uno su un canale sonoro o aptico; `localAlertRetryMs > 0`. L'engine rifiuta di partire altrimenti.
 */
fun isAlarmPolicyValid(policy: AlarmPolicyConfig): Boolean {
    val immediate = policy.steps.filter {
        it.minimumLevel == AlarmLevel.CRITICAL && it.afterMs == 0L && it.families == null
    }
    return policy.localAlertRetryMs > 0 &&
        immediate.any { step -> step.channels.any { it in VISUAL_CHANNELS } } &&
        immediate.any { step -> step.channels.any { it in SOUND_OR_HAPTIC_CHANNELS } }
}
