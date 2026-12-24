package org.opennest.testfixtures

import org.opennest.core.alarm.AlarmPolicyConfig
import org.opennest.core.alarm.EscalationStep
import org.opennest.core.alarm.RiskFamily
import org.opennest.core.api.AdapterEvent
import org.opennest.core.api.AdapterId
import org.opennest.core.api.AddressRotation
import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.AlertIntensity
import org.opennest.core.api.CapabilityAccess
import org.opennest.core.api.CapabilityDescriptor
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeviceId
import org.opennest.core.api.DeviceObservation
import org.opennest.core.api.DeviceProfile
import org.opennest.core.api.LinkCause
import org.opennest.core.api.LinkState
import org.opennest.core.api.LoadState
import org.opennest.core.api.MaturityLevel
import org.opennest.core.api.ObservationQuality
import org.opennest.core.api.ObservationSemantics
import org.opennest.core.api.OrderingGuarantee
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.PlatformEvent
import org.opennest.core.api.ProfileId
import org.opennest.core.api.SignalValue
import org.opennest.core.api.StateOnConnect
import org.opennest.core.api.Transport
import org.opennest.core.api.TransportRequirements
import org.opennest.core.api.UpdateMode
import org.opennest.core.engine.EngineInput
import org.opennest.core.safety.ProfilePolicy
import org.opennest.core.safety.SafetyPolicy

/** Dispositivi, policy ed eventi sintetici. Soglie SOLO per test e simulazione, NON per l'uso reale. */
object Synthetic {
    val padProfileId: ProfileId = ProfileId("synthetic-pad/1")

    /** Cuscino con heartbeat ogni 5 s, sequenza del dispositivo e campione fresco alla connessione. */
    val padProfile: DeviceProfile = DeviceProfile(
        profileId = padProfileId,
        adapterId = AdapterId("synthetic"),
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
        primarySignal = PhysicalSignal.SEAT_OCCUPANCY,
        capabilities = mapOf(
            PhysicalSignal.SEAT_OCCUPANCY to CapabilityDescriptor(
                CapabilityAccess.READABLE,
                ObservationSemantics(
                    updateMode = UpdateMode.HEARTBEAT,
                    heartbeatIntervalMs = 5_000,
                    stateOnConnect = StateOnConnect.READ_AVAILABLE,
                    ordering = OrderingGuarantee.DEVICE_SEQUENCE,
                    connectSampleFresh = true,
                ),
            ),
        ),
        temperatureRangeCelsius = null,
        maturity = MaturityLevel.SIMULATED,
    )

    /** G = 3 s, sync = 5 s, conferma = 2 s, ripristino = 10 s, causa locale = 60 s, età massima = 15 s. */
    val safetyPolicy: SafetyPolicy = SafetyPolicy(
        version = "safety-test",
        recoveryGraceMs = 10_000,
        localLossEscalationMs = 60_000,
        vehicleStopToleranceMs = 30_000,
        coTravelMinMs = 60_000,
        motionMaxAgeMs = 30_000,
        byProfile = mapOf(
            padProfileId to ProfilePolicy(
                maxObservationAgeMs = mapOf(PhysicalSignal.SEAT_OCCUPANCY to 15_000L),
                linkLossGraceMs = 3_000,
                syncTimeoutMs = 5_000,
                sessionEndConfirmMs = 2_000,
            ),
        ),
    )

    /** Policy di simulazione di RFC-004 §8. */
    val alarmPolicy: AlarmPolicyConfig = AlarmPolicyConfig(
        version = "alarm-test",
        steps = listOf(
            EscalationStep(
                "critical-0-visual", AlarmLevel.CRITICAL, null, 0,
                setOf(DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.IN_APP), AlertIntensity.NORMAL, false,
            ),
            EscalationStep(
                "critical-0-audible", AlarmLevel.CRITICAL, null, 0,
                setOf(DeliveryChannel.LOCAL_AUDIO, DeliveryChannel.VIBRATION), AlertIntensity.NORMAL, true,
            ),
            EscalationStep(
                "critical-1", AlarmLevel.CRITICAL, null, 10_000,
                setOf(DeliveryChannel.LOCAL_AUDIO), AlertIntensity.HIGH, true,
            ),
            EscalationStep(
                "emergency-0", AlarmLevel.EMERGENCY, null, 0,
                setOf(DeliveryChannel.LOCAL_AUDIO, DeliveryChannel.VIBRATION), AlertIntensity.MAX, true,
            ),
            EscalationStep(
                "warning-0", AlarmLevel.WARNING, RiskFamily.entries.toSet() - RiskFamily.ALERT_PATH_COMPROMISED, 0,
                setOf(DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.IN_APP), AlertIntensity.NORMAL, false,
            ),
            EscalationStep(
                "path-0", AlarmLevel.WARNING, setOf(RiskFamily.ALERT_PATH_COMPROMISED), 0,
                setOf(DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.IN_APP, DeliveryChannel.VIBRATION),
                AlertIntensity.NORMAL, false,
            ),
        ),
        ackHoldMs = 60_000,
        emergencyAfterMs = 60_000,
        outboxRetentionMs = 3_600_000,
        localAlertRetryMs = 5_000,
    )

    fun configure(
        id: DeviceId,
        profile: DeviceProfile? = padProfile,
        enabled: Boolean = true,
        firmwareSupported: Boolean = true,
        riskReviewConfirmed: Boolean = false,
    ): EngineInput = EngineInput.Configure(id, profile, enabled, firmwareSupported, riskReviewConfirmed)

    fun link(id: DeviceId, state: LinkState, connectionId: Long, cause: LinkCause? = null): EngineInput =
        EngineInput.FromPlatform(PlatformEvent.LinkChanged(id, state, cause, connectionId))

    fun load(id: DeviceId, state: LoadState, sequence: Long, epoch: String = "e1"): EngineInput =
        EngineInput.FromAdapter(
            AdapterEvent.Observation(
                DeviceObservation(
                    deviceId = id,
                    value = SignalValue.SeatLoad(state),
                    quality = ObservationQuality.DIRECT,
                    deviceSequence = sequence,
                    deviceEpoch = epoch,
                    dedupKey = "$epoch-$sequence",
                    deviceTimestamp = null,
                ),
            ),
        )
}
