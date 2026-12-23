package org.opennest.adapters.simulator

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.opennest.core.api.CapabilityAccess
import org.opennest.core.api.ClosureState
import org.opennest.core.api.DeviceId
import org.opennest.core.api.DeviceProfile
import org.opennest.core.api.FirmwareInfo
import org.opennest.core.api.GattFailure
import org.opennest.core.api.LoadState
import org.opennest.core.api.MonitoringClass
import org.opennest.core.api.OrderingGuarantee
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.SafetyStatus
import org.opennest.core.api.SignalValue
import org.opennest.core.api.StateOnConnect
import org.opennest.core.api.UpdateMode
import org.opennest.core.safety.RejectReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Dal dispositivo simulato a `reduceSafety`, con un runtime minimo di prova. */
@OptIn(ExperimentalCoroutinesApi::class)
class SimulatorPipelineTest {
    private val seat = PhysicalSignal.SEAT_OCCUPANCY
    private val pad = SimulatorProfiles.pad(variant())

    private fun frame(sequence: Long, state: LoadState) =
        SimulatorProtocol.encode(Frame.Value(FrameCounter(1, sequence), SignalValue.SeatLoad(state)))

    private fun Pipeline.seatRecord(id: DeviceId = deviceA) = memory(id).latestBySignal.getValue(seat)

    @Test
    fun `CAP-01 closed clip never yields SeatLoad and is only RESTRAINT_CLOSED_ONLY`() = runTest {
        for (variant in SimulatorProfiles.standardVariants(HEARTBEAT_MS)) {
            val clip = SimulatorProfiles.clip(variant)
            val device = SimulatedDevice(clip)
            val pipeline = Pipeline(this)
            pipeline.configure(clip)
            pipeline.connect(device)
            device.setClosure(ClosureState.CLOSED)
            device.emitHeartbeat()
            pipeline.advance(READ_INTERVAL_MS)
            assertTrue(SignalValue.Restraint(ClosureState.CLOSED) in pipeline.events.values(), variant.name)
            assertTrue(pipeline.events.values().none { it is SignalValue.SeatLoad }, variant.name)
            if (variant.stateOnConnect == StateOnConnect.NOT_AVAILABLE) continue // RESEARCH_ONLY: vedi CAP-13
            assertEquals(MonitoringClass.RESTRAINT, pipeline.assessment().monitoringClass, variant.name)
            assertEquals(ReasonCode.RESTRAINT_CLOSED_ONLY, pipeline.assessment().primaryReason, variant.name)
        }
    }

    @Test
    fun `CAP-02 disconnection after an occupied seat keeps positive history and never NO_LOAD`() = runTest {
        for (variant in SimulatorProfiles.standardVariants(HEARTBEAT_MS)) {
            if (variant.stateOnConnect == StateOnConnect.NOT_AVAILABLE) continue
            val profile = SimulatorProfiles.pad(variant)
            val device = SimulatedDevice(profile).apply { setLoad(LoadState.LOAD_DETECTED) }
            val pipeline = Pipeline(this)
            pipeline.configure(profile)
            pipeline.connect(device)
            device.emitHeartbeat()
            pipeline.advance(100)
            assertEquals(SafetyStatus.MONITORING, pipeline.assessment().status, variant.name)

            pipeline.disconnect(device)
            pipeline.advance(20_000)

            assertEquals(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, pipeline.assessment().primaryReason, variant.name)
            assertNotNull(pipeline.memory().session, variant.name)
            assertFalse(SignalValue.SeatLoad(LoadState.NO_LOAD) in pipeline.events.values(), variant.name)
        }
    }

