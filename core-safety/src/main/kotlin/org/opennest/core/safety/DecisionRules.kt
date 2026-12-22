package org.opennest.core.safety

import org.opennest.core.api.EvidenceId
import org.opennest.core.api.LinkState
import org.opennest.core.api.LoadState
import org.opennest.core.api.LocalAlarmView
import org.opennest.core.api.MonitoringClass
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.PlatformCondition
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.RecordId
import org.opennest.core.api.SafetyAssessment
import org.opennest.core.api.SafetyStatus
import org.opennest.core.api.SessionOrigin
import org.opennest.core.api.SignalValue
import org.opennest.core.api.ClosureState
import org.opennest.core.api.elapsedSince

// Procedura di decisione R0–R14 (RFC-003 §8.2) con motivi secondari (§8.3) ed evidenze (§6).
// Funzioni pure, solo tempo monotono. Confronti tra boot diversi: l'intervallo vale «scaduto».

/** Regola applicata; `R5B` è R5b (inserita dopo R5 senza rinumerare). */
internal enum class DecisionRule { R0, R1, R2, R3, R4, R5, R5B, R6, R7, R8, R9, R10, R11, R12, R13, R14 }

/** Esito interno: la valutazione, la regola che l'ha prodotta e le evidenze (utile ai test). */
internal data class DeviceDecision(
    val assessment: SafetyAssessment,
    val rule: DecisionRule,
    val evidences: List<Evidence>,
)

/** Classificazione del valore del primario ai fini della sessione. */
internal enum class PrimaryKind { POSITIVE, END, UNKNOWN, OTHER }

internal fun classifyPrimary(value: SignalValue?): PrimaryKind = when (value) {
    is SignalValue.SeatLoad -> when (value.state) {
        LoadState.LOAD_DETECTED -> PrimaryKind.POSITIVE
        LoadState.NO_LOAD -> PrimaryKind.END
        LoadState.UNKNOWN -> PrimaryKind.UNKNOWN
    }
    is SignalValue.Restraint -> when (value.state) {
        ClosureState.CLOSED -> PrimaryKind.POSITIVE
        ClosureState.OPEN -> PrimaryKind.END
        ClosureState.UNKNOWN -> PrimaryKind.UNKNOWN
    }
    else -> PrimaryKind.OTHER
}

/** `true` se `now` è strettamente prima di [limit]; boot diversi → `false` (scaduto). */
internal fun isBefore(now: MonotonicInstant, limit: MonotonicInstant): Boolean {
    val diff = now.elapsedSince(limit) ?: return false
    return diff < 0
}

/** `true` se da [since] sono trascorsi almeno [ms]; boot diversi → `true` (scaduto). */
internal fun hasElapsed(now: MonotonicInstant, since: MonotonicInstant, ms: Long): Boolean {
    val diff = now.elapsedSince(since) ?: return true
    return diff >= ms
}

/**
 * Condizione che spiega la perdita locale, con la precedenza di OBS-T47 (permesso prima della radio).
 * Coerente con [isLocalLoss]: `null` se la perdita non è locale.
 */
internal fun localLossCondition(
    device: DeviceSafetyMemory,
    platform: Map<PlatformCondition, MonotonicInstant>,
    policy: SafetyPolicy,
): PlatformCondition? {
    if (!isLocalLoss(device, platform, policy)) return null
    val lostAt = device.link.notConnectedSince ?: return null
    val grace = policy.byProfile[device.config.profile.profileId]?.linkLossGraceMs ?: return null
    return listOf(PlatformCondition.TRANSPORT_PERMISSION_MISSING, PlatformCondition.RADIO_OFF).firstOrNull { c ->
        val offset = platform[c]?.elapsedSince(lostAt)
        offset != null && offset <= grace
    }
}

private fun reasonOf(condition: PlatformCondition): ReasonCode =
    if (condition == PlatformCondition.TRANSPORT_PERMISSION_MISSING) ReasonCode.PERMISSION_MISSING else ReasonCode.RADIO_OFF

/**
 * Evidenza `SEPARATION_CONFIRMED` (R2), riservata (RFC-003 §6, OBS-T16): nella serie 0.x nessuna fonte
 * validata la produce e una disconnessione BLE non la produce mai. Lo stato non la contiene: la inietta
 * solo il punto `internal` [reduceSafetyWith], usato dai test; `reduceSafety` pubblico non ha alcun parametro
 * per produrla.
 */
