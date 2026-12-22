package org.opennest.adapters.simulator

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.opennest.core.api.AdapterEvent
import org.opennest.core.api.CharacteristicRef
import org.opennest.core.api.ClosureState
import org.opennest.core.api.FaultCode
import org.opennest.core.api.GattFailure
import org.opennest.core.api.GattLink
import org.opennest.core.api.GattResult
import org.opennest.core.api.LoadState
import org.opennest.core.api.OrderingGuarantee
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.SignalValue
import org.opennest.core.api.StateOnConnect
import org.opennest.core.api.UpdateMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Contratto di `attach` (RFC-002 §7.1). */
@OptIn(ExperimentalCoroutinesApi::class)
class SimulatorAttachTest {
    private val seat = PhysicalSignal.SEAT_OCCUPANCY
    private val seatRef = SimulatorProtocol.characteristicOf(seat)
    private val pad = SimulatorProfiles.pad(variant())

    private fun load(state: LoadState) = SignalValue.SeatLoad(state)

    private fun List<AdapterEvent>.loads() = values().filterIsInstance<SignalValue.SeatLoad>().map { it.state }

    @Test
    fun `primary state is published first then notifications`() = runTest {
        for (state in listOf(StateOnConnect.READ_AVAILABLE, StateOnConnect.SENT_ON_SUBSCRIBE)) {
            val profile = SimulatorProfiles.pad(variant(stateOnConnect = state))
            val device = SimulatedDevice(profile).apply { setLoad(LoadState.LOAD_DETECTED) }
            val attached = Attached(this, profile, device.connect())
            assertEquals(load(LoadState.LOAD_DETECTED), attached.events.values().first(), "$state")
            assertEquals(3, attached.events.size, "primario, batteria e allarme")
            device.setLoad(LoadState.NO_LOAD)
            runCurrent()
            assertEquals(load(LoadState.NO_LOAD), attached.events.values().last())
        }
    }

    @Test
    fun `the state before any command is UNKNOWN and never NO_LOAD`() = runTest {
        val attached = Attached(this, pad, SimulatedDevice(pad).connect())
        assertEquals(listOf(LoadState.UNKNOWN), attached.events.loads())
        val clip = SimulatorProfiles.clip(variant())
        assertEquals(
            SignalValue.Restraint(ClosureState.UNKNOWN),
            Attached(this, clip, SimulatedDevice(clip).connect()).events.values().first(),
        )
    }

    @Test
    fun `HEARTBEAT_ONLY and NOT_AVAILABLE publish nothing until the device speaks`() = runTest {
        val heartbeat = SimulatorProfiles.pad(variant(UpdateMode.HEARTBEAT, StateOnConnect.HEARTBEAT_ONLY))
        val device = SimulatedDevice(heartbeat).apply { setLoad(LoadState.LOAD_DETECTED) }
        val attached = Attached(this, heartbeat, device.connect())
        assertEquals(emptyList(), attached.events.loads())
        device.emitHeartbeat()
        device.emitHeartbeat()
        runCurrent()
        assertEquals(List(2) { LoadState.LOAD_DETECTED }, attached.events.loads())

        val noState = SimulatorProfiles.pad(variant(stateOnConnect = StateOnConnect.NOT_AVAILABLE))
        val silent = SimulatedDevice(noState).apply { setLoad(LoadState.LOAD_DETECTED) }
        assertEquals(emptyList(), Attached(this, noState, silent.connect()).events.loads())
    }

    @Test
    fun `READ_ON_DEMAND reads again at every interval and stops promptly when the link drops`() = runTest {
        val profile = SimulatorProfiles.pad(variant(UpdateMode.READ_ON_DEMAND))
        val device = SimulatedDevice(profile).apply { setLoad(LoadState.LOAD_DETECTED) }
        val attached = Attached(this, profile, device.connect())
        device.setLoad(LoadState.NO_LOAD)
        runCurrent()
        assertEquals(listOf(LoadState.LOAD_DETECTED), attached.events.loads())
        advanceTimeBy(READ_INTERVAL_MS)
        runCurrent()
        assertEquals(listOf(LoadState.LOAD_DETECTED, LoadState.NO_LOAD), attached.events.loads())
        device.dropLink()
        runCurrent()
        assertTrue(attached.job.isCompleted, "senza attendere la lettura successiva")
    }

