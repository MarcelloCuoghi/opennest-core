package org.opennest.core.safety

import org.opennest.core.api.AdapterId
import org.opennest.core.api.AddressRotation
import org.opennest.core.api.BootSessionId
import org.opennest.core.api.CapabilityAccess
import org.opennest.core.api.CapabilityDescriptor
import org.opennest.core.api.DeviceId
import org.opennest.core.api.DeviceObservation
import org.opennest.core.api.DeviceProfile
import org.opennest.core.api.LinkState
import org.opennest.core.api.LoadState
import org.opennest.core.api.MaturityLevel
import org.opennest.core.api.MonitoringClass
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

// Fixture sintetiche per i test di scadenze, predicati e audit. I valori di laboratorio di
// RFC-003 §4.3 stanno solo qui. Nessun dato reale: identificativi e versioni sono inventati.

internal val deadlineBoot = BootSessionId("boot-a")
internal val deadlineOtherBoot = BootSessionId("boot-b")

internal fun deadlineAt(ms: Long, boot: BootSessionId = deadlineBoot) = MonotonicInstant(boot, ms)

internal val deadlineProfileId = ProfileId("simulator-pad/1")
internal val deadlineDeviceId = DeviceId("dev-1")

/** Valori di laboratorio di RFC-003 §4.3 (solo test e simulatore). */
internal fun deadlinePolicy(
    maxAgeMs: Long = 15_000,
    graceMs: Long = 3_000,
    syncMs: Long = 5_000,
    endConfirmMs: Long = 2_000,
): SafetyPolicy = SafetyPolicy(
    version = "test-policy/1",
    recoveryGraceMs = 10_000,
    localLossEscalationMs = 60_000,
    vehicleStopToleranceMs = 30_000,
    coTravelMinMs = 60_000,
    motionMaxAgeMs = 30_000,
    byProfile = mapOf(
        deadlineProfileId to ProfilePolicy(
            maxObservationAgeMs = mapOf(
                PhysicalSignal.SEAT_OCCUPANCY to maxAgeMs,
                PhysicalSignal.RESTRAINT_CLOSURE to maxAgeMs,
                PhysicalSignal.DEVICE_LOCAL_ALARM to maxAgeMs,
            ),
            linkLossGraceMs = graceMs,
            syncTimeoutMs = syncMs,
            sessionEndConfirmMs = endConfirmMs,
        ),
    ),
)

internal fun deadlineSemantics(
    mode: UpdateMode = UpdateMode.HEARTBEAT,
    ordering: OrderingGuarantee = OrderingGuarantee.DEVICE_SEQUENCE,
    connectSampleFresh: Boolean = true,
) = ObservationSemantics(
    updateMode = mode,
    heartbeatIntervalMs = if (mode == UpdateMode.HEARTBEAT) 5_000 else null,
    stateOnConnect = StateOnConnect.SENT_ON_SUBSCRIBE,
    ordering = ordering,
    connectSampleFresh = connectSampleFresh,
)

internal fun deadlineProfile(
    mode: UpdateMode = UpdateMode.HEARTBEAT,
    ordering: OrderingGuarantee = OrderingGuarantee.DEVICE_SEQUENCE,
    connectSampleFresh: Boolean = true,
    primary: PhysicalSignal? = PhysicalSignal.SEAT_OCCUPANCY,
    profileId: ProfileId = deadlineProfileId,
    extra: Map<PhysicalSignal, CapabilityDescriptor> = emptyMap(),
): DeviceProfile {
    val descriptor = CapabilityDescriptor(CapabilityAccess.TESTED, deadlineSemantics(mode, ordering, connectSampleFresh))
    val capabilities = buildMap {
        if (primary != null) put(primary, descriptor)
        putAll(extra)
    }
    return DeviceProfile(
        profileId = profileId,
        adapterId = AdapterId("simulator-adapter"),
        adapterVersion = "1.2.3",
        manufacturer = "Simulato",
        model = "Cuscino simulato",
        hardwareRevisions = null,
        firmwareVersions = setOf("sim-1"),
        transports = setOf(Transport.SIMULATED),
        transportRequirements = TransportRequirements(null, AddressRotation.NONE, null, null, false, null),
        primarySignal = primary,
        capabilities = capabilities,
        temperatureRangeCelsius = null,
        maturity = MaturityLevel.SIMULATED,
    )
}

