package org.opennest.core.safety

import org.opennest.core.api.CapabilityAccess
import org.opennest.core.api.ClosureState
import org.opennest.core.api.DeviceId
import org.opennest.core.api.DeviceProfile
import org.opennest.core.api.LinkState
import org.opennest.core.api.LoadState
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.SessionEvent
import org.opennest.core.api.SessionId
import org.opennest.core.api.SessionOrigin
import org.opennest.core.api.SignalValue
import org.opennest.core.api.StateOnConnect
import org.opennest.core.api.UpdateMode
import org.opennest.core.api.monitoringClass

// `Configure` (RFC-003 §12, §10.4, S1) e `Attestation` (S2).

private val DEVICE_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,64}")
private const val RESERVED_DEVICE_ID = "phone"
private val RESERVED_SIGNALS = setOf(PhysicalSignal.MOTION, PhysicalSignal.VEHICLE_IGNITION, PhysicalSignal.VEHICLE_DOOR)

/** `DeviceId`: solo `[A-Za-z0-9_-]`, al massimo 64 caratteri; `phone` è riservato (RFC-003 §7.1). */
internal fun isValidDeviceId(id: DeviceId): Boolean = DEVICE_ID_PATTERN.matches(id.value) && id.value != RESERVED_DEVICE_ID

/** Validazione del profilo (RFC-002 §4.1). */
internal fun isProfileValid(profile: DeviceProfile): Boolean {
    val capabilities = profile.capabilities
    val primary = profile.primarySignal
    if (primary != null) {
        if (primary != PhysicalSignal.SEAT_OCCUPANCY && primary != PhysicalSignal.RESTRAINT_CLOSURE) return false
        if (primary !in capabilities) return false
    }
    val seat = capabilities[PhysicalSignal.SEAT_OCCUPANCY]
    val restraint = capabilities[PhysicalSignal.RESTRAINT_CLOSURE]
    if (seat != null && restraint != null &&
        seat.access >= CapabilityAccess.READABLE && restraint.access >= CapabilityAccess.READABLE &&
        primary != PhysicalSignal.SEAT_OCCUPANCY
    ) {
        return false
    }
    for ((signal, capability) in capabilities) {
        if (signal in RESERVED_SIGNALS) return false
        val semantics = capability.semantics
        if (semantics.updateMode == UpdateMode.HEARTBEAT && (semantics.heartbeatIntervalMs ?: 0L) <= 0L) return false
        if (semantics.stateOnConnect == StateOnConnect.HEARTBEAT_ONLY && semantics.updateMode != UpdateMode.HEARTBEAT) return false
    }
    if (PhysicalSignal.AMBIENT_TEMPERATURE in capabilities) {
        val range = profile.temperatureRangeCelsius ?: return false
        if (!range.minCelsius.isFinite() || !range.maxCelsius.isFinite() || range.minCelsius >= range.maxCelsius) return false
    }
    return true
}

/** Policy completa e coerente per il profilo (RFC-003 §4.3); `false` → `POLICY_MISSING`. */
internal fun isPolicyComplete(profile: DeviceProfile, policy: SafetyPolicy): Boolean {
    if (policy.vehicleStopToleranceMs <= 0L || policy.coTravelMinMs <= 0L || policy.motionMaxAgeMs <= 0L) return false
    val profilePolicy = policy.byProfile[profile.profileId] ?: return false
    // Durate negative o intervalli incoerenti disattiverebbero grazie e isteresi senza alcun rifiuto.
    if (policy.recoveryGraceMs < 0L || policy.localLossEscalationMs < 0L) return false
    if (profilePolicy.linkLossGraceMs < 0L || profilePolicy.syncTimeoutMs < 0L || profilePolicy.sessionEndConfirmMs < 0L) return false
    for ((signal, capability) in profile.capabilities) {
        val semantics = capability.semantics
        when (semantics.updateMode) {
            UpdateMode.HEARTBEAT -> {
                val maxAge = profilePolicy.maxObservationAgeMs[signal] ?: return false
                val interval = semantics.heartbeatIntervalMs ?: return false
                if (maxAge <= interval) return false
            }
            UpdateMode.READ_ON_DEMAND -> {
                val maxAge = profilePolicy.maxObservationAgeMs[signal] ?: return false
                if (maxAge <= 0L) return false
            }
            UpdateMode.ON_CHANGE -> Unit
        }
    }
    return true
}

/** Chiude la sessione: `primaryGap` ed `endCandidate` si annullano; restituisce l'evento `Ended`. */
internal fun endSession(
    device: DeviceSafetyMemory,
    at: MonotonicInstant,
    reason: ReasonCode,
): Pair<DeviceSafetyMemory, SessionEvent.Ended> {
    val session = checkNotNull(device.session) { "nessuna sessione da chiudere" }
    return device.copy(session = null, primaryGap = null) to
        SessionEvent.Ended(device.deviceId, session.sessionId, at, reason)
}