    @Test
    fun `a change between subscription and read is not lost`() = runTest {
        for (ordering in listOf(OrderingGuarantee.DEVICE_SEQUENCE, OrderingGuarantee.CONNECTION_ORDER)) {
            val profile = SimulatorProfiles.pad(variant(ordering = ordering))
            val device = SimulatedDevice(profile).apply { setLoad(LoadState.NO_LOAD) }
            val link = device.connect()
            val racing = object : GattLink by link {
                override suspend fun read(ref: CharacteristicRef): GattResult<ByteArray> {
                    val result = link.read(ref)
                    // Il cambiamento segue il campione letto ma precede il ritorno della lettura.
                    if (ref == seatRef) device.setLoad(LoadState.LOAD_DETECTED)
                    return result
                }
            }
            val attached = Attached(this, profile, racing)
            assertEquals(listOf(LoadState.NO_LOAD, LoadState.LOAD_DETECTED), attached.events.loads(), "$ordering")
        }
    }

    @Test
    fun `attach is cold and completes on link loss without any extra event`() = runTest {
        for (variant in SimulatorProfiles.standardVariants(HEARTBEAT_MS)) {
            val profile = SimulatorProfiles.pad(variant)
            val device = SimulatedDevice(profile).apply { setLoad(LoadState.LOAD_DETECTED) }
            val attached = Attached(this, profile, device.connect())
            val before = attached.events.toList()
            device.dropLink()
            runCurrent()
            assertTrue(attached.job.isCompleted && !attached.job.isCancelled, variant.name)
            assertEquals(before, attached.events, variant.name)
        }
    }

    @Test
    fun `attach on a link already lost completes with no events`() = runTest {
        for (variant in SimulatorProfiles.standardVariants(HEARTBEAT_MS)) {
            val profile = SimulatorProfiles.pad(variant)
            val device = SimulatedDevice(profile)
            val link = device.connect()
            device.dropLink()
            val attached = Attached(this, profile, link)
            assertTrue(attached.job.isCompleted, variant.name)
            assertEquals(emptyList(), attached.events, variant.name)
        }
    }

    @Test
    fun `a failed primary read is a fault and never a value`() = runTest {
        val expected = mapOf(
            GattFailure.TIMEOUT to FaultCode.SYNC_FAILED,
            GattFailure.NOT_FOUND to FaultCode.SYNC_FAILED,
            GattFailure.BUSY to FaultCode.SYNC_FAILED,
            GattFailure.OTHER to FaultCode.SYNC_FAILED,
            GattFailure.NOT_PERMITTED to FaultCode.AUTH_FAILED,
        )
        for ((failure, code) in expected) {
            val device = SimulatedDevice(pad).apply { setLoad(LoadState.LOAD_DETECTED) }
            device.failReads(seat, failure)
            val attached = Attached(this, pad, device.connect())
            assertEquals(listOf(AdapterEvent.Fault(deviceA, code, setOf(seat), true)), attached.events.faults())
            assertEquals(emptyList(), attached.events.loads())
            // Le notifiche continuano: il primo cambiamento ripristina il segnale.
            device.setLoad(LoadState.NO_LOAD)
            runCurrent()
            assertEquals(listOf(LoadState.NO_LOAD), attached.events.loads())
        }
    }

    @Test
    fun `a hanging secondary read does not delay the primary`() = runTest {
        val device = SimulatedDevice(pad).apply { setLoad(LoadState.NO_LOAD) }
        val link = device.connect()
        val hanging = object : GattLink by link {
            override suspend fun read(ref: CharacteristicRef): GattResult<ByteArray> =
                if (ref == seatRef) link.read(ref) else CompletableDeferred<Nothing>().await()
        }
        val attached = Attached(this, pad, hanging)
        device.setLoad(LoadState.LOAD_DETECTED)
        runCurrent()
        assertEquals(listOf(LoadState.NO_LOAD, LoadState.LOAD_DETECTED), attached.events.loads())
    }