    @Test
    fun `CAP-03 battery at 150 percent is rejected OUT_OF_RANGE`() = runTest {
        val device = SimulatedDevice(pad)
        val pipeline = Pipeline(this)
        pipeline.configure(pad)
        pipeline.connect(device)
        val before = pipeline.memory().latestBySignal[PhysicalSignal.DEVICE_BATTERY]
        device.setBattery(low = false, percent = 150)
        runCurrent()
        assertEquals(listOf(RejectReason.OUT_OF_RANGE), pipeline.rejections)
        assertEquals(before, pipeline.memory().latestBySignal[PhysicalSignal.DEVICE_BATTERY])
    }

    @Test
    fun `CAP-04 repeated emission on the same connection is DUPLICATE and changes nothing`() = runTest {
        val device = SimulatedDevice(pad)
        val pipeline = Pipeline(this)
        pipeline.configure(pad)
        pipeline.connect(device)
        val payload = frame(100, LoadState.LOAD_DETECTED)
        device.sendRaw(seat, payload)
        runCurrent()
        assertEquals(emptyList(), pipeline.rejections)
        val before = pipeline.seatRecord()
        device.sendRaw(seat, payload)
        runCurrent()
        assertEquals(listOf(RejectReason.DUPLICATE), pipeline.rejections)
        assertEquals(before, pipeline.seatRecord())
    }

    @Test
    fun `CAP-04 the reread after a reconnection is not a duplicate`() = runTest {
        val device = SimulatedDevice(pad).apply { setLoad(LoadState.LOAD_DETECTED) }
        val pipeline = Pipeline(this)
        pipeline.configure(pad)
        pipeline.connect(device)
        pipeline.disconnect(device)
        pipeline.connect(device)
        assertEquals(emptyList(), pipeline.rejections)
        assertEquals(SafetyStatus.MONITORING, pipeline.assessment().status)
    }

    @Test
    fun `CAP-05 older sequence in the same epoch does not overwrite newer data`() = runTest {
        val device = SimulatedDevice(pad)
        val pipeline = Pipeline(this)
        pipeline.configure(pad)
        pipeline.connect(device)
        device.sendRaw(seat, frame(100, LoadState.LOAD_DETECTED))
        device.sendRaw(seat, frame(99, LoadState.NO_LOAD))
        runCurrent()
        assertEquals(listOf(RejectReason.OBSOLETE_SEQUENCE), pipeline.rejections)
        assertEquals(SignalValue.SeatLoad(LoadState.LOAD_DETECTED), pipeline.seatRecord().observation.value)
    }

    @Test
    fun `a restarted device is accepted because its epoch changes`() = runTest {
        val device = SimulatedDevice(pad).apply { setLoad(LoadState.LOAD_DETECTED) }
        val pipeline = Pipeline(this)
        pipeline.configure(pad)
        pipeline.connect(device)
        device.restart()
        pipeline.disconnect(device)
        pipeline.connect(device)
        assertEquals(emptyList(), pipeline.rejections)
        assertEquals("2", pipeline.seatRecord().observation.deviceEpoch)
    }

    @Test
    fun `CAP-07 primary only DECLARED is research only and opens no session`() = runTest {
        val capability = pad.capabilities.getValue(seat).copy(access = CapabilityAccess.DECLARED)
        assertResearchOnly(pad.copy(capabilities = pad.capabilities + (seat to capability)))
    }

    @Test
    fun `CAP-13 state on connect NOT_AVAILABLE is research only`() = runTest {
        assertResearchOnly(SimulatorProfiles.pad(variant(stateOnConnect = StateOnConnect.NOT_AVAILABLE)))
    }

    @Test
    fun `CAP-19 UNVERIFIED ordering is research only`() = runTest {
        assertResearchOnly(SimulatorProfiles.pad(variant(ordering = OrderingGuarantee.UNVERIFIED)))
    }

    private suspend fun TestScope.assertResearchOnly(profile: DeviceProfile) {
        val device = SimulatedDevice(profile)
        val pipeline = Pipeline(this)
        pipeline.configure(profile)
        pipeline.connect(device)
        device.setLoad(LoadState.LOAD_DETECTED)
        runCurrent()
        assertEquals(LoadState.LOAD_DETECTED, (pipeline.events.values().last() as SignalValue.SeatLoad).state)
        assertEquals(MonitoringClass.RESEARCH_ONLY, pipeline.assessment().monitoringClass)
        assertEquals(SafetyStatus.NOT_MONITORING, pipeline.assessment().status)
        assertNull(pipeline.memory().session)
    }

