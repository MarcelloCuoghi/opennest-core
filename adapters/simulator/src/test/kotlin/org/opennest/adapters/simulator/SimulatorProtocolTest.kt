package org.opennest.adapters.simulator

import org.opennest.core.api.ClosureState
import org.opennest.core.api.FirmwareInfo
import org.opennest.core.api.LoadState
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.SignalValue
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SimulatorProtocolTest {
    private val values = LoadState.entries.map { SignalValue.SeatLoad(it) } +
        ClosureState.entries.map { SignalValue.Restraint(it) } +
        listOf(SignalValue.Battery(true, 7), SignalValue.Battery(false, null), SignalValue.Battery(false, 150)) +
        listOf(SignalValue.LocalAlarm(true), SignalValue.LocalAlarm(false))

    @Test
    fun `every value survives a round trip with and without counter`() {
        for (value in values) {
            for (counter in listOf(null, FrameCounter(0xFFFF, 0xFFFF_FFFFL))) {
                val payload = SimulatorProtocol.encode(Frame.Value(counter, value))
                val decoded = SimulatorProtocol.decode(value.signal, payload, counted = counter != null)
                assertEquals(Frame.Value(counter, value), decoded)
                assertNull(SimulatorProtocol.decode(value.signal, payload, counter == null), "formato inatteso")
            }
        }
    }

    @Test
    fun `any single corrupted byte or truncation is rejected`() {
        for (value in values) {
            val payload = SimulatorProtocol.encode(Frame.Value(FrameCounter(1, 2), value))
            for (index in payload.indices) {
                for (mask in 1..255) {
                    val corrupted = payload.copyOf().also { it[index] = (it[index].toInt() xor mask).toByte() }
                    assertNull(SimulatorProtocol.decode(value.signal, corrupted, counted = true))
                }
                assertNull(SimulatorProtocol.decode(value.signal, payload.copyOf(index), counted = true))
            }
        }
    }

    @Test
    fun `undefined codes with a valid checksum are not decodable`() {
        // Formato, stato, valore, controllo: codice di carico 3, mai definito.
        val body = byteArrayOf(2, 0, 3)
        val payload = body + (0x5A xor 2 xor 0 xor 3).toByte()
        assertNull(SimulatorProtocol.decode(PhysicalSignal.SEAT_OCCUPANCY, payload, counted = false))
        assertNull(SimulatorProtocol.decode(PhysicalSignal.DEVICE_LOCAL_ALARM, payload, counted = false))
    }

    @Test
    fun `decoding never throws on random payloads`() {
        val random = Random(1)
        repeat(20_000) {
            val payload = random.nextBytes(random.nextInt(0, 14))
            SimulatorProtocol.decodeInfo(payload)
            for (signal in values.map { it.signal }.distinct()) {
                SimulatorProtocol.decode(signal, payload, counted = it % 2 == 0)
            }
        }
    }

    @Test
    fun `info keeps missing fields as null`() {
        val info = FirmwareInfo("m", null, "f")
        assertEquals(info, SimulatorProtocol.decodeInfo(SimulatorProtocol.encodeInfo(info)))
        assertNull(SimulatorProtocol.decodeInfo("senza separatori".toByteArray()))
    }
}
