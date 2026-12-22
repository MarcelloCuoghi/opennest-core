package org.opennest.core.safety

import org.opennest.core.api.ClosureState
import org.opennest.core.api.LinkState
import org.opennest.core.api.LoadState
import org.opennest.core.api.MonitoringClass
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.ObservationQuality
import org.opennest.core.api.OrderingGuarantee
import org.opennest.core.api.PhoneMotion
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.PlatformCondition
import org.opennest.core.api.SignalValue
import org.opennest.core.api.UpdateMode
import org.opennest.core.api.elapsedSince

// Predicati puri di RFC-003 §4.1, §4.2, §5.5, §7.1 e §8.2. Nessuna mutazione dello stato.

/** Validità dell'ultimo record di [signal] a [now] (§4.1); `null` se non esiste alcun record. */
internal fun recordValidity(
    device: DeviceSafetyMemory,
    signal: PhysicalSignal,
    now: MonotonicInstant,
    policy: SafetyPolicy,
): EvidenceValidity? {
    val record = device.latestBySignal[signal] ?: return null
    // 1. un altro boot
    if (record.receivedAt.boot != now.boot) return EvidenceValidity.HISTORICAL
    // 2. collegamento, connessione o profilo diversi
    if (device.link.state != LinkState.CONNECTED ||
        record.connectionSerial != device.link.connectionSerial ||
        record.profileId != device.config.profile.profileId
    ) {
        return EvidenceValidity.HISTORICAL
    }
    // 3. fault più recente del record
    val fault = device.faults[signal]
    if (fault != null && fault.kind != SignalFaultKind.DEGRADED && fault.ingressSequence > record.ingressSequence) {
        return EvidenceValidity.STALE
    }
    // 4. età massima per HEARTBEAT e READ_ON_DEMAND; ON_CHANGE resta corrente finché la connessione è la stessa
    val mode = device.config.profile.capabilities[signal]?.semantics?.updateMode
    if (mode == UpdateMode.HEARTBEAT || mode == UpdateMode.READ_ON_DEMAND) {
        val maxAge = policy.byProfile[record.profileId]?.maxObservationAgeMs?.get(signal)
            ?: return EvidenceValidity.STALE // età non definita: esito prudente
        val age = now.elapsedSince(record.receivedAt) ?: return EvidenceValidity.HISTORICAL
        if (age >= maxAge) return EvidenceValidity.STALE
    }
    return EvidenceValidity.CURRENT
}

/** Il record più recente di [signal] può ridurre il rischio (§4.2, condizioni 1–6). */
internal fun canReduceRisk(
    device: DeviceSafetyMemory,
    signal: PhysicalSignal,
    now: MonotonicInstant,
    policy: SafetyPolicy,
): Boolean {
    val record = device.latestBySignal[signal] ?: return false
    val capability = device.config.profile.capabilities[signal] ?: return false
    return recordValidity(device, signal, now, policy) == EvidenceValidity.CURRENT &&
        record.observation.quality == ObservationQuality.DIRECT &&
        (
            capability.semantics.ordering == OrderingGuarantee.DEVICE_SEQUENCE ||
                capability.semantics.ordering == OrderingGuarantee.CONNECTION_ORDER
            ) &&
        device.faults[signal]?.kind != SignalFaultKind.DEGRADED &&
        device.config.monitoringClass != MonitoringClass.RESEARCH_ONLY &&
        !(record.connectSample && !capability.semantics.connectSampleFresh)
}

/** Primario utilizzabile: `P` corrente e con stato diverso da `UNKNOWN` (§7.1). */
internal fun isPrimaryUsable(device: DeviceSafetyMemory, now: MonotonicInstant, policy: SafetyPolicy): Boolean {
    val primary = device.config.profile.primarySignal ?: return false
    if (recordValidity(device, primary, now, policy) != EvidenceValidity.CURRENT) return false
    return when (val value = device.latestBySignal[primary]?.observation?.value) {
        is SignalValue.SeatLoad -> value.state != LoadState.UNKNOWN
        is SignalValue.Restraint -> value.state != ClosureState.UNKNOWN
        else -> false
    }
}

