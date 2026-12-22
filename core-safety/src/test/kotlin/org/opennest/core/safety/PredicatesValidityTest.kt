package org.opennest.core.safety

import org.opennest.core.api.CapabilityAccess
import org.opennest.core.api.CapabilityDescriptor
import org.opennest.core.api.ClosureState
import org.opennest.core.api.FaultCode
import org.opennest.core.api.LinkState
import org.opennest.core.api.LoadState
import org.opennest.core.api.MonitoringClass
import org.opennest.core.api.ObservationQuality
import org.opennest.core.api.OrderingGuarantee
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.ProfileId
import org.opennest.core.api.SignalValue
import org.opennest.core.api.UpdateMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PredicatesValidityTest {
    private val policy = deadlinePolicy()
    private val seat = PhysicalSignal.SEAT_OCCUPANCY

    private fun validity(device: DeviceSafetyMemory, nowMs: Long, boot: org.opennest.core.api.BootSessionId = deadlineBoot) =
        recordValidity(device, seat, deadlineAt(nowMs, boot), policy)

    private fun deviceWith(
        profile: org.opennest.core.api.DeviceProfile = deadlineProfile(),
        link: LinkStatus = deadlineConnectedLink(),
        record: IngressRecord = deadlineRecord(1, deadlineAt(1_000)),
        faults: Map<PhysicalSignal, SignalFault> = emptyMap(),
    ) = deadlineDevice(profile = profile, link = link, records = listOf(record), faults = faults)

    // --- recordValidity (§4.1) ---

    @Test
    fun `OBS-T12 senza record la validita e nulla`() {
        assertNull(validity(deadlineDevice(), 2_000))
    }

    @Test
    fun `OBS-T12 regola 1 un altro boot rende il record HISTORICAL`() {
        assertEquals(EvidenceValidity.HISTORICAL, validity(deviceWith(), 2_000, deadlineOtherBoot))
    }

    @Test
    fun `regola 2 collegamento non connesso rende HISTORICAL`() {
        val device = deviceWith(link = deadlineLostLink(deadlineAt(1_500)))
        assertEquals(EvidenceValidity.HISTORICAL, validity(device, 2_000))
    }

    @Test
    fun `regola 2 connessione diversa rende HISTORICAL`() {
        val device = deviceWith(link = deadlineConnectedLink(serial = 2))
        assertEquals(EvidenceValidity.HISTORICAL, validity(device, 2_000))
    }

    @Test
    fun `regola 2 profilo diverso rende HISTORICAL`() {
        val device = deviceWith(record = deadlineRecord(1, deadlineAt(1_000), profileId = ProfileId("altro/1")))
        assertEquals(EvidenceValidity.HISTORICAL, validity(device, 2_000))
    }

    @Test
    fun `regola 3 un fault piu recente rende STALE`() {
        val fault = SignalFault(SignalFaultKind.FAULT, FaultCode.SENSOR_ERROR, ingressSequence = 2)
        assertEquals(EvidenceValidity.STALE, validity(deviceWith(faults = mapOf(seat to fault)), 2_000))
        val unavailable = SignalFault(SignalFaultKind.UNAVAILABLE, null, ingressSequence = 2)
        assertEquals(EvidenceValidity.STALE, validity(deviceWith(faults = mapOf(seat to unavailable)), 2_000))
    }

    @Test
    fun `regola 3 un fault piu vecchio del record non rende STALE`() {
        val fault = SignalFault(SignalFaultKind.FAULT, FaultCode.SENSOR_ERROR, ingressSequence = 1)
        val device = deviceWith(record = deadlineRecord(2, deadlineAt(1_000)), faults = mapOf(seat to fault))
        assertEquals(EvidenceValidity.CURRENT, validity(device, 2_000))
    }

    @Test
    fun `regola 3 un segnale DEGRADED non rende STALE`() {
        val fault = SignalFault(SignalFaultKind.DEGRADED, null, ingressSequence = 5)
        assertEquals(EvidenceValidity.CURRENT, validity(deviceWith(faults = mapOf(seat to fault)), 2_000))
    }

    @Test
    fun `OBS-T06 regola 4 HEARTBEAT scade a receivedAt piu maxObservationAgeMs inclusivo`() {
        val device = deviceWith()
        assertEquals(EvidenceValidity.CURRENT, validity(device, 1_000 + 14_999))
        assertEquals(EvidenceValidity.STALE, validity(device, 1_000 + 15_000))
        assertEquals(EvidenceValidity.STALE, validity(device, 1_000 + 40_000))
    }

    @Test
    fun `regola 4 READ_ON_DEMAND scade come HEARTBEAT`() {
        val device = deviceWith(profile = deadlineProfile(mode = UpdateMode.READ_ON_DEMAND))
        assertEquals(EvidenceValidity.CURRENT, validity(device, 1_000 + 14_999))
        assertEquals(EvidenceValidity.STALE, validity(device, 1_000 + 15_000))
    }

    @Test
    fun `regola 4 ON_CHANGE resta CURRENT con la stessa connessione anche dopo molto tempo`() {
        val device = deviceWith(profile = deadlineProfile(mode = UpdateMode.ON_CHANGE))
        assertEquals(EvidenceValidity.CURRENT, validity(device, 1_000 + 15_000))
        assertEquals(EvidenceValidity.CURRENT, validity(device, 1_000 + 10_000_000))
    }

    @Test
    fun `regola 4 ON_CHANGE resta soggetto alla regola 2 e alla regola 3`() {
        val onChange = deadlineProfile(mode = UpdateMode.ON_CHANGE)
        val lost = deviceWith(profile = onChange, link = deadlineLostLink(deadlineAt(2_000)))
        assertEquals(EvidenceValidity.HISTORICAL, validity(lost, 3_000))
        val fault = SignalFault(SignalFaultKind.FAULT, null, ingressSequence = 9)
        val faulty = deviceWith(profile = onChange, faults = mapOf(seat to fault))
        assertEquals(EvidenceValidity.STALE, validity(faulty, 3_000))
    }

    @Test
    fun `regola 4 con l'eta massima non definita l'esito e STALE`() {
        val noAge = policy.copy(
            byProfile = mapOf(
                deadlineProfileId to policy.byProfile.getValue(deadlineProfileId).copy(maxObservationAgeMs = emptyMap()),
            ),
        )
        assertEquals(EvidenceValidity.STALE, recordValidity(deviceWith(), seat, deadlineAt(1_100), noAge))
    }

    // --- canReduceRisk (§4.2) ---

    private fun reduces(device: DeviceSafetyMemory, nowMs: Long = 2_000) =
        canReduceRisk(device, seat, deadlineAt(nowMs), policy)

    private val noLoad = SignalValue.SeatLoad(LoadState.NO_LOAD)

    @Test
    fun `canReduceRisk positivo con tutte le sei condizioni`() {
        assertTrue(reduces(deviceWith()))
    }

    @Test
    fun `canReduceRisk senza record o senza capacita e falso`() {
        assertFalse(reduces(deadlineDevice()))
        val noCap = deadlineDevice(
            profile = deadlineProfile(primary = PhysicalSignal.RESTRAINT_CLOSURE),
            records = listOf(deadlineRecord(1, deadlineAt(1_000))),
        )
        assertFalse(reduces(noCap))
    }

    @Test
    fun `canReduceRisk condizione 1 un record STALE non riduce il rischio`() {
        assertFalse(reduces(deviceWith(), 1_000 + 15_000))
    }

    @Test
    fun `canReduceRisk condizione 1 un record HISTORICAL non riduce il rischio`() {
        assertFalse(reduces(deviceWith(link = deadlineLostLink(deadlineAt(1_500)))))
    }

    @Test
    fun `OBS-T24 canReduceRisk condizione 2 la qualita INFERRED non riduce il rischio`() {
        val device = deviceWith(record = deadlineRecord(1, deadlineAt(1_000), noLoad, ObservationQuality.INFERRED))
        assertFalse(reduces(device))
    }

    @Test
    fun `canReduceRisk condizione 2 la qualita DEGRADED non riduce il rischio`() {
        val device = deviceWith(record = deadlineRecord(1, deadlineAt(1_000), noLoad, ObservationQuality.DEGRADED))
        assertFalse(reduces(device))
    }

    @Test
    fun `OBS-T20 canReduceRisk condizione 3 l'ordinamento UNVERIFIED non riduce il rischio`() {
        val device = deviceWith(profile = deadlineProfile(ordering = OrderingGuarantee.UNVERIFIED))
        assertFalse(reduces(device))
    }

    @Test
    fun `canReduceRisk condizione 3 CONNECTION_ORDER e DEVICE_SEQUENCE sono ammessi`() {
        assertTrue(reduces(deviceWith(profile = deadlineProfile(ordering = OrderingGuarantee.CONNECTION_ORDER))))
        assertTrue(reduces(deviceWith(profile = deadlineProfile(ordering = OrderingGuarantee.DEVICE_SEQUENCE))))
    }

    @Test
    fun `canReduceRisk condizione 4 un segnale DEGRADED non riduce il rischio`() {
        val fault = SignalFault(SignalFaultKind.DEGRADED, null, ingressSequence = 5)
        assertFalse(reduces(deviceWith(faults = mapOf(seat to fault))))
    }

    @Test
    fun `canReduceRisk condizione 5 la classe RESEARCH_ONLY non riduce il rischio`() {
        val device = deviceWith().let {
            it.copy(config = it.config.copy(monitoringClass = MonitoringClass.RESEARCH_ONLY))
        }
        assertFalse(reduces(device))
    }

    @Test
    fun `OBS-T42 canReduceRisk condizione 6 un connectSample con connectSampleFresh falso non riduce il rischio`() {
        val sample = deadlineRecord(1, deadlineAt(1_000), noLoad, connectSample = true)
        val stale = deviceWith(profile = deadlineProfile(connectSampleFresh = false), record = sample)
        assertFalse(reduces(stale))
        // un record notificato (non campione di connessione) dello stesso profilo riduce il rischio
        val notified = deviceWith(
            profile = deadlineProfile(connectSampleFresh = false),
            record = deadlineRecord(2, deadlineAt(1_500), noLoad, connectSample = false),
        )
        assertTrue(reduces(notified))
    }

    @Test
    fun `OBS-T50 canReduceRisk condizione 6 un connectSample con connectSampleFresh vero riduce il rischio`() {
        val sample = deadlineRecord(1, deadlineAt(1_000), noLoad, connectSample = true)
        assertTrue(reduces(deviceWith(profile = deadlineProfile(connectSampleFresh = true), record = sample)))
    }

    // --- isPrimaryUsable (§7.1) ---

    private fun usable(device: DeviceSafetyMemory, nowMs: Long = 2_000) = isPrimaryUsable(device, deadlineAt(nowMs), policy)

    @Test
    fun `isPrimaryUsable con primario corrente e stato noto`() {
        assertTrue(usable(deviceWith()))
        assertTrue(usable(deviceWith(record = deadlineRecord(1, deadlineAt(1_000), noLoad))))
    }

    @Test
    fun `isPrimaryUsable falso con stato UNKNOWN anche se corrente`() {
        val unknown = SignalValue.SeatLoad(LoadState.UNKNOWN)
        assertFalse(usable(deviceWith(record = deadlineRecord(1, deadlineAt(1_000), unknown))))
    }

    @Test
    fun `isPrimaryUsable con primario di tipo clip`() {
        val clipProfile = deadlineProfile(primary = PhysicalSignal.RESTRAINT_CLOSURE)
        val closed = deadlineRecord(1, deadlineAt(1_000), SignalValue.Restraint(ClosureState.CLOSED))
        assertTrue(usable(deadlineDevice(profile = clipProfile, records = listOf(closed))))
        val unknown = deadlineRecord(1, deadlineAt(1_000), SignalValue.Restraint(ClosureState.UNKNOWN))
        assertFalse(usable(deadlineDevice(profile = clipProfile, records = listOf(unknown))))
    }

    @Test
    fun `isPrimaryUsable falso senza primario, senza record o con record non corrente`() {
        assertFalse(usable(deadlineDevice(profile = deadlineProfile(primary = null))))
        assertFalse(usable(deadlineDevice()))
        assertFalse(usable(deviceWith(), 1_000 + 15_000))
        assertFalse(usable(deviceWith(link = deadlineLostLink(deadlineAt(1_500)))))
    }

    @Test
    fun `isPrimaryUsable falso se esiste un record solo per un altro segnale`() {
        val extra = mapOf(
            PhysicalSignal.DEVICE_BATTERY to CapabilityDescriptor(CapabilityAccess.TESTED, deadlineSemantics()),
        )
        // il record e di una batteria, il primario dichiarato e la seduta: nessun record del primario
        val battery = deadlineRecord(1, deadlineAt(1_000), SignalValue.Battery(false, 80))
        val device = deadlineDevice(profile = deadlineProfile(extra = extra), records = listOf(battery))
        assertFalse(usable(device))
        assertEquals(LinkState.CONNECTED, device.link.state)
    }
}
