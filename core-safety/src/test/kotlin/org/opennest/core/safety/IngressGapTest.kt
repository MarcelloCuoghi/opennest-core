package org.opennest.core.safety

import org.opennest.core.api.LinkState
import org.opennest.core.api.LoadState
import org.opennest.core.api.PhysicalSignal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class IngressGapTest {
    private fun sessionHarness(): IngressHarness {
        val h = IngressHarness()
        h.connectedDevice(ingressAt(0))
        h.openSession(ingressAt(0))
        h.observation(ingressLoad(), 1, ingressAt(1_000))
        return h
    }

    @Test
    fun `OBS-T17 tick invents no observation and keeps the gap closed while the primary is usable`() {
        val h = sessionHarness()
        val records = h.device().latestBySignal
        h.tick(ingressAt(5_000))
        assertEquals(records, h.device().latestBySignal)
        assertNull(h.device().primaryGap)
    }

    @Test
    fun `link loss opens the gap at receivedAt, reconnection does not close it, a usable primary does`() {
        val h = sessionHarness()
        h.link(LinkState.DISCONNECTED, 1, ingressAt(3_000))
        assertEquals(PrimaryGap(ingressAt(3_000), ingressAt(11_000)), h.device().primaryGap)
        h.connect(2, ingressAt(4_000))
        assertEquals(PrimaryGap(ingressAt(3_000), ingressAt(11_000)), h.device().primaryGap)
        h.observation(ingressLoad(), 2, ingressAt(5_000))
        assertNull(h.device().primaryGap)
    }

    @Test
    fun `OBS-T06 age expiry opens the gap at receivedAt plus maxObservationAge even on a late tick`() {
        val h = sessionHarness()
        h.tick(ingressAt(15_999))
        assertNull(h.device().primaryGap)
        h.tick(ingressAt(20_000))
        assertEquals(PrimaryGap(ingressAt(16_000), ingressAt(24_000)), h.device().primaryGap)
        // Un secondo tick non sposta il gap.
        h.tick(ingressAt(30_000))
        assertEquals(PrimaryGap(ingressAt(16_000), ingressAt(24_000)), h.device().primaryGap)
    }

    @Test
    fun `OBS-T38 intermittent link never resets the transient limit`() {
        val h = sessionHarness()
        var id = 2L
        h.link(LinkState.DISCONNECTED, 1, ingressAt(2_000))
        val gap = assertNotNull(h.device().primaryGap)
        var t = 3_000L
        repeat(5) {
            h.connect(id, ingressAt(t))
            h.link(LinkState.DISCONNECTED, id, ingressAt(t + 1_000))
            id++
            t += 2_000
        }
        assertEquals(gap, h.device().primaryGap)
    }

    @Test
    fun `UNKNOWN primary record opens the gap at its receivedAt`() {
        val h = sessionHarness()
        h.observation(ingressLoad(LoadState.UNKNOWN), 2, ingressAt(2_000))
        assertEquals(PrimaryGap(ingressAt(2_000), ingressAt(10_000)), h.device().primaryGap)
    }

    @Test
    fun `fault on the primary opens the gap at the fault instant`() {
        val h = sessionHarness()
        h.fault(ingressAt(2_500), signals = setOf(PhysicalSignal.SEAT_OCCUPANCY))
        assertEquals(PrimaryGap(ingressAt(2_500), ingressAt(10_500)), h.device().primaryGap)
    }

    @Test
    fun `without a session there is no gap`() {
        val h = IngressHarness()
        h.connectedDevice(ingressAt(0))
        h.link(LinkState.DISCONNECTED, 1, ingressAt(100))
        h.tick(ingressAt(200))
        assertNull(h.device().primaryGap)
        assertFalse(h.device().session != null)
    }
}
