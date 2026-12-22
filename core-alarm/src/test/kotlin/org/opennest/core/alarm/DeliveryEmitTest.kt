package org.opennest.core.alarm

import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.AlertIntensity
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeliveryStatus
import org.opennest.core.api.IntentKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeliveryEmitTest {
    private val policy = alarmTestPolicy()
    private val ch = DeliveryChannel.entries.associateBy { it.name }

    private fun emit(state: AlarmState, vararg e: Emission, now: Long = 100) =
        emitIntents(state, e.toList(), deliveryAt(now), 0, policy)

    private fun alert(incident: AlarmIncident, vararg channels: DeliveryChannel, intensity: AlertIntensity = AlertIntensity.NORMAL) =
        Emission(IntentKind.ALERT, incident.id, channels = channels.toSet(), intensity = intensity)

    @Test
    fun `ALM-T11 nuovo step stessa incidente nuova chiave con formato v1`() {
        val inc = deliveryIncident()
        val s1 = emit(deliveryState(inc), alert(inc, DeliveryChannel.SYSTEM_NOTIFICATION))
        val s2 = emit(s1.state, alert(inc, DeliveryChannel.SYSTEM_NOTIFICATION))
        assertEquals("v1/I:dev1:i1/1/SYSTEM_NOTIFICATION/-", s1.intents.single().idempotencyKey)
        assertEquals("v1/I:dev1:i1/2/SYSTEM_NOTIFICATION/-", s2.intents.single().idempotencyKey)
        assertEquals(2, s2.state.incidents.getValue(inc.id).intentSeq)
        assertEquals(1L, s1.intents.single().actionRevision)
    }

    @Test
    fun `ALM-T10 stesso tentativo con la stessa chiave non cambia nulla`() {
        val inc = deliveryIncident()
        val first = emit(deliveryState(inc), alert(inc, DeliveryChannel.IN_APP))
        // Si riporta lo stato a prima della sequenza: la chiave esiste già nell'outbox.
        val replay = first.state.copy(incidents = deliveryState(inc).incidents)
        val again = emit(replay, alert(inc, DeliveryChannel.IN_APP))
        assertTrue(again.intents.isEmpty())
        assertEquals(replay, again.state)
        assertTrue(again.audit.isEmpty())
    }

    @Test
    fun `ALM-T48 due ALERT_UPDATE nella stessa revisione hanno chiavi distinte`() {
        val inc = deliveryIncident()
        val upd = Emission(IntentKind.ALERT_UPDATE, inc.id, channels = setOf(DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.IN_APP))
        val r = emit(deliveryState(inc), upd, upd)
        val keys = r.intents.map { it.idempotencyKey }
        assertEquals(4, keys.toSet().size)
        assertTrue(keys.all { it.matches(Regex("v1/I:dev1:i1/[12]/[A-Z_]+/-")) })
        assertEquals(2, r.state.incidents.getValue(inc.id).intentSeq)
        assertTrue(r.state.incidents.getValue(inc.id).activeChannels.isEmpty()) // l'update non attiva canali
    }

    @Test
    fun `una sola emissione condivide la sequenza tra i canali ed e in QUEUED non obsoleta`() {
        val inc = deliveryIncident()
        val r = emit(deliveryState(inc), alert(inc, DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.IN_APP))
        assertEquals(setOf(1L), r.intents.map { it.intentSeq }.toSet())
        assertEquals(2, r.state.outbox.size)
        assertTrue(r.state.outbox.values.all { it.status == DeliveryStatus.QUEUED && !it.obsolete && it.enqueuedAt == deliveryAt(100) })
        assertEquals(r.intents.map { it.idempotencyKey }, r.state.outbox.keys.toList())
        assertTrue(r.audit.single().idempotencyKeys.size == 2)
    }

    @Test
    fun `ALERT audio e vibrazione critici sono continui e attivi`() {
        val inc = deliveryIncident(level = AlarmLevel.CRITICAL)
        val r = emit(deliveryState(inc), alert(inc, DeliveryChannel.LOCAL_AUDIO, DeliveryChannel.VIBRATION, DeliveryChannel.IN_APP, intensity = AlertIntensity.HIGH))
        val byCh = r.intents.associateBy { it.channel }
        assertTrue(byCh.getValue(DeliveryChannel.LOCAL_AUDIO).continuous)
        assertTrue(byCh.getValue(DeliveryChannel.VIBRATION).continuous)
        assertFalse(byCh.getValue(DeliveryChannel.IN_APP).continuous)
        val active = r.state.incidents.getValue(inc.id).activeChannels
        assertEquals(ActiveAlert(1, AlertIntensity.HIGH, true), active[DeliveryChannel.LOCAL_AUDIO])
        assertEquals(ActiveAlert(1, AlertIntensity.HIGH, false), active[DeliveryChannel.IN_APP])
    }

    @Test
    fun `vibrazione breve di un WARNING non e continua ne attiva`() {
        val inc = deliveryIncident(family = RiskFamily.ALERT_PATH_COMPROMISED, level = AlarmLevel.WARNING, deviceId = null)
        val r = emit(deliveryState(inc), alert(inc, DeliveryChannel.VIBRATION, DeliveryChannel.SYSTEM_NOTIFICATION))
        assertTrue(r.intents.none { it.continuous })
        assertNull(r.intents.first().deviceId)
        assertEquals(setOf(DeliveryChannel.SYSTEM_NOTIFICATION), r.state.incidents.getValue(inc.id).activeChannels.keys)
    }

    @Test
    fun `ALERT sostituisce l'ALERT attivo dello stesso canale`() {
        val inc = deliveryIncident(
            intentSeq = 1,
            activeChannels = mapOf(DeliveryChannel.LOCAL_AUDIO to ActiveAlert(1, AlertIntensity.NORMAL, true)),
        )
        val r = emit(deliveryState(inc), alert(inc, DeliveryChannel.LOCAL_AUDIO, intensity = AlertIntensity.MAX))
        assertEquals(ActiveAlert(2, AlertIntensity.MAX, true), r.state.incidents.getValue(inc.id).activeChannels[DeliveryChannel.LOCAL_AUDIO])
    }

    @Test
    fun `ALM-T43 ALERT_STOP toglie canale e retryAt solo dell'incidente indicato`() {
        val active = mapOf(
            DeliveryChannel.LOCAL_AUDIO to ActiveAlert(1, AlertIntensity.NORMAL, true),
            DeliveryChannel.SYSTEM_NOTIFICATION to ActiveAlert(1, AlertIntensity.NORMAL, false),
        )
        val retry = mapOf(DeliveryChannel.LOCAL_AUDIO to deliveryAt(5_000))
        val a = deliveryIncident(n = 1, intentSeq = 1, activeChannels = active, retryAt = retry)
        val b = deliveryIncident(n = 2, intentSeq = 1, activeChannels = active, retryAt = retry)
        val stop = Emission(IntentKind.ALERT_STOP, a.id, channels = stopChannels(a, StopScope.AUDIO_AND_VIBRATION))
        val r = emit(deliveryState(a, b), stop)
        val na = r.state.incidents.getValue(a.id)
        assertEquals(setOf(DeliveryChannel.SYSTEM_NOTIFICATION), na.activeChannels.keys)
        assertTrue(na.retryAt.isEmpty())
        assertEquals(b, r.state.incidents.getValue(b.id)) // l'altro incidente resta attivo
        assertEquals(IntentKind.ALERT_STOP, r.intents.single().kind)
        assertFalse(r.intents.single().continuous)
    }

    @Test
    fun `ALM-T20 incidenti critici precedono i warning nell'outbox`() {
        val warn = deliveryIncident(n = 1, family = RiskFamily.DEVICE_BATTERY_LOW, level = AlarmLevel.WARNING)
        val crit = deliveryIncident(n = 2, level = AlarmLevel.CRITICAL)
        val crit0 = deliveryIncident(n = 0, level = AlarmLevel.CRITICAL)
        val r = emit(
            deliveryState(warn, crit, crit0),
            alert(warn, DeliveryChannel.IN_APP),
            alert(crit, DeliveryChannel.IN_APP),
            alert(crit, DeliveryChannel.SYSTEM_NOTIFICATION),
            alert(crit0, DeliveryChannel.IN_APP),
        )
        assertEquals(
            listOf("dev1:i0", "dev1:i2", "dev1:i2", "dev1:i1"),
            r.intents.map { it.incidentId!!.value },
        )
        // stesso incidente: ordine ricevuto
        assertEquals(listOf(DeliveryChannel.IN_APP, DeliveryChannel.SYSTEM_NOTIFICATION), r.intents.filter { it.incidentId == crit.id }.map { it.channel })
    }

    @Test
    fun `ALM-T25 SESSION_CONFIRMATION usa chiave di sessione, seq 1 e revisione 0`() {
        val e = Emission(
            IntentKind.SESSION_CONFIRMATION, null, deviceId = deliveryDevice, sessionId = deliverySession,
            channels = setOf(DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.VIBRATION),
        )
        val r = emit(AlarmState.EMPTY, e)
        assertEquals(
            setOf("v1/S:dev1:s1/1/SYSTEM_NOTIFICATION/-", "v1/S:dev1:s1/1/VIBRATION/-"),
            r.intents.map { it.idempotencyKey }.toSet(),
        )
        assertTrue(r.intents.all { it.actionRevision == 0L && it.intentSeq == 1L && it.level == AlarmLevel.INFO && it.incidentId == null })
        assertEquals(0, emit(r.state, e).intents.size) // una sola volta
    }

    @Test
    fun `nessuna emissione su REMOTE_MESSAGE ne per incidenti sconosciuti`() {
        val inc = deliveryIncident()
        val ghost = deliveryIncident(n = 9)
        val r = emit(
            deliveryState(inc),
            alert(inc, DeliveryChannel.REMOTE_MESSAGE),
            alert(ghost, DeliveryChannel.IN_APP),
        )
        assertTrue(r.intents.isEmpty())
        assertEquals(deliveryState(inc), r.state)
    }
}
