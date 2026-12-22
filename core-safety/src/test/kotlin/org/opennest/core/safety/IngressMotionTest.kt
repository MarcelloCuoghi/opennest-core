package org.opennest.core.safety

import org.opennest.core.api.LinkCause
import org.opennest.core.api.LinkState
import org.opennest.core.api.PhoneMotion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IngressMotionTest {
    /** Collegamento connesso da 0 e `VEHICLE_MOVING` riconfermato fino a 60 s (`coTravelMinMs`). */
    private fun travelling(): IngressHarness {
        val h = IngressHarness()
        h.connectedDevice(ingressAt(0))
        h.motion(PhoneMotion.VEHICLE_MOVING, ingressAt(0))
        h.motion(PhoneMotion.VEHICLE_MOVING, ingressAt(20_000))
        h.motion(PhoneMotion.VEHICLE_MOVING, ingressAt(40_000))
        h.motion(PhoneMotion.VEHICLE_MOVING, ingressAt(60_000))
        return h
    }

    private fun lose(h: IngressHarness, at: Long) {
        h.link(LinkState.DISCONNECTED, 1, ingressAt(at), cause = LinkCause.TIMEOUT)
    }

    @Test
    fun `OBS-T57 loss after co-travel is classified in transit`() {
        val h = travelling()
        assertEquals(ingressAt(0), h.state.motion.travelSince)
        lose(h, 61_000)
        assertTrue(h.device().link.lostInTransit)
    }

    @Test
    fun `OBS-T58 ON_FOOT or UNKNOWN interrupt the in transit loss at the same receivedAt`() {
        val onFoot = travelling().also { lose(it, 61_000) }
        onFoot.motion(PhoneMotion.ON_FOOT, ingressAt(62_000))
        assertFalse(onFoot.device().link.lostInTransit)
        assertNull(onFoot.state.motion.travelSince)

        val unknown = travelling().also { lose(it, 61_000) }
        unknown.motion(PhoneMotion.UNKNOWN, ingressAt(62_000))
        assertFalse(unknown.device().link.lostInTransit)
        // Un nuovo viaggio non riapre il rinvio (H-34).
        unknown.motion(PhoneMotion.VEHICLE_MOVING, ingressAt(63_000))
        assertFalse(unknown.device().link.lostInTransit)
    }

    @Test
    fun `OBS-T59 stationary beyond the tolerance interrupts, a new trip does not reopen`() {
        // (a) VEHICLE_MOVING prima di vehicleStopToleranceMs: il viaggio continua.
        val a = travelling().also { lose(it, 61_000) }
        a.motion(PhoneMotion.STATIONARY, ingressAt(62_000))
        assertTrue(a.device().link.lostInTransit)
        a.motion(PhoneMotion.VEHICLE_MOVING, ingressAt(80_000))
        assertTrue(a.device().link.lostInTransit)
        assertEquals(ingressAt(0), a.state.motion.travelSince)

        // (b) nessun input: il Tick a since + tolleranza interrompe, non prima.
        val b = travelling().also { lose(it, 61_000) }
        b.motion(PhoneMotion.STATIONARY, ingressAt(62_000))
        b.tick(ingressAt(91_999))
        assertTrue(b.device().link.lostInTransit)
        b.tick(ingressAt(92_000))
        assertFalse(b.device().link.lostInTransit)

        // (c) VEHICLE_MOVING dopo il limite, senza Tick intermedio: l'interruzione precede il nuovo viaggio.
        val c = travelling().also { lose(it, 61_000) }
        c.motion(PhoneMotion.STATIONARY, ingressAt(62_000))
        c.motion(PhoneMotion.VEHICLE_MOVING, ingressAt(100_000))
        assertFalse(c.device().link.lostInTransit)
        assertEquals(ingressAt(100_000), c.state.motion.travelSince)
    }

    @Test
    fun `OBS-T60 loss during a stop is not in transit and a later departure does not change it`() {
        val h = travelling()
        h.motion(PhoneMotion.STATIONARY, ingressAt(61_000))
        lose(h, 62_000)
        assertFalse(h.device().link.lostInTransit)
        h.motion(PhoneMotion.VEHICLE_MOVING, ingressAt(63_000))
        assertFalse(h.device().link.lostInTransit)
    }

    @Test
    fun `OBS-T61 trip started after the loss does not defer it`() {
        val h = IngressHarness()
        h.connectedDevice(ingressAt(0))
        lose(h, 1_000) // contesto UNKNOWN
        listOf(2_000L, 20_000L, 40_000L, 60_000L, 80_000L).forEach { h.motion(PhoneMotion.VEHICLE_MOVING, ingressAt(it)) }
        assertFalse(h.device().link.lostInTransit)
    }

    @Test
    fun `OBS-T62 short co-travel or connection after the trip start are not in transit`() {
        val short = IngressHarness()
        short.connectedDevice(ingressAt(0))
        short.motion(PhoneMotion.VEHICLE_MOVING, ingressAt(0))
        short.motion(PhoneMotion.VEHICLE_MOVING, ingressAt(20_000))
        lose(short, 30_000)
        assertFalse(short.device().link.lostInTransit)

        // Connesso dopo travelSince: non c'è evidenza di viaggio insieme.
        val late = IngressHarness()
        late.configure(at = ingressAt(0))
        late.motion(PhoneMotion.VEHICLE_MOVING, ingressAt(0))
        late.connect(1, ingressAt(10_000))
        listOf(25_000L, 50_000L, 75_000L).forEach { late.motion(PhoneMotion.VEHICLE_MOVING, ingressAt(it)) }
        lose(late, 80_000)
        assertFalse(late.device().link.lostInTransit)
    }

    @Test
    fun `OBS-T63 motion context no longer confirmed interrupts at confirmedAt plus motionMaxAge`() {
        val h = travelling().also { lose(it, 61_000) }
        h.tick(ingressAt(89_999))
        assertTrue(h.device().link.lostInTransit)
        h.tick(ingressAt(90_000))
        assertFalse(h.device().link.lostInTransit)
    }

    @Test
    fun `OBS-T66 without a motion source the loss is never in transit`() {
        val h = IngressHarness()
        h.connectedDevice(ingressAt(0))
        lose(h, 100_000)
        assertFalse(h.device().link.lostInTransit)
    }

    @Test
    fun `OBS-T67 repeated category only updates confirmedAt`() {
        val h = IngressHarness()
        h.motion(PhoneMotion.VEHICLE_MOVING, ingressAt(0))
        h.motion(PhoneMotion.VEHICLE_MOVING, ingressAt(10_000))
        val motion = h.state.motion
        assertEquals(ingressAt(0), motion.since)
        assertEquals(ingressAt(10_000), motion.confirmedAt)
        assertEquals(ingressAt(0), motion.travelSince)
        // Fuori sessione e senza dispositivi nessun effetto sui dispositivi.
        assertTrue(h.state.devices.isEmpty())
    }

    @Test
    fun `OBS-T68 loss and VEHICLE_MOVING at the same instant are never in transit in either order`() {
        val lossFirst = IngressHarness()
        lossFirst.connectedDevice(ingressAt(0))
        lose(lossFirst, 5_000)
        lossFirst.motion(PhoneMotion.VEHICLE_MOVING, ingressAt(5_000))
        assertFalse(lossFirst.device().link.lostInTransit)

        val motionFirst = IngressHarness()
        motionFirst.connectedDevice(ingressAt(0))
        motionFirst.motion(PhoneMotion.VEHICLE_MOVING, ingressAt(5_000))
        lose(motionFirst, 5_000)
        assertFalse(motionFirst.device().link.lostInTransit)
    }

    @Test
    fun `reconnection clears lostInTransit and a stale motion context is never in travel`() {
        val h = travelling().also { lose(it, 61_000) }
        h.connect(2, ingressAt(65_000))
        assertFalse(h.device().link.lostInTransit)
        assertFalse(isPhoneInTravel(h.state.motion, ingressAt(95_000), h.policy))
    }
}
