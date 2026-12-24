package org.opennest.core.safety

import org.opennest.core.api.AdapterId
import org.opennest.core.api.AddressRotation
import org.opennest.core.api.BootSessionId
import org.opennest.core.api.CapabilityAccess
import org.opennest.core.api.CapabilityDescriptor
import org.opennest.core.api.ClosureState
import org.opennest.core.api.DeviceId
import org.opennest.core.api.DeviceObservation
import org.opennest.core.api.DeviceProfile
import org.opennest.core.api.LinkCause
import org.opennest.core.api.LinkState
import org.opennest.core.api.LoadState
import org.opennest.core.api.MaturityLevel
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.ObservationQuality
import org.opennest.core.api.ObservationSemantics
import org.opennest.core.api.OrderingGuarantee
import org.opennest.core.api.PhoneMotion
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.PlatformCondition
import org.opennest.core.api.ProfileId
import org.opennest.core.api.RecordId
import org.opennest.core.api.SessionId
import org.opennest.core.api.SessionOrigin
import org.opennest.core.api.SignalValue
import org.opennest.core.api.StateOnConnect
import org.opennest.core.api.Transport
import org.opennest.core.api.TransportRequirements
import org.opennest.core.api.UpdateMode
import org.opennest.core.api.monitoringClass

// Fixture sintetiche per i test di sessione e decisione. Nessun dato personale: id e istanti fittizi.

internal val decisionBoot = BootSessionId("boot-a")
internal val decisionOtherBoot = BootSessionId("boot-b")
internal val decisionDeviceId = DeviceId("dev1")

internal fun decisionAt(ms: Long, boot: BootSessionId = decisionBoot) = MonotonicInstant(boot, ms)

/** Valori di laboratorio di RFC-003 §4.3: solo per i test. */
internal val decisionCushionProfileId = ProfileId("decision-cushion/1")
internal val decisionClipProfileId = ProfileId("decision-clip/1")

internal fun decisionPolicy() = SafetyPolicy(
    version = "decision-test",
    recoveryGraceMs = 10_000,
    localLossEscalationMs = 60_000,
    vehicleStopToleranceMs = 30_000,
    coTravelMinMs = 60_000,
    motionMaxAgeMs = 30_000,
    byProfile = mapOf(
        decisionCushionProfileId to ProfilePolicy(
            maxObservationAgeMs = mapOf(PhysicalSignal.SEAT_OCCUPANCY to 15_000L),
            linkLossGraceMs = 3_000,
            syncTimeoutMs = 5_000,
            sessionEndConfirmMs = 2_000,
        ),
        decisionClipProfileId to ProfilePolicy(
            maxObservationAgeMs = emptyMap(),
            linkLossGraceMs = 3_000,
            syncTimeoutMs = 5_000,
            sessionEndConfirmMs = 2_000,
        ),
    ),
)

private fun decisionCapability(
    mode: UpdateMode,
    ordering: OrderingGuarantee = OrderingGuarantee.DEVICE_SEQUENCE,
    connectSampleFresh: Boolean = true,
) = CapabilityDescriptor(
    CapabilityAccess.TESTED,
    ObservationSemantics(
        updateMode = mode,
        heartbeatIntervalMs = if (mode == UpdateMode.HEARTBEAT) 5_000 else null,
        stateOnConnect = StateOnConnect.SENT_ON_SUBSCRIBE,
        ordering = ordering,
        connectSampleFresh = connectSampleFresh,
    ),
)

internal fun decisionProfile(
    clip: Boolean = false,
    connectSampleFresh: Boolean = true,
    firmwareKnown: Boolean = true,
    seatOrdering: OrderingGuarantee = OrderingGuarantee.DEVICE_SEQUENCE,
): DeviceProfile {
    val primary = if (clip) PhysicalSignal.RESTRAINT_CLOSURE else PhysicalSignal.SEAT_OCCUPANCY
    val mode = if (clip) UpdateMode.ON_CHANGE else UpdateMode.HEARTBEAT
    return DeviceProfile(
        profileId = if (clip) decisionClipProfileId else decisionCushionProfileId,
        adapterId = AdapterId("decision-adapter"),
        adapterVersion = "0",
        manufacturer = "synthetic",
        model = "synthetic",
        hardwareRevisions = null,
        firmwareVersions = if (firmwareKnown) setOf("1") else null,
        transports = setOf(Transport.SIMULATED),
        transportRequirements = TransportRequirements(null, AddressRotation.NONE, null, null, false, null),
        primarySignal = primary,
        capabilities = mapOf(
            primary to decisionCapability(mode, seatOrdering, connectSampleFresh),
            PhysicalSignal.DEVICE_LOCAL_ALARM to decisionCapability(UpdateMode.ON_CHANGE),
            PhysicalSignal.DEVICE_BATTERY to decisionCapability(UpdateMode.ON_CHANGE),
        ),
        temperatureRangeCelsius = null,
        maturity = MaturityLevel.SIMULATED,
    )
}

