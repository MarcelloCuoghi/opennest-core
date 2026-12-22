package org.opennest.core.alarm

import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeliveryStatus
import org.opennest.core.api.IntentKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeliveryOutboxTest {
    private val policy = alarmTestPolicy(outboxRetentionMs = 1_000)

    private fun emitOn(state: AlarmState, inc: AlarmIncident, kind: IntentKind, at: Long = 0, channel: DeliveryChannel = DeliveryChannel.LOCAL_AUDIO) =
        emitIntents(state, listOf(Emission(kind, inc.id, channels = setOf(channel))), deliveryAt(at), 0, policy)

    @Test
    fun `ALM-T26 ALERT_STOP di una revisione vecchia diventa obsoleto dopo il riarmo`() {
        val inc = deliveryIncident(actionRevision = 1)
        val r = emitOn(deliveryState(inc), inc, IntentKind.ALERT_STOP)
        val key = r.intents.single().idempotencyKey
        val rearmed = r.state.copy(
            incidents = r.state.incidents + (inc.id to r.state.incidents.getValue(inc.id).copy(actionRevision = 2)),
        )
        val out = updateOutbox(rearmed, deliveryAt(10), policy)
        assertTrue(out.outbox.getValue(key).obsolete)
        assertEquals(DeliveryStatus.QUEUED, out.outbox.getValue(key).status)
    }

    @Test
    fun `voce QUEUED della revisione corrente non e obsoleta`() {
        val inc = deliveryIncident(actionRevision = 2)
        val r = emitOn(deliveryState(inc), inc, IntentKind.ALERT)
        assertFalse(updateOutbox(r.state, deliveryAt(10), policy).outbox.values.single().obsolete)
    }

    @Test
    fun `incidente risolto rende obsoleti ALERT e ALERT_UPDATE QUEUED ma non ALERT_STOP`() {
        val inc = deliveryIncident(lifecycle = IncidentLifecycle.RESOLVED)
        var s = deliveryState(inc)
        s = emitOn(s, inc, IntentKind.ALERT).state
        s = emitOn(s, inc, IntentKind.ALERT_UPDATE, channel = DeliveryChannel.IN_APP).state
        s = emitOn(s, inc, IntentKind.ALERT_STOP).state
        val out = updateOutbox(s, deliveryAt(10), policy).outbox.values.toList()
        assertEquals(listOf(true, true, false), out.map { it.obsolete })
    }

    @Test
    fun `retention elimina voci non QUEUED di incidenti risolti oltre il limite`() {
        val inc = deliveryIncident(lifecycle = IncidentLifecycle.RESOLVED)
        val r = emitOn(deliveryState(inc), inc, IntentKind.ALERT_STOP)
        val key = r.intents.single().idempotencyKey
        val done = r.state.copy(outbox = r.state.outbox + (key to r.state.outbox.getValue(key).copy(status = DeliveryStatus.ACCEPTED_BY_PLATFORM)))
        assertTrue(key in updateOutbox(done, deliveryAt(999), policy).outbox)
        assertFalse(key in updateOutbox(done, deliveryAt(1_000), policy).outbox)
    }

    @Test
    fun `voci QUEUED di incidenti non risolti mai eliminate`() {
        for (lifecycle in listOf(IncidentLifecycle.ACTIVE, IncidentLifecycle.RESOLUTION_PENDING)) {
            val inc = deliveryIncident(lifecycle = lifecycle)
            val r = emitOn(deliveryState(inc), inc, IntentKind.ALERT)
            val out = updateOutbox(r.state, deliveryAt(10_000_000), policy)
            assertEquals(1, out.outbox.size)
        }
    }

    @Test
    fun `voci non QUEUED di incidenti non risolti non si eliminano`() {
        val inc = deliveryIncident()
        val r = emitOn(deliveryState(inc), inc, IntentKind.ALERT)
        val key = r.intents.single().idempotencyKey
        val done = r.state.copy(outbox = mapOf(key to r.state.outbox.getValue(key).copy(status = DeliveryStatus.ACCEPTED_BY_PLATFORM)))
        assertTrue(key in updateOutbox(done, deliveryAt(10_000_000), policy).outbox)
    }

    @Test
    fun `voce QUEUED di incidente risolto obsoleta si elimina oltre il limite`() {
        val inc = deliveryIncident(lifecycle = IncidentLifecycle.RESOLVED)
        val r = emitOn(deliveryState(inc), inc, IntentKind.ALERT)
        assertEquals(1, updateOutbox(r.state, deliveryAt(500), policy).outbox.size)
        assertEquals(0, updateOutbox(r.state, deliveryAt(1_000), policy).outbox.size)
    }

    @Test
    fun `SESSION_CONFIRMATION di sessione terminata eliminata solo se non QUEUED e oltre il limite`() {
        val e = Emission(
            IntentKind.SESSION_CONFIRMATION, null, deviceId = deliveryDevice, sessionId = deliverySession,
            channels = setOf(DeliveryChannel.SYSTEM_NOTIFICATION),
        )
        val r = emitIntents(AlarmState.EMPTY, listOf(e), deliveryAt(0), 0, policy)
        val key = r.intents.single().idempotencyKey
        val sent = r.state.copy(outbox = mapOf(key to r.state.outbox.getValue(key).copy(status = DeliveryStatus.ACCEPTED_BY_PLATFORM)))
        // sessione ancora aperta: resta
        val open = sent.copy(devices = mapOf(deliveryDevice to deliveryDeviceContext(deliverySession)))
        assertTrue(key in updateOutbox(open, deliveryAt(5_000), policy).outbox)
        // sessione terminata: resta prima del limite, sparisce dopo
        val ended = sent.copy(devices = mapOf(deliveryDevice to deliveryDeviceContext(null)))
        assertTrue(key in updateOutbox(ended, deliveryAt(999), policy).outbox)
        assertFalse(key in updateOutbox(ended, deliveryAt(1_000), policy).outbox)
        // ancora QUEUED: mai eliminata
        assertTrue(key in updateOutbox(r.state, deliveryAt(5_000), policy).outbox)
    }

    @Test
    fun `l'outbox resta nell'ordine di inserimento`() {
        val inc = deliveryIncident()
        var s = deliveryState(inc)
        repeat(3) { s = emitOn(s, inc, IntentKind.ALERT).state }
        val before = s.outbox.keys.toList()
        assertEquals(before, updateOutbox(s, deliveryAt(1), policy).outbox.keys.toList())
        assertEquals(AlarmLevel.CRITICAL, s.incidents.values.single().level)
    }
}
