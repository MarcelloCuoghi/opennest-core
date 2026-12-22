package org.opennest.core.alarm

import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.AlertIntensity
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeliveryStatus
import org.opennest.core.api.IntentKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeliveryReceiptTest {
    private val policy = alarmTestPolicy()

    private fun applyOn(state: AlarmState, key: String, status: DeliveryStatus, now: Long = 1_000, at: Long = 1_000) =
        applyReceipt(state, deliveryReceipt(key, status, at), deliveryAt(now), 0, policy)

    /** Incidente con un ALERT continuo su audio (seq 1) già emesso. */
    private fun audioScenario(
        lifecycle: IncidentLifecycle = IncidentLifecycle.ACTIVE,
        ack: Acknowledgement? = null,
        level: AlarmLevel = AlarmLevel.CRITICAL,
    ): Pair<AlarmState, String> {
        val inc = deliveryIncident(lifecycle = lifecycle, acknowledgement = ack, level = level)
        val e = Emission(IntentKind.ALERT, inc.id, channels = setOf(DeliveryChannel.LOCAL_AUDIO), intensity = AlertIntensity.HIGH)
        val r = emitIntents(deliveryState(inc), listOf(e), deliveryAt(0), 0, policy)
        return r.state to r.intents.single().idempotencyKey
    }

    @Test
    fun `chiave sconosciuta rifiutata e non cambia lo stato`() {
        val (s, _) = audioScenario()
        val r = applyOn(s, "v1/I:dev1:i1/99/LOCAL_AUDIO/-", DeliveryStatus.FAILED)
        assertEquals(AlarmRejectReason.UNKNOWN_RECEIPT, r.rejected)
        assertEquals(s, r.state)
        assertNull(r.pathEvent)
        assertEquals(AlarmAuditKind.INPUT_REJECTED, r.audit.single().kind)
    }

    @Test
    fun `ALM-T14 ACCEPTED_BY_PLATFORM non risolve ne avvisa e produce Accepted`() {
        val (s, key) = audioScenario()
        val r = applyOn(s, key, DeliveryStatus.ACCEPTED_BY_PLATFORM)
        assertEquals(DeliveryStatus.ACCEPTED_BY_PLATFORM, r.state.outbox.getValue(key).status)
        assertEquals(PathEvent.Accepted(DeliveryChannel.LOCAL_AUDIO), r.pathEvent)
        val inc = r.state.incidents.values.single()
        assertEquals(IncidentLifecycle.ACTIVE, inc.lifecycle)
        assertNull(inc.acknowledgement)
        assertNull(inc.resolution)
        assertTrue(inc.retryAt.isEmpty())
        assertEquals(AlarmAuditKind.RECEIPT_RECORDED, r.audit.single().kind)
        assertEquals(DeliveryStatus.ACCEPTED_BY_PLATFORM, r.audit.single().status)
    }

    @Test
    fun `stessa ricevuta ripetuta non duplica la voce`() {
        val (s, key) = audioScenario()
        val r = applyOn(applyOn(s, key, DeliveryStatus.ACCEPTED_BY_PLATFORM).state, key, DeliveryStatus.ACCEPTED_BY_PLATFORM)
        assertEquals(s.outbox.size, r.state.outbox.size)
        assertEquals(1, r.state.outbox.getValue(key).receipts.size)
    }

    @Test
    fun `ALM-T13 ALM-T50 FAILED su audio continuo produce Failed con la famiglia e ritenta`() {
        val (s, key) = audioScenario()
        val r = applyOn(s, key, DeliveryStatus.FAILED, at = 2_000)
        assertEquals(PathEvent.Failed(DeliveryChannel.LOCAL_AUDIO, RiskFamily.POSSIBLE_SEPARATION), r.pathEvent)
        assertEquals(IncidentLifecycle.ACTIVE, r.state.incidents.values.single().lifecycle)
        assertEquals(deliveryAt(7_000), r.state.incidents.values.single().retryAt[DeliveryChannel.LOCAL_AUDIO])
        assertTrue(r.audit.any { it.kind == AlarmAuditKind.RETRY_SCHEDULED })
        assertEquals("X", applyReceipt(s, deliveryReceipt(key, DeliveryStatus.FAILED, 2_000, "X"), deliveryAt(2_000), 0, policy).audit.first().failureCode)
    }

    @Test
    fun `ALM-T51 BLOCKED e UNKNOWN pianificano la riemissione, BLOCKED fa Failed, UNKNOWN nessun PathEvent`() {
        val (s, key) = audioScenario()
        val b = applyOn(s, key, DeliveryStatus.BLOCKED)
        assertEquals(deliveryAt(6_000), b.state.incidents.values.single().retryAt[DeliveryChannel.LOCAL_AUDIO])
        assertTrue(b.pathEvent is PathEvent.Failed)
        val u = applyOn(s, key, DeliveryStatus.UNKNOWN)
        assertEquals(deliveryAt(6_000), u.state.incidents.values.single().retryAt[DeliveryChannel.LOCAL_AUDIO])
        assertNull(u.pathEvent)
    }

    @Test
    fun `ALM-T51 ricevuta di un ALERT gia sostituito non attiva la riemissione`() {
        val (s0, oldKey) = audioScenario()
        val inc = s0.incidents.values.single()
        val e = Emission(IntentKind.ALERT, inc.id, channels = setOf(DeliveryChannel.LOCAL_AUDIO), intensity = AlertIntensity.MAX)
        val s1 = emitIntents(s0, listOf(e), deliveryAt(10), 0, policy).state
        val r = applyOn(s1, oldKey, DeliveryStatus.FAILED)
        assertTrue(r.state.incidents.values.single().retryAt.isEmpty())
        assertTrue(r.audit.none { it.kind == AlarmAuditKind.RETRY_SCHEDULED })
        assertTrue(r.pathEvent is PathEvent.Failed) // il percorso si segnala comunque
    }

    @Test
    fun `ALM-T51 nessuna riemissione dopo presa visione valida`() {
        val (s, key) = audioScenario(ack = Acknowledgement(deliveryAt(500), 0))
        val r = applyOn(s, key, DeliveryStatus.FAILED, now = 1_000) // 500 ms < ackHoldMs
        assertTrue(r.state.incidents.values.single().retryAt.isEmpty())
    }

    @Test
    fun `ALM-T51 presa visione scaduta non impedisce la riemissione`() {
        val (s, key) = audioScenario(ack = Acknowledgement(deliveryAt(0), 0))
        val r = applyOn(s, key, DeliveryStatus.FAILED, now = 60_000)
        assertEquals(1, r.state.incidents.values.single().retryAt.size)
    }

    @Test
    fun `ALM-T51 nessuna riemissione in RESOLUTION_PENDING o sotto CRITICAL`() {
        val (s, key) = audioScenario(lifecycle = IncidentLifecycle.RESOLUTION_PENDING)
        assertTrue(applyOn(s, key, DeliveryStatus.FAILED).state.incidents.values.single().retryAt.isEmpty())
        val (w, wkey) = audioScenario(level = AlarmLevel.WARNING)
        assertTrue(applyOn(w, wkey, DeliveryStatus.FAILED).state.incidents.values.single().retryAt.isEmpty())
    }

    @Test
    fun `ALM-T51 un ALERT non continuo non pianifica la riemissione`() {
        val inc = deliveryIncident()
        val e = Emission(IntentKind.ALERT, inc.id, channels = setOf(DeliveryChannel.SYSTEM_NOTIFICATION))
        val r0 = emitIntents(deliveryState(inc), listOf(e), deliveryAt(0), 0, policy)
        val r = applyOn(r0.state, r0.intents.single().idempotencyKey, DeliveryStatus.FAILED)
        assertTrue(r.state.incidents.values.single().retryAt.isEmpty())
        assertEquals(PathEvent.Failed(DeliveryChannel.SYSTEM_NOTIFICATION, RiskFamily.POSSIBLE_SEPARATION), r.pathEvent)
    }

    @Test
    fun `ALM-T57 BLOCKED su SESSION_CONFIRMATION produce Failed senza famiglia`() {
        val e = Emission(
            IntentKind.SESSION_CONFIRMATION, null, deviceId = deliveryDevice, sessionId = deliverySession,
            channels = setOf(DeliveryChannel.SYSTEM_NOTIFICATION),
        )
        val r0 = emitIntents(AlarmState.EMPTY, listOf(e), deliveryAt(0), 0, policy)
        val r = applyOn(r0.state, r0.intents.single().idempotencyKey, DeliveryStatus.BLOCKED)
        assertEquals(PathEvent.Failed(DeliveryChannel.SYSTEM_NOTIFICATION, null), r.pathEvent)
    }

    @Test
    fun `ALM-T47 BLOCKED su intento di ALERT_PATH_COMPROMISED riporta la sua famiglia`() {
        val inc = deliveryIncident(family = RiskFamily.ALERT_PATH_COMPROMISED, level = AlarmLevel.WARNING, deviceId = null)
        val e = Emission(IntentKind.ALERT, inc.id, channels = setOf(DeliveryChannel.SYSTEM_NOTIFICATION))
        val r0 = emitIntents(deliveryState(inc), listOf(e), deliveryAt(0), 0, policy)
        val r = applyOn(r0.state, r0.intents.single().idempotencyKey, DeliveryStatus.BLOCKED)
        assertEquals(PathEvent.Failed(DeliveryChannel.SYSTEM_NOTIFICATION, RiskFamily.ALERT_PATH_COMPROMISED), r.pathEvent)
    }
}
