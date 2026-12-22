package org.opennest.core.alarm

import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.IntentKind
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.elapsedSince

// Funzioni di appoggio dell'escalation (RFC-004 §8). Pure, solo tempo monotono: un istante di un altro
// boot non è confrontabile e si considera scaduto (RFC-003 §2), mai `max(0, …)`.

/** Incidente `ACTIVE` di livello almeno `CRITICAL`: l'unico che riarma, riemette e sale a `EMERGENCY`. */
internal fun AlarmIncident.isActiveCritical(): Boolean =
    lifecycle == IncidentLifecycle.ACTIVE && level >= AlarmLevel.CRITICAL

/** Presa visione valida: stesso boot e `now < at + ackHoldMs`. Altro boot = scaduta. */
internal fun AlarmIncident.hasValidAck(now: MonotonicInstant, policy: AlarmPolicyConfig): Boolean {
    val ack = acknowledgement ?: return false
    val elapsed = now.elapsedSince(ack.at) ?: return false
    return elapsed < policy.ackHoldMs
}

/**
 * `max(levelReachedAt[level], armedAt)` limitato agli istanti dello stesso boot di [now]. Gli istanti di un
 * altro boot non sono confrontabili e contano come scaduti: restituisce `null` se non ne resta nessuno.
 */
internal fun AlarmIncident.baseInstant(level: AlarmLevel, now: MonotonicInstant): MonotonicInstant? =
    listOfNotNull(levelReachedAt[level], armedAt)
        .filter { it.boot == now.boot }
        .maxByOrNull { it.elapsedMs }

/** Condizioni 2 e 3 di §8 (la 1 e la 7 le valuta chi chiama). */
internal fun AlarmIncident.isStepApplicable(step: EscalationStep): Boolean {
    if (step.minimumLevel !in levelReachedAt) return false
    if (step.minimumLevel == AlarmLevel.WARNING && level != AlarmLevel.WARNING) return false
    return step.families == null || family in step.families
}

/** Condizione 7 di §8: in attesa solo gli step con `afterMs = 0` dei livelli `CRITICAL` e corrente. */
internal fun AlarmIncident.isStepAllowedWhileAwaiting(step: EscalationStep): Boolean =
    step.afterMs == 0L && (step.minimumLevel == AlarmLevel.CRITICAL || step.minimumLevel == level)

internal fun AlarmState.isAwaitingNonTransient(incident: AlarmIncident): Boolean =
    incident.deviceId?.let { devices[it]?.awaitingNonTransient } == true

internal fun auditOf(
    now: MonotonicInstant,
    wallClockMs: Long,
    kind: AlarmAuditKind,
    incident: AlarmIncident,
    previous: String? = null,
    current: String? = null,
    idempotencyKeys: List<String> = emptyList(),
): AlarmAuditRecord = AlarmAuditRecord(
    at = now,
    wallClockMs = wallClockMs,
    kind = kind,
    incidentId = incident.id,
    deviceId = incident.deviceId,
    family = incident.family,
    previous = previous,
    current = current,
    actionRevision = incident.actionRevision,
    assessmentRevision = incident.latestAssessmentRevision,
    reasons = incident.reasons,
    evidenceIds = incident.evidenceIds,
    idempotencyKeys = idempotencyKeys,
    status = null,
    failureCode = null,
    rejected = null,
    policyVersion = incident.policyVersion,
)

/**
 * Step dovuti di [incident] a [now] (condizioni 1–8 di §8, nell'ordine della policy). [awaiting] applica la
 * condizione 7. Restituisce gli step da segnare eseguiti e le emissioni, già filtrate dalla regola
 * dell'intensità non decrescente (ALM-021): uno step escluso da ogni canale si segna eseguito senza emettere.
 */
internal fun dueStepRun(
    incident: AlarmIncident,
    awaiting: Boolean,
    now: MonotonicInstant,
    policy: AlarmPolicyConfig,
): StepRun {
    if (incident.lifecycle != IncidentLifecycle.ACTIVE) return StepRun(emptySet(), emptyList())
    val ackValid = incident.hasValidAck(now, policy)
    val due = policy.steps.filter { step ->
        step.stepId !in incident.executedSteps &&
            incident.isStepApplicable(step) &&
            !(step.suspendedByAck && ackValid) &&
            !(awaiting && !incident.isStepAllowedWhileAwaiting(step)) &&
            isStepTimeDue(incident, step, now)
    }
    if (due.isEmpty()) return StepRun(emptySet(), emptyList())

    // Un canale è continuo a livello ≥ CRITICAL (lo calcola la consegna con lo stesso criterio).
    val continuousLevel = incident.level >= AlarmLevel.CRITICAL
    fun isContinuous(channel: DeliveryChannel) = continuousLevel && channel in CONTINUOUS_CAPABLE

    // Canale continuo già attivo con intensità maggiore: lo step non emette su quel canale.
    fun excludedByActive(step: EscalationStep, channel: DeliveryChannel): Boolean {
        val active = incident.activeChannels[channel] ?: return false
        return isContinuous(channel) && active.continuous && active.intensity > step.intensity
    }

    // Più step dovuti sullo stesso canale continuo: vince l'intensità maggiore, a parità il primo.
    val winner = mutableMapOf<DeliveryChannel, Int>()
    due.forEachIndexed { index, step ->
        for (channel in step.channels) {
            if (!isContinuous(channel) || excludedByActive(step, channel)) continue
            val current = winner[channel]
            if (current == null || step.intensity > due[current].intensity) winner[channel] = index
        }
    }

    val emissions = due.mapIndexedNotNull { index, step ->
        val channels = step.channels.filterTo(LinkedHashSet()) { channel ->
            if (isContinuous(channel)) winner[channel] == index else true
        }
        if (channels.isEmpty()) {
            null
        } else {
            Emission(IntentKind.ALERT, incident.id, channels = channels, intensity = step.intensity)
        }
    }
    return StepRun(due.mapTo(LinkedHashSet()) { it.stepId }, emissions)
}

internal data class StepRun(val executed: Set<String>, val emissions: List<Emission>)

/** Condizione 4: `now ≥ max(levelReachedAt[min], armedAt) + afterMs`; senza base confrontabile = scaduto. */
private fun isStepTimeDue(incident: AlarmIncident, step: EscalationStep, now: MonotonicInstant): Boolean {
    val base = incident.baseInstant(step.minimumLevel, now) ?: return true
    return now.elapsedMs - base.elapsedMs >= step.afterMs
}

internal val NOTIFICATION_AND_IN_APP: Set<DeliveryChannel> =
    linkedSetOf(DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.IN_APP)

