package org.opennest.core.alarm

import org.opennest.core.api.AlarmIntent
import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeliveryStatus
import org.opennest.core.api.IntentKind
import org.opennest.core.api.elapsedSince
import org.opennest.core.api.DeliveryReceipt
import org.opennest.core.api.MonotonicInstant

internal data class DeliveryStep(
    val state: AlarmState,
    val intents: List<AlarmIntent> = emptyList(),
    val audit: List<AlarmAuditRecord> = emptyList(),
)

internal data class ReceiptStep(
    val state: AlarmState,
    val pathEvent: PathEvent? = null,
    val rejected: AlarmRejectReason? = null,
    val audit: List<AlarmAuditRecord> = emptyList(),
)

/**
 * Trasforma le emissioni in intenti e voci di outbox (RFC-004 §9 «Emissione degli intenti», §10): una
 * `intentSeq` per emissione, chiave `v1/<ambito>/<intentSeq>/<canale>/<destinatario>`, `continuous` per
 * `LOCAL_AUDIO`/`VIBRATION` a livello ≥ `CRITICAL`, aggiornamento di `activeChannels` (`ALERT` aggiunge,
 * `ALERT_STOP` toglie canale e `retryAt`), `actionRevision` dell'incidente (0 per `SESSION_CONFIRMATION`).
 * Un intento con chiave già presente non cambia nulla. Ordine: incidenti di livello più alto per primi, poi
 * per `IncidentId`; le emissioni dello stesso incidente restano nell'ordine ricevuto.
 *
 * Scelte prudenti: `REMOTE_MESSAGE` non si emette mai (fuori dalla 0.x, ALM-007); un'emissione di un
 * incidente sconosciuto o senza incidente che non sia `SESSION_CONFIRMATION` si scarta.
 */
internal fun emitIntents(
    state: AlarmState,
    emissions: List<Emission>,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
): DeliveryStep {
    if (emissions.isEmpty()) return DeliveryStep(state)

    fun levelOf(e: Emission): AlarmLevel =
        e.incidentId?.let { state.incidents[it]?.level } ?: AlarmLevel.INFO

    // Ordinamento stabile: livello decrescente, poi IncidentId (le emissioni senza incidente in coda).
    val ordered = emissions.sortedWith(
        Comparator { a, b ->
            val byLevel = levelOf(b).compareTo(levelOf(a))
            val ia = a.incidentId
            val ib = b.incidentId
            when {
                byLevel != 0 -> byLevel
                ia == null && ib == null -> 0
                ia == null -> 1
                ib == null -> -1
                else -> INCIDENT_ORDER.compare(ia, ib)
            }
        },
    )

    var incidents = state.incidents
    var outbox = state.outbox
    val emitted = mutableListOf<AlarmIntent>()
    val audit = mutableListOf<AlarmAuditRecord>()

    for (emission in ordered) {
        val channels = DeliveryChannel.entries.filter { it in emission.channels && it != DeliveryChannel.REMOTE_MESSAGE }
        if (channels.isEmpty()) continue

        if (emission.kind == IntentKind.SESSION_CONFIRMATION) {
            val sessionId = emission.sessionId ?: continue
            val newEntries = channels.map { channel ->
                AlarmIntent(
                    idempotencyKey = deliveryKey("S:${sessionId.value}", 1, channel, null),
                    kind = IntentKind.SESSION_CONFIRMATION,
                    incidentId = null,
                    sessionId = sessionId,
                    deviceId = emission.deviceId,
                    level = AlarmLevel.INFO,
                    channel = channel,
                    intensity = emission.intensity,
                    continuous = false,
                    actionRevision = 0,
                    intentSeq = 1,
                    recipientId = null,
                    reasons = emptySet(),
                )
            }.filter { it.idempotencyKey !in outbox }
            if (newEntries.isEmpty()) continue
            for (intent in newEntries) outbox = outbox + (intent.idempotencyKey to queued(intent, now))
            emitted += newEntries
            audit += emittedAudit(newEntries, null, now, wallClockMs, policy, emission.deviceId, null, AlarmLevel.INFO.name)
            continue
        }

        val incident = emission.incidentId?.let { incidents[it] } ?: continue
        val seq = incident.intentSeq + 1
        val scope = "I:${incident.id.value}"
        val newEntries = channels.map { channel ->
            AlarmIntent(
                idempotencyKey = deliveryKey(scope, seq, channel, null),
                kind = emission.kind,
                incidentId = incident.id,
                sessionId = null,
                deviceId = incident.deviceId,
                level = incident.level,
                channel = channel,
                intensity = emission.intensity,
                // Continuo solo per ALERT su audio/vibrazione a livello >= CRITICAL (§8).
                continuous = emission.kind == IntentKind.ALERT &&
                    channel in CONTINUOUS_CAPABLE && incident.level >= AlarmLevel.CRITICAL,
                actionRevision = incident.actionRevision,
                intentSeq = seq,
                recipientId = null,
                reasons = incident.reasons,
            )
        }.filter { it.idempotencyKey !in outbox }
        // Chiavi già presenti: nessun cambiamento (ALM-T48).
        if (newEntries.isEmpty()) continue

        var active = incident.activeChannels
        var retry = incident.retryAt
        for (intent in newEntries) {
            when (emission.kind) {
                IntentKind.ALERT -> {
                    // Audio e vibrazione restano «attivi» solo se continui; notifica e in-app sempre.
                    if (intent.continuous || intent.channel !in CONTINUOUS_CAPABLE) {
                        active = active + (intent.channel to ActiveAlert(seq, intent.intensity, intent.continuous))
                    }
                }
                IntentKind.ALERT_STOP -> {
                    active = active - intent.channel
                    retry = retry - intent.channel
                }
                else -> Unit
            }
            outbox = outbox + (intent.idempotencyKey to queued(intent, now))
        }
        incidents = incidents + (incident.id to incident.copy(intentSeq = seq, activeChannels = active, retryAt = retry))
        emitted += newEntries
        audit += emittedAudit(
            newEntries, incident.id, now, wallClockMs, policy, incident.deviceId, incident.family,
            incident.level.name, incident.actionRevision, incident.latestAssessmentRevision, incident.reasons,
            incident.evidenceIds,
        )
    }

    return DeliveryStep(state.copy(incidents = incidents, outbox = outbox), emitted, audit)
}

