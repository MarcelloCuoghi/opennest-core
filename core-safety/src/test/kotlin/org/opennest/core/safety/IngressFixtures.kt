package org.opennest.core.safety

import org.opennest.core.api.AdapterEvent
import org.opennest.core.api.AdapterId
import org.opennest.core.api.BootSessionId
import org.opennest.core.api.CapabilityAccess
import org.opennest.core.api.CapabilityDescriptor
import org.opennest.core.api.DeviceId
import org.opennest.core.api.DeviceObservation
import org.opennest.core.api.DeviceProfile
import org.opennest.core.api.FaultCode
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
import org.opennest.core.api.PlatformEvent
import org.opennest.core.api.ProfileId
import org.opennest.core.api.RecordId
import org.opennest.core.api.RuntimeAvailability
import org.opennest.core.api.SessionId
import org.opennest.core.api.SessionOrigin
import org.opennest.core.api.SignalValue
import org.opennest.core.api.StateOnConnect
import org.opennest.core.api.TemperatureRange
import org.opennest.core.api.Transport
import org.opennest.core.api.TransportRequirements
import org.opennest.core.api.AddressRotation
import org.opennest.core.api.UpdateMode
import kotlin.test.assertEquals
import kotlin.test.assertIs

// Fixture sintetiche dei test d'ingresso. Valori di laboratorio di RFC-003 §4.3: solo per i test.

internal val ingressBoot = BootSessionId("ingress-boot-1")
internal val ingressBoot2 = BootSessionId("ingress-boot-2")
internal val ingressDevice = DeviceId("ingress-dev-1")
internal val ingressDeviceB = DeviceId("ingress-dev-2")

internal fun ingressAt(ms: Long, boot: BootSessionId = ingressBoot): MonotonicInstant = MonotonicInstant(boot, ms)

internal val ingressProfileId = ProfileId("ingress-pad/1")
internal val ingressProfileId2 = ProfileId("ingress-pad/2")

private fun ingressSemantics(mode: UpdateMode, ordering: OrderingGuarantee, heartbeat: Long? = null) = ObservationSemantics(
    updateMode = mode,
    heartbeatIntervalMs = heartbeat,
    stateOnConnect = StateOnConnect.READ_AVAILABLE,
    ordering = ordering,
    connectSampleFresh = true,
)

/** Cuscino simulato: primario con heartbeat da 5 s e `DEVICE_SEQUENCE`; batteria e temperatura `UNVERIFIED`. */
internal fun ingressProfile(
    profileId: ProfileId = ingressProfileId,
    primary: PhysicalSignal? = PhysicalSignal.SEAT_OCCUPANCY,
    extra: Map<PhysicalSignal, CapabilityDescriptor> = emptyMap(),
): DeviceProfile = DeviceProfile(
    profileId = profileId,
    adapterId = AdapterId("ingress-sim"),
    adapterVersion = "0.0.0",
    manufacturer = "Test",
    model = "Pad",
    hardwareRevisions = null,
    firmwareVersions = setOf("1.0"),
    transports = setOf(Transport.SIMULATED),
    transportRequirements = TransportRequirements(
        requiresBonding = null,
        addressRotation = AddressRotation.NONE,
        advertisesWhenIdle = null,
        maxConcurrentCentrals = null,
        requiresContinuousConnection = true,
        livenessProbe = null,
    ),
    primarySignal = primary,
    capabilities = mapOf(
        PhysicalSignal.SEAT_OCCUPANCY to CapabilityDescriptor(
            CapabilityAccess.READABLE,
            ingressSemantics(UpdateMode.HEARTBEAT, OrderingGuarantee.DEVICE_SEQUENCE, heartbeat = 5_000),
        ),
        PhysicalSignal.DEVICE_BATTERY to CapabilityDescriptor(
            CapabilityAccess.READABLE,
            ingressSemantics(UpdateMode.ON_CHANGE, OrderingGuarantee.UNVERIFIED),
        ),
        PhysicalSignal.AMBIENT_TEMPERATURE to CapabilityDescriptor(
            CapabilityAccess.READABLE,
            ingressSemantics(UpdateMode.ON_CHANGE, OrderingGuarantee.UNVERIFIED),
        ),
    ) + extra,
    temperatureRangeCelsius = TemperatureRange(-20.0, 60.0),
    maturity = MaturityLevel.SIMULATED,
)

internal fun ingressPolicy(): SafetyPolicy {
    val perProfile = ProfilePolicy(
        maxObservationAgeMs = mapOf(PhysicalSignal.SEAT_OCCUPANCY to 15_000L),
        linkLossGraceMs = 3_000,
        syncTimeoutMs = 5_000,
        sessionEndConfirmMs = 2_000,
    )
    return SafetyPolicy(
        version = "ingress-test",
        recoveryGraceMs = 10_000,
        localLossEscalationMs = 60_000,
        vehicleStopToleranceMs = 30_000,
        coTravelMinMs = 60_000,
        motionMaxAgeMs = 30_000,
        byProfile = mapOf(ingressProfileId to perProfile, ingressProfileId2 to perProfile),
    )
}

