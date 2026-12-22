package org.opennest.core.alarm

import org.opennest.core.api.AlarmIntent
import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.AlertIntensity
import org.opennest.core.api.BootSessionId
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeliveryReceipt
import org.opennest.core.api.DeliveryStatus
import org.opennest.core.api.DeviceId
import org.opennest.core.api.IncidentId
import org.opennest.core.api.IntentKind
import org.opennest.core.api.LocalAlarmView
import org.opennest.core.api.MaturityLevel
import org.opennest.core.api.MonitoringClass
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.RecoveryGap
import org.opennest.core.api.SafetyAssessment
import org.opennest.core.api.SafetyStatus
import org.opennest.core.api.SessionEvent
import org.opennest.core.api.SessionId
import org.opennest.core.api.TerminationCause
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Scenari end-to-end su `reduceAlarm` (RFC-004 §16, §17): incidenti, escalation e consegna insieme. */
class ReduceAlarmScenarioTest {
    private val boot = BootSessionId("scenario-boot")
    private val dev = DeviceId("dev1")
    private val dev2 = DeviceId("dev2")
    private val session = SessionId("dev1:s1")

    private inner class Run(val policy: AlarmPolicyConfig = alarmTestPolicy()) {
        var state: AlarmState = AlarmState.EMPTY
        var last: AlarmReduction? = null
        var revision = 0L
        val allIntents = mutableListOf<AlarmIntent>()

        fun at(ms: Long) = MonotonicInstant(boot, ms)

        fun feed(ms: Long, input: AlarmInput): AlarmReduction {
            val r = reduceAlarm(state, input, at(ms), 0, policy)
            state = r.state
            last = r
            allIntents += r.intents
            return r
        }

        fun assess(
            ms: Long,
            status: SafetyStatus,
            reason: ReasonCode,
            reasons: Set<ReasonCode> = setOf(reason),
            device: DeviceId = dev,
            sessionId: SessionId? = session,
            canReduce: Boolean = false,
            events: List<SessionEvent> = emptyList(),
            local: LocalAlarmView = LocalAlarmView.NOT_CURRENT,
        ): AlarmReduction {
            revision += 1
            val a = SafetyAssessment(
                deviceId = device, revision = revision, status = status, primaryReason = reason, reasons = reasons,
                localAlarm = local, localAlarmRecordId = null, primaryCanReduceRisk = canReduce,
                evidenceIds = emptySet(), sessionId = sessionId, monitoringClass = MonitoringClass.OCCUPANCY,
                maturity = MaturityLevel.SIMULATED, evaluatedAt = at(ms),
            )
            return feed(ms, AlarmInput.AssessmentChanged(a, events))
        }

        fun started(ms: Long, device: DeviceId = dev, id: SessionId = session) =
            assess(
                ms, SafetyStatus.MONITORING, ReasonCode.OCCUPANCY_OBSERVED,
                setOf(ReasonCode.OCCUPANCY_OBSERVED, ReasonCode.SESSION_STARTED), device, id,
                events = listOf(SessionEvent.Started(device, id, at(ms), org.opennest.core.api.SessionOrigin.EVIDENCE, null)),
            )

        fun linkLost(ms: Long) = assess(
            ms, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY,
        )

        fun tick(ms: Long) = feed(ms, AlarmInput.Tick)

        fun incidents() = state.incidents.values.sortedBy { it.id.value }

        fun only(family: RiskFamily) = state.incidents.values.single { it.family == family }
    }

    private fun List<AlarmIntent>.kinds(kind: IntentKind) = filter { it.kind == kind }
    private fun List<AlarmIntent>.channels(kind: IntentKind) = kinds(kind).map { it.channel }.toSet()

