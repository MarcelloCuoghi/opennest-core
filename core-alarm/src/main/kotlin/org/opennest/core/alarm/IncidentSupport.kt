package org.opennest.core.alarm

import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeviceId
import org.opennest.core.api.EvidenceId
import org.opennest.core.api.IncidentId
import org.opennest.core.api.IntentKind
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.RecordId
import org.opennest.core.api.SessionId

/** Canali di un `ALERT_UPDATE` (RFC-004 §9): notifica e in-app. */
internal val UPDATE_CHANNELS: Set<DeliveryChannel> = setOf(DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.IN_APP)

/** Canali di un `SESSION_CONFIRMATION` (RFC-004 §9): notifica e vibrazione, mai uno solo (SAF-004). */
internal val SESSION_CONFIRMATION_CHANNELS: Set<DeliveryChannel> =
    setOf(DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.VIBRATION)

internal val SEPARATION_FAMILIES: Set<RiskFamily> = setOf(RiskFamily.POSSIBLE_SEPARATION, RiskFamily.CONFIRMED_SEPARATION)

/** Famiglie risolte da `ConfirmPhysicalCheck` (RFC-004 §7): restano escluse batteria e percorso d'avviso. */
internal val ATTESTABLE_FAMILIES: Set<RiskFamily> =
    SEPARATION_FAMILIES + RiskFamily.HARDWARE_ALARM + RiskFamily.MONITORING_DEGRADED

internal val ALERT_PATH_CONDITIONS = setOf(
    org.opennest.core.api.PlatformCondition.ALERT_PERMISSION_MISSING,
    org.opennest.core.api.PlatformCondition.ALERT_CHANNEL_BLOCKED,
    org.opennest.core.api.PlatformCondition.BACKGROUND_EXECUTION_RESTRICTED,
)

internal fun AlarmIncident.isUnresolved(): Boolean = lifecycle != IncidentLifecycle.RESOLVED

/**
 * Area di lavoro mutabile (locale alla chiamata) per le funzioni sugli incidenti: accumula nuovo stato,
 * emissioni e audit. Nessun I/O, nessuno stato condiviso: il reducer resta puro.
 */