internal fun separationConfirmedEvidence(device: DeviceSafetyMemory): Evidence = Evidence(
    id = EvidenceId("SEPARATION_CONFIRMED:${device.deviceId.value}"),
    deviceId = device.deviceId,
    kind = EvidenceKind.SEPARATION_CONFIRMED,
    validity = EvidenceValidity.CURRENT,
    canReduceRisk = false,
    sourceRecordIds = emptySet(),
)

private data class AlarmView(val view: LocalAlarmView, val recordId: RecordId?)

private fun localAlarmOf(device: DeviceSafetyMemory, now: MonotonicInstant, policy: SafetyPolicy): AlarmView {
    val record = device.latestBySignal[PhysicalSignal.DEVICE_LOCAL_ALARM] ?: return AlarmView(LocalAlarmView.NOT_CURRENT, null)
    val value = record.observation.value as? SignalValue.LocalAlarm
        ?: return AlarmView(LocalAlarmView.NOT_CURRENT, record.recordId)
    if (recordValidity(device, PhysicalSignal.DEVICE_LOCAL_ALARM, now, policy) != EvidenceValidity.CURRENT) {
        return AlarmView(LocalAlarmView.NOT_CURRENT, record.recordId)
    }
    val view = when {
        value.active -> LocalAlarmView.ACTIVE_CURRENT
        canReduceRisk(device, PhysicalSignal.DEVICE_LOCAL_ALARM, now, policy) -> LocalAlarmView.INACTIVE_CURRENT
        else -> LocalAlarmView.NOT_CURRENT
    }
    return AlarmView(view, record.recordId)
}

private class Outcome(
    val rule: DecisionRule,
    val status: SafetyStatus,
    val reason: ReasonCode,
    val evidences: List<Evidence>,
)