    @Test
    fun `ALM-T02 link lost with positive history opens a CRITICAL POSSIBLE_SEPARATION with visual and audible intents`() {
        val r = Run()
        r.started(0)
        val red = r.linkLost(1_000)
        val inc = r.only(RiskFamily.POSSIBLE_SEPARATION)
        assertEquals(AlarmLevel.CRITICAL, inc.level)
        assertEquals(IncidentLifecycle.ACTIVE, inc.lifecycle)
        val alerts = red.intents.kinds(IntentKind.ALERT)
        assertEquals(
            setOf(DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.IN_APP, DeliveryChannel.LOCAL_AUDIO, DeliveryChannel.VIBRATION),
            alerts.map { it.channel }.toSet(),
        )
        assertTrue(alerts.filter { it.channel == DeliveryChannel.LOCAL_AUDIO || it.channel == DeliveryChannel.VIBRATION }.all { it.continuous })
        assertTrue(alerts.filter { it.channel == DeliveryChannel.SYSTEM_NOTIFICATION }.none { it.continuous })
        assertTrue(alerts.all { it.idempotencyKey.startsWith("v1/I:${inc.id.value}/") })
    }

    @Test
    fun `ALM-T25 a session start emits exactly one SESSION_CONFIRMATION`() {
        val r = Run()
        val first = r.started(0)
        assertEquals(setOf(DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.VIBRATION), first.intents.channels(IntentKind.SESSION_CONFIRMATION))
        val again = r.assess(500, SafetyStatus.MONITORING, ReasonCode.OCCUPANCY_OBSERVED)
        assertTrue(again.intents.kinds(IntentKind.SESSION_CONFIRMATION).isEmpty())
    }

    @Test
    fun `ALM-T03 link lost without a session opens no incident`() {
        val r = Run()
        r.assess(
            0, SafetyStatus.NOT_MONITORING, ReasonCode.NO_ACTIVE_SESSION, sessionId = null,
        )
        assertTrue(r.state.incidents.isEmpty())
        assertTrue(r.allIntents.isEmpty())
    }

    @Test
    fun `ALM-T09 two identical assessments open one incident and emit nothing new`() {
        val r = Run()
        r.started(0)
        r.linkLost(1_000)
        val count = r.allIntents.size
        r.linkLost(1_500)
        assertEquals(1, r.state.incidents.values.count { it.family == RiskFamily.POSSIBLE_SEPARATION })
        assertTrue(r.allIntents.drop(count).kinds(IntentKind.ALERT).isEmpty())
    }

    @Test
    fun `ALM-T04 acknowledge stops audio and vibration but never resolves`() {
        val r = Run()
        r.started(0)
        r.linkLost(1_000)
        val inc = r.only(RiskFamily.POSSIBLE_SEPARATION)
        val red = r.feed(6_000, AlarmInput.UserAction(AlarmUserAction.Acknowledge(inc.id)))
        assertEquals(setOf(DeliveryChannel.LOCAL_AUDIO, DeliveryChannel.VIBRATION), red.intents.channels(IntentKind.ALERT_STOP))
        assertEquals(IncidentLifecycle.ACTIVE, r.only(RiskFamily.POSSIBLE_SEPARATION).lifecycle)
        assertNull(red.rejected)
    }

    @Test
    fun `example B acknowledge then rearm at ackHoldMs, critical-1 ten seconds later, EMERGENCY a minute after the rearm`() {
        val r = Run()
        r.started(0)
        r.linkLost(0)
        val inc = r.only(RiskFamily.POSSIBLE_SEPARATION)
        r.feed(5_000, AlarmInput.UserAction(AlarmUserAction.Acknowledge(inc.id)))
        r.tick(64_999)
        assertEquals(1L, r.only(RiskFamily.POSSIBLE_SEPARATION).actionRevision)
        val rearm = r.tick(65_000)
        val after = r.only(RiskFamily.POSSIBLE_SEPARATION)
        assertEquals(2L, after.actionRevision)
        assertNull(after.acknowledgement)
        assertEquals(setOf(DeliveryChannel.LOCAL_AUDIO, DeliveryChannel.VIBRATION), rearm.intents.kinds(IntentKind.ALERT).filter { it.continuous }.map { it.channel }.toSet())
        val c1 = r.tick(75_000)
        assertTrue(c1.intents.kinds(IntentKind.ALERT).any { it.channel == DeliveryChannel.LOCAL_AUDIO && it.intensity == AlertIntensity.HIGH })
        r.tick(124_999)
        assertEquals(AlarmLevel.CRITICAL, r.only(RiskFamily.POSSIBLE_SEPARATION).level)
        r.tick(125_000)
        assertEquals(AlarmLevel.EMERGENCY, r.only(RiskFamily.POSSIBLE_SEPARATION).level)
    }

