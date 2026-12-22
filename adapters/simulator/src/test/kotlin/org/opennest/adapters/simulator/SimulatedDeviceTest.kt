package org.opennest.adapters.simulator

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.opennest.core.api.CharacteristicRef
import org.opennest.core.api.GattFailure
import org.opennest.core.api.GattResult
import org.opennest.core.api.LoadState
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.WriteMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SimulatedDeviceTest {
    private val seat = SimulatorProtocol.characteristicOf(PhysicalSignal.SEAT_OCCUPANCY)

    @Test
    fun `CAP-20 after the link drops read and write fail with LINK_LOST and notifications complete`() = runTest {
        val device = SimulatedDevice(SimulatorProfiles.pad(variant()))
        val link = device.connect()
        assertIs<GattResult.Ok<ByteArray>>(link.read(seat))
        val collection = launch { link.notifications(seat).collect {} }
        runCurrent()
        assertTrue(collection.isActive)

        device.dropLink()
        runCurrent()

        assertTrue(collection.isCompleted && !collection.isCancelled)
        val lost = GattResult.Failed(GattFailure.LINK_LOST, null)
        assertEquals(lost, link.read(seat))
        assertEquals(lost, link.write(seat, byteArrayOf(1), WriteMode.WITH_RESPONSE))
        assertEquals(emptyList(), link.notifications(seat).toList(), "anche un'iscrizione tardiva completa")
    }

    @Test
    fun `CAP-20 an old link stays lost after a new connection`() = runTest {
        val device = SimulatedDevice(SimulatorProfiles.pad(variant()))
        val old = device.connect()
        val current = device.connect()
        assertEquals(GattResult.Failed(GattFailure.LINK_LOST, null), old.read(seat))
        assertIs<GattResult.Ok<ByteArray>>(current.read(seat))
    }

    @Test
    fun `unknown characteristics are NOT_FOUND and nothing is writable`() = runTest {
        val link = SimulatedDevice(SimulatorProfiles.clip(variant())).connect()
        assertEquals(GattResult.Failed(GattFailure.NOT_FOUND, null), link.read(seat))
        val other = CharacteristicRef("x", "y")
        val written = link.write(other, byteArrayOf(), WriteMode.WITH_RESPONSE)
        assertEquals(GattResult.Failed(GattFailure.NOT_FOUND, null), written)
        val clip = SimulatorProtocol.characteristicOf(PhysicalSignal.RESTRAINT_CLOSURE)
        assertEquals(
            GattResult.Failed(GattFailure.NOT_PERMITTED, null),
            link.write(clip, byteArrayOf(), WriteMode.WITHOUT_RESPONSE),
        )
    }

    @Test
    fun `unchanged value is not a change`() = runTest {
        val device = SimulatedDevice(SimulatorProfiles.pad(variant()))
        val received = mutableListOf<ByteArray>()
        val link = device.connect()
        backgroundScope.launch { link.notifications(seat).collect { received += it } }
        runCurrent()
        device.setLoad(LoadState.LOAD_DETECTED)
        device.setLoad(LoadState.LOAD_DETECTED)
        runCurrent()
        assertEquals(1, received.size)
    }
}
