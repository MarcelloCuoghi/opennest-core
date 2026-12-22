package org.opennest.core.safety

import org.opennest.core.api.Deadline
import org.opennest.core.api.DeadlineUrgency
import org.opennest.core.api.LinkState
import org.opennest.core.api.LoadState
import org.opennest.core.api.PhoneMotion
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.PlatformCondition
import org.opennest.core.api.SignalValue
import org.opennest.core.api.UpdateMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DeadlinesTest {
    private val policy = deadlinePolicy() // G 3 s, sync 5 s, endConfirm 2 s, maxAge 15 s
    private val critical = DeadlineUrgency.CRITICAL_WINDOW
    private val normal = DeadlineUrgency.NORMAL

    private fun at(ms: Long) = deadlineAt(ms)

    private fun next(device: DeviceSafetyMemory, nowMs: Long, platform: Map<PlatformCondition, org.opennest.core.api.MonotonicInstant> = emptyMap(), motion: MotionStatus = MotionStatus.UNKNOWN): Deadline? =
        nextEvaluation(deadlineState(device, platform, motion), at(nowMs), policy)

    private val seatRecord = deadlineRecord(1, at(1_000))

    @Test
    fun `senza dispositivi o senza candidati il risultato e nullo`() {
        assertNull(nextEvaluation(SafetyState.EMPTY, at(1_000), policy))
        // connesso, nessuna sessione, primario corrente ma ON_CHANGE: nessun candidato
        val device = deadlineDevice(profile = deadlineProfile(mode = UpdateMode.ON_CHANGE), records = listOf(seatRecord))
        assertNull(next(device, 2_000))
    }

    @Test
    fun `OBS-T33 collegamento interrotto con sessione scade a notConnectedSince piu G con urgenza critica`() {
        val device = deadlineDevice(
            link = deadlineLostLink(at(10_000)),
            session = deadlineSession(),
            primaryGap = PrimaryGap(at(10_000), transientUntil = at(10_000 + 3_000 + 5_000)),
        )
        assertEquals(Deadline(at(13_000), critical), next(device, 10_000))
    }

    @Test
    fun `OBS-T38 candidato 2 transientUntil piu vicino di graceEnd e scelto`() {
        val device = deadlineDevice(
            link = deadlineLostLink(at(10_000)),
            session = deadlineSession(),
            primaryGap = PrimaryGap(at(5_000), transientUntil = at(11_000)),
        )
        assertEquals(Deadline(at(11_000), critical), next(device, 10_000))
    }

    @Test
    fun `i candidati non strettamente successivi a now sono esclusi`() {
        val device = deadlineDevice(
            link = deadlineLostLink(at(10_000)),
            session = deadlineSession(),
            primaryGap = PrimaryGap(at(10_000), transientUntil = at(18_000)),
        )
        // a now = 13_000 graceEnd non e piu strettamente successivo: resta transientUntil
        assertEquals(Deadline(at(18_000), critical), next(device, 13_000))
        assertNull(next(device, 18_000))
        assertNull(next(device, 30_000))
    }

    @Test
    fun `i candidati di un altro boot non contano`() {
        val device = deadlineDevice(
            link = deadlineLostLink(at(10_000)),
            session = deadlineSession(),
            primaryGap = PrimaryGap(at(10_000), transientUntil = deadlineAt(18_000, deadlineOtherBoot)),
        )
        assertEquals(Deadline(at(13_000), critical), next(device, 10_000))
        val afterReboot = nextEvaluation(deadlineState(device), deadlineAt(1_000, deadlineOtherBoot), policy)
        assertEquals(Deadline(deadlineAt(18_000, deadlineOtherBoot), critical), afterReboot)
    }

    @Test
    fun `OBS-T26 perdita locale con sessione scade a notConnectedSince piu localLossEscalationMs`() {
        val device = deadlineDevice(link = deadlineLostLink(at(10_000)), session = deadlineSession())
        val platform = mapOf(PlatformCondition.RADIO_OFF to at(10_000))
        assertEquals(Deadline(at(70_000), critical), next(device, 10_000, platform))
    }

    @Test
    fun `OBS-T35 senza perdita locale il candidato 1 non vale e vale graceEnd`() {
        // radio spenta oltre G dalla perdita: non spiega la perdita, grazia normale
        val device = deadlineDevice(link = deadlineLostLink(at(10_000)), session = deadlineSession())
        val platform = mapOf(PlatformCondition.RADIO_OFF to at(20_000))
        assertEquals(Deadline(at(13_000), critical), next(device, 10_000, platform))
    }

    @Test
    fun `OBS-T52 riaccensione a 59 s la grazia scade a 60 s`() {
        val device = deadlineDevice(
            link = deadlineLostLink(at(0), graceOrigin = GraceOrigin.LOCAL_CAUSE_CLEARED, graceFrom = at(59_000)),
            session = deadlineSession(),
        )
        assertEquals(Deadline(at(60_000), critical), next(device, 59_000))
    }

    @Test
    fun `OBS-T08 connesso con primario non corrente in sessione scade al primo tra sync e transientUntil`() {
        val device = deadlineDevice(
            link = deadlineConnectedLink(since = at(10_000), serial = 2),
            session = deadlineSession(),
            primaryGap = PrimaryGap(at(8_000), transientUntil = at(12_000)),
        )
        assertEquals(Deadline(at(12_000), critical), next(device, 10_000))
        val later = device.copy(primaryGap = PrimaryGap(at(8_000), transientUntil = at(40_000)))
        assertEquals(Deadline(at(15_000), critical), next(later, 10_000))
    }

    @Test
    fun `candidato 3 non vale con il primario utilizzabile`() {
        val device = deadlineDevice(
            link = deadlineConnectedLink(since = at(0)),
            records = listOf(seatRecord),
            session = deadlineSession(),
        )
        // solo il candidato 5: scadenza d'eta del primario
        assertEquals(Deadline(at(16_000), critical), next(device, 2_000))
    }

    @Test
    fun `OBS-T29 senza sessione connesso con primario non corrente scade a connectedSince piu sync con urgenza normale`() {
        val device = deadlineDevice(link = deadlineConnectedLink(since = at(10_000)))
        assertEquals(Deadline(at(15_000), normal), next(device, 10_000))
        assertNull(next(device, 15_000))
    }

    @Test
    fun `candidato 4 anche con primario corrente ma UNKNOWN`() {
        val unknown = deadlineRecord(1, at(10_000), SignalValue.SeatLoad(LoadState.UNKNOWN))
        val device = deadlineDevice(
            profile = deadlineProfile(mode = UpdateMode.ON_CHANGE),
            link = deadlineConnectedLink(since = at(10_000)),
            records = listOf(unknown),
        )
        assertEquals(Deadline(at(15_000), normal), next(device, 10_000))
    }

    @Test
    fun `OBS-T06 scadenza d'eta del primario a receivedAt piu maxObservationAgeMs`() {
        val device = deadlineDevice(link = deadlineConnectedLink(since = at(0)), records = listOf(seatRecord))
        assertEquals(Deadline(at(16_000), normal), next(device, 2_000))
        // dopo la scadenza il record e STALE: nessun candidato 5
        assertNull(next(device, 16_000))
    }

    @Test
    fun `candidato 5 vale anche per l'allarme locale e READ_ON_DEMAND`() {
        val alarm = deadlineRecord(2, at(5_000), SignalValue.LocalAlarm(false))
        val extra = mapOf(
            PhysicalSignal.DEVICE_LOCAL_ALARM to
                org.opennest.core.api.CapabilityDescriptor(
                    org.opennest.core.api.CapabilityAccess.TESTED,
                    deadlineSemantics(UpdateMode.READ_ON_DEMAND),
                ),
        )
        val device = deadlineDevice(
            profile = deadlineProfile(mode = UpdateMode.ON_CHANGE, extra = extra),
            records = listOf(seatRecord, alarm),
        )
        assertEquals(Deadline(at(20_000), normal), next(device, 6_000))
    }

    @Test
    fun `candidato 5 non vale per un record non corrente o ON_CHANGE`() {
        val lost = deadlineDevice(link = deadlineLostLink(at(1_500)), records = listOf(seatRecord))
        assertNull(next(lost, 2_000))
        val onChange = deadlineDevice(profile = deadlineProfile(mode = UpdateMode.ON_CHANGE), records = listOf(seatRecord))
        assertNull(next(onChange, 2_000))
    }

    @Test
    fun `OBS-T02 endCandidate scade a since piu sessionEndConfirmMs`() {
        val noLoad = deadlineRecord(2, at(10_000), SignalValue.SeatLoad(LoadState.NO_LOAD))
        val device = deadlineDevice(
            records = listOf(noLoad),
            session = deadlineSession(endCandidate = EndCandidate(noLoad.recordId, at(10_000))),
        )
        // 10_000 + 2_000 precede la scadenza d'eta 25_000
        assertEquals(Deadline(at(12_000), critical), next(device, 10_000))
        assertEquals(Deadline(at(25_000), critical), next(device, 12_000))
    }

    @Test
    fun `OBS-T59 perdita in viaggio con sosta scade a since piu vehicleStopToleranceMs`() {
        val device = deadlineDevice(
            link = deadlineLostLink(at(100_000), lostInTransit = true),
            session = deadlineSession(),
            primaryGap = PrimaryGap(at(100_000), transientUntil = at(100_000)),
        )
        val motion = deadlineMotion(PhoneMotion.STATIONARY, since = 110_000, confirmedAt = 115_000, travelSince = 0)
        // since + 30_000 = 140_000; confirmedAt + 30_000 = 145_000; graceEnd = 103_000 gia passato
        assertEquals(Deadline(at(140_000), critical), next(device, 120_000, motion = motion))
    }

    @Test
    fun `OBS-T63 perdita in viaggio in movimento scade a confirmedAt piu motionMaxAgeMs`() {
        val device = deadlineDevice(
            link = deadlineLostLink(at(100_000), lostInTransit = true),
            session = deadlineSession(),
            primaryGap = PrimaryGap(at(100_000), transientUntil = at(100_000)),
        )
        val motion = deadlineMotion(PhoneMotion.VEHICLE_MOVING, since = 0, confirmedAt = 110_000, travelSince = 0)
        assertEquals(Deadline(at(140_000), critical), next(device, 120_000, motion = motion))
    }

    @Test
    fun `OBS-T60 senza lostInTransit i candidati 7 e 8 non valgono`() {
        val device = deadlineDevice(
            link = deadlineLostLink(at(100_000), lostInTransit = false),
            session = deadlineSession(),
            primaryGap = PrimaryGap(at(100_000), transientUntil = at(100_000)),
        )
        val motion = deadlineMotion(PhoneMotion.VEHICLE_MOVING, since = 0, confirmedAt = 110_000, travelSince = 0)
        assertNull(next(device, 120_000, motion = motion))
    }

    @Test
    fun `OBS-T58 senza sessione i candidati 7 e 8 non valgono`() {
        val device = deadlineDevice(link = deadlineLostLink(at(100_000), lostInTransit = true))
        val motion = deadlineMotion(PhoneMotion.VEHICLE_MOVING, since = 0, confirmedAt = 110_000, travelSince = 0)
        assertNull(next(device, 120_000, motion = motion))
    }

    @Test
    fun `l'urgenza e critica se un candidato successivo al minimo e di un dispositivo in sessione`() {
        val normalDevice = deadlineDevice(link = deadlineConnectedLink(since = at(10_000)))
        val sessionDevice = deadlineDevice(
            link = deadlineLostLink(at(10_000)),
            session = deadlineSession(),
            primaryGap = PrimaryGap(at(10_000), transientUntil = at(30_000)),
        ).copy(deviceId = org.opennest.core.api.DeviceId("dev-2"))
        val state = SafetyState(
            devices = mapOf(normalDevice.deviceId to normalDevice, sessionDevice.deviceId to sessionDevice),
            platform = emptyMap(),
            motion = MotionStatus.UNKNOWN,
            retiredDevices = emptySet(),
            lastInputAt = null,
        )
        // il minimo e 13_000 (graceEnd di dev-2, in sessione). Per vedere il caso inverso: dev-1 vince.
        assertEquals(Deadline(at(13_000), critical), nextEvaluation(state, at(10_000), policy))
        val earlier = normalDevice.copy(link = deadlineConnectedLink(since = at(8_000)))
        val state2 = state.copy(devices = mapOf(earlier.deviceId to earlier, sessionDevice.deviceId to sessionDevice))
        // minimo a 13_000 (dev-1: 8_000 + 5_000) e candidato in sessione a 13_000/30_000: critica
        assertEquals(critical, nextEvaluation(state2, at(9_000), policy)?.urgency)
    }

    @Test
    fun `urgenza normale se i candidati critici sono tutti gia scaduti`() {
        val normalDevice = deadlineDevice(link = deadlineConnectedLink(since = at(10_000)))
        val sessionDevice = deadlineDevice(
            link = deadlineLostLink(at(0)),
            session = deadlineSession(),
            primaryGap = PrimaryGap(at(0), transientUntil = at(8_000)),
        ).copy(deviceId = org.opennest.core.api.DeviceId("dev-2"))
        val state = SafetyState(
            devices = mapOf(normalDevice.deviceId to normalDevice, sessionDevice.deviceId to sessionDevice),
            platform = emptyMap(),
            motion = MotionStatus.UNKNOWN,
            retiredDevices = emptySet(),
            lastInputAt = null,
        )
        assertEquals(Deadline(at(15_000), normal), nextEvaluation(state, at(10_000), policy))
    }

    @Test
    fun `senza policy del profilo non c'e scadenza basata sui parametri di profilo`() {
        val device = deadlineDevice(link = deadlineConnectedLink(since = at(10_000)))
        val empty = policy.copy(byProfile = emptyMap())
        assertNull(nextEvaluation(deadlineState(device), at(10_000), empty))
        assertEquals(LinkState.CONNECTED, device.link.state)
    }
}