    @Test
    fun `CAP-15 direct NO_LOAD with UNVERIFIED ordering does not reduce risk`() = runTest {
        val profile = SimulatorProfiles.pad(variant(ordering = OrderingGuarantee.UNVERIFIED))
        val device = SimulatedDevice(profile).apply { setLoad(LoadState.LOAD_DETECTED) }
        val pipeline = Pipeline(this)
        pipeline.configure(profile)
        pipeline.connect(device)
        device.setLoad(LoadState.NO_LOAD)
        pipeline.advance(10_000)
        assertEquals(SignalValue.SeatLoad(LoadState.NO_LOAD), pipeline.seatRecord().observation.value)
        assertFalse(pipeline.assessment().primaryCanReduceRisk)
        assertEquals(SafetyStatus.NOT_MONITORING, pipeline.assessment().status)
    }

    @Test
    fun `CAP-09 two devices with equal sequences are independent`() = runTest {
        val deviceB = DeviceId("sim-b")
        val first = SimulatedDevice(pad).apply { setLoad(LoadState.LOAD_DETECTED) }
        val second = SimulatedDevice(pad).apply { setLoad(LoadState.NO_LOAD) }
        val pipeline = Pipeline(this)
        pipeline.configure(pad, deviceA)
        pipeline.configure(pad, deviceB)
        pipeline.connect(first, deviceA)
        pipeline.connect(second, deviceB)
        assertEquals(emptyList(), pipeline.rejections)
        val a = pipeline.seatRecord(deviceA)
        val b = pipeline.seatRecord(deviceB)
        assertEquals(a.observation.deviceSequence, b.observation.deviceSequence)
        assertEquals(a.ingressSequence, b.ingressSequence)
        assertTrue(a.recordId != b.recordId)

        pipeline.disconnect(second, deviceB)
        pipeline.advance(20_000)
        assertEquals(SafetyStatus.MONITORING, pipeline.assessment(deviceA).status)
        assertEquals(SignalValue.SeatLoad(LoadState.LOAD_DETECTED), pipeline.seatRecord(deviceA).observation.value)
    }

    @Test
    fun `CAP-10 unsupported firmware makes the device research only and attach is not collected`() = runTest {
        val device = SimulatedDevice(pad, FirmwareInfo(pad.model, "sim-hw-1", "sim-fw-99"))
        device.setLoad(LoadState.LOAD_DETECTED)
        val pipeline = Pipeline(this)
        pipeline.configure(pad)
        pipeline.connect(device)
        assertEquals(0, pipeline.attachCount)
        assertEquals(MonitoringClass.RESEARCH_ONLY, pipeline.assessment().monitoringClass)
        assertTrue(ReasonCode.FIRMWARE_UNSUPPORTED in pipeline.assessment().reasons)
    }

    @Test
    fun `CAP-10 firmware updated between two connections does not close the session`() = runTest {
        val device = SimulatedDevice(pad).apply { setLoad(LoadState.LOAD_DETECTED) }
        val pipeline = Pipeline(this)
        pipeline.configure(pad)
        pipeline.connect(device)
        pipeline.disconnect(device)
        device.info = device.info.copy(firmware = "sim-fw-99")
        device.setLoad(LoadState.NO_LOAD)
        pipeline.connect(device)
        assertEquals(1, pipeline.attachCount)
        assertEquals(ReasonCode.FIRMWARE_UNSUPPORTED, pipeline.assessment().primaryReason)
        assertNotNull(pipeline.memory().session)
    }

