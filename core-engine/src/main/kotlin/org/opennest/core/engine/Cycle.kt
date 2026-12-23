package org.opennest.core.engine

import org.opennest.core.alarm.AlarmAuditRecord
import org.opennest.core.alarm.AlarmInput
import org.opennest.core.alarm.AlarmPolicyConfig
import org.opennest.core.alarm.AlarmState
import org.opennest.core.alarm.AlarmUserAction
import org.opennest.core.alarm.IncidentLifecycle
import org.opennest.core.alarm.reduceAlarm
import org.opennest.core.api.Deadline
import org.opennest.core.api.DeadlineUrgency
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.PlatformEvent
import org.opennest.core.api.RecoveryGap
import org.opennest.core.api.elapsedSince
import org.opennest.core.safety.RejectReason
import org.opennest.core.safety.SafetyAuditKind
import org.opennest.core.safety.SafetyAuditRecord
import org.opennest.core.safety.SafetyInput
import org.opennest.core.safety.SafetyPolicy
import org.opennest.core.safety.SafetyState
import org.opennest.core.safety.reduceSafety

// Parte pura del ciclo (RFC-007 §4.1, punti 3–5 e scelta della scadenza): nessuna porta, nessuna coroutine.

internal sealed interface CycleInput {
    val kind: String

    data class External(val input: EngineInput) : CycleInput {
        override val kind: String get() = kindOf(input)
    }

    data class Recovery(val gap: RecoveryGap, val lastCommitAt: MonotonicInstant?) : CycleInput {
        override val kind: String get() = "Recovery.Loaded"
    }
}

internal data class CycleResult(
    val safety: SafetyState,
    val alarm: AlarmState,
    val deadline: Deadline?,
    val safetyAudit: List<SafetyAuditRecord>,
    val alarmAudit: List<AlarmAuditRecord>,
    val safetyRejected: Boolean,
    val clockViolation: Boolean,
)

/** Una chiamata a `reduceSafety`, poi le chiamate a `reduceAlarm` nell'ordine canonico, `Tick` per ultimo. */
internal fun reduceCycle(
    safety: SafetyState,
    alarm: AlarmState,
    input: CycleInput,
    receivedAt: MonotonicInstant,
    now: MonotonicInstant,
    wallClockMs: Long,
    stateLost: Boolean,
    safetyPolicy: SafetyPolicy,
    alarmPolicy: AlarmPolicyConfig,
): CycleResult {
    val reduction = reduceSafety(safety, safetyInput(input, receivedAt, stateLost), now, wallClockMs, safetyPolicy)
    if (reduction.rejected == RejectReason.CLOCK_VIOLATION) {
        return CycleResult(safety, alarm, null, reduction.audit, emptyList(), safetyRejected = true, clockViolation = true)
    }

    val alarmInputs = buildList {
        when (input) {
            is CycleInput.Recovery -> add(AlarmInput.RuntimeRecovered(input.gap))
            is CycleInput.External -> directAlarmInput(input.input)?.let(::add)
        }
        reduction.removedDevices.forEach { add(AlarmInput.DeviceRemoved(it)) }
        // Al ripristino si inviano tutte le valutazioni: `RuntimeRecovered` ha messo ogni dispositivo in attesa di
        // una valutazione non transitoria (RFC-004 §10), e con una invariata l'escalation resterebbe ferma.
        val assessments = when (input) {
            is CycleInput.Recovery -> reduction.state.devices.values.mapNotNull { it.assessment }
            is CycleInput.External -> reduction.changedAssessments
        }
        assessments.sortedBy { it.deviceId.value }.forEach { assessment ->
            add(AlarmInput.AssessmentChanged(assessment, reduction.sessionEvents.filter { it.deviceId == assessment.deviceId }))
        }
        add(AlarmInput.Tick)
    }

    var state = alarm
    var alarmDeadline: Deadline? = null
    val audit = mutableListOf<AlarmAuditRecord>()
    for (alarmInput in alarmInputs) {
        val step = reduceAlarm(state, alarmInput, now, wallClockMs, alarmPolicy)
        state = step.state
        alarmDeadline = step.nextDeadlineAt
        audit += step.audit
    }
    return CycleResult(
        safety = reduction.state,
        alarm = state,
        deadline = mergeDeadlines(reduction.nextEvaluationAt, alarmDeadline),
        safetyAudit = reduction.audit,
        alarmAudit = audit,
        safetyRejected = reduction.rejected != null,
        clockViolation = false,
    )
}