internal fun deadlineConnectedLink(
    since: MonotonicInstant = deadlineAt(0),
    serial: Long = 1,
) = LinkStatus(
    state = LinkState.CONNECTED,
    runtimeConnectionId = serial,
    connectionSerial = serial,
    lastLossCause = null,
    connectedSince = since,
    notConnectedSince = null,
    graceFrom = null,
    graceOrigin = null,
    lostInTransit = false,
)

internal fun deadlineLostLink(
    lostAt: MonotonicInstant,
    serial: Long = 1,
    graceOrigin: GraceOrigin = GraceOrigin.LOSS,
    graceFrom: MonotonicInstant = lostAt,
    state: LinkState = LinkState.DISCONNECTED,
    lostInTransit: Boolean = false,
) = LinkStatus(
    state = state,
    runtimeConnectionId = null,
    connectionSerial = serial,
    lastLossCause = null,
    connectedSince = null,
    notConnectedSince = lostAt,
    graceFrom = graceFrom,
    graceOrigin = graceOrigin,
    lostInTransit = lostInTransit,
)

internal fun deadlineRecord(
    seq: Long,
    receivedAt: MonotonicInstant,
    value: SignalValue = SignalValue.SeatLoad(LoadState.LOAD_DETECTED),
    quality: ObservationQuality = ObservationQuality.DIRECT,
    connectionSerial: Long? = 1,
    connectSample: Boolean = false,
    profileId: ProfileId = deadlineProfileId,
) = IngressRecord(
    recordId = RecordId("${deadlineDeviceId.value}:r$seq"),
    ingressSequence = seq,
    receivedAt = receivedAt,
    connectionSerial = connectionSerial,
    connectSample = connectSample,
    profileId = profileId,
    observation = DeviceObservation(
        deviceId = deadlineDeviceId,
        value = value,
        quality = quality,
        deviceSequence = seq,
        deviceEpoch = "e1",
        dedupKey = "k$seq",
        deviceTimestamp = null,
    ),
)

internal fun deadlineSession(
    startedAt: MonotonicInstant = deadlineAt(0),
    endCandidate: EndCandidate? = null,
) = MonitoringSession(
    sessionId = SessionId("${deadlineDeviceId.value}:s1"),
    origin = SessionOrigin.EVIDENCE,
    startedAt = startedAt,
    lastPositive = RecordId("${deadlineDeviceId.value}:r1"),
    endCandidate = endCandidate,
)

internal fun deadlineDevice(
    profile: DeviceProfile = deadlineProfile(),
    link: LinkStatus = deadlineConnectedLink(),
    records: List<IngressRecord> = emptyList(),
    session: MonitoringSession? = null,
    primaryGap: PrimaryGap? = null,
    faults: Map<PhysicalSignal, SignalFault> = emptyMap(),
    monitoringClass: MonitoringClass = MonitoringClass.OCCUPANCY,
) = DeviceSafetyMemory(
    deviceId = deadlineDeviceId,
    config = DeviceConfig(profile, monitoringEnabled = true, firmwareSupported = true, monitoringClass = monitoringClass),
    nextIngressSequence = (records.maxOfOrNull { it.ingressSequence } ?: 0) + 1,
    nextSessionNumber = 2,
    ordering = OrderingMemory(null, emptyList(), emptyMap(), emptyList()),
    latestBySignal = records.associateBy { it.observation.value.signal },
    link = link,
    primaryGap = primaryGap,
    faults = faults,
    session = session,
    blindSinceRecovery = false,
    assessment = null,
)

internal fun deadlineState(
    device: DeviceSafetyMemory,
    platform: Map<PlatformCondition, MonotonicInstant> = emptyMap(),
    motion: MotionStatus = MotionStatus.UNKNOWN,
) = SafetyState(
    devices = mapOf(device.deviceId to device),
    platform = platform,
    motion = motion,
    retiredDevices = emptySet(),
    lastInputAt = null,
)

internal fun deadlineMotion(
    motion: PhoneMotion,
    since: Long?,
    confirmedAt: Long?,
    travelSince: Long?,
) = MotionStatus(
    motion = motion,
    since = since?.let { deadlineAt(it) },
    confirmedAt = confirmedAt?.let { deadlineAt(it) },
    travelSince = travelSince?.let { deadlineAt(it) },
)