    @Test
    fun `ALM-T07 ALM-T55 reconnection never resolves and only a risk-reducing reading reaches RESOLUTION_PENDING`() {
        val r = Run()
        r.started(0)
        r.linkLost(1_000)
        val notReducing = r.assess(2_000, SafetyStatus.MONITORING, ReasonCode.OCCUPANCY_OBSERVED, canReduce = false)
        assertEquals(IncidentLifecycle.ACTIVE, r.only(RiskFamily.POSSIBLE_SEPARATION).lifecycle)
        assertTrue(notReducing.intents.kinds(IntentKind.ALERT_STOP).isEmpty())
        val reducing = r.assess(3_000, SafetyStatus.MONITORING, ReasonCode.OCCUPANCY_OBSERVED, canReduce = true)
        assertEquals(IncidentLifecycle.RESOLUTION_PENDING, r.only(RiskFamily.POSSIBLE_SEPARATION).lifecycle)
        assertEquals(setOf(DeliveryChannel.LOCAL_AUDIO, DeliveryChannel.VIBRATION), reducing.intents.channels(IntentKind.ALERT_STOP))
    }

    @Test
    fun `ALM-T29 session ended empty resolves with EVIDENCE and stops every active channel`() {
        val r = Run()
        r.started(0)
        r.linkLost(1_000)
        r.assess(2_000, SafetyStatus.MONITORING, ReasonCode.OCCUPANCY_OBSERVED, canReduce = true)
        val red = r.assess(
            9_000, SafetyStatus.EMPTY_OBSERVED, ReasonCode.EMPTY_SEAT_OBSERVED, sessionId = null,
            events = listOf(SessionEvent.Ended(dev, session, r.at(9_000), ReasonCode.SESSION_ENDED_EMPTY)),
        )
        val inc = r.only(RiskFamily.POSSIBLE_SEPARATION)
        assertEquals(IncidentLifecycle.RESOLVED, inc.lifecycle)
        assertEquals(ResolutionKind.EVIDENCE, inc.resolution!!.kind)
        assertTrue(red.intents.kinds(IntentKind.ALERT_STOP).isNotEmpty())
    }

    @Test
    fun `ALM-T30 attestation resolves with USER_ATTESTATION`() {
        val r = Run()
        r.started(0)
        r.linkLost(1_000)
        r.feed(2_000, AlarmInput.UserAction(AlarmUserAction.ConfirmPhysicalCheck(dev)))
        val inc = r.only(RiskFamily.POSSIBLE_SEPARATION)
        assertEquals(IncidentLifecycle.RESOLVED, inc.lifecycle)
        assertEquals(ResolutionKind.USER_ATTESTATION, inc.resolution!!.kind)
    }

    @Test
    fun `ALM-T18 degraded warning is superseded, never resolved by evidence, when the separation opens`() {
        val r = Run()
        r.started(0)
        r.assess(1_000, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.RADIO_OFF)
        assertEquals(AlarmLevel.WARNING, r.only(RiskFamily.MONITORING_DEGRADED).level)
        r.linkLost(2_000)
        val degraded = r.only(RiskFamily.MONITORING_DEGRADED)
        assertEquals(IncidentLifecycle.RESOLVED, degraded.lifecycle)
        assertEquals(ResolutionKind.SUPERSEDED, degraded.resolution!!.kind)
        assertEquals(AlarmLevel.CRITICAL, r.only(RiskFamily.POSSIBLE_SEPARATION).level)
    }

    @Test
    fun `ALM-T20 critical intents precede warning intents in the outbox`() {
        val r = Run()
        r.started(0)
        val red = r.assess(
            1_000, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY,
            setOf(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, ReasonCode.BATTERY_LOW),
        )
        val levels = red.intents.kinds(IntentKind.ALERT).map { it.level }
        assertTrue(levels.isNotEmpty())
        assertEquals(levels.sortedByDescending { it.ordinal }, levels)
        assertEquals(1, r.state.incidents.values.count { it.family == RiskFamily.DEVICE_BATTERY_LOW })
    }