private fun safetyInput(input: CycleInput, receivedAt: MonotonicInstant, stateLost: Boolean): SafetyInput = when (input) {
    is CycleInput.Recovery -> SafetyInput.ProcessRecovered(input.gap, input.lastCommitAt, receivedAt)
    is CycleInput.External -> when (val external = input.input) {
        is EngineInput.FromAdapter -> SafetyInput.Adapter(external.event, receivedAt)
        is EngineInput.FromPlatform -> SafetyInput.Platform(external.event, receivedAt)
        is EngineInput.Configure -> SafetyInput.Configure(
            deviceId = external.deviceId,
            profile = external.profile,
            monitoringEnabled = external.monitoringEnabled,
            firmwareSupported = external.firmwareSupported,
            riskReviewConfirmed = external.riskReviewConfirmed,
            stateLost = stateLost,
            receivedAt = receivedAt,
        )
        is EngineInput.User -> when (val action = external.action) {
            is AlarmUserAction.ConfirmPhysicalCheck -> SafetyInput.Attestation(action.deviceId, receivedAt)
            is AlarmUserAction.Acknowledge, is AlarmUserAction.SnoozeWarning -> SafetyInput.Tick
        }
        is EngineInput.Receipt, EngineInput.ConfigurationCompleted, EngineInput.Tick -> SafetyInput.Tick
    }
}

/** Punti 5.2 e 5.3. Un `MotionChanged` arriva all'allarme solo tramite le valutazioni cambiate. */
private fun directAlarmInput(input: EngineInput): AlarmInput? = when (input) {
    is EngineInput.User -> AlarmInput.UserAction(input.action)
    is EngineInput.Receipt -> AlarmInput.DeliveryResult(input.receipt)
    is EngineInput.FromPlatform -> (input.event as? PlatformEvent.ConditionsChanged)?.let { AlarmInput.PlatformChanged(it.conditions) }
    is EngineInput.FromAdapter, is EngineInput.Configure, EngineInput.ConfigurationCompleted, EngineInput.Tick -> null
}

/** La minima delle due, con l'urgenza maggiore (ENG-005). */
internal fun mergeDeadlines(a: Deadline?, b: Deadline?): Deadline? {
    if (a == null || b == null) return a ?: b
    val critical = a.urgency == DeadlineUrgency.CRITICAL_WINDOW || b.urgency == DeadlineUrgency.CRITICAL_WINDOW
    val aFirst = (b.at.elapsedSince(a.at) ?: 0L) >= 0L
    return Deadline(if (aFirst) a.at else b.at, if (critical) DeadlineUrgency.CRITICAL_WINDOW else DeadlineUrgency.NORMAL)
}

/** Disattivazione o rimozione con incidenti non risolti del dispositivo, senza revisione del rischio (ENG-T18). */
internal fun needsRiskReview(configure: EngineInput.Configure, alarm: AlarmState): Boolean {
    val stopsMonitoring = configure.profile == null || !configure.monitoringEnabled
    return stopsMonitoring && !configure.riskReviewConfirmed &&
        alarm.incidents.values.any { it.deviceId == configure.deviceId && it.lifecycle != IncidentLifecycle.RESOLVED }
}

/** Il reducer di sicurezza vede solo le sessioni: il rifiuto per gli incidenti lo registra l'engine. */
internal fun riskReviewRejection(
    configure: EngineInput.Configure,
    safety: SafetyState,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: SafetyPolicy,
): SafetyAuditRecord {
    val device = safety.devices[configure.deviceId]
    val assessment = device?.assessment
    return SafetyAuditRecord(
        at = now,
        wallClockMs = wallClockMs,
        kind = SafetyAuditKind.INPUT_REJECTED,
        inputKind = kindOf(configure),
        deviceId = configure.deviceId,
        previousRevision = assessment?.revision,
        revision = assessment?.revision,
        previousStatus = assessment?.status,
        status = assessment?.status,
        previousPrimaryReason = assessment?.primaryReason,
        primaryReason = assessment?.primaryReason,
        reasons = emptySet(),
        evidenceIds = emptySet(),
        recordIds = emptySet(),
        sessionEvent = null,
        rejected = RejectReason.RISK_REVIEW_REQUIRED,
        policyVersion = policy.version,
        profileId = device?.config?.profile?.profileId,
        adapterVersion = device?.config?.profile?.adapterVersion,
    )
}
