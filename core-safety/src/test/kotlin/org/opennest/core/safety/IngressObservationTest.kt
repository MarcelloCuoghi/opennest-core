package org.opennest.core.safety

import org.opennest.core.api.LinkState
import org.opennest.core.api.LoadState
import org.opennest.core.api.ObservationQuality
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.RecordId
import org.opennest.core.api.RuntimeAvailability
import org.opennest.core.api.SignalValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IngressObservationTest {
    private fun harness(): IngressHarness = IngressHarness().also { it.connectedDevice() }

    @Test
    fun `accepted observation gets sequential record id and current connection`() {
        val h = harness()
        h.observation(ingressLoad(), 1, ingressAt(100))
        val record = assertNotNull(h.device().latestBySignal[PhysicalSignal.SEAT_OCCUPANCY])
        assertEquals(RecordId("ingress-dev-1:r1"), record.recordId)
        assertEquals(1L, record.connectionSerial)
        assertTrue(record.connectSample)
        h.observation(ingressLoad(), 2, ingressAt(200))
        val second = assertNotNull(h.device().latestBySignal[PhysicalSignal.SEAT_OCCUPANCY])
        assertEquals(2L, second.ingressSequence)
        assertFalse(second.connectSample)
    }

    @Test
    fun `observation of unknown device is rejected UNKNOWN_DEVICE`() {
        val h = IngressHarness()
        val result = h.observation(ingressLoad(), 1, ingressAt(0))
        assertEquals(RejectReason.UNKNOWN_DEVICE, assertIs<IngressResult.Rejected>(result).reason)
    }

    @Test
    fun `signal missing from the profile is rejected SIGNAL_NOT_IN_PROFILE`() {
        val h = harness()
        h.rejected(
            SafetyInput.Adapter(
                org.opennest.core.api.AdapterEvent.Observation(
                    org.opennest.core.api.DeviceObservation(
                        ingressDevice, SignalValue.Restraint(org.opennest.core.api.ClosureState.CLOSED),
                        ObservationQuality.DIRECT, 1, "e1", "x", null,
                    ),
                ),
                ingressAt(10),
            ),
            ingressAt(10), RejectReason.SIGNAL_NOT_IN_PROFILE,
        )
    }

    @Test
    fun `OBS-T09 duplicate event does not transition twice`() {
        val h = harness()
        h.observation(ingressLoad(), 1, ingressAt(100), key = "same")
        val before = h.state
        val result = h.observation(ingressLoad(), 2, ingressAt(200), key = "same")
        assertEquals(RejectReason.DUPLICATE, assertIs<IngressResult.Rejected>(result).reason)
        assertEquals(before, h.state)
    }

    @Test
    fun `OBS-T10 NO_LOAD with lower sequence than accepted LOAD_DETECTED is obsolete`() {
        val h = harness()
        h.observation(ingressLoad(), 5, ingressAt(100))
        h.rejected(
            SafetyInput.Adapter(
                org.opennest.core.api.AdapterEvent.Observation(
                    org.opennest.core.api.DeviceObservation(
                        ingressDevice, ingressLoad(LoadState.NO_LOAD), ObservationQuality.DIRECT, 3, "e1", "k3", null,
                    ),
                ),
                ingressAt(200),
            ),
            ingressAt(200), RejectReason.OBSOLETE_SEQUENCE,
        )
        assertEquals(LoadState.LOAD_DETECTED, ((h.device().latestBySignal.getValue(PhysicalSignal.SEAT_OCCUPANCY).observation.value) as SignalValue.SeatLoad).state)
    }

    @Test
    fun `OBS-T18 NaN temperature and battery 150 percent are OUT_OF_RANGE`() {
        val h = harness()
        assertEquals(
            RejectReason.OUT_OF_RANGE,
            assertIs<IngressResult.Rejected>(h.observation(SignalValue.TemperatureCelsius(Double.NaN), null, ingressAt(10))).reason,
        )
        assertEquals(
            RejectReason.OUT_OF_RANGE,
            assertIs<IngressResult.Rejected>(h.observation(SignalValue.TemperatureCelsius(500.0), null, ingressAt(10))).reason,
        )
        assertEquals(
            RejectReason.OUT_OF_RANGE,
            assertIs<IngressResult.Rejected>(h.observation(SignalValue.Battery(false, 150), null, ingressAt(10))).reason,
        )
        // Negativo: valori nei limiti sono accettati.
        assertIs<IngressResult.Accepted>(h.observation(SignalValue.Battery(false, 100), null, ingressAt(11), key = "b"))
        assertIs<IngressResult.Accepted>(h.observation(SignalValue.TemperatureCelsius(21.5), null, ingressAt(12), key = "t"))
    }

    @Test
    fun `OBS-T20 non primary signal with UNVERIFIED ordering is accepted and does not reduce risk`() {
        val h = harness()
        assertIs<IngressResult.Accepted>(h.observation(SignalValue.Battery(true, 5), null, ingressAt(10), key = "b1"))
        assertFalse(canReduceRisk(h.device(), PhysicalSignal.DEVICE_BATTERY, ingressAt(10), h.policy))
        // Arrivo successivo: il più recente per ordine di arrivo.
        assertIs<IngressResult.Accepted>(h.observation(SignalValue.Battery(false, 90), null, ingressAt(20), key = "b2"))
        assertEquals(
            SignalValue.Battery(false, 90),
            h.device().latestBySignal.getValue(PhysicalSignal.DEVICE_BATTERY).observation.value,
        )
    }

    @Test
    fun `OBS-T39 renewal with same epoch, sequence and value is accepted, a different value is a conflict`() {
        val h = harness()
        h.observation(ingressLoad(), 7, ingressAt(100))
        h.link(LinkState.DISCONNECTED, 1, ingressAt(200))
        h.connect(2, ingressAt(300))
        assertIs<IngressResult.Accepted>(h.observation(ingressLoad(), 7, ingressAt(400), key = "renewal"))
        val record = h.device().latestBySignal.getValue(PhysicalSignal.SEAT_OCCUPANCY)
        assertEquals(2L, record.connectionSerial)
        assertTrue(record.connectSample)
        // Sulla stessa connessione la stessa sequenza è un duplicato, non un altro rinnovo.
        assertEquals(RejectReason.DUPLICATE, assertIs<IngressResult.Rejected>(h.observation(ingressLoad(), 7, ingressAt(500), key = "again")).reason)

        h.link(LinkState.DISCONNECTED, 2, ingressAt(600))
        h.connect(3, ingressAt(700))
        val before = h.state
        val conflict = h.observation(ingressLoad(LoadState.NO_LOAD), 7, ingressAt(800), key = "conflict")
        assertEquals(RejectReason.SEQUENCE_CONFLICT, assertIs<IngressResult.Rejected>(conflict).reason)
        assertEquals(before, h.state)
    }

    @Test
    fun `OBS-T40 retired epoch is obsolete, new epoch resets sequences, missing sequence is SCHEMA`() {
        val h = harness()
        h.observation(ingressLoad(), 10, ingressAt(100), epoch = "e1")
        // Nuova epoca: la sequenza può ripartire da 1 e e1 viene ritirata.
        assertIs<IngressResult.Accepted>(h.observation(ingressLoad(), 1, ingressAt(200), epoch = "e2"))
        assertEquals("e2", h.device().ordering.currentEpoch)
        assertEquals(listOf("e1"), h.device().ordering.retiredEpochs)
        val before = h.state
        assertEquals(
            RejectReason.OBSOLETE_SEQUENCE,
            assertIs<IngressResult.Rejected>(h.observation(ingressLoad(), 99, ingressAt(300), epoch = "e1")).reason,
        )
        assertEquals(before, h.state)
        assertEquals(
            RejectReason.SCHEMA,
            assertIs<IngressResult.Rejected>(h.observation(ingressLoad(), null, ingressAt(400), epoch = "e2")).reason,
        )
    }

    @Test
    fun `OBS-T41 rejected inputs consume no sequence and the same dedup key is accepted on a new connection`() {
        val h = harness()
        h.observation(ingressLoad(), 1, ingressAt(100), key = "k")
        h.observation(ingressLoad(), 2, ingressAt(110), key = "k") // rifiutata
        h.fault(ingressAt(120)) // consuma una sequenza
        h.fault(ingressAt(125), signals = setOf(PhysicalSignal.MOTION)) // rifiutata
        h.capability(PhysicalSignal.SEAT_OCCUPANCY, RuntimeAvailability.AVAILABLE, ingressAt(130)) // consuma
        h.observation(ingressLoad(), 3, ingressAt(140), key = "k3")
        assertEquals(RecordId("ingress-dev-1:r4"), h.device().latestBySignal.getValue(PhysicalSignal.SEAT_OCCUPANCY).recordId)
        assertEquals(5L, h.device().nextIngressSequence)

        h.link(LinkState.DISCONNECTED, 1, ingressAt(200))
        h.connect(2, ingressAt(300))
        assertIs<IngressResult.Accepted>(h.observation(ingressLoad(), 4, ingressAt(400), key = "k"))
    }

    @Test
    fun `observation while not connected is stored as historical`() {
        val h = harness()
        h.link(LinkState.DISCONNECTED, 1, ingressAt(100))
        assertIs<IngressResult.Accepted>(h.observation(ingressLoad(), 1, ingressAt(200)))
        val record = h.device().latestBySignal.getValue(PhysicalSignal.SEAT_OCCUPANCY)
        assertNull(record.connectionSerial)
        assertEquals(EvidenceValidity.HISTORICAL, recordValidity(h.device(), PhysicalSignal.SEAT_OCCUPANCY, ingressAt(200), h.policy))
    }

    @Test
    fun `fault newer than the record makes it stale and a newer record clears the fault`() {
        val h = harness()
        h.observation(ingressLoad(), 1, ingressAt(100))
        h.fault(ingressAt(200))
        assertEquals(EvidenceValidity.STALE, recordValidity(h.device(), PhysicalSignal.SEAT_OCCUPANCY, ingressAt(200), h.policy))
        // Fault senza segnali = tutti i segnali del profilo.
        assertEquals(h.device().config.profile.capabilities.keys, h.device().faults.keys)
        h.observation(ingressLoad(), 2, ingressAt(300))
        assertFalse(PhysicalSignal.SEAT_OCCUPANCY in h.device().faults)
        assertEquals(EvidenceValidity.CURRENT, recordValidity(h.device(), PhysicalSignal.SEAT_OCCUPANCY, ingressAt(300), h.policy))
    }

    @Test
    fun `DEGRADED mark survives a new record and only AVAILABLE clears it`() {
        val h = harness()
        h.observation(ingressLoad(), 1, ingressAt(100))
        h.capability(PhysicalSignal.SEAT_OCCUPANCY, RuntimeAvailability.DEGRADED, ingressAt(150))
        h.observation(ingressLoad(), 2, ingressAt(200))
        assertEquals(SignalFaultKind.DEGRADED, h.device().faults.getValue(PhysicalSignal.SEAT_OCCUPANCY).kind)
        assertFalse(canReduceRisk(h.device(), PhysicalSignal.SEAT_OCCUPANCY, ingressAt(200), h.policy))
        h.capability(PhysicalSignal.SEAT_OCCUPANCY, RuntimeAvailability.AVAILABLE, ingressAt(300))
        assertTrue(h.device().faults.isEmpty())
    }

    @Test
    fun `UNAVAILABLE capability creates a fault and fails on unknown signal`() {
        val h = harness()
        h.capability(PhysicalSignal.SEAT_OCCUPANCY, RuntimeAvailability.UNAVAILABLE, ingressAt(100))
        assertEquals(SignalFaultKind.UNAVAILABLE, h.device().faults.getValue(PhysicalSignal.SEAT_OCCUPANCY).kind)
        h.rejected(
            SafetyInput.Adapter(
                org.opennest.core.api.AdapterEvent.CapabilityChanged(ingressDevice, PhysicalSignal.VEHICLE_DOOR, RuntimeAvailability.AVAILABLE),
                ingressAt(200),
            ),
            ingressAt(200), RejectReason.SIGNAL_NOT_IN_PROFILE,
        )
    }
}
