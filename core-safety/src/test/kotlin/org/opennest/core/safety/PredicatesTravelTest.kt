package org.opennest.core.safety

import org.opennest.core.api.LinkState
import org.opennest.core.api.PhoneMotion
import org.opennest.core.api.PlatformCondition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PredicatesTravelTest {
    private val policy = deadlinePolicy() // coTravel 60 s, motionMaxAge 30 s, stopTolerance 30 s, G 3 s

    private fun at(ms: Long) = deadlineAt(ms)

    // --- isMotionRecent / isPhoneInTravel (§5.5) ---

    @Test
    fun `contesto recente solo prima di confirmedAt piu motionMaxAgeMs`() {
        val motion = deadlineMotion(PhoneMotion.VEHICLE_MOVING, 0, 100_000, 0)
        assertTrue(isMotionRecent(motion, at(100_000 + 29_999), policy))
        assertFalse(isMotionRecent(motion, at(100_000 + 30_000), policy))
    }

    @Test
    fun `contesto non recente senza confirmedAt o in un altro boot`() {
        assertFalse(isMotionRecent(MotionStatus.UNKNOWN, at(1_000), policy))
        val motion = deadlineMotion(PhoneMotion.VEHICLE_MOVING, 0, 100, 0)
        assertFalse(isMotionRecent(motion, deadlineAt(200, deadlineOtherBoot), policy))
    }

    @Test
    fun `OBS-T63 VEHICLE_MOVING in viaggio solo con contesto recente e travelSince`() {
        val motion = deadlineMotion(PhoneMotion.VEHICLE_MOVING, 0, 100_000, 0)
        assertTrue(isPhoneInTravel(motion, at(100_010), policy))
        assertFalse(isPhoneInTravel(motion, at(100_000 + 30_000), policy))
        assertFalse(isPhoneInTravel(motion.copy(travelSince = null), at(100_010), policy))
    }

    @Test
    fun `OBS-T59 STATIONARY e in viaggio fino a since piu vehicleStopToleranceMs`() {
        val motion = deadlineMotion(PhoneMotion.STATIONARY, since = 100_000, confirmedAt = 110_000, travelSince = 0)
        assertTrue(isPhoneInTravel(motion, at(115_000), policy))
        // sosta lunga: con conferme recenti il viaggio finisce comunque a since + tolleranza
        val longStop = deadlineMotion(PhoneMotion.STATIONARY, since = 100_000, confirmedAt = 129_000, travelSince = 0)
        assertTrue(isPhoneInTravel(longStop, at(129_999), policy))
        assertFalse(isPhoneInTravel(longStop, at(130_000), policy))
    }

    @Test
    fun `OBS-T59 STATIONARY senza since o senza travelSince non e in viaggio`() {
        assertFalse(isPhoneInTravel(deadlineMotion(PhoneMotion.STATIONARY, null, 1_000, 0), at(1_100), policy))
        assertFalse(isPhoneInTravel(deadlineMotion(PhoneMotion.STATIONARY, 1_000, 1_000, null), at(1_100), policy))
    }

    @Test
    fun `OBS-T58 ON_FOOT e UNKNOWN non sono mai in viaggio`() {
        assertFalse(isPhoneInTravel(deadlineMotion(PhoneMotion.ON_FOOT, 0, 1_000, 0), at(1_100), policy))
        assertFalse(isPhoneInTravel(deadlineMotion(PhoneMotion.UNKNOWN, 0, 1_000, 0), at(1_100), policy))
    }

    @Test
    fun `OBS-T66 senza sorgente del contesto non c'e viaggio`() {
        assertFalse(isPhoneInTravel(MotionStatus.UNKNOWN, at(1_000), policy))
    }

    // --- classifyLossInTransit (§5.5) ---

    private fun connectedSince(ms: Long) = deadlineDevice(link = deadlineConnectedLink(since = at(ms)))

    @Test
    fun `OBS-T57 perdita in viaggio con le tre condizioni`() {
        val motion = deadlineMotion(PhoneMotion.VEHICLE_MOVING, 0, 100_000, travelSince = 10_000)
        assertTrue(classifyLossInTransit(connectedSince(0), motion, at(100_000), policy))
        // inclusivo: esattamente coTravelMinMs
        assertTrue(classifyLossInTransit(connectedSince(0), motion, at(10_000 + 60_000), policy))
    }

    @Test
    fun `OBS-T62 viaggio da meno di coTravelMinMs non e perdita in viaggio`() {
        val motion = deadlineMotion(PhoneMotion.VEHICLE_MOVING, 0, 69_000, travelSince = 10_000)
        assertFalse(classifyLossInTransit(connectedSince(0), motion, at(69_999), policy))
    }

    @Test
    fun `OBS-T62 collegamento connesso dopo travelSince non e perdita in viaggio`() {
        val motion = deadlineMotion(PhoneMotion.VEHICLE_MOVING, 0, 100_000, travelSince = 10_000)
        assertFalse(classifyLossInTransit(connectedSince(10_001), motion, at(100_000), policy))
        // connectedSince == travelSince e ammesso (condizione 2 inclusiva)
        assertTrue(classifyLossInTransit(connectedSince(10_000), motion, at(100_000), policy))
    }

    @Test
    fun `OBS-T60 perdita durante una sosta non e in viaggio`() {
        val motion = deadlineMotion(PhoneMotion.STATIONARY, since = 90_000, confirmedAt = 95_000, travelSince = 10_000)
        assertFalse(classifyLossInTransit(connectedSince(0), motion, at(100_000), policy))
    }

    @Test
    fun `OBS-T61 senza contesto o a piedi la perdita non e in viaggio`() {
        assertFalse(classifyLossInTransit(connectedSince(0), MotionStatus.UNKNOWN, at(100_000), policy))
        val onFoot = deadlineMotion(PhoneMotion.ON_FOOT, 0, 99_000, null)
        assertFalse(classifyLossInTransit(connectedSince(0), onFoot, at(100_000), policy))
    }

    @Test
    fun `classifyLossInTransit con contesto scaduto o senza connectedSince o con travelSince nullo`() {
        val motion = deadlineMotion(PhoneMotion.VEHICLE_MOVING, 0, 10_000, travelSince = 0)
        assertFalse(classifyLossInTransit(connectedSince(0), motion, at(10_000 + 30_000), policy))
        val fresh = deadlineMotion(PhoneMotion.VEHICLE_MOVING, 0, 100_000, travelSince = 10_000)
        val noConnectedSince = deadlineDevice(link = deadlineLostLink(at(50_000)))
        assertFalse(classifyLossInTransit(noConnectedSince, fresh, at(100_000), policy))
        assertFalse(classifyLossInTransit(connectedSince(0), fresh.copy(travelSince = null), at(100_000), policy))
    }

    @Test
    fun `classifyLossInTransit non confronta istanti di boot diversi`() {
        val motion = deadlineMotion(PhoneMotion.VEHICLE_MOVING, 0, 100_000, travelSince = 10_000)
        val otherBootDevice = deadlineDevice(link = deadlineConnectedLink(since = deadlineAt(0, deadlineOtherBoot)))
        assertFalse(classifyLossInTransit(otherBootDevice, motion, at(100_000), policy))
    }

    // --- isLossInTransit ---

    @Test
    fun `isLossInTransit richiede non connesso, lostInTransit e telefono in viaggio`() {
        val motion = deadlineMotion(PhoneMotion.VEHICLE_MOVING, 0, 100_000, 10_000)
        val lost = deadlineDevice(link = deadlineLostLink(at(95_000), lostInTransit = true))
        assertTrue(isLossInTransit(lost, motion, at(100_010), policy))
        // viaggio interrotto (a piedi): non piu in viaggio anche se il flag non e ancora azzerato
        assertFalse(isLossInTransit(lost, deadlineMotion(PhoneMotion.ON_FOOT, 0, 100_000, null), at(100_010), policy))
        // contesto scaduto
        assertFalse(isLossInTransit(lost, motion, at(130_000), policy))
        // flag falso
        val unflagged = deadlineDevice(link = deadlineLostLink(at(95_000), lostInTransit = false))
        assertFalse(isLossInTransit(unflagged, motion, at(100_010), policy))
        // connesso
        assertFalse(isLossInTransit(connectedSince(0), motion, at(100_010), policy))
    }

    @Test
    fun `isLossInTransit vale anche in CONNECTING`() {
        val motion = deadlineMotion(PhoneMotion.VEHICLE_MOVING, 0, 100_000, 10_000)
        val connecting = deadlineDevice(
            link = deadlineLostLink(at(95_000), state = LinkState.CONNECTING, lostInTransit = true),
        )
        assertTrue(isLossInTransit(connecting, motion, at(100_010), policy))
    }

    // --- isLocalLoss (§8.2) ---

    private fun lostDevice(lostAt: Long) = deadlineDevice(link = deadlineLostLink(at(lostAt)))

    @Test
    fun `OBS-T26 perdita locale con radio spenta comparsa entro G`() {
        val platform = mapOf(PlatformCondition.RADIO_OFF to at(10_000))
        assertTrue(isLocalLoss(lostDevice(10_000), platform, policy))
        // comparsa prima della perdita
        assertTrue(isLocalLoss(lostDevice(12_000), platform, policy))
        // comparsa esattamente a notConnectedSince + G: inclusivo
        assertTrue(isLocalLoss(lostDevice(7_000), platform, policy))
    }

    @Test
    fun `OBS-T47 anche il permesso mancante e una perdita locale`() {
        val platform = mapOf(PlatformCondition.TRANSPORT_PERMISSION_MISSING to at(10_000))
        assertTrue(isLocalLoss(lostDevice(10_000), platform, policy))
    }

    @Test
    fun `OBS-T35 una condizione comparsa dopo notConnectedSince piu G non spiega la perdita`() {
        val platform = mapOf(PlatformCondition.RADIO_OFF to at(10_000 + 3_001))
        assertFalse(isLocalLoss(lostDevice(10_000), platform, policy))
    }

    @Test
    fun `isLocalLoss falso con collegamento connesso o senza condizione utile`() {
        val platform = mapOf(PlatformCondition.RADIO_OFF to at(10_000))
        assertFalse(isLocalLoss(connectedSince(0), platform, policy))
        assertFalse(isLocalLoss(lostDevice(10_000), emptyMap(), policy))
        // condizioni di piattaforma non rilevanti per il collegamento
        val unrelated = mapOf(
            PlatformCondition.ALERT_PERMISSION_MISSING to at(10_000),
            PlatformCondition.ALERT_CHANNEL_BLOCKED to at(10_000),
            PlatformCondition.BACKGROUND_EXECUTION_RESTRICTED to at(10_000),
        )
        assertFalse(isLocalLoss(lostDevice(10_000), unrelated, policy))
    }

    @Test
    fun `isLocalLoss con una condizione di un altro boot non e confrontabile`() {
        val platform = mapOf(PlatformCondition.RADIO_OFF to deadlineAt(10_000, deadlineOtherBoot))
        assertFalse(isLocalLoss(lostDevice(10_000), platform, policy))
    }

    @Test
    fun `isLocalLoss con una seconda condizione valida basta anche se la prima e tardiva`() {
        val platform = mapOf(
            PlatformCondition.RADIO_OFF to at(20_000),
            PlatformCondition.TRANSPORT_PERMISSION_MISSING to at(10_000),
        )
        assertTrue(isLocalLoss(lostDevice(10_000), platform, policy))
    }

    // --- graceEnd (§8.2) ---

    @Test
    fun `graceEnd LOSS e graceFrom piu G`() {
        val device = deadlineDevice(link = deadlineLostLink(at(10_000), graceOrigin = GraceOrigin.LOSS))
        assertEquals(at(13_000), graceEnd(device, policy))
    }

    @Test
    fun `graceEnd RECOVERY e graceFrom piu recoveryGraceMs`() {
        val device = deadlineDevice(
            link = deadlineLostLink(at(10_000), graceOrigin = GraceOrigin.RECOVERY, graceFrom = at(20_000)),
        )
        assertEquals(at(30_000), graceEnd(device, policy))
    }

    @Test
    fun `OBS-T52 graceEnd LOCAL_CAUSE_CLEARED e il minimo tra recovery ed escalation`() {
        // radio spenta a 0 s, riaccesa a 59 s: R5 fino a 60 s e non a 69 s
        val late = deadlineDevice(
            link = deadlineLostLink(at(0), graceOrigin = GraceOrigin.LOCAL_CAUSE_CLEARED, graceFrom = at(59_000)),
        )
        assertEquals(at(60_000), graceEnd(late, policy))
        // riaccesa a 20 s: la grazia di recupero (30 s) precede l'escalation (60 s)
        val early = deadlineDevice(
            link = deadlineLostLink(at(0), graceOrigin = GraceOrigin.LOCAL_CAUSE_CLEARED, graceFrom = at(20_000)),
        )
        assertEquals(at(30_000), graceEnd(early, policy))
    }

    @Test
    fun `OBS-T51 graceEnd LOCAL_CAUSE_CLEARED con riaccensione oltre l'escalation non concede altra grazia`() {
        val device = deadlineDevice(
            link = deadlineLostLink(at(0), graceOrigin = GraceOrigin.LOCAL_CAUSE_CLEARED, graceFrom = at(58_000)),
        )
        assertEquals(at(60_000), graceEnd(device, policy))
    }

    @Test
    fun `graceEnd nullo senza grazia o senza policy del profilo`() {
        assertNull(graceEnd(deadlineDevice(), policy))
        val lost = deadlineDevice(link = deadlineLostLink(at(10_000)))
        assertNull(graceEnd(lost, policy.copy(byProfile = emptyMap())))
        val noOrigin = deadlineDevice(link = deadlineLostLink(at(10_000)).copy(graceOrigin = null))
        assertNull(graceEnd(noOrigin, policy))
    }
}