    @Test
    fun `a broken subscription is a fault that follows the state read`() = runTest {
        for (error in listOf(IllegalStateException("x"), CancellationException("x"))) {
            val device = SimulatedDevice(pad).apply { setLoad(LoadState.NO_LOAD) }
            val link = device.connect()
            val broken = object : GattLink by link {
                override fun notifications(ref: CharacteristicRef): Flow<ByteArray> =
                    if (ref == seatRef) flow { throw error } else link.notifications(ref)
            }
            val attached = Attached(this, pad, broken)
            // Il fault deve essere più recente del valore, altrimenti un ON_CHANGE muto resterebbe corrente.
            val onSeat = attached.events.filter {
                it is AdapterEvent.Observation && it.data.value.signal == seat || it is AdapterEvent.Fault
            }
            assertEquals(load(LoadState.NO_LOAD), onSeat.values().single())
            assertEquals(AdapterEvent.Fault(deviceA, FaultCode.SYNC_FAILED, setOf(seat), true), onSeat.last())
            assertTrue(attached.job.isActive)
        }
    }

    @Test
    fun `an exception from read is a fault`() = runTest {
        val link = SimulatedDevice(pad).connect()
        val throwing = object : GattLink by link {
            override suspend fun read(ref: CharacteristicRef): GattResult<ByteArray> = throw IllegalStateException("x")
        }
        val attached = Attached(this, pad, throwing)
        assertEquals(List(3) { FaultCode.SYNC_FAILED }, attached.events.faults().map { it.code })
        assertTrue(attached.job.isActive)
    }

    @Test
    fun `DEVICE_SEQUENCE gives increasing sequence and a key unique per emission`() = runTest {
        val device = SimulatedDevice(pad).apply { setLoad(LoadState.LOAD_DETECTED) }
        val first = Attached(this, pad, device.connect())
        device.setLoad(LoadState.NO_LOAD)
        device.setLoad(LoadState.LOAD_DETECTED)
        runCurrent()
        // La riconnessione rilegge lo stesso stato: nuova emissione, stessa epoca, chiave diversa.
        val second = Attached(this, pad, device.connect())
        val data = (first.events + second.events).map { (it as AdapterEvent.Observation).data }
        assertEquals(data.size, data.map { it.dedupKey }.toSet().size)
        val seatData = data.filter { it.value.signal == seat }
        val sequences = seatData.map { it.deviceSequence!! }
        assertEquals(sequences.sorted().distinct(), sequences)
        assertEquals(1, seatData.map { it.deviceEpoch }.toSet().size)

        device.restart()
        val third = Attached(this, pad, device.connect()).events.first() as AdapterEvent.Observation
        assertNotEquals(seatData.last().deviceEpoch, third.data.deviceEpoch)
        assertEquals(1L, third.data.deviceSequence)
    }

    @Test
    fun `without a device counter sequence epoch and key are absent`() = runTest {
        for (ordering in listOf(OrderingGuarantee.CONNECTION_ORDER, OrderingGuarantee.UNVERIFIED)) {
            val profile = SimulatorProfiles.pad(variant(ordering = ordering))
            val attached = Attached(this, profile, SimulatedDevice(profile).connect())
            assertEquals(3, attached.events.size)
            for (event in attached.events) {
                val data = (event as AdapterEvent.Observation).data
                assertNull(data.deviceSequence)
                assertNull(data.deviceEpoch)
                assertNull(data.dedupKey)
            }
        }
    }

    @Test
    fun `CAP-17 undecodable payload is a PROTOCOL_ERROR fault and no observation`() = runTest {
        val device = SimulatedDevice(pad).apply { setLoad(LoadState.LOAD_DETECTED) }
        val attached = Attached(this, pad, device.connect())
        val before = attached.events.size
        val valid = SimulatorProtocol.encode(Frame.Value(FrameCounter(1, 900), load(LoadState.NO_LOAD)))
        val malformed = listOf(
            byteArrayOf(),
            byteArrayOf(0),
            valid.copyOf(valid.size - 1),
            valid + 0,
            // Trama senza contatore su un profilo DEVICE_SEQUENCE.
            SimulatorProtocol.encode(Frame.Value(null, load(LoadState.NO_LOAD))),
            // Valore di un altro segnale: due byte invece di uno.
            SimulatorProtocol.encode(Frame.Value(FrameCounter(1, 901), SignalValue.Battery(false, 50))),
        )
        malformed.forEach { device.sendRaw(seat, it) }
        runCurrent()
        val produced = attached.events.drop(before)
        val fault = AdapterEvent.Fault(deviceA, FaultCode.PROTOCOL_ERROR, setOf(seat), true)
        assertEquals(List<AdapterEvent>(malformed.size) { fault }, produced)
        assertFalse(LoadState.NO_LOAD in attached.events.loads())
        assertTrue(attached.job.isActive)
    }
}