    @Test
    fun `ALM-T17 two devices keep isolated incidents and intents`() {
        val r = Run()
        r.started(0)
        r.started(0, dev2, SessionId("dev2:s1"))
        r.linkLost(1_000)
        assertEquals(1, r.state.incidents.values.count { it.deviceId == dev && it.family == RiskFamily.POSSIBLE_SEPARATION })
        assertTrue(r.state.incidents.values.none { it.deviceId == dev2 && it.family == RiskFamily.POSSIBLE_SEPARATION })
    }

    @Test
    fun `ALM-T13 a BLOCKED notification receipt opens ALERT_PATH_COMPROMISED and audio is still requested`() {
        val r = Run()
        r.started(0)
        val open = r.linkLost(1_000)
        val notification = open.intents.first { it.kind == IntentKind.ALERT && it.channel == DeliveryChannel.SYSTEM_NOTIFICATION }
        r.feed(1_100, AlarmInput.DeliveryResult(DeliveryReceipt(notification.idempotencyKey, DeliveryStatus.BLOCKED, "permission", r.at(1_100))))
        val path = r.only(RiskFamily.ALERT_PATH_COMPROMISED)
        assertTrue(DeliveryChannel.SYSTEM_NOTIFICATION in path.blockedChannels)
        assertEquals(IncidentLifecycle.ACTIVE, r.only(RiskFamily.POSSIBLE_SEPARATION).lifecycle)
        assertTrue(r.only(RiskFamily.POSSIBLE_SEPARATION).activeChannels.keys.containsAll(setOf(DeliveryChannel.LOCAL_AUDIO, DeliveryChannel.VIBRATION)))
    }

    @Test
    fun `ALM-T14 ACCEPTED_BY_PLATFORM is recorded and never means the user was alerted`() {
        val r = Run()
        r.started(0)
        val open = r.linkLost(1_000)
        val any = open.intents.first { it.kind == IntentKind.ALERT }
        r.feed(1_100, AlarmInput.DeliveryResult(DeliveryReceipt(any.idempotencyKey, DeliveryStatus.ACCEPTED_BY_PLATFORM, null, r.at(1_100))))
        assertEquals(DeliveryStatus.ACCEPTED_BY_PLATFORM, r.state.outbox.getValue(any.idempotencyKey).status)
        assertEquals(IncidentLifecycle.ACTIVE, r.only(RiskFamily.POSSIBLE_SEPARATION).lifecycle)
        assertNull(r.only(RiskFamily.POSSIBLE_SEPARATION).acknowledgement)
    }

    @Test
    fun `ALM-T51 a failed continuous audio alert is requested again after localAlertRetryMs`() {
        val r = Run()
        r.started(0)
        val open = r.linkLost(1_000)
        val audio = open.intents.first { it.kind == IntentKind.ALERT && it.channel == DeliveryChannel.LOCAL_AUDIO }
        r.feed(2_000, AlarmInput.DeliveryResult(DeliveryReceipt(audio.idempotencyKey, DeliveryStatus.FAILED, "ended", r.at(2_000))))
        val before = r.tick(6_999)
        assertTrue(before.intents.kinds(IntentKind.ALERT).none { it.channel == DeliveryChannel.LOCAL_AUDIO })
        val retry = r.tick(7_000)
        assertTrue(retry.intents.kinds(IntentKind.ALERT).any { it.channel == DeliveryChannel.LOCAL_AUDIO && it.continuous })
    }

