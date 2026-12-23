package org.opennest.core.engine

import kotlinx.serialization.json.JsonElement
import org.opennest.core.alarm.AlarmAuditRecord
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.SessionEvent
import org.opennest.core.safety.SafetyAuditRecord

/**
 * Formato di sola scrittura dell'audit (RFC-007 §6), per gli store che lo salvano insieme allo stato (ENG-003).
 *
 * Una riga JSON per [AuditEnvelope]. Il Core non lo rilegge mai: serve a diagnostica ed esportazione, quindi
 * nessuna decisione può dipenderne. `v` cambia a ogni modifica dei campi.
 */
object AuditFormat {
    const val VERSION: Int = 1

    fun encode(envelope: AuditEnvelope): String = obj(
        "v" to num(VERSION),
        "processId" to str(envelope.processId),
        "boot" to str(envelope.boot.value),
        "at" to instant(envelope.at),
        "wallClockMs" to num(envelope.wallClockMs),
        "appVersion" to str(envelope.appVersion),
        "inputKind" to str(envelope.inputKind),
        "safety" to envelope.safety.arr(::safetyRecord),
        "alarm" to envelope.alarm.arr(::alarmRecord),
    ).toString()
}

private fun instant(i: MonotonicInstant): JsonElement = obj("boot" to str(i.boot.value), "elapsedMs" to num(i.elapsedMs))

private fun safetyRecord(r: SafetyAuditRecord): JsonElement = obj(
    "at" to instant(r.at),
    "wallClockMs" to num(r.wallClockMs),
    "kind" to name(r.kind),
    "inputKind" to str(r.inputKind),
    "deviceId" to str(r.deviceId?.value),
    "previousRevision" to num(r.previousRevision),
    "revision" to num(r.revision),
    "previousStatus" to name(r.previousStatus),
    "status" to name(r.status),
    "previousPrimaryReason" to name(r.previousPrimaryReason),
    "primaryReason" to name(r.primaryReason),
    "reasons" to r.reasons.arr { name(it) },
    "evidenceIds" to r.evidenceIds.arr { str(it.value) },
    "recordIds" to r.recordIds.arr { str(it.value) },
    "sessionEvent" to r.sessionEvent.orNull(::sessionEvent),
    "rejected" to name(r.rejected),
    "policyVersion" to str(r.policyVersion),
    "profileId" to str(r.profileId?.value),
    "adapterVersion" to str(r.adapterVersion),
)

private fun alarmRecord(r: AlarmAuditRecord): JsonElement = obj(
    "at" to instant(r.at),
    "wallClockMs" to num(r.wallClockMs),
    "kind" to name(r.kind),
    "incidentId" to str(r.incidentId?.value),
    "deviceId" to str(r.deviceId?.value),
    "family" to name(r.family),
    "previous" to str(r.previous),
    "current" to str(r.current),
    "actionRevision" to num(r.actionRevision),
    "assessmentRevision" to num(r.assessmentRevision),
    "reasons" to r.reasons.arr { name(it) },
    "evidenceIds" to r.evidenceIds.arr { str(it.value) },
    "idempotencyKeys" to r.idempotencyKeys.arr { str(it) },
    "status" to name(r.status),
    "failureCode" to str(r.failureCode),
    "rejected" to name(r.rejected),
    "policyVersion" to str(r.policyVersion),
)

private fun sessionEvent(e: SessionEvent): JsonElement = when (e) {
    is SessionEvent.Started -> obj(
        "type" to str("Started"),
        "deviceId" to str(e.deviceId.value),
        "sessionId" to str(e.sessionId.value),
        "at" to instant(e.at),
        "origin" to name(e.origin),
        "recordId" to str(e.recordId?.value),
    )
    is SessionEvent.Ended -> obj(
        "type" to str("Ended"),
        "deviceId" to str(e.deviceId.value),
        "sessionId" to str(e.sessionId.value),
        "at" to instant(e.at),
        "reason" to name(e.reason),
    )
}
