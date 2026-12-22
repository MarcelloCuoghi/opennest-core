package org.opennest.core.alarm

import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.AlertIntensity
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.IntentKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EscalationTimeTest {
    private val policy = alarmTestPolicy()
    private fun run(state: AlarmState, atSeconds: Long) = applyTimeTransitions(state, escalationT(atSeconds), 0, policy)

    @Test
    fun `ALM-T11 al tempo zero scattano gli step critical-0 e nessun altro`() {
        val step = run(escalationState(escalationIncident()), 0)
        assertEquals(setOf("critical-0-visual", "critical-0-audible"), step.incident().executedSteps)
        assertEquals(2, step.emissions.size)
        assertTrue(step.emissions.all { it.kind == IntentKind.ALERT && it.incidentId != null })
    }

    @Test
    fun `una seconda chiamata allo stesso istante non emette nulla`() {
        val first = run(escalationState(escalationIncident()), 0)
        val second = run(first.state, 0)
        assertTrue(second.emissions.isEmpty())
        assertEquals(first.state, second.state)
    }

    @Test
    fun `critical-1 non scatta prima di dieci secondi e poi emette audio HIGH`() {
        val s0 = run(escalationState(escalationIncident()), 0).state
        assertTrue(run(s0, 9).emissions.isEmpty())
        val step = run(s0, 10)
        val emission = step.emissions.single()
        assertEquals(setOf(DeliveryChannel.LOCAL_AUDIO), emission.channels)
        assertEquals(AlertIntensity.HIGH, emission.intensity)
    }

    @Test
    fun `ALM-T26 esempio B - presa visione, riarmo alla scadenza, critical-1 a armedAt piu 10 s, EMERGENCY a 125 s`() {
        val state = escalationState(
            escalationIncident(
                acknowledgement = escalationAck(5),
                executedSteps = setOf("critical-0-visual", "critical-0-audible", "critical-1"),
            ),
        )
        // Prima della scadenza (5 + 60): nessun riarmo, nessun EMERGENCY, nessuno step sospeso.
        val early = run(state, 64)
        assertTrue(early.emissions.isEmpty())
        assertEquals(1, early.incident().actionRevision)
        assertEquals(escalationAck(5), early.incident().acknowledgement)
        assertEquals(AlarmLevel.CRITICAL, early.incident().level)

        val rearmed = run(state, 65)
        assertEquals(2, rearmed.incident().actionRevision)
        assertEquals(null, rearmed.incident().acknowledgement)
        assertEquals(escalationT(65), rearmed.incident().armedAt)
        assertEquals(setOf("critical-0-visual", "critical-0-audible"), rearmed.incident().executedSteps)
        assertEquals(2, rearmed.emissions.size)
        assertTrue(rearmed.audit.any { it.kind == AlarmAuditKind.REARMED && it.actionRevision == 2L })

        assertTrue(run(rearmed.state, 74).emissions.isEmpty())
        val c1 = run(rearmed.state, 75)
        assertEquals(AlertIntensity.HIGH, c1.emissions.single().intensity)
        // EMERGENCY = max(levelReachedAt[CRITICAL]=0, armedAt=65) + 60 s.
        assertEquals(AlarmLevel.CRITICAL, run(c1.state, 124).incident().level)
        val emergency = run(c1.state, 125)
        assertEquals(AlarmLevel.EMERGENCY, emergency.incident().level)
        assertEquals(escalationT(125), emergency.incident().levelReachedAt[AlarmLevel.EMERGENCY])
        assertEquals(AlertIntensity.MAX, emergency.emissions.alertsOn(DeliveryChannel.LOCAL_AUDIO).single().intensity)
        assertTrue(emergency.audit.any { it.kind == AlarmAuditKind.LEVEL_CHANGED && it.current == "EMERGENCY" })
    }

    @Test
    fun `ALM-T35 senza presa visione EMERGENCY a emergencyAfterMs, non prima`() {
        val s0 = run(escalationState(escalationIncident()), 0).state
        assertEquals(AlarmLevel.CRITICAL, run(s0, 59).incident().level)
        assertEquals(AlarmLevel.EMERGENCY, run(s0, 60).incident().level)
    }

    @Test
    fun `ALM-T35 negativo - presa visione valida non porta a EMERGENCY anche oltre la soglia`() {
        val state = escalationState(
            escalationIncident(
                acknowledgement = escalationAck(50),
                executedSteps = setOf("critical-0-visual", "critical-0-audible", "critical-1"),
            ),
        )
        val step = run(state, 100)
        assertEquals(AlarmLevel.CRITICAL, step.incident().level)
        assertTrue(step.emissions.isEmpty())
        assertEquals(1, step.incident().actionRevision)
    }

    @Test
    fun `ALM-T35 una presa visione di un'altra sessione di boot e scaduta e riarma`() {
        val state = escalationState(
            escalationIncident(
                acknowledgement = escalationAck(50, escalationOtherBoot),
                armedAt = escalationT(0, escalationOtherBoot),
            ),
        )
        val step = run(state, 5)
        assertEquals(2, step.incident().actionRevision)
        assertEquals(escalationT(5), step.incident().armedAt)
        assertEquals(null, step.incident().acknowledgement)
    }

    @Test
    fun `boot cambiato - istanti di un altro boot non si confrontano, gli step passano per scaduti`() {
        val state = escalationState(
            escalationIncident(
                level = AlarmLevel.EMERGENCY,
                armedAt = escalationT(0, escalationOtherBoot),
                reachedAt = escalationT(0, escalationOtherBoot),
            ),
        )
        val step = run(state, 1)
        // Nessuna base confrontabile: critical-1 (10 s) ed emergency-0 sono scaduti; audio una sola volta, MAX.
        assertEquals(
            setOf("critical-0-visual", "critical-0-audible", "critical-1", "emergency-0"),
            step.incident().executedSteps,
        )
        assertEquals(AlertIntensity.MAX, step.emissions.alertsOn(DeliveryChannel.LOCAL_AUDIO).single().intensity)
    }

    @Test
    fun `ALM-T52 critical-1 non declassa un audio MAX gia attivo e si segna eseguito`() {
        val state = escalationState(
            escalationIncident(
                level = AlarmLevel.EMERGENCY,
                armedAt = escalationT(0),
                executedSteps = setOf("critical-0-visual", "critical-0-audible", "emergency-0"),
                activeChannels = mapOf(
                    DeliveryChannel.LOCAL_AUDIO to escalationAlert(AlertIntensity.MAX),
                    DeliveryChannel.VIBRATION to escalationAlert(AlertIntensity.MAX),
                ),
            ),
        )
        val step = run(state, 10)
        assertTrue(step.emissions.isEmpty())
        assertTrue("critical-1" in step.incident().executedSteps)
    }

    @Test
    fun `ALM-T52 riarmo di un EMERGENCY - un solo audio e una sola vibrazione a MAX`() {
        val state = escalationState(
            escalationIncident(
                level = AlarmLevel.EMERGENCY,
                armedAt = escalationT(0),
                acknowledgement = escalationAck(0),
                executedSteps = setOf("critical-0-visual", "critical-0-audible", "emergency-0"),
            ),
        )
        val rearmed = run(state, 60)
        assertEquals(2, rearmed.incident().actionRevision)
        assertEquals(AlertIntensity.MAX, rearmed.emissions.alertsOn(DeliveryChannel.LOCAL_AUDIO).single().intensity)
        assertEquals(AlertIntensity.MAX, rearmed.emissions.alertsOn(DeliveryChannel.VIBRATION).single().intensity)
        // L'audio e ora attivo a MAX (lo aggiorna la consegna): critical-1 a +10 s non emette sull'audio.
        val active = rearmed.state.incidents.getValue(rearmed.incident().id).copy(
            activeChannels = mapOf(DeliveryChannel.LOCAL_AUDIO to escalationAlert(AlertIntensity.MAX)),
        )
        val later = run(rearmed.state.copy(incidents = mapOf(active.id to active)), 70)
        assertTrue(later.emissions.isEmpty())
    }

    @Test
    fun `ALM-021 piu step dovuti sullo stesso canale - emette solo quello a intensita maggiore`() {
        // Tick in ritardo: critical-1 (HIGH) ed emergency-0 (MAX) dovuti insieme; vince emergency-0.
        val state = escalationState(
            escalationIncident(executedSteps = setOf("critical-0-visual", "critical-0-audible")),
        )
        val step = run(state, 300)
        assertEquals(AlarmLevel.EMERGENCY, step.incident().level)
        assertEquals(setOf("critical-1", "critical-0-visual", "critical-0-audible", "emergency-0"), step.incident().executedSteps)
        val audio = step.emissions.alertsOn(DeliveryChannel.LOCAL_AUDIO)
        assertEquals(1, audio.size)
        assertEquals(AlertIntensity.MAX, audio.single().intensity)
    }

    @Test
    fun `ALM-021 a parita di intensita vince il primo nella policy`() {
        val tiePolicy = policy.copy(
            steps = listOf(
                EscalationStep("a", AlarmLevel.CRITICAL, null, 0, setOf(DeliveryChannel.LOCAL_AUDIO), AlertIntensity.HIGH, false),
                EscalationStep("b", AlarmLevel.CRITICAL, null, 0, setOf(DeliveryChannel.LOCAL_AUDIO, DeliveryChannel.IN_APP), AlertIntensity.HIGH, false),
            ),
        )
        val step = applyTimeTransitions(escalationState(escalationIncident()), escalationT(0), 0, tiePolicy)
        assertEquals(setOf("a", "b"), step.incident().executedSteps)
        assertEquals(listOf(setOf(DeliveryChannel.LOCAL_AUDIO), setOf(DeliveryChannel.IN_APP)), step.emissions.map { it.channels })
    }

    @Test
    fun `ALM-T45 la scadenza della presa visione di un WARNING non riarma nulla`() {
        val warning = escalationIncident(
            level = AlarmLevel.WARNING,
            family = RiskFamily.MONITORING_DEGRADED,
            acknowledgement = escalationAck(0),
            executedSteps = setOf("warning-0"),
        )
        val step = run(escalationState(warning), 500)
        assertEquals(1, step.incident().actionRevision)
        assertTrue(step.emissions.isEmpty())
        assertEquals(AlarmLevel.WARNING, step.incident().level)
    }

    @Test
    fun `ALM-T28 RESOLUTION_PENDING non esegue step, non sale a EMERGENCY e non riarma`() {
        val pending = escalationIncident(
            lifecycle = IncidentLifecycle.RESOLUTION_PENDING,
            acknowledgement = escalationAck(0),
        )
        val step = run(escalationState(pending), 500)
        assertTrue(step.emissions.isEmpty())
        assertEquals(AlarmLevel.CRITICAL, step.incident().level)
        assertEquals(1, step.incident().actionRevision)
    }

    @Test
    fun `ALM-T44 la presa visione scaduta in RESOLUTION_PENDING non riarma da sola`() {
        val pending = escalationIncident(lifecycle = IncidentLifecycle.RESOLUTION_PENDING, acknowledgement = escalationAck(0))
        assertEquals(1, run(escalationState(pending), 61).incident().actionRevision)
    }

    @Test
    fun `condizione 7 - awaitingNonTransient blocca critical-1 ed EMERGENCY ma non gli step a ritardo zero`() {
        val state = escalationState(escalationIncident(), awaiting = true)
        val step = run(state, 300)
        assertEquals(AlarmLevel.CRITICAL, step.incident().level)
        assertEquals(setOf("critical-0-visual", "critical-0-audible"), step.incident().executedSteps)
    }

    @Test
    fun `ALM-T51 riemissione dovuta - ALERT continuo con l'intensita registrata e retryAt cancellato`() {
        val state = escalationState(
            escalationIncident(
                executedSteps = setOf("critical-0-visual", "critical-0-audible", "critical-1"),
                activeChannels = mapOf(DeliveryChannel.LOCAL_AUDIO to escalationAlert(AlertIntensity.HIGH)),
                retryAt = mapOf(
                    DeliveryChannel.LOCAL_AUDIO to escalationT(20),
                    DeliveryChannel.VIBRATION to escalationT(30),
                ),
            ),
        )
        assertTrue(run(state, 19).emissions.isEmpty())
        val step = run(state, 20)
        val emission = step.emissions.single()
        assertEquals(IntentKind.ALERT, emission.kind)
        assertEquals(setOf(DeliveryChannel.LOCAL_AUDIO), emission.channels)
        assertEquals(AlertIntensity.HIGH, emission.intensity)
        assertEquals(setOf(DeliveryChannel.VIBRATION), step.incident().retryAt.keys)
        assertTrue(step.audit.any { it.kind == AlarmAuditKind.RETRY_SCHEDULED })
    }

    @Test
    fun `ALM-T51 nessuna riemissione dopo presa visione, in RESOLUTION_PENDING o con incidente WARNING`() {
        val retry = mapOf(DeliveryChannel.LOCAL_AUDIO to escalationT(5))
        val acked = escalationIncident(
            acknowledgement = escalationAck(0),
            executedSteps = setOf("critical-0-visual", "critical-0-audible", "critical-1"),
            retryAt = retry,
        )
        val pending = escalationIncident("dev-1:i2", lifecycle = IncidentLifecycle.RESOLUTION_PENDING, retryAt = retry)
        val warning = escalationIncident("dev-1:i3", level = AlarmLevel.WARNING, executedSteps = setOf("warning-0"), retryAt = retry)
        val step = run(escalationState(acked, pending, warning), 10)
        assertTrue(step.emissions.isEmpty())
        assertTrue(step.state.incidents.values.all { it.retryAt.isEmpty() })
    }

    @Test
    fun `riarmo cancella le riemissioni pendenti`() {
        val state = escalationState(
            escalationIncident(
                acknowledgement = escalationAck(0),
                executedSteps = setOf("critical-0-visual", "critical-0-audible", "critical-1"),
                retryAt = mapOf(DeliveryChannel.LOCAL_AUDIO to escalationT(70)),
            ),
        )
        val step = run(state, 65)
        assertTrue(step.incident().retryAt.isEmpty())
        assertEquals(1, step.emissions.alertsOn(DeliveryChannel.LOCAL_AUDIO).size)
    }

    @Test
    fun `incidenti in ordine di IncidentId e RESOLVED ignorato`() {
        val step = run(
            escalationState(
                escalationIncident("dev-1:i2"),
                escalationIncident("dev-1:i1"),
                escalationIncident("dev-1:i3", lifecycle = IncidentLifecycle.RESOLVED),
            ),
            0,
        )
        assertEquals(
            listOf("dev-1:i1", "dev-1:i1", "dev-1:i2", "dev-1:i2"),
            step.emissions.map { it.incidentId!!.value },
        )
        assertFalse(step.incident("dev-1:i3").executedSteps.isNotEmpty())
    }

    @Test
    fun `path-0 per ALERT_PATH_COMPROMISED e warning-0 per le altre famiglie`() {
        val path = escalationIncident(
            "phone:i1", level = AlarmLevel.WARNING, family = RiskFamily.ALERT_PATH_COMPROMISED, deviceId = null,
        )
        val other = escalationIncident("dev-1:i1", level = AlarmLevel.WARNING, family = RiskFamily.DEVICE_BATTERY_LOW)
        val step = run(escalationState(other, path), 0)
        assertEquals(setOf("path-0"), step.incident("phone:i1").executedSteps)
        assertEquals(setOf("warning-0"), step.incident("dev-1:i1").executedSteps)
        assertNull(step.incident("phone:i1").deviceId)
    }
}