internal fun ingestConfigure(state: SafetyState, input: SafetyInput.Configure, policy: SafetyPolicy): IngressStep {
    val id = input.deviceId
    val at = input.receivedAt
    if (id in state.retiredDevices) return IngressStep.Reject(RejectReason.DEVICE_RETIRED)
    val existing = state.devices[id]
    val profile = input.profile

    if (profile == null) {
        // Rimozione (S1): con sessione aperta serve la revisione del rischio.
        if (existing == null) return IngressStep.Reject(RejectReason.UNKNOWN_DEVICE)
        var events = emptyList<SessionEvent>()
        if (existing.session != null) {
            if (!input.riskReviewConfirmed) return IngressStep.Reject(RejectReason.RISK_REVIEW_REQUIRED)
            events = listOf(endSession(existing, at, ReasonCode.MONITORING_DISABLED).second)
        }
        val next = state.copy(devices = state.devices - id, retiredDevices = state.retiredDevices + id)
        return IngressStep.Ok(next, events, listOf(id))
    }

    if (!isValidDeviceId(id) || !isProfileValid(profile)) return IngressStep.Reject(RejectReason.SCHEMA)
    if (!isPolicyComplete(profile, policy)) return IngressStep.Reject(RejectReason.POLICY_MISSING)
    val config = DeviceConfig(
        profile = profile,
        monitoringEnabled = input.monitoringEnabled,
        firmwareSupported = input.firmwareSupported,
        monitoringClass = monitoringClass(profile, input.firmwareSupported),
    )

    if (existing == null) return newDevice(state, id, config, input.stateLost, at, policy)

    // Riconfigurazione: sessione e collegamento si conservano; la classe è ricalcolata.
    val reconfigured = existing.copy(config = config)
    if (!input.monitoringEnabled && reconfigured.session != null) {
        if (!input.riskReviewConfirmed) return IngressStep.Reject(RejectReason.RISK_REVIEW_REQUIRED)
        val (ended, event) = endSession(reconfigured, at, ReasonCode.MONITORING_DISABLED)
        return IngressStep.Ok(state.withDevice(ended), listOf(event))
    }
    return IngressStep.Ok(state.withDevice(reconfigured))
}

private fun newDevice(
    state: SafetyState,
    id: DeviceId,
    config: DeviceConfig,
    stateLost: Boolean,
    at: MonotonicInstant,
    policy: SafetyPolicy,
): IngressStep {
    var device = DeviceSafetyMemory(
        deviceId = id,
        config = config,
        nextIngressSequence = 1,
        nextSessionNumber = 1,
        ordering = OrderingMemory(null, emptyList(), emptyMap(), emptyList()),
        latestBySignal = emptyMap(),
        link = LinkStatus(
            state = LinkState.DISCONNECTED,
            runtimeConnectionId = null,
            connectionSerial = 0,
            lastLossCause = null,
            connectedSince = null,
            notConnectedSince = at,
            graceFrom = at,
            graceOrigin = GraceOrigin.LOSS,
            lostInTransit = false,
        ),
        primaryGap = null,
        faults = emptyMap(),
        session = null,
        blindSinceRecovery = false,
        assessment = null,
    )
    var events = emptyList<SessionEvent>()
    if (stateLost && config.monitoringEnabled) {
        // Anche `RESEARCH_ONLY`: la classe può essere cambiata a sessione aperta, e la sessione persa valeva ancora (INV-008).
        // Sessione presunta (§10.4): non si trasforma una corruzione dei dati in uno stato rassicurante (OBS-018).
        val sessionId = SessionId("${id.value}:s${device.nextSessionNumber}")
        val profilePolicy = policy.byProfile[config.profile.profileId]
        device = device.copy(
            nextSessionNumber = device.nextSessionNumber + 1,
            session = MonitoringSession(sessionId, SessionOrigin.STATE_LOSS, at, lastPositive = null, endCandidate = null),
            link = device.link.copy(graceOrigin = GraceOrigin.RECOVERY),
            // `primaryGap` da receivedAt, con la grazia di ripristino al posto di G (come §10.2).
            primaryGap = PrimaryGap(at, at.plusMs(policy.recoveryGraceMs + (profilePolicy?.syncTimeoutMs ?: 0L))),
        )
        events = listOf(SessionEvent.Started(id, sessionId, at, SessionOrigin.STATE_LOSS, recordId = null))
    }
    return IngressStep.Ok(state.withDevice(device), events)
}

/** Primario positivo `CURRENT` (`LOAD_DETECTED` o `CLOSED`), di qualunque qualità (§7.2). */
private fun hasCurrentPositivePrimary(device: DeviceSafetyMemory, now: MonotonicInstant, policy: SafetyPolicy): Boolean {
    val primary = device.config.profile.primarySignal ?: return false
    if (recordValidity(device, primary, now, policy) != EvidenceValidity.CURRENT) return false
    return when (val value = device.latestBySignal[primary]?.observation?.value) {
        is SignalValue.SeatLoad -> value.state == LoadState.LOAD_DETECTED
        is SignalValue.Restraint -> value.state == ClosureState.CLOSED
        else -> false
    }
}

internal fun ingestAttestation(state: SafetyState, input: SafetyInput.Attestation, policy: SafetyPolicy): IngressStep {
    val device = state.devices[input.deviceId] ?: return IngressStep.Reject(RejectReason.UNKNOWN_DEVICE)
    if (device.session == null || hasCurrentPositivePrimary(device, input.receivedAt, policy)) return IngressStep.Ok(state)
    // S2: con un positivo corrente l'adulto è presso il seggiolino e la sessione resta aperta.
    val (ended, event) = endSession(device, input.receivedAt, ReasonCode.SESSION_ENDED_BY_ATTESTATION)
    return IngressStep.Ok(state.withDevice(ended), listOf(event))
}