/** Contesto di viaggio recente: `t < confirmedAt + motionMaxAgeMs` (§5.5), nello stesso boot. */
internal fun isMotionRecent(motion: MotionStatus, now: MonotonicInstant, policy: SafetyPolicy): Boolean {
    val confirmedAt = motion.confirmedAt ?: return false
    val age = now.elapsedSince(confirmedAt) ?: return false
    return age < policy.motionMaxAgeMs
}

/** Telefono «in viaggio» a [now] (§5.5). */
internal fun isPhoneInTravel(motion: MotionStatus, now: MonotonicInstant, policy: SafetyPolicy): Boolean {
    if (!isMotionRecent(motion, now, policy) || motion.travelSince == null) return false
    return when (motion.motion) {
        PhoneMotion.VEHICLE_MOVING -> true
        PhoneMotion.STATIONARY -> {
            val since = motion.since ?: return false
            val stopped = now.elapsedSince(since) ?: return false
            stopped < policy.vehicleStopToleranceMs
        }
        PhoneMotion.ON_FOOT, PhoneMotion.UNKNOWN -> false
    }
}

/**
 * Classificazione `lostInTransit` alla transizione «da `CONNECTED`» (§5.5): da calcolare con lo stato
 * **prima** di azzerare `connectedSince`. Le tre condizioni devono valere tutte a [receivedAt].
 */
internal fun classifyLossInTransit(
    device: DeviceSafetyMemory,
    motion: MotionStatus,
    receivedAt: MonotonicInstant,
    policy: SafetyPolicy,
): Boolean {
    if (!isMotionRecent(motion, receivedAt, policy) || motion.motion != PhoneMotion.VEHICLE_MOVING) return false
    val travelSince = motion.travelSince ?: return false
    val connectedSince = device.link.connectedSince ?: return false
    val connectedBeforeTravel = travelSince.elapsedSince(connectedSince) ?: return false
    if (connectedBeforeTravel < 0) return false
    val travelDuration = receivedAt.elapsedSince(travelSince) ?: return false
    return travelDuration >= policy.coTravelMinMs
}

/** Perdita locale (§8.2): `L` non connesso e radio o permesso comparsi non oltre `notConnectedSince + G`. */
internal fun isLocalLoss(
    device: DeviceSafetyMemory,
    platform: Map<PlatformCondition, MonotonicInstant>,
    policy: SafetyPolicy,
): Boolean {
    if (device.link.state == LinkState.CONNECTED) return false
    val lostAt = device.link.notConnectedSince ?: return false
    val grace = policy.byProfile[device.config.profile.profileId]?.linkLossGraceMs ?: return false
    return listOf(PlatformCondition.TRANSPORT_PERMISSION_MISSING, PlatformCondition.RADIO_OFF).any { condition ->
        val presentSince = platform[condition] ?: return@any false
        val offset = presentSince.elapsedSince(lostAt) ?: return@any false
        offset <= grace
    }
}

/** Fine della grazia corrente (§8.2); `null` se non c'è una grazia. */
internal fun graceEnd(device: DeviceSafetyMemory, policy: SafetyPolicy): MonotonicInstant? {
    val from = device.link.graceFrom ?: return null
    val profile = policy.byProfile[device.config.profile.profileId] ?: return null
    return when (device.link.graceOrigin ?: return null) {
        GraceOrigin.LOSS -> from.plusMs(profile.linkLossGraceMs)
        GraceOrigin.RECOVERY -> from.plusMs(policy.recoveryGraceMs)
        GraceOrigin.LOCAL_CAUSE_CLEARED -> {
            val recoveryEnd = from.plusMs(policy.recoveryGraceMs)
            val escalation = device.link.notConnectedSince?.plusMs(policy.localLossEscalationMs)
            if (escalation == null) recoveryEnd else (minOf(recoveryEnd, escalation) ?: recoveryEnd)
        }
    }
}

/** Perdita in viaggio (§5.5): `L` non connesso, `lostInTransit` vero e telefono in viaggio a [now]. */
internal fun isLossInTransit(
    device: DeviceSafetyMemory,
    motion: MotionStatus,
    now: MonotonicInstant,
    policy: SafetyPolicy,
): Boolean =
    device.link.state != LinkState.CONNECTED && device.link.lostInTransit && isPhoneInTravel(motion, now, policy)