    @Test
    fun `CAP-14 sensor fault makes the primary no longer current until a new reading`() = runTest {
        val device = SimulatedDevice(pad).apply { setLoad(LoadState.LOAD_DETECTED) }
        val pipeline = Pipeline(this)
        pipeline.configure(pad)
        pipeline.connect(device)
        device.setSensorFault(seat, active = true)
        runCurrent()
        assertEquals(ReasonCode.DEVICE_FAULT, pipeline.assessment().primaryReason)
        assertFalse(pipeline.assessment().primaryCanReduceRisk)
        assertNotNull(pipeline.memory().session)
        device.setSensorFault(seat, active = false)
        runCurrent()
        assertEquals(SafetyStatus.MONITORING, pipeline.assessment().status)
    }

    @Test
    fun `CAP-17 malformed payload never ends a session`() = runTest {
        val device = SimulatedDevice(pad).apply { setLoad(LoadState.LOAD_DETECTED) }
        val pipeline = Pipeline(this)
        pipeline.configure(pad)
        pipeline.connect(device)
        val payload = frame(100, LoadState.NO_LOAD)
        payload[payload.size - 1] = (payload.last() + 1).toByte()
        device.sendRaw(seat, payload)
        pipeline.advance(10_000)
        assertEquals(ReasonCode.DEVICE_FAULT, pipeline.assessment().primaryReason)
        assertNotNull(pipeline.memory().session)
        assertEquals(SignalValue.SeatLoad(LoadState.LOAD_DETECTED), pipeline.seatRecord().observation.value)
    }

    @Test
    fun `CAP-18 profile without its primary capability is rejected SCHEMA`() = runTest {
        val invalid = pad.copy(capabilities = pad.capabilities - seat)
        assertEquals(RejectReason.SCHEMA, Pipeline(this).configure(invalid).rejected)
        val noInterval = SimulatorProfiles.pad(variant(UpdateMode.HEARTBEAT).copy(heartbeatIntervalMs = null))
        assertEquals(RejectReason.SCHEMA, Pipeline(this).configure(noInterval).rejected)
    }

    @Test
    fun `every standard profile is accepted by Configure`() = runTest {
        for (variant in SimulatorProfiles.standardVariants(HEARTBEAT_MS)) {
            for (profile in listOf(SimulatorProfiles.pad(variant), SimulatorProfiles.clip(variant))) {
                assertNull(Pipeline(this).configure(profile).rejected, profile.profileId.value)
            }
        }
    }

    @Test
    fun `a NO_LOAD read at reconnection does not end the session until a fresh sample`() = runTest {
        val device = SimulatedDevice(pad).apply { setLoad(LoadState.LOAD_DETECTED) }
        val pipeline = Pipeline(this)
        pipeline.configure(pad)
        pipeline.connect(device)
        pipeline.disconnect(device)
        device.setLoad(LoadState.NO_LOAD)
        pipeline.connect(device)
        pipeline.advance(10_000)
        // connectSampleFresh = false (DEV-012): la prima lettura non riduce il rischio.
        assertNotNull(pipeline.memory().session)
        device.setLoad(LoadState.LOAD_DETECTED)
        device.setLoad(LoadState.NO_LOAD)
        pipeline.advance(100)
        pipeline.advance(3_000)
        assertNull(pipeline.memory().session)
        assertEquals(SafetyStatus.EMPTY_OBSERVED, pipeline.assessment().status)
    }

    @Test
    fun `failed primary read keeps the session open and is never reassuring`() = runTest {
        val device = SimulatedDevice(pad).apply { setLoad(LoadState.LOAD_DETECTED) }
        val pipeline = Pipeline(this)
        pipeline.configure(pad)
        pipeline.connect(device)
        pipeline.disconnect(device)
        device.failReads(seat, GattFailure.TIMEOUT)
        pipeline.connect(device)
        pipeline.advance(10_000)
        assertEquals(ReasonCode.DEVICE_FAULT, pipeline.assessment().primaryReason)
        assertNotNull(pipeline.memory().session)
    }
}
