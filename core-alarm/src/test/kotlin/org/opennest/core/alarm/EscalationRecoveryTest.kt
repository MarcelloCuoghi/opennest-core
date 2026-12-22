package org.opennest.core.alarm

import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.AlertIntensity
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.IntentKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EscalationRecoveryTest {
    private val policy = alarmTestPolicy()
    private fun recover(state: AlarmState, atSeconds: Long, boot: org.opennest.core.api.BootSessionId = escalationBoot) =
        applyRecovery(state, escalationRecovered, escalationT(atSeconds, boot), 0, policy)

    @Test
    fun `ALM-T15 riavvio con CRITICAL attivo - riarmo e step critical-0 subito, nulla risolto`() {
        val state = escalationState(
            escalationIncident(
                executedSteps = setOf("critical-0-visual", "critical-0-audible"),
                activeChannels = mapOf(
                    DeliveryChannel.LOCAL_AUDIO to escalationAlert(AlertIntensity.NORMAL),
                    DeliveryChannel.VIBRATION to escalationAlert(AlertIntensity.NORMAL),
                    DeliveryChannel.SYSTEM_NOTIFICATION to escalationAlert(AlertIntensity.NORMAL, false),
                ),
                retryAt = mapOf(DeliveryChannel.LOCAL_AUDIO to escalationT(50)),
            ),
        )
        val step = recover(state, 45)
        val incident = step.incident()
        assertEquals(IncidentLifecycle.ACTIVE, incident.lifecycle)
        assertEquals(2, incident.actionRevision)
        assertEquals(setOf("critical-0-visual", "critical-0-audible"), incident.executedSteps)
        assertEquals(escalationT(45), incident.armedAt)
        assertEquals(setOf(DeliveryChannel.SYSTEM_NOTIFICATION), incident.activeChannels.keys)
        assertTrue(incident.retryAt.isEmpty())
        assertEquals(2, step.emissions.size)
        assertTrue(step.emissions.all { it.kind == IntentKind.ALERT })
        assertEquals(1, step.emissions.alertsOn(DeliveryChannel.LOCAL_AUDIO).size)
        assertTrue(step.audit.any { it.kind == AlarmAuditKind.REARMED })
        assertTrue(step.state.devices.getValue(escalationDevice).awaitingNonTransient)
    }

    @Test
    fun `ALM-T41 ripristino EMERGENCY - tre step eseguiti, audio e vibrazione una sola volta a MAX, critical-1 no`() {
        val state = escalationState(escalationIncident(level = AlarmLevel.EMERGENCY, armedAt = escalationT(0)))
        val step = recover(state, 100)
        assertEquals(
            setOf("critical-0-visual", "critical-0-audible", "emergency-0"),
            step.incident().executedSteps,
        )
        for (channel in listOf(DeliveryChannel.LOCAL_AUDIO, DeliveryChannel.VIBRATION)) {
            val alerts = step.emissions.alertsOn(channel)
            assertEquals(1, alerts.size)
            assertEquals(AlertIntensity.MAX, alerts.single().intensity)
        }
        assertFalse("critical-1" in step.incident().executedSteps)
    }

    @Test
    fun `ALM-T16 scadenze superate durante il crash - critical-1 ed EMERGENCY solo dopo valutazione non transitoria`() {
        val recovered = recover(escalationState(escalationIncident()), 45).state
        val blocked = applyTimeTransitions(recovered, escalationT(300), 0, policy)
        assertTrue(blocked.emissions.isEmpty())
        assertEquals(AlarmLevel.CRITICAL, blocked.incident().level)
        assertFalse("critical-1" in blocked.incident().executedSteps)

        val released = recovered.copy(
            devices = recovered.devices.mapValues { it.value.copy(awaitingNonTransient = false) },
        )
        val step = applyTimeTransitions(released, escalationT(300), 0, policy)
        assertEquals(AlarmLevel.EMERGENCY, step.incident().level)
        assertEquals(escalationT(300), step.incident().levelReachedAt[AlarmLevel.EMERGENCY])
        assertTrue("critical-1" in step.incident().executedSteps)
        assertTrue("emergency-0" in step.incident().executedSteps)
    }

    @Test
    fun `ALM-T42 stesso boot con presa visione valida - presa visione conservata, ALERT_UPDATE, nessun riarmo`() {
        val state = escalationState(escalationIncident(acknowledgement = escalationAck(10)))
        val step = recover(state, 30)
        val incident = step.incident()
        assertEquals(escalationAck(10), incident.acknowledgement)
        assertEquals(1, incident.actionRevision)
        assertEquals(escalationT(0), incident.armedAt)
        assertEquals(listOf(IntentKind.ALERT_UPDATE), step.emissions.map { it.kind })
        assertEquals(setOf(DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.IN_APP), step.emissions.single().channels)
    }

    @Test
    fun `ALM-T42 boot cambiato - presa visione annullata, istanti a now, riarmo e step critical-0 subito`() {
        val old = escalationOtherBoot
        val state = escalationState(
            escalationIncident(
                level = AlarmLevel.EMERGENCY,
                armedAt = escalationT(5, old),
                reachedAt = escalationT(2, old),
                acknowledgement = escalationAck(10, old),
            ),
        )
        val step = recover(state, 3, boot = escalationBoot)
        val incident = step.incident()
        assertEquals(null, incident.acknowledgement)
        assertEquals(escalationT(3), incident.armedAt)
        assertTrue(incident.levelReachedAt.values.all { it == escalationT(3) })
        assertEquals(2, incident.actionRevision)
        assertTrue(step.emissions.alertsOn(DeliveryChannel.SYSTEM_NOTIFICATION).isNotEmpty())
        assertTrue("critical-0-audible" in incident.executedSteps)
    }

    @Test
    fun `ALM-T56 ripristino di WARNING, RESOLUTION_PENDING e CRITICAL con presa visione - un ALERT_UPDATE ciascuno`() {
        val state = escalationState(
            escalationIncident("dev-1:i1", level = AlarmLevel.WARNING, family = RiskFamily.MONITORING_DEGRADED),
            escalationIncident("dev-1:i2", lifecycle = IncidentLifecycle.RESOLUTION_PENDING),
            escalationIncident("dev-1:i3", acknowledgement = escalationAck(5)),
        )
        val step = recover(state, 20)
        assertEquals(3, step.emissions.size)
        assertTrue(step.emissions.all { it.kind == IntentKind.ALERT_UPDATE })
        assertEquals(listOf("dev-1:i1", "dev-1:i2", "dev-1:i3"), step.emissions.map { it.incidentId!!.value })
        assertTrue(step.state.incidents.values.all { it.actionRevision == 1L })
        assertEquals(escalationAck(5), step.incident("dev-1:i3").acknowledgement)
    }

    @Test
    fun `il ripristino non tocca un incidente RISOLTO`() {
        val resolved = escalationIncident(lifecycle = IncidentLifecycle.RESOLVED)
        val step = recover(escalationState(resolved), 20)
        assertEquals(resolved, step.incident())
        assertTrue(step.emissions.isEmpty())
    }

    @Test
    fun `ALM-T56 ripristino senza incidenti imposta comunque awaitingNonTransient`() {
        val step = recover(escalationState(), 20)
        assertTrue(step.state.devices.getValue(escalationDevice).awaitingNonTransient)
    }
}
