package org.opennest.core.safety

import org.opennest.core.api.LinkCause
import org.opennest.core.api.LinkState
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.PlatformCondition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IngressLinkTest {
    private fun harness(): IngressHarness = IngressHarness().also { it.configure(at = ingressAt(0)) }

    @Test
    fun `new device starts disconnected with a loss grace from receivedAt`() {
        val h = harness()
        val link = h.device().link
        assertEquals(LinkState.DISCONNECTED, link.state)
        assertEquals(ingressAt(0), link.notConnectedSince)
        assertEquals(ingressAt(0), link.graceFrom)
        assertEquals(GraceOrigin.LOSS, link.graceOrigin)
        assertEquals(0L, link.connectionSerial)
        assertNull(h.device().session)
    }

    @Test
    fun `link event of unknown device and missing cause are rejected`() {
        val h = harness()
        h.rejected(
            SafetyInput.Platform(org.opennest.core.api.PlatformEvent.LinkChanged(ingressDeviceB, LinkState.CONNECTED, null, 1), ingressAt(1)),
            ingressAt(1), RejectReason.UNKNOWN_DEVICE,
        )
        h.rejected(
            SafetyInput.Platform(org.opennest.core.api.PlatformEvent.LinkChanged(ingressDevice, LinkState.DISCONNECTED, null, 1), ingressAt(1)),
            ingressAt(1), RejectReason.SCHEMA,
        )
    }

    @Test
    fun `OBS-T37 link ordering is idempotent or obsolete and CONNECTED after CONNECTING bumps the serial`() {
        val h = harness()
        h.link(LinkState.CONNECTING, 5, ingressAt(10))
        h.link(LinkState.CONNECTED, 5, ingressAt(20))
        assertEquals(1L, h.device().link.connectionSerial)
        // connectionId minore: obsoleto.
        h.rejected(
            SafetyInput.Platform(org.opennest.core.api.PlatformEvent.LinkChanged(ingressDevice, LinkState.DISCONNECTED, LinkCause.TIMEOUT, 4), ingressAt(30)),
            ingressAt(30), RejectReason.OBSOLETE_SEQUENCE,
        )
        // Stesso stato e stesso id: idempotente, nessun effetto.
        val before = h.state
        assertIs<IngressResult.Accepted>(h.link(LinkState.CONNECTED, 5, ingressAt(40)))
        assertEquals(before, h.state)
        h.link(LinkState.DISCONNECTED, 5, ingressAt(50))
        // CONNECTED dopo DISCONNECTED con lo stesso id: retrocede.
        h.rejected(
            SafetyInput.Platform(org.opennest.core.api.PlatformEvent.LinkChanged(ingressDevice, LinkState.CONNECTED, null, 5), ingressAt(60)),
            ingressAt(60), RejectReason.OBSOLETE_SEQUENCE,
        )
        // Un secondo terminale con lo stesso id è idempotente.
        val beforeTerminal = h.state
        assertIs<IngressResult.Accepted>(h.link(LinkState.UNAVAILABLE, 5, ingressAt(70), cause = LinkCause.UNKNOWN))
        assertEquals(beforeTerminal, h.state)
    }

    @Test
    fun `loss from CONNECTED records instants, cause and clears connection data`() {
        val h = harness()
        h.connect(1, ingressAt(100))
        assertEquals(ingressAt(100), h.device().link.connectedSince)
        h.link(LinkState.DISCONNECTED, 1, ingressAt(500), cause = LinkCause.TIMEOUT)
        val link = h.device().link
        assertEquals(ingressAt(500), link.notConnectedSince)
        assertEquals(ingressAt(500), link.graceFrom)
        assertEquals(GraceOrigin.LOSS, link.graceOrigin)
        assertEquals(LinkCause.TIMEOUT, link.lastLossCause)
        assertNull(link.connectedSince)
    }

    @Test
    fun `OBS-T36 failed attempts do not move notConnectedSince`() {
        val h = harness()
        h.connect(1, ingressAt(100))
        h.link(LinkState.DISCONNECTED, 1, ingressAt(1_000))
        var id = 2L
        var t = 3_000L
        repeat(4) {
            h.link(LinkState.CONNECTING, id, ingressAt(t))
            h.link(LinkState.DISCONNECTED, id, ingressAt(t + 1_000), cause = LinkCause.TIMEOUT)
            id++
            t += 2_000
        }
        assertEquals(ingressAt(1_000), h.device().link.notConnectedSince)
        assertEquals(ingressAt(1_000), h.device().link.graceFrom)
        assertEquals(1L, h.device().link.connectionSerial)
    }

    @Test
    fun `OBS-T54 CONNECTED with a new id while connected is a loss and a new connection at the same instant`() {
        val h = harness()
        h.connect(1, ingressAt(100))
        h.openSession(ingressAt(100))
        h.observation(ingressLoad(), 1, ingressAt(200))
        h.link(LinkState.CONNECTED, 2, ingressAt(1_000))
        val device = h.device()
        assertEquals(2L, device.link.connectionSerial)
        assertEquals(ingressAt(1_000), device.link.connectedSince)
        assertEquals(LinkState.CONNECTED, device.link.state)
        assertEquals(LinkCause.UNKNOWN, device.link.lastLossCause)
        assertEquals(EvidenceValidity.HISTORICAL, recordValidity(device, PhysicalSignal.SEAT_OCCUPANCY, ingressAt(1_000), h.policy))
        // primaryGap aperto all'istante dell'evento: G = 3 s, sync = 5 s.
        assertEquals(PrimaryGap(ingressAt(1_000), ingressAt(9_000)), device.primaryGap)
        assertNull(device.link.notConnectedSince)
    }

    @Test
    fun `new connection clears faults and the dedup keys of the previous one`() {
        val h = harness()
        h.connect(1, ingressAt(100))
        h.observation(ingressLoad(), 1, ingressAt(200), key = "a")
        h.fault(ingressAt(250))
        h.link(LinkState.DISCONNECTED, 1, ingressAt(300))
        h.connect(2, ingressAt(400))
        assertTrue(h.device().faults.isEmpty())
        assertTrue(h.device().ordering.dedupKeysThisConnection.isEmpty())
    }

    @Test
    fun `OBS-T46 radio off forces a CONNECTED link to DISCONNECTED without a link event`() {
        val h = harness()
        h.connect(7, ingressAt(100))
        h.openSession(ingressAt(100))
        h.observation(ingressLoad(), 1, ingressAt(200))
        h.conditions(setOf(PlatformCondition.RADIO_OFF), ingressAt(1_000))
        val device = h.device()
        assertEquals(LinkState.DISCONNECTED, device.link.state)
        assertEquals(LinkCause.RADIO_OFF, device.link.lastLossCause)
        assertEquals(7L, device.link.runtimeConnectionId)
        assertEquals(ingressAt(1_000), device.link.notConnectedSince)
        assertEquals(ingressAt(1_000), h.state.platform[PlatformCondition.RADIO_OFF])
        assertEquals(EvidenceValidity.HISTORICAL, recordValidity(device, PhysicalSignal.SEAT_OCCUPANCY, ingressAt(1_000), h.policy))
        assertNotNull(device.primaryGap)
        // Negativo: una condizione non locale non tocca il collegamento.
        val other = IngressHarness().also { it.connectedDevice() }
        other.conditions(setOf(PlatformCondition.ALERT_CHANNEL_BLOCKED), ingressAt(10))
        assertEquals(LinkState.CONNECTED, other.device().link.state)
    }

    @Test
    fun `missing permission wins over radio off as the loss cause`() {
        val h = IngressHarness().also { it.connectedDevice() }
        h.conditions(setOf(PlatformCondition.RADIO_OFF, PlatformCondition.TRANSPORT_PERMISSION_MISSING), ingressAt(10))
        assertEquals(LinkCause.PERMISSION_DENIED, h.device().link.lastLossCause)
    }

    @Test
    fun `condition instants are kept while it stays present`() {
        val h = harness()
        h.conditions(setOf(PlatformCondition.RADIO_OFF), ingressAt(10))
        h.conditions(setOf(PlatformCondition.RADIO_OFF, PlatformCondition.ALERT_PERMISSION_MISSING), ingressAt(20))
        assertEquals(ingressAt(10), h.state.platform[PlatformCondition.RADIO_OFF])
        assertEquals(ingressAt(20), h.state.platform[PlatformCondition.ALERT_PERMISSION_MISSING])
        h.conditions(emptySet(), ingressAt(30))
        assertTrue(h.state.platform.isEmpty())
    }

    private fun lostByRadio(): IngressHarness {
        val h = IngressHarness().also { it.connectedDevice() }
        h.openSession(ingressAt(0))
        h.conditions(setOf(PlatformCondition.RADIO_OFF), ingressAt(0))
        return h
    }

    @Test
    fun `OBS-T52 radio back on at 59 s grants grace only up to notConnectedSince plus escalation`() {
        val h = lostByRadio()
        h.conditions(emptySet(), ingressAt(59_000))
        val device = h.device()
        assertEquals(GraceOrigin.LOCAL_CAUSE_CLEARED, device.link.graceOrigin)
        assertEquals(ingressAt(59_000), device.link.graceFrom)
        assertEquals(LinkCause.UNKNOWN, device.link.lastLossCause)
        assertEquals(ingressAt(60_000), graceEnd(device, h.policy))
        assertEquals(ingressAt(65_000), device.primaryGap?.transientUntil)
    }

    @Test
    fun `OBS-T51 flapping radio does not grant a second grace`() {
        val h = lostByRadio()
        h.conditions(emptySet(), ingressAt(50_000))
        h.conditions(setOf(PlatformCondition.RADIO_OFF), ingressAt(55_000))
        h.conditions(emptySet(), ingressAt(58_000))
        val device = h.device()
        assertEquals(ingressAt(50_000), device.link.graceFrom)
        assertEquals(ingressAt(60_000), graceEnd(device, h.policy))
    }

    @Test
    fun `cause cleared grants no grace to a loss that the condition did not explain`() {
        val h = IngressHarness()
        h.configure(at = ingressAt(0)) // perso a 0
        h.conditions(setOf(PlatformCondition.RADIO_OFF), ingressAt(10_000)) // oltre G: non spiega la perdita
        h.conditions(emptySet(), ingressAt(20_000))
        assertEquals(GraceOrigin.LOSS, h.device().link.graceOrigin)
        assertEquals(ingressAt(0), h.device().link.graceFrom)
    }

    @Test
    fun `cause cleared acts only on devices with a local loss`() {
        val h = IngressHarness()
        h.configure(at = ingressAt(0))
        h.configure(id = ingressDeviceB, at = ingressAt(0))
        h.connect(1, ingressAt(0), id = ingressDeviceB)
        h.conditions(setOf(PlatformCondition.RADIO_OFF), ingressAt(1))
        h.connect(2, ingressAt(2), id = ingressDeviceB)
        val before = h.device(ingressDeviceB)
        h.conditions(emptySet(), ingressAt(3))
        assertEquals(before.link, h.device(ingressDeviceB).link)
        assertEquals(GraceOrigin.LOCAL_CAUSE_CLEARED, h.device(ingressDevice).link.graceOrigin)
    }
}
