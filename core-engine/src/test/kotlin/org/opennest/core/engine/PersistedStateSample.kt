package org.opennest.core.engine

import org.opennest.core.alarm.Acknowledgement
import org.opennest.core.alarm.ActiveAlert
import org.opennest.core.alarm.AlarmDeviceContext
import org.opennest.core.alarm.AlarmIncident
import org.opennest.core.alarm.AlarmState
import org.opennest.core.alarm.IncidentLifecycle
import org.opennest.core.alarm.OutboxEntry
import org.opennest.core.alarm.Resolution
import org.opennest.core.alarm.ResolutionKind
import org.opennest.core.alarm.RiskFamily
import org.opennest.core.api.AdapterId
import org.opennest.core.api.AddressRotation
import org.opennest.core.api.AlarmIntent
import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.AlertIntensity
import org.opennest.core.api.BootSessionId
import org.opennest.core.api.CapabilityAccess
import org.opennest.core.api.CapabilityDescriptor
import org.opennest.core.api.CharacteristicRef
import org.opennest.core.api.ClosureState
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeliveryReceipt
import org.opennest.core.api.DeliveryStatus
import org.opennest.core.api.DeviceId
import org.opennest.core.api.DeviceObservation
import org.opennest.core.api.DeviceProfile
import org.opennest.core.api.EvidenceId
import org.opennest.core.api.FaultCode
import org.opennest.core.api.IncidentId
import org.opennest.core.api.IntentKind
import org.opennest.core.api.LinkCause
import org.opennest.core.api.LinkState
import org.opennest.core.api.LoadState
import org.opennest.core.api.LocalAlarmView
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
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.RecordId
import org.opennest.core.api.SafetyAssessment
import org.opennest.core.api.SafetyStatus
import org.opennest.core.api.SessionId
import org.opennest.core.api.SessionOrigin
import org.opennest.core.api.SignalValue
import org.opennest.core.api.StateOnConnect
import org.opennest.core.api.TemperatureRange
import org.opennest.core.api.Transport
import org.opennest.core.api.TransportRequirements
import org.opennest.core.api.UpdateMode
import org.opennest.core.safety.DeviceConfig
import org.opennest.core.safety.DeviceSafetyMemory
import org.opennest.core.safety.EndCandidate
import org.opennest.core.safety.GraceOrigin
import org.opennest.core.safety.IngressRecord
import org.opennest.core.safety.LinkStatus
import org.opennest.core.safety.MonitoringSession
import org.opennest.core.safety.MotionStatus
import org.opennest.core.safety.OrderingMemory
import org.opennest.core.safety.PrimaryGap
import org.opennest.core.safety.SafetyState
import org.opennest.core.safety.SequenceMark
import org.opennest.core.safety.SignalFault
import org.opennest.core.safety.SignalFaultKind

/**
 * Stato sintetico con ogni campo valorizzato, compresi quelli facoltativi e quelli con un default. Non è uno
 * stato raggiungibile: serve solo a provare il formato. Cambiarlo cambia il file di riferimento.
 */
internal object PersistedStateSample {
    private val boot = BootSessionId("boot-1")
    private fun at(ms: Long) = MonotonicInstant(boot, ms)

    private val dev = DeviceId("dev1")
    private val session = SessionId("dev1:s1")
    private val incident = IncidentId("dev1:i1")
    private val evidence = linkedSetOf(EvidenceId("LINK_LOST:1"), EvidenceId("SEAT_LOAD_PRESENT:dev1:r1"))
    private const val KEY = "v1/dev1:i1/1/LOCAL_AUDIO/local"

    private val profile = DeviceProfile(
        profileId = ProfileId("test-pad/1"),
        adapterId = AdapterId("test"),
        adapterVersion = "1.0",
        manufacturer = "Sintetico «è»",
        model = "Riga1\nRiga2 \"\\ \uD83D\uDE00",
        hardwareRevisions = linkedSetOf("b", "a"),
        firmwareVersions = setOf("1.0"),
        transports = linkedSetOf(Transport.SIMULATED, Transport.BLE_GATT),
        transportRequirements = TransportRequirements(
            true, AddressRotation.RESOLVABLE, false, 2, true, CharacteristicRef("180f", "2a19"),
        ),
        primarySignal = PhysicalSignal.SEAT_OCCUPANCY,
        capabilities = linkedMapOf(
            PhysicalSignal.SEAT_OCCUPANCY to CapabilityDescriptor(
                CapabilityAccess.TESTED,
                ObservationSemantics(UpdateMode.HEARTBEAT, 5_000, StateOnConnect.READ_AVAILABLE, OrderingGuarantee.DEVICE_SEQUENCE, true),
            ),
        ),
        temperatureRangeCelsius = TemperatureRange(-20.5, 0.1),
        maturity = MaturityLevel.SIMULATED,
        limitations = setOf("solo test"),
    )

    private fun record(n: Long, value: SignalValue) = IngressRecord(
        recordId = RecordId("dev1:r$n"),
        ingressSequence = n,
        receivedAt = at(100 + n),
        connectionSerial = 1,
        connectSample = n == 1L,
        profileId = profile.profileId,
        observation = DeviceObservation(dev, value, ObservationQuality.DIRECT, n, "epoch-1", "key-$n", 1_000 + n),
    )

