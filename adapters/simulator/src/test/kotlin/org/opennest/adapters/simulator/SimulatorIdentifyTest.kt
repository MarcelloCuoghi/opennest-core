package org.opennest.adapters.simulator

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.opennest.core.api.CharacteristicRef
import org.opennest.core.api.DiscoveryFilter
import org.opennest.core.api.FirmwareInfo
import org.opennest.core.api.GattFailure
import org.opennest.core.api.GattLink
import org.opennest.core.api.GattResult
import org.opennest.core.api.GattServiceInfo
import org.opennest.core.api.Identification
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SimulatorIdentifyTest {
    private val pad = SimulatorProfiles.pad(variant())
    private val clip = SimulatorProfiles.clip(variant())
    private val adapter = adapterFor(pad, clip)

    @Test
    fun `identify selects the profile of each standard variant`() = runTest {
        val profiles = SimulatorProfiles.standardVariants(HEARTBEAT_MS)
            .flatMap { listOf(SimulatorProfiles.pad(it), SimulatorProfiles.clip(it)) }
        val all = SimulatorAdapter(profiles, READ_INTERVAL_MS)
        for (profile in profiles) {
            val result = all.identify(SimulatedDevice(profile).connect())
            assertEquals(profile.profileId, assertIs<Identification.Supported>(result).profileId)
        }
        assertEquals(listOf(DiscoveryFilter.ServiceUuid(SimulatorProtocol.SERVICE_UUID)), all.discoveryFilters())
    }

    @Test
    fun `unknown model hardware or firmware is Unsupported and keeps the info read`() = runTest {
        for (info in listOf(
            FirmwareInfo("altro", "sim-hw-1", "sim-fw-1"),
            FirmwareInfo(pad.model, "sim-hw-2", "sim-fw-1"),
            FirmwareInfo(pad.model, "sim-hw-1", "sim-fw-2"),
            FirmwareInfo(pad.model, "sim-hw-1", null),
        )) {
            val result = adapter.identify(SimulatedDevice(pad, info).connect())
            assertEquals(info, assertIs<Identification.Unsupported>(result).info)
        }
    }

    @Test
    fun `failed reads and a lost link are Unsupported`() = runTest {
        val device = SimulatedDevice(pad)
        val link = device.connect()
        for (failure in GattFailure.entries) {
            device.failInfoReads(failure)
            assertIs<Identification.Unsupported>(adapter.identify(link))
        }
        device.failInfoReads(null)
        assertIs<Identification.Supported>(adapter.identify(link))
        device.dropLink()
        assertIs<Identification.Unsupported>(adapter.identify(link))
    }

    @Test
    fun `a device without the characteristics of its profile is Unsupported`() = runTest {
        // Una clip che si dichiara cuscino: manca la caratteristica della seduta.
        val fake = SimulatedDevice(clip, FirmwareInfo(pad.model, "sim-hw-1", "sim-fw-1"))
        assertIs<Identification.Unsupported>(adapter.identify(fake.connect()))
    }

    @Test
    fun `identify never throws when the transport throws`() = runTest {
        val link = SimulatedDevice(pad).connect()
        for (error in listOf(IllegalStateException("x"), CancellationException("x"))) {
            val failingServices = object : GattLink by link {
                override suspend fun services(): List<GattServiceInfo> = throw error
            }
            val failingRead = object : GattLink by link {
                override suspend fun read(ref: CharacteristicRef): GattResult<ByteArray> = throw error
            }
            assertIs<Identification.Unsupported>(adapter.identify(failingServices))
            assertIs<Identification.Unsupported>(adapter.identify(failingRead))
        }
    }

    @Test
    fun `cancelling the caller still cancels identify`() = runTest {
        val link = SimulatedDevice(pad).connect()
        val hanging = object : GattLink by link {
            override suspend fun read(ref: CharacteristicRef): GattResult<ByteArray> =
                CompletableDeferred<Nothing>().await()
        }
        val result = async { adapter.identify(hanging) }
        runCurrent()
        result.cancel()
        runCurrent()
        assertTrue(result.isCancelled && result.isCompleted)
    }
}