/** Applica la prima regola R0…R14 che corrisponde (R5b dopo R5) e aggiunge i motivi secondari. */
internal fun decideDevice(
    state: SafetyState,
    device: DeviceSafetyMemory,
    now: MonotonicInstant,
    policy: SafetyPolicy,
    transition: SessionTransition,
    separationConfirmed: Boolean = false,
): DeviceDecision {
    val config = device.config
    val profilePolicy = policy.byProfile[config.profile.profileId]
    val primary = config.profile.primarySignal
    val pRecord = primary?.let { device.latestBySignal[it] }
    val pCurrent = primary != null && recordValidity(device, primary, now, policy) == EvidenceValidity.CURRENT
    val pKind = classifyPrimary(pRecord?.observation?.value)
    val pEvidence = primaryEvidence(device, now, policy)
    val pCanReduce = primary != null && canReduceRisk(device, primary, now, policy)
    val session = device.session
    val link = device.link
    val connected = link.state == LinkState.CONNECTED
    val alarm = localAlarmOf(device, now, policy)
    val gap = device.primaryGap
    val positiveEvidence = lastPositiveEvidence(device, now, policy)
    val localCondition = localLossCondition(device, state.platform, policy)

    fun out(rule: DecisionRule, status: SafetyStatus, reason: ReasonCode, vararg evidences: Evidence?) =
        Outcome(rule, status, reason, evidences.filterNotNull())

    val outcome: Outcome = run {
        // R0: disabilitato. Con una sessione aperta non si applica mai (INV-008).
        if (!config.monitoringEnabled && session == null) {
            return@run out(DecisionRule.R0, SafetyStatus.NOT_MONITORING, ReasonCode.MONITORING_DISABLED)
        }
        // R1
        if (session == null && config.monitoringClass == MonitoringClass.RESEARCH_ONLY) {
            return@run out(DecisionRule.R1, SafetyStatus.NOT_MONITORING, ReasonCode.PROFILE_RESEARCH_ONLY)
        }
        // R2: sessione e separazione confermata (mai prodotta dalla serie 0.x).
        if (session != null && separationConfirmed) {
            return@run out(
                DecisionRule.R2, SafetyStatus.DANGER, ReasonCode.SEPARATION_CONFIRMED,
                separationConfirmedEvidence(device),
            )
        }
        // R3
        if (alarm.view == LocalAlarmView.ACTIVE_CURRENT) {
            val record = device.latestBySignal[PhysicalSignal.DEVICE_LOCAL_ALARM]
            val evidence = record?.let { recordEvidence(device, it, now, policy) }
            return@run out(DecisionRule.R3, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.HARDWARE_ALARM, evidence)
        }
        if (session != null) {
            // R4: perdita locale, limitata nel tempo (OBS-016).
            val sinceLoss = link.notConnectedSince?.let { now.elapsedSince(it) }
            if (localCondition != null && sinceLoss != null && sinceLoss < policy.localLossEscalationMs) {
                return@run out(
                    DecisionRule.R4, SafetyStatus.ATTENTION_REQUIRED, reasonOf(localCondition),
                    platformEvidence(device, state.platform, localCondition), positiveEvidence,
                )
            }
            if (!connected) {
                // R5: grazia in corso e primario ancora transitorio. Senza grazia o senza gap: non transitorio.
                val graceEnd = graceEnd(device, policy)
                if (graceEnd != null && isBefore(now, graceEnd) && gap != null && isBefore(now, gap.transientUntil)) {
                    return@run out(
                        DecisionRule.R5, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_INTERRUPTED,
                        linkEvidence(device, EvidenceKind.LINK_INTERRUPTED), positiveEvidence,
                    )
                }
                // R5b
                if (isLossInTransit(device, state.motion, now, policy)) {
                    return@run out(
                        DecisionRule.R5B, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_LOST_IN_TRANSIT,
                        linkEvidence(device, EvidenceKind.LINK_LOST), positiveEvidence,
                    )
                }
                // R6: risposta alla lettura più grave (SAF-007); mai MONITORING_LOST in sessione.
                return@run out(
                    DecisionRule.R6, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY,
                    linkEvidence(device, EvidenceKind.LINK_LOST), positiveEvidence,
                )
            }
            // R7
            if (config.monitoringClass == MonitoringClass.RESEARCH_ONLY || !pCurrent) {
                val fault = primary?.let { blockingFault(device, it) }
                val syncEnd = link.connectedSince?.let { it.plusMs(profilePolicy?.syncTimeoutMs ?: 0L) }
                val syncPending = syncEnd != null && isBefore(now, syncEnd) && gap != null &&
                    isBefore(now, gap.transientUntil)
                val staleByAge = primary != null &&
                    recordValidity(device, primary, now, policy) == EvidenceValidity.STALE
                val reason = when {
                    config.monitoringClass == MonitoringClass.RESEARCH_ONLY && !config.firmwareSupported ->
                        ReasonCode.FIRMWARE_UNSUPPORTED
                    config.monitoringClass == MonitoringClass.RESEARCH_ONLY -> ReasonCode.PROFILE_RESEARCH_ONLY
                    fault != null -> ReasonCode.DEVICE_FAULT
                    staleByAge -> ReasonCode.OBSERVATION_STALE
                    syncPending -> ReasonCode.SYNC_PENDING
                    else -> ReasonCode.SENSOR_STATE_UNKNOWN
                }
                val evidence = if (reason == ReasonCode.DEVICE_FAULT && fault != null) {
                    faultEvidence(device, fault)
                } else {
                    pEvidence
                }
                return@run out(DecisionRule.R7, SafetyStatus.ATTENTION_REQUIRED, reason, evidence)
            }
            // R8
            if (pKind == PrimaryKind.UNKNOWN) {
                return@run out(
                    DecisionRule.R8, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.SENSOR_STATE_UNKNOWN, pEvidence,
                )
            }
            // R9
            if (pKind == PrimaryKind.END && !pCanReduce) {
                return@run out(
                    DecisionRule.R9, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.NEGATIVE_EVIDENCE_UNVERIFIED, pEvidence,
                )
            }
            // R10
            if (pKind == PrimaryKind.POSITIVE) {
                val reason = if (config.monitoringClass == MonitoringClass.RESTRAINT) {
                    ReasonCode.RESTRAINT_CLOSED_ONLY
                } else {
                    ReasonCode.OCCUPANCY_OBSERVED
                }
                return@run out(DecisionRule.R10, SafetyStatus.MONITORING, reason, pEvidence)
            }
            if (pKind == PrimaryKind.END) {
                // Fine in conferma (S3). Se `endCandidate` mancasse (reducer non passato dalle regole di
                // sessione) si resta comunque in conferma: esito prudente, la sessione non si chiude qui.
                return@run out(DecisionRule.R10, SafetyStatus.MONITORING, ReasonCode.SESSION_END_PENDING, pEvidence)
            }
            // Nessuna regola specifica: in sessione mai uno stato rassicurante né NOT_MONITORING (INV-008).
            return@run out(
                DecisionRule.R8, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.SENSOR_STATE_UNKNOWN, pEvidence,
            )
        }
        // Da qui nessuna sessione.
        // R11
        if (device.blindSinceRecovery) {
            return@run out(DecisionRule.R11, SafetyStatus.MONITORING_LOST, ReasonCode.RECOVERY_GAP)
        }
        // R12
        val syncTimeout = profilePolicy?.syncTimeoutMs
        val connectedSince = link.connectedSince
        if (connected && syncTimeout != null &&
            (connectedSince == null || hasElapsed(now, connectedSince, syncTimeout)) &&
            (!pCurrent || pKind == PrimaryKind.UNKNOWN)
        ) {
            return@run out(
                DecisionRule.R12, SafetyStatus.MONITORING_LOST, ReasonCode.SENSOR_STATE_UNKNOWN, pEvidence,
            )
        }
        // R13
        if (config.monitoringClass == MonitoringClass.OCCUPANCY && pCurrent &&
            (pRecord?.observation?.value as? SignalValue.SeatLoad)?.state == LoadState.NO_LOAD && pCanReduce
        ) {
            return@run out(DecisionRule.R13, SafetyStatus.EMPTY_OBSERVED, ReasonCode.EMPTY_SEAT_OBSERVED, pEvidence)
        }
        // R14
        out(
            DecisionRule.R14, SafetyStatus.NOT_MONITORING,
            transition.endedReason ?: ReasonCode.NO_ACTIVE_SESSION,
        )
    }

    val evidences = LinkedHashMap<String, Evidence>()
    fun addEvidence(evidence: Evidence?) {
        if (evidence != null) evidences[evidence.id.value] = evidence
    }
    outcome.evidences.forEach(::addEvidence)

    val reasons = linkedSetOf(outcome.reason)

    // Motivi secondari (§8.3).
    if (transition.started) reasons += ReasonCode.SESSION_STARTED
    transition.endedReason?.let { reasons += it }
    if ((outcome.rule == DecisionRule.R5 || outcome.rule == DecisionRule.R6) && link.graceOrigin == GraceOrigin.RECOVERY) {
        reasons += ReasonCode.RESTART_RECOVERY
    }
    if ((outcome.rule == DecisionRule.R5B || outcome.rule == DecisionRule.R6) && localCondition != null) {
        reasons += reasonOf(localCondition)
        addEvidence(platformEvidence(device, state.platform, localCondition))
    }
    if (session?.origin == SessionOrigin.STATE_LOSS) reasons += ReasonCode.STATE_LOST
    if (outcome.rule == DecisionRule.R1 && !config.firmwareSupported) reasons += ReasonCode.FIRMWARE_UNSUPPORTED
    val battery = device.latestBySignal[PhysicalSignal.DEVICE_BATTERY]
    if ((battery?.observation?.value as? SignalValue.Battery)?.low == true) {
        reasons += ReasonCode.BATTERY_LOW
        addEvidence(recordEvidence(device, battery, now, policy))
    }
    if (session != null) {
        val blocked = listOf(
            PlatformCondition.ALERT_PERMISSION_MISSING,
            PlatformCondition.ALERT_CHANNEL_BLOCKED,
            PlatformCondition.BACKGROUND_EXECUTION_RESTRICTED,
        ).filter { it in state.platform }
        if (blocked.isNotEmpty()) {
            reasons += ReasonCode.ALERT_PATH_BLOCKED
            blocked.forEach { addEvidence(platformEvidence(device, state.platform, it)) }
        }
    }
    // DEVICE_FAULT secondario: fault su un segnale non primario, oppure sul primario in R12.
    device.faults.entries.sortedBy { it.key.name }.forEach { (signal, fault) ->
        if (fault.kind == SignalFaultKind.DEGRADED) return@forEach
        val isPrimary = signal == primary
        if (!isPrimary || outcome.rule == DecisionRule.R12) {
            reasons += ReasonCode.DEVICE_FAULT
            addEvidence(faultEvidence(device, fault))
        }
    }

    val sorted = evidences.values.sortedBy { it.id.value }
    val assessment = SafetyAssessment(
        deviceId = device.deviceId,
        revision = 0,
        status = outcome.status,
        primaryReason = outcome.reason,
        reasons = reasons,
        localAlarm = alarm.view,
        localAlarmRecordId = alarm.recordId,
        primaryCanReduceRisk = primary != null && isPrimaryUsable(device, now, policy) && pCanReduce,
        evidenceIds = sorted.mapTo(LinkedHashSet()) { it.id },
        sessionId = session?.sessionId,
        monitoringClass = config.monitoringClass,
        maturity = config.profile.maturity,
        evaluatedAt = now,
    )
    return DeviceDecision(assessment, outcome.rule, sorted)
}