    private val values = listOf(
        SignalValue.SeatLoad(LoadState.UNKNOWN), SignalValue.Restraint(ClosureState.OPEN),
        SignalValue.Battery(low = true, percent = 7), SignalValue.LocalAlarm(active = true),
        SignalValue.SelfTest(passed = false), SignalValue.TemperatureCelsius(21.3),
    )

    private val assessment = SafetyAssessment(
        deviceId = dev,
        revision = 4,
        status = SafetyStatus.DANGER,
        primaryReason = ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY,
        reasons = linkedSetOf(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, ReasonCode.BATTERY_LOW),
        localAlarm = LocalAlarmView.ACTIVE_CURRENT,
        localAlarmRecordId = RecordId("dev1:r4"),
        primaryCanReduceRisk = true,
        evidenceIds = evidence,
        sessionId = session,
        monitoringClass = MonitoringClass.OCCUPANCY,
        maturity = MaturityLevel.SIMULATED,
        evaluatedAt = at(400),
    )

    private val safety = SafetyState(
        devices = mapOf(
            dev to DeviceSafetyMemory(
                deviceId = dev,
                config = DeviceConfig(profile, monitoringEnabled = true, firmwareSupported = true, MonitoringClass.OCCUPANCY),
                nextIngressSequence = 7,
                nextSessionNumber = 2,
                ordering = OrderingMemory(
                    "epoch-1", listOf("epoch-0"), mapOf(PhysicalSignal.SEAT_OCCUPANCY to SequenceMark(9, 1)), listOf("key-1", "key-2"),
                ),
                latestBySignal = values.withIndex().associate { (i, v) -> v.signal to record(i + 1L, v) },
                link = LinkStatus(
                    LinkState.DISCONNECTED, 3, 1, LinkCause.TIMEOUT, at(90), at(200), at(201), GraceOrigin.LOSS, lostInTransit = true,
                ),
                primaryGap = PrimaryGap(at(200), at(300)),
                faults = mapOf(PhysicalSignal.DEVICE_BATTERY to SignalFault(SignalFaultKind.FAULT, FaultCode.SENSOR_ERROR, 5)),
                session = MonitoringSession(
                    session, SessionOrigin.EVIDENCE, at(101), RecordId("dev1:r1"), EndCandidate(RecordId("dev1:r2"), at(150)),
                ),
                blindSinceRecovery = true,
                assessment = assessment,
                degraded = setOf(PhysicalSignal.RESTRAINT_CLOSURE),
            ),
        ),
        platform = linkedMapOf(PlatformCondition.RADIO_OFF to at(10), PlatformCondition.ALERT_CHANNEL_BLOCKED to at(11)),
        motion = MotionStatus(PhoneMotion.STATIONARY, at(20), at(21), at(5)),
        retiredDevices = setOf(DeviceId("dev0")),
        lastInputAt = at(400),
    )

    private val alarm = AlarmState(
        incidents = mapOf(
            incident to AlarmIncident(
                id = incident,
                deviceId = dev,
                sessionId = session,
                family = RiskFamily.POSSIBLE_SEPARATION,
                level = AlarmLevel.EMERGENCY,
                lifecycle = IncidentLifecycle.RESOLVED,
                openedAt = at(400),
                openedWallClockMs = 1_700_000_000_000,
                levelReachedAt = linkedMapOf(AlarmLevel.CRITICAL to at(400), AlarmLevel.EMERGENCY to at(500)),
                armedAt = at(400),
                acknowledgement = Acknowledgement(at(410), 1_700_000_000_010),
                actionRevision = 2,
                executedSteps = linkedSetOf("critical-1", "critical-0"),
                intentSeq = 3,
                activeChannels = mapOf(DeliveryChannel.LOCAL_AUDIO to ActiveAlert(1, AlertIntensity.MAX, continuous = true)),
                retryAt = mapOf(DeliveryChannel.VIBRATION to at(600)),
                blockedChannels = setOf(DeliveryChannel.SYSTEM_NOTIFICATION),
                triggerRecordId = RecordId("dev1:r4"),
                resolution = Resolution(ResolutionKind.SUPERSEDED, at(700), 1_700_000_000_300, evidence, IncidentId("dev1:i2")),
                reasons = setOf(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY),
                evidenceIds = evidence,
                firstAssessmentRevision = 3,
                latestAssessmentRevision = 4,
                policyVersion = "test-1",
            ),
        ),
        // Ordine di inserimento diverso da quello alfabetico: va conservato.
        outbox = listOf("z-$KEY", KEY).associateWith { key ->
            OutboxEntry(
                intent = AlarmIntent(
                    key, IntentKind.ALERT, incident, session, dev, AlarmLevel.CRITICAL, DeliveryChannel.LOCAL_AUDIO,
                    AlertIntensity.HIGH, continuous = true, actionRevision = 2, intentSeq = 1, recipientId = "local",
                    reasons = setOf(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY),
                ),
                enqueuedAt = at(401),
                status = DeliveryStatus.FAILED,
                receipts = listOf(DeliveryReceipt(key, DeliveryStatus.FAILED, "test", at(402))),
                obsolete = true,
            )
        },
        devices = mapOf(dev to AlarmDeviceContext(assessment, session, setOf(session), awaitingNonTransient = true, localAlarmAttested = true, 3)),
        alertPathConditions = setOf(PlatformCondition.ALERT_CHANNEL_BLOCKED),
        nextPhoneIncidentNumber = 5,
    )

    val state = PersistedState(PersistedState.CURRENT_SCHEMA_VERSION, safety, alarm, at(700), stateLost = true)
}
