package org.opennest.core.alarm

import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.DeadlineUrgency
import org.opennest.core.api.DeliveryChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EscalationDeadlineTest {
    private val policy = alarmTestPolicy()
    private val criticalDone = setOf("critical-0-visual", "critical-0-audible")
    private fun next(state: AlarmState, atSeconds: Long) = nextDeadline(state, escalationT(atSeconds), policy)

    @Test
    fun `senza incidenti nessuna scadenza`() {
        assertNull(next(escalationState(), 0))
    }

    @Test
    fun `candidato 1 - prossimo step critical-1 a 10 s, finestra critica`() {
        val deadline = next(escalationState(escalationIncident(executedSteps = criticalDone)), 0)!!
        assertEquals(escalationT(10), deadline.at)
        assertEquals(DeadlineUrgency.CRITICAL_WINDOW, deadline.urgency)
    }

    @Test
    fun `solo candidati strettamente successivi a now`() {
        val state = escalationState(escalationIncident(executedSteps = criticalDone))
        assertEquals(escalationT(60), next(state, 10)!!.at)
    }

    @Test
    fun `candidato 2 - presa visione blocca gli step sospesi, resta la scadenza della presa visione`() {
        val state = escalationState(
            escalationIncident(acknowledgement = escalationAck(5), executedSteps = criticalDone),
        )
        assertEquals(escalationT(65), next(state, 6)!!.at)
    }

    @Test
    fun `candidato 3 - soglia EMERGENCY a 60 s dopo critical-1`() {
        val state = escalationState(escalationIncident(executedSteps = criticalDone + "critical-1"))
        assertEquals(escalationT(60), next(state, 11)!!.at)
    }

    @Test
    fun `candidato 4 - retryAt di un ACTIVE critico`() {
        val state = escalationState(
            escalationIncident(
                executedSteps = criticalDone + "critical-1",
                retryAt = mapOf(DeliveryChannel.LOCAL_AUDIO to escalationT(25)),
            ),
        )
        assertEquals(escalationT(25), next(state, 11)!!.at)
    }

    @Test
    fun `retryAt non conta con presa visione valida o in RESOLUTION_PENDING`() {
        val retry = mapOf(DeliveryChannel.LOCAL_AUDIO to escalationT(25))
        val pending = escalationIncident(
            lifecycle = IncidentLifecycle.RESOLUTION_PENDING, retryAt = retry, executedSteps = criticalDone + "critical-1",
        )
        assertNull(next(escalationState(pending), 11))
    }

    @Test
    fun `awaitingNonTransient - non contano critical-1 ed EMERGENCY, contano gli step a ritardo zero`() {
        val blocked = escalationState(escalationIncident(executedSteps = criticalDone), awaiting = true)
        assertNull(next(blocked, 1))
        // Un riarmo in attesa: critical-0 ancora da eseguire con base futura non esiste, ma il livello EMERGENCY si'.
        val emergency = escalationState(
            escalationIncident(level = AlarmLevel.EMERGENCY, executedSteps = criticalDone, armedAt = escalationT(10)),
            awaiting = true,
        )
        assertEquals(escalationT(10), emergency.incidents.values.single().armedAt)
        assertNull(next(emergency, 11))
    }

    @Test
    fun `urgenza NORMAL per un WARNING, CRITICAL_WINDOW se un candidato successivo e critico`() {
        val warning = escalationIncident(
            "dev-1:i1", level = AlarmLevel.WARNING, family = RiskFamily.DEVICE_BATTERY_LOW,
            armedAt = escalationT(0), executedSteps = setOf("warning-0"),
        )
        assertNull(next(escalationState(warning), 0))
        val delayedWarning = escalationIncident(
            "dev-1:i1", level = AlarmLevel.WARNING, family = RiskFamily.DEVICE_BATTERY_LOW,
            armedAt = escalationT(5),
        )
        val normal = next(escalationState(delayedWarning), 0)!!
        assertEquals(DeadlineUrgency.NORMAL, normal.urgency)
        assertEquals(escalationT(5), normal.at)

        val critical = escalationIncident("dev-1:i2", executedSteps = criticalDone, armedAt = escalationT(0))
        val both = next(escalationState(delayedWarning, critical), 0)!!
        assertEquals(escalationT(5), both.at)
        assertEquals(DeadlineUrgency.CRITICAL_WINDOW, both.urgency)
    }

    @Test
    fun `istanti di un altro boot non contano`() {
        val state = escalationState(
            escalationIncident(
                armedAt = escalationT(0, escalationOtherBoot),
                acknowledgement = escalationAck(0, escalationOtherBoot),
                retryAt = mapOf(DeliveryChannel.LOCAL_AUDIO to escalationT(50, escalationOtherBoot)),
                executedSteps = criticalDone,
            ),
        )
        assertNull(next(state, 1))
    }

    @Test
    fun `incidente RISOLTO non genera scadenze`() {
        assertNull(next(escalationState(escalationIncident(lifecycle = IncidentLifecycle.RESOLVED)), 0))
    }

    @Test
    fun `ALM-T58 policy valida solo con step critici immediati su tutte le famiglie e retry positivo`() {
        assertTrue(isAlarmPolicyValid(policy))
        val restrictedAudible = policy.copy(
            steps = policy.steps.map {
                if (it.stepId == "critical-0-audible") it.copy(families = setOf(RiskFamily.POSSIBLE_SEPARATION)) else it
            },
        )
        assertFalse(isAlarmPolicyValid(restrictedAudible))
        assertFalse(isAlarmPolicyValid(policy.copy(localAlertRetryMs = 0)))
        assertFalse(isAlarmPolicyValid(policy.copy(steps = emptyList())))
        val delayedVisual = policy.copy(
            steps = policy.steps.map { if (it.stepId == "critical-0-visual") it.copy(afterMs = 1) else it },
        )
        assertFalse(isAlarmPolicyValid(delayedVisual))
    }
}