private fun deliveryKey(scope: String, seq: Long, channel: DeliveryChannel, recipient: String?): String =
    "v1/$scope/$seq/${channel.name}/${recipient ?: "-"}"

private fun queued(intent: AlarmIntent, now: MonotonicInstant) = OutboxEntry(
    intent = intent,
    enqueuedAt = now,
    status = DeliveryStatus.QUEUED,
    receipts = emptyList(),
    obsolete = false,
)

private fun emittedAudit(
    intents: List<AlarmIntent>,
    incidentId: org.opennest.core.api.IncidentId?,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
    deviceId: org.opennest.core.api.DeviceId?,
    family: RiskFamily?,
    level: String,
    actionRevision: Long? = null,
    assessmentRevision: Long? = null,
    reasons: Set<org.opennest.core.api.ReasonCode> = emptySet(),
    evidenceIds: Set<org.opennest.core.api.EvidenceId> = emptySet(),
) = AlarmAuditRecord(
    at = now, wallClockMs = wallClockMs, kind = AlarmAuditKind.INTENT_EMITTED,
    incidentId = incidentId, deviceId = deviceId, family = family,
    previous = null, current = "${intents.first().kind}@$level",
    actionRevision = actionRevision, assessmentRevision = assessmentRevision,
    reasons = reasons, evidenceIds = evidenceIds,
    idempotencyKeys = intents.map { it.idempotencyKey },
    status = null, failureCode = null, rejected = null, policyVersion = policy.version,
)

/**
 * Registra una ricevuta (RFC-004 §9 «Ricevute», §8 «Riemissione»): chiave sconosciuta → `UNKNOWN_RECEIPT`;
 * aggiorna stato e ricevute della voce; per `FAILED`/`BLOCKED`/`UNKNOWN` sull'ultimo `ALERT` continuo di un
 * canale di un incidente `ACTIVE` ≥ `CRITICAL` senza presa visione valida imposta
 * `retryAt[c] = observedAt + localAlertRetryMs` (non per un `ALERT` già sostituito); restituisce il
 * [PathEvent] per `ALERT_PATH_COMPROMISED`.
 *
 * `ACCEPTED_BY_PLATFORM` non significa «utente avvisato» e non cambia l'incidente. Un `ALERT_STOP`
 * `FAILED`/`BLOCKED` produce comunque `Failed` (è l'intento di un incidente).
 */
