package org.opennest.core.alarm

import org.opennest.core.api.AlarmIntent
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
 */
internal fun emitIntents(
    state: AlarmState,
    emissions: List<Emission>,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
): DeliveryStep = TODO("assegnato: consegna")

/**
 * Registra una ricevuta (RFC-004 §9 «Ricevute», §8 «Riemissione»): chiave sconosciuta → `UNKNOWN_RECEIPT`;
 * aggiorna stato e ricevute della voce; per `FAILED`/`BLOCKED`/`UNKNOWN` sull'ultimo `ALERT` continuo di un
 * canale di un incidente `ACTIVE` ≥ `CRITICAL` senza presa visione valida imposta
 * `retryAt[c] = observedAt + localAlertRetryMs` (non per un `ALERT` già sostituito); restituisce il
 * [PathEvent] per `ALERT_PATH_COMPROMISED`.
 */
internal fun applyReceipt(
    state: AlarmState,
    receipt: DeliveryReceipt,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
): ReceiptStep = TODO("assegnato: consegna")

/**
 * Obsolescenza (RFC-004 §10): una voce `QUEUED` è obsoleta se la sua `actionRevision` è minore di quella
 * corrente dell'incidente, o se l'incidente è risolto e la voce è un `ALERT` o un `ALERT_UPDATE`.
 * Elimina inoltre le voci non `QUEUED` (o obsolete) di incidenti risolti, e le `SESSION_CONFIRMATION` di
 * sessioni terminate, oltre `outboxRetentionMs`. Le `QUEUED` di incidenti non risolti non si eliminano mai.
 */
internal fun updateOutbox(
    state: AlarmState,
    now: MonotonicInstant,
    policy: AlarmPolicyConfig,
): AlarmState = TODO("assegnato: consegna")