internal fun ingressLoad(state: LoadState = LoadState.LOAD_DETECTED): SignalValue = SignalValue.SeatLoad(state)

/** Banco di prova: tiene lo stato corrente e applica gli input con `now = receivedAt`. */
internal class IngressHarness(var state: SafetyState = SafetyState.EMPTY, val policy: SafetyPolicy = ingressPolicy()) {
    fun send(input: SafetyInput, nowMs: MonotonicInstant): IngressResult {
        val result = applyInput(state, input, nowMs, policy)
        state = result.state
        return result
    }

    fun accepted(input: SafetyInput, now: MonotonicInstant): IngressResult.Accepted =
        assertIs<IngressResult.Accepted>(send(input, now))

    fun rejected(input: SafetyInput, now: MonotonicInstant, reason: RejectReason) {
        val before = state
        val result = assertIs<IngressResult.Rejected>(send(input, now))
        assertEquals(reason, result.reason)
        assertEquals(before, state, "un input rifiutato non cambia lo stato")
    }

    fun configure(
        id: DeviceId = ingressDevice,
        profile: DeviceProfile? = ingressProfile(),
        enabled: Boolean = true,
        firmwareSupported: Boolean = true,
        review: Boolean = false,
        stateLost: Boolean = false,
        at: MonotonicInstant = ingressAt(0),
    ): IngressResult = send(SafetyInput.Configure(id, profile, enabled, firmwareSupported, review, stateLost, at), at)

    fun link(
        linkState: LinkState,
        connectionId: Long,
        at: MonotonicInstant,
        cause: LinkCause? = if (linkState == LinkState.DISCONNECTED || linkState == LinkState.UNAVAILABLE) LinkCause.TIMEOUT else null,
        id: DeviceId = ingressDevice,
    ): IngressResult =
        send(SafetyInput.Platform(PlatformEvent.LinkChanged(id, linkState, cause, connectionId), at), at)

    fun connect(connectionId: Long, at: MonotonicInstant, id: DeviceId = ingressDevice) {
        link(LinkState.CONNECTING, connectionId, at, id = id)
        assertIs<IngressResult.Accepted>(link(LinkState.CONNECTED, connectionId, at, id = id))
    }

    fun observation(
        value: SignalValue,
        sequence: Long?,
        at: MonotonicInstant,
        key: String? = "k$sequence",
        epoch: String? = "e1",
        quality: ObservationQuality = ObservationQuality.DIRECT,
        id: DeviceId = ingressDevice,
    ): IngressResult = send(
        SafetyInput.Adapter(
            AdapterEvent.Observation(DeviceObservation(id, value, quality, sequence, epoch, key, null)),
            at,
        ),
        at,
    )

    fun conditions(set: Set<PlatformCondition>, at: MonotonicInstant): IngressResult =
        send(SafetyInput.Platform(PlatformEvent.ConditionsChanged(set), at), at)

    fun motion(value: PhoneMotion, at: MonotonicInstant): IngressResult =
        send(SafetyInput.Platform(PlatformEvent.MotionChanged(value), at), at)

    fun fault(
        at: MonotonicInstant,
        signals: Set<PhysicalSignal> = emptySet(),
        id: DeviceId = ingressDevice,
    ): IngressResult = send(
        SafetyInput.Adapter(AdapterEvent.Fault(id, FaultCode.SENSOR_ERROR, signals, recoverable = true), at),
        at,
    )

    fun capability(signal: PhysicalSignal, availability: RuntimeAvailability, at: MonotonicInstant): IngressResult = send(
        SafetyInput.Adapter(AdapterEvent.CapabilityChanged(ingressDevice, signal, availability), at),
        at,
    )

    fun tick(at: MonotonicInstant): IngressResult = send(SafetyInput.Tick, at)

    fun device(id: DeviceId = ingressDevice): DeviceSafetyMemory = checkNotNull(state.devices[id]) { "dispositivo assente" }

    /** Apre direttamente una sessione (S4 non è dell'ingresso). */
    fun openSession(at: MonotonicInstant, id: DeviceId = ingressDevice) {
        val d = device(id)
        val session = MonitoringSession(SessionId("${id.value}:s${d.nextSessionNumber}"), SessionOrigin.EVIDENCE, at, RecordId("${id.value}:r1"), null)
        state = state.withDevice(d.copy(session = session, nextSessionNumber = d.nextSessionNumber + 1))
    }

    /** Dispositivo configurato e connesso a [at]. */
    fun connectedDevice(at: MonotonicInstant = ingressAt(0), connectionId: Long = 1) {
        configure(at = at)
        connect(connectionId, at)
    }
}