internal fun applyReceipt(
    state: AlarmState,
    receipt: DeliveryReceipt,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
): ReceiptStep {
    val entry = state.outbox[receipt.idempotencyKey]
    if (entry == null) {
        val record = AlarmAuditRecord(
            at = now, wallClockMs = wallClockMs, kind = AlarmAuditKind.INPUT_REJECTED,
            incidentId = null, deviceId = null, family = null, previous = null, current = null,
            actionRevision = null, assessmentRevision = null, reasons = emptySet(), evidenceIds = emptySet(),
            idempotencyKeys = listOf(receipt.idempotencyKey), status = receipt.status,
            failureCode = receipt.failureCode, rejected = AlarmRejectReason.UNKNOWN_RECEIPT,
            policyVersion = policy.version,
        )
        return ReceiptStep(state, rejected = AlarmRejectReason.UNKNOWN_RECEIPT, audit = listOf(record))
    }

    // Consegna at-least-once: una ricevuta identica già registrata non ha alcun effetto.
    if (entry.receipts.any { it.status == receipt.status && it.observedAt == receipt.observedAt && it.failureCode == receipt.failureCode }) {
        return ReceiptStep(state)
    }

    val intent = entry.intent
    val incident = intent.incidentId?.let { state.incidents[it] }
    var newState = state.copy(
        outbox = state.outbox + (
            receipt.idempotencyKey to entry.copy(status = receipt.status, receipts = entry.receipts + receipt)
            ),
    )
    val audit = mutableListOf<AlarmAuditRecord>()
    fun record(kind: AlarmAuditKind) = AlarmAuditRecord(
        at = now, wallClockMs = wallClockMs, kind = kind,
        incidentId = intent.incidentId, deviceId = intent.deviceId, family = incident?.family,
        previous = null, current = null,
        actionRevision = intent.actionRevision, assessmentRevision = incident?.latestAssessmentRevision,
        reasons = intent.reasons, evidenceIds = incident?.evidenceIds ?: emptySet(),
        idempotencyKeys = listOf(receipt.idempotencyKey), status = receipt.status,
        failureCode = receipt.failureCode, rejected = null, policyVersion = policy.version,
    )
    audit += record(AlarmAuditKind.RECEIPT_RECORDED)

    val failedLike = receipt.status == DeliveryStatus.FAILED || receipt.status == DeliveryStatus.BLOCKED ||
        receipt.status == DeliveryStatus.UNKNOWN

    // Riemissione (§8, ALM-020): solo per l'ultimo ALERT continuo del canale.
    if (failedLike && incident != null && intent.kind == IntentKind.ALERT && intent.continuous &&
        incident.lifecycle == IncidentLifecycle.ACTIVE && incident.level >= AlarmLevel.CRITICAL &&
        !hasValidAck(incident, now, policy) &&
        incident.activeChannels[intent.channel]?.intentSeq == intent.intentSeq
    ) {
        val at = receipt.observedAt.copy(elapsedMs = receipt.observedAt.elapsedMs + policy.localAlertRetryMs)
        newState = newState.copy(
            incidents = newState.incidents + (incident.id to incident.copy(retryAt = incident.retryAt + (intent.channel to at))),
        )
        audit += record(AlarmAuditKind.RETRY_SCHEDULED).copy(current = intent.channel.name)
    }

    val pathEvent: PathEvent? = when (receipt.status) {
        DeliveryStatus.BLOCKED, DeliveryStatus.FAILED -> PathEvent.Failed(
            intent.channel,
            // Senza incidente nello stato (anomalia) si tratta come SESSION_CONFIRMATION: esito prudente.
            if (intent.kind == IntentKind.SESSION_CONFIRMATION) null else incident?.family,
        )
        DeliveryStatus.ACCEPTED_BY_PLATFORM -> PathEvent.Accepted(intent.channel)
        else -> null
    }
    return ReceiptStep(newState, pathEvent = pathEvent, audit = audit)
}

private fun hasValidAck(incident: AlarmIncident, now: MonotonicInstant, policy: AlarmPolicyConfig): Boolean {
    val ack = incident.acknowledgement ?: return false
    val elapsed = now.elapsedSince(ack.at) ?: return false // altro boot: non valida
    return elapsed < policy.ackHoldMs
}

/**
 * Obsolescenza (RFC-004 §10): una voce `QUEUED` è obsoleta se la sua `actionRevision` è minore di quella
 * corrente dell'incidente, o se l'incidente è risolto e la voce è un `ALERT` o un `ALERT_UPDATE`.
 * Elimina inoltre le voci non `QUEUED` (o obsolete) di incidenti risolti, e le `SESSION_CONFIRMATION` di
 * sessioni terminate, oltre `outboxRetentionMs`. Le `QUEUED` di incidenti non risolti non si eliminano mai.
 *
 * Scelte prudenti: una `SESSION_CONFIRMATION` ancora `QUEUED` e non obsoleta non si elimina mai, nemmeno a
 * sessione terminata; le voci di un incidente assente dallo stato si conservano; un'età non calcolabile
 * (boot diverso) conta come scaduta (RFC-003 §2).
 */
internal fun updateOutbox(
    state: AlarmState,
    now: MonotonicInstant,
    policy: AlarmPolicyConfig,
): AlarmState {
    val result = LinkedHashMap<String, OutboxEntry>()
    for ((key, original) in state.outbox) {
        val intent = original.intent
        val incident = intent.incidentId?.let { state.incidents[it] }
        var entry = original
        if (entry.status == DeliveryStatus.QUEUED && !entry.obsolete && incident != null) {
            val stale = intent.actionRevision < incident.actionRevision
            val resolved = incident.lifecycle == IncidentLifecycle.RESOLVED &&
                (intent.kind == IntentKind.ALERT || intent.kind == IntentKind.ALERT_UPDATE)
            if (stale || resolved) entry = entry.copy(obsolete = true)
        }
        val removable = entry.status != DeliveryStatus.QUEUED || entry.obsolete
        val expired = (now.elapsedSince(entry.enqueuedAt) ?: Long.MAX_VALUE) >= policy.outboxRetentionMs
        val droppable = when {
            !removable || !expired -> false
            intent.kind == IntentKind.SESSION_CONFIRMATION -> {
                val sessionId = intent.sessionId
                val device = intent.deviceId?.let { state.devices[it] }
                sessionId != null && device?.openSessionId != sessionId
            }
            incident != null -> incident.lifecycle == IncidentLifecycle.RESOLVED
            else -> false
        }
        if (!droppable) result[key] = entry
    }
    return if (result == state.outbox) state else state.copy(outbox = result)
}