    @Test
    fun `example C ALM-T15 ALM-T16 crash keeps the incident and rearms with the first critical steps only until a non transient assessment`() {
        val r = Run()
        r.started(0)
        r.linkLost(1_000)
        val inc = r.only(RiskFamily.POSSIBLE_SEPARATION)
        val rec = r.feed(45_000, AlarmInput.RuntimeRecovered(RecoveryGap(TerminationCause.CRASH, null)))
        val after = r.only(RiskFamily.POSSIBLE_SEPARATION)
        assertNotEquals(IncidentLifecycle.RESOLVED, after.lifecycle)
        assertEquals(inc.actionRevision + 1, after.actionRevision)
        assertTrue(rec.intents.kinds(IntentKind.ALERT).any { it.channel == DeliveryChannel.LOCAL_AUDIO })
        // dopo 10 s e oltre `emergencyAfterMs` ancora in attesa di una valutazione non transitoria: nessun critical-1 né EMERGENCY
        val blocked = r.tick(120_000)
        assertEquals(AlarmLevel.CRITICAL, r.only(RiskFamily.POSSIBLE_SEPARATION).level)
        assertTrue(blocked.intents.kinds(IntentKind.ALERT).none { it.intensity == AlertIntensity.HIGH })
        // valutazione non transitoria: gli step ripartono
        r.linkLost(121_000)
        val later = r.tick(135_000)
        assertTrue(
            later.intents.kinds(IntentKind.ALERT).any { it.intensity == AlertIntensity.HIGH } ||
                r.only(RiskFamily.POSSIBLE_SEPARATION).executedSteps.contains("critical-1"),
        )
    }

    @Test
    fun `ALM-T34 transient assessments open nothing and leave the lifecycle unchanged`() {
        val r = Run()
        r.started(0)
        r.assess(1_000, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.LINK_INTERRUPTED)
        assertTrue(r.state.incidents.isEmpty())
        r.linkLost(2_000)
        val before = r.only(RiskFamily.POSSIBLE_SEPARATION)
        r.assess(3_000, SafetyStatus.ATTENTION_REQUIRED, ReasonCode.SYNC_PENDING)
        assertEquals(before.lifecycle, r.only(RiskFamily.POSSIBLE_SEPARATION).lifecycle)
    }

    @Test
    fun `invariant - a critical incident never becomes RESOLVED over time without evidence or attestation`() {
        val r = Run()
        r.started(0)
        r.linkLost(1_000)
        val inc = r.only(RiskFamily.POSSIBLE_SEPARATION)
        r.feed(2_000, AlarmInput.UserAction(AlarmUserAction.Acknowledge(inc.id)))
        for (t in 3_000L..600_000L step 1_000L) {
            r.tick(t)
            assertNotEquals(IncidentLifecycle.RESOLVED, r.only(RiskFamily.POSSIBLE_SEPARATION).lifecycle, "t=$t")
        }
        assertFalse(r.state.incidents.values.any { it.family == RiskFamily.POSSIBLE_SEPARATION && it.level < AlarmLevel.CRITICAL })
    }

    @Test
    fun `an identical idempotency key is never emitted twice`() {
        val r = Run()
        r.started(0)
        r.linkLost(1_000)
        for (t in 2_000L..300_000L step 1_000L) r.tick(t)
        val keys = r.allIntents.map { it.idempotencyKey }
        assertEquals(keys.size, keys.toSet().size)
    }

    @Test
    fun `a device removed and associated again never reuses an incident id or idempotency keys`() {
        val r = Run()
        r.started(0)
        r.linkLost(1_000)
        val firstKeys = r.allIntents.map { it.idempotencyKey }.toSet()
        r.feed(2_000, AlarmInput.DeviceRemoved(dev))
        r.started(10_000)
        val red = r.linkLost(11_000)
        val second = r.state.incidents.values.filter { it.family == RiskFamily.POSSIBLE_SEPARATION && it.lifecycle == IncidentLifecycle.ACTIVE }
        assertEquals(1, second.size)
        assertNotEquals(IncidentId("dev1:i1"), second.single().id)
        assertTrue(red.intents.kinds(IntentKind.ALERT).any { it.channel == DeliveryChannel.LOCAL_AUDIO })
        assertTrue(red.intents.none { it.idempotencyKey in firstKeys })
    }

    @Test
    fun `incident ids sort numerically so i2 precedes i10`() {
        val ids = listOf("dev1:i10", "dev1:i2", "dev1:i1", "phone:i3").map { IncidentId(it) }
        assertEquals(listOf("dev1:i1", "dev1:i2", "dev1:i10", "phone:i3"), ids.sortedWith(INCIDENT_ORDER).map { it.value })
    }

    @Test
    fun `incident ids are deterministic per device`() {
        val r = Run()
        r.started(0)
        r.linkLost(1_000)
        assertEquals(IncidentId("dev1:i1"), r.only(RiskFamily.POSSIBLE_SEPARATION).id)
    }
}