internal fun decisionConnectedLink(serial: Long = 1, since: Long = 0) = LinkStatus(
    state = LinkState.CONNECTED,
    runtimeConnectionId = serial,
    connectionSerial = serial,
    lastLossCause = null,
    connectedSince = decisionAt(since),
    notConnectedSince = null,
    graceFrom = null,
    graceOrigin = null,
    lostInTransit = false,
)

internal fun decisionLostLink(
    lostAt: Long,
    serial: Long = 1,
    origin: GraceOrigin = GraceOrigin.LOSS,
    graceFrom: Long = lostAt,
    inTransit: Boolean = false,
) = LinkStatus(
    state = LinkState.DISCONNECTED,
    runtimeConnectionId = null,
    connectionSerial = serial,
    lastLossCause = LinkCause.TIMEOUT,
    connectedSince = null,
    notConnectedSince = decisionAt(lostAt),
    graceFrom = decisionAt(graceFrom),
    graceOrigin = origin,
    lostInTransit = inTransit,
)

internal fun decisionRecord(
    seq: Long,
    value: SignalValue,
    at: Long,
    quality: ObservationQuality = ObservationQuality.DIRECT,
    serial: Long? = 1,
    connectSample: Boolean = false,
    profileId: ProfileId = decisionCushionProfileId,
    boot: BootSessionId = decisionBoot,
) = IngressRecord(
    recordId = RecordId("${decisionDeviceId.value}:r$seq"),
    ingressSequence = seq,
    receivedAt = decisionAt(at, boot),
    connectionSerial = serial,
    connectSample = connectSample,
    profileId = profileId,
    observation = DeviceObservation(
        deviceId = decisionDeviceId,
        value = value,
        quality = quality,
        deviceSequence = seq,
        deviceEpoch = "e1",
        dedupKey = "k$seq",
        deviceTimestamp = null,
    ),
)

internal fun decisionLoad(state: LoadState) = SignalValue.SeatLoad(state)
internal fun decisionClosure(state: ClosureState) = SignalValue.Restraint(state)

internal fun decisionSession(
    n: Long = 1,
    lastPositive: RecordId? = RecordId("dev1:r1"),
    endCandidate: EndCandidate? = null,
    origin: SessionOrigin = SessionOrigin.EVIDENCE,
) = MonitoringSession(SessionId("dev1:s$n"), origin, decisionAt(0), lastPositive, endCandidate)

internal fun decisionDevice(
    records: List<IngressRecord> = emptyList(),
    link: LinkStatus = decisionConnectedLink(),
    session: MonitoringSession? = null,
    gap: PrimaryGap? = null,
    faults: Map<PhysicalSignal, SignalFault> = emptyMap(),
    blind: Boolean = false,
    enabled: Boolean = true,
    firmwareSupported: Boolean = true,
    profile: DeviceProfile = decisionProfile(),
    nextSessionNumber: Long = 1,
): DeviceSafetyMemory = DeviceSafetyMemory(
    deviceId = decisionDeviceId,
    config = DeviceConfig(profile, enabled, firmwareSupported, monitoringClass(profile, firmwareSupported)),
    nextIngressSequence = 100,
    nextSessionNumber = nextSessionNumber,
    ordering = OrderingMemory(null, emptyList(), emptyMap(), emptyList()),
    latestBySignal = records.associateBy { it.observation.value.signal },
    link = link,
    primaryGap = gap,
    faults = faults,
    session = session,
    blindSinceRecovery = blind,
    assessment = null,
)

internal fun decisionState(
    vararg devices: DeviceSafetyMemory,
    platform: Map<PlatformCondition, MonotonicInstant> = emptyMap(),
    motion: MotionStatus = MotionStatus.UNKNOWN,
) = SafetyState(
    devices = devices.associateBy { it.deviceId },
    platform = platform,
    motion = motion,
    retiredDevices = emptySet(),
    lastInputAt = null,
)

internal fun decisionMoving(travelSince: Long, confirmedAt: Long) =
    MotionStatus(PhoneMotion.VEHICLE_MOVING, decisionAt(travelSince), decisionAt(confirmedAt), decisionAt(travelSince))

/** Valuta il dispositivo unico dello stato. */
internal fun decisionOf(
    state: SafetyState,
    nowMs: Long,
    transition: SessionTransition = SessionTransition.NONE,
): DeviceDecision {
    val device = state.devices.values.single()
    return decideDevice(state, device, decisionAt(nowMs), decisionPolicy(), transition)
}

internal fun decisionOf(
    device: DeviceSafetyMemory,
    nowMs: Long,
    transition: SessionTransition = SessionTransition.NONE,
    platform: Map<PlatformCondition, MonotonicInstant> = emptyMap(),
    motion: MotionStatus = MotionStatus.UNKNOWN,
): DeviceDecision = decisionOf(decisionState(device, platform = platform, motion = motion), nowMs, transition)