internal class IncidentWork(
    private val base: AlarmState,
    val now: MonotonicInstant,
    val wallClockMs: Long,
    val policy: AlarmPolicyConfig,
) {
    val incidents: MutableMap<IncidentId, AlarmIncident> = LinkedHashMap(base.incidents)
    val devices: MutableMap<DeviceId, AlarmDeviceContext> = LinkedHashMap(base.devices)
    var alertPathConditions: Set<org.opennest.core.api.PlatformCondition> = base.alertPathConditions
    var nextPhoneNumber: Long = base.nextPhoneIncidentNumber
    val emissions: MutableList<Emission> = mutableListOf()
    val audit: MutableList<AlarmAuditRecord> = mutableListOf()

    /** Incidenti toccati da un'apertura, un riarmo o una sostituzione nella chiamata corrente. */
    val touched: MutableSet<IncidentId> = mutableSetOf()

    fun finish(rejected: AlarmRejectReason? = null): AlarmStep = AlarmStep(
        state = base.copy(
            incidents = incidents,
            devices = devices,
            alertPathConditions = alertPathConditions,
            nextPhoneIncidentNumber = nextPhoneNumber,
        ),
        emissions = emissions,
        rejected = rejected,
        audit = audit,
    )

    fun unresolvedOf(deviceId: DeviceId): List<AlarmIncident> =
        incidents.values.filter { it.deviceId == deviceId && it.isUnresolved() }.sortedWith(compareBy(INCIDENT_ORDER) { it.id })

    fun find(deviceId: DeviceId, family: RiskFamily, sessionId: SessionId?): AlarmIncident? =
        incidents.values.firstOrNull {
            it.deviceId == deviceId && it.family == family && it.isUnresolved() &&
                (sessionId == null || it.sessionId == sessionId)
        }

    fun pathIncident(): AlarmIncident? =
        incidents.values.firstOrNull { it.family == RiskFamily.ALERT_PATH_COMPROMISED && it.isUnresolved() }

    fun record(
        kind: AlarmAuditKind,
        incident: AlarmIncident?,
        previous: String? = null,
        current: String? = null,
        rejected: AlarmRejectReason? = null,
        deviceId: DeviceId? = incident?.deviceId,
    ): AlarmAuditRecord = AlarmAuditRecord(
        at = now,
        wallClockMs = wallClockMs,
        kind = kind,
        incidentId = incident?.id,
        deviceId = deviceId,
        family = incident?.family,
        previous = previous,
        current = current,
        actionRevision = incident?.actionRevision,
        assessmentRevision = incident?.latestAssessmentRevision,
        reasons = incident?.reasons ?: emptySet(),
        evidenceIds = incident?.evidenceIds ?: emptySet(),
        idempotencyKeys = emptyList(),
        status = null,
        failureCode = null,
        rejected = rejected,
        policyVersion = policy.version,
    )

    /**
     * Apre un incidente. Gli step iniziali (`critical-0-*`, `warning-0`) non si emettono qui: li esegue
     * `applyTimeTransitions` nella stessa chiamata di `reduceAlarm`.
     */
    fun open(
        deviceId: DeviceId?,
        sessionId: SessionId?,
        family: RiskFamily,
        level: AlarmLevel,
        reasons: Set<ReasonCode>,
        evidenceIds: Set<EvidenceId>,
        assessmentRevision: Long,
        triggerRecordId: RecordId? = null,
        blockedChannels: Set<DeliveryChannel> = emptySet(),
    ): AlarmIncident {
        val id: IncidentId
        if (deviceId != null) {
            val ctx = devices.getValue(deviceId)
            // Mai riusare un id (e le sue chiavi di idempotenza), nemmeno dopo `DeviceRemoved` e una nuova associazione.
            var number = ctx.nextIncidentNumber
            while (incidents.containsKey(IncidentId("${deviceId.value}:i$number"))) number += 1
            id = IncidentId("${deviceId.value}:i$number")
            devices[deviceId] = ctx.copy(nextIncidentNumber = number + 1)
        } else {
            while (incidents.containsKey(IncidentId("phone:i$nextPhoneNumber"))) nextPhoneNumber += 1
            id = IncidentId("phone:i$nextPhoneNumber")
            nextPhoneNumber += 1
        }
        val incident = AlarmIncident(
            id = id,
            deviceId = deviceId,
            sessionId = sessionId,
            family = family,
            level = level,
            lifecycle = IncidentLifecycle.ACTIVE,
            openedAt = now,
            openedWallClockMs = wallClockMs,
            levelReachedAt = mapOf(level to now),
            armedAt = now,
            acknowledgement = null,
            actionRevision = 1,
            executedSteps = emptySet(),
            intentSeq = 0,
            activeChannels = emptyMap(),
            retryAt = emptyMap(),
            blockedChannels = blockedChannels,
            triggerRecordId = triggerRecordId,
            resolution = null,
            reasons = reasons,
            evidenceIds = evidenceIds,
            firstAssessmentRevision = assessmentRevision,
            latestAssessmentRevision = assessmentRevision,
            policyVersion = policy.version,
        )
        incidents[id] = incident
        touched += id
        audit += record(AlarmAuditKind.INCIDENT_OPENED, incident, previous = null, current = level.name)
        return incident
    }

    /** `ACTIVE` -> `RESOLUTION_PENDING`: `ALERT_STOP` su audio e vibrazione, poi `ALERT_UPDATE` (§9). */
    fun enterPending(incident: AlarmIncident, reasons: Set<ReasonCode>, evidenceIds: Set<EvidenceId>, revision: Long) {
        val stop = stopChannels(incident, StopScope.AUDIO_AND_VIBRATION)
        if (stop.isNotEmpty()) emissions += Emission(IntentKind.ALERT_STOP, incident.id, channels = stop)
        emissions += Emission(IntentKind.ALERT_UPDATE, incident.id, channels = UPDATE_CHANNELS)
        val next = incident.copy(
            lifecycle = IncidentLifecycle.RESOLUTION_PENDING,
            reasons = reasons,
            evidenceIds = evidenceIds,
            latestAssessmentRevision = revision,
        )
        incidents[incident.id] = next
        audit += record(
            AlarmAuditKind.LIFECYCLE_CHANGED, next,
            previous = incident.lifecycle.name, current = next.lifecycle.name,
        )
    }

    /**
     * `RESOLUTION_PENDING` -> `ACTIVE` = riarmo (§6, §8). Nessun intento: li emettono gli step
     * dell'escalation. La presa visione si annulla e gli step eseguiti si azzerano.
     */
    fun rearm(
        incident: AlarmIncident,
        reasons: Set<ReasonCode>,
        evidenceIds: Set<EvidenceId>,
        revision: Long,
        triggerRecordId: RecordId? = incident.triggerRecordId,
    ): AlarmIncident {
        val next = incident.copy(
            lifecycle = IncidentLifecycle.ACTIVE,
            armedAt = now,
            acknowledgement = null,
            actionRevision = incident.actionRevision + 1,
            executedSteps = emptySet(),
            reasons = reasons,
            evidenceIds = evidenceIds,
            latestAssessmentRevision = revision,
            triggerRecordId = triggerRecordId,
        )
        incidents[incident.id] = next
        touched += incident.id
        audit += record(
            AlarmAuditKind.LIFECYCLE_CHANGED, next,
            previous = incident.lifecycle.name, current = next.lifecycle.name,
        )
        audit += record(AlarmAuditKind.REARMED, next, previous = incident.actionRevision.toString(), current = next.actionRevision.toString())
        return next
    }

    /** Qualunque stato non risolto -> `RESOLVED`; `ALERT_STOP` su ogni canale attivo (§9). */
    fun resolve(
        incident: AlarmIncident,
        kind: ResolutionKind,
        evidenceIds: Set<EvidenceId> = emptySet(),
        supersededBy: IncidentId? = null,
        auditKind: AlarmAuditKind = AlarmAuditKind.LIFECYCLE_CHANGED,
    ): AlarmIncident {
        val stop = stopChannels(incident, StopScope.ALL)
        if (stop.isNotEmpty()) emissions += Emission(IntentKind.ALERT_STOP, incident.id, channels = stop)
        val next = incident.copy(
            lifecycle = IncidentLifecycle.RESOLVED,
            resolution = Resolution(kind, now, wallClockMs, evidenceIds, supersededBy),
        )
        incidents[incident.id] = next
        touched += incident.id
        audit += record(auditKind, next, previous = incident.lifecycle.name, current = next.lifecycle.name)
        return next
    }

    /**
     * Aggiorna motivi, evidenze e revisione (§5). `ALERT_UPDATE` solo se cambiano i motivi: due valutazioni
     * identiche non producono nulla (ALM-T09).
     */
    fun update(incident: AlarmIncident, reasons: Set<ReasonCode>, evidenceIds: Set<EvidenceId>, revision: Long) {
        if (reasons == incident.reasons && evidenceIds == incident.evidenceIds &&
            revision == incident.latestAssessmentRevision
        ) {
            return
        }
        if (reasons != incident.reasons) {
            emissions += Emission(IntentKind.ALERT_UPDATE, incident.id, channels = UPDATE_CHANNELS)
        }
        incidents[incident.id] = incident.copy(
            reasons = reasons,
            evidenceIds = evidenceIds,
            latestAssessmentRevision = revision,
        )
    }

    /**
     * `ALERT_PATH_COMPROMISED` (§4, §6) da stato: si apre con una condizione del percorso d'avviso e almeno
     * un dispositivo in sessione; si risolve senza condizioni se nessun canale resta bloccato (ogni
     * `Accepted` lo toglie da `blockedChannels`) oppure se nessun dispositivo è in sessione.
     */
    fun reconcileAlertPath() {
        val inSession = devices.values.any { it.openSessionId != null }
        val existing = pathIncident()
        if (existing == null) {
            if (alertPathConditions.isNotEmpty() && inSession) {
                open(null, null, RiskFamily.ALERT_PATH_COMPROMISED, AlarmLevel.WARNING, setOf(ReasonCode.ALERT_PATH_BLOCKED), emptySet(), 0)
            }
        } else if (alertPathConditions.isEmpty() && (existing.blockedChannels.isEmpty() || !inSession)) {
            resolve(existing, ResolutionKind.EVIDENCE)
        }
    }
}
