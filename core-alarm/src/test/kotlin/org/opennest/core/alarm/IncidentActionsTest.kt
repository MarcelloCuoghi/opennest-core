package org.opennest.core.alarm

import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.IncidentId
import org.opennest.core.api.IntentKind
import org.opennest.core.api.LocalAlarmView
import org.opennest.core.api.PlatformCondition
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.SafetyStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IncidentActionsTest {
    private val i1 = incidentId(incidentDevice, 1)

    @Test
    fun `ALM-T04 acknowledge on critical stops audio and vibration only and resolves nothing`() {
        val s = incidentPossibleSeparationState()
        val step = incidentAction(s, AlarmUserAction.Acknowledge(i1), 5_000)
        val inc = step.state.incidents.getValue(i1)
        assertEquals(IncidentLifecycle.ACTIVE, inc.lifecycle)
        assertEquals(AlarmLevel.CRITICAL, inc.level)
        assertEquals(Acknowledgement(incidentAt(5_000), 6_000), inc.acknowledgement)
        val stop = step.emissions.single()
        assertEquals(IntentKind.ALERT_STOP, stop.kind)
        assertEquals(setOf(DeliveryChannel.LOCAL_AUDIO, DeliveryChannel.VIBRATION), stop.channels)
        assertNull(step.rejected)
        assertTrue(step.audit.any { it.kind == AlarmAuditKind.ACKNOWLEDGED })
        assertTrue(step.audit.none { it.kind == AlarmAuditKind.ATTESTED })
    }

    @Test
    fun `ALM-T04 acknowledge in RESOLUTION_PENDING only records the acknowledgement`() {
        val pending = incidentAssess(
            incidentPossibleSeparationState(),
            incidentAssessment(ReasonCode.OCCUPANCY_OBSERVED, status = SafetyStatus.MONITORING, canReduceRisk = true, revision = 2),
        ).state
        val step = incidentAction(pending, AlarmUserAction.Acknowledge(i1))
        assertTrue(step.emissions.isEmpty())
        assertEquals(IncidentLifecycle.RESOLUTION_PENDING, step.state.incidents.getValue(i1).lifecycle)
    }

    @Test
    fun `ALM-T43 acknowledge stops only that incident`() {
        var s = incidentPossibleSeparationState()
        s = incidentAssess(s, incidentAssessment(ReasonCode.HARDWARE_ALARM, localAlarm = LocalAlarmView.ACTIVE_CURRENT, revision = 2)).state
        val hw = s.incidentOf(RiskFamily.HARDWARE_ALARM).single()
        s = incidentWithActiveAlerts(s, hw.id)
        val step = incidentAction(s, AlarmUserAction.Acknowledge(i1))
        assertEquals(i1, step.emissions.single().incidentId)
        assertNull(step.state.incidents.getValue(hw.id).acknowledgement)
    }

    @Test
    fun `ALM-T04 acknowledge of unknown or resolved incident is rejected and audited`() {
        val unknown = incidentAction(AlarmState.EMPTY, AlarmUserAction.Acknowledge(IncidentId("x:i9")))
        assertEquals(AlarmRejectReason.UNKNOWN_INCIDENT, unknown.rejected)
        assertTrue(unknown.audit.single().let { it.kind == AlarmAuditKind.INPUT_REJECTED && it.rejected == AlarmRejectReason.UNKNOWN_INCIDENT })
        val resolved = applyDeviceRemoved(incidentPossibleSeparationState(), AlarmInput.DeviceRemoved(incidentDevice), incidentAt(1), 1, incidentPolicy).state
        val step = incidentAction(resolved, AlarmUserAction.Acknowledge(i1))
        assertEquals(AlarmRejectReason.ALREADY_RESOLVED, step.rejected)
        assertTrue(step.emissions.isEmpty())
        assertNull(step.state.incidents.getValue(i1).acknowledgement)
    }

    @Test
    fun `ALM-T05 and ALM-T06 snooze is not supported on critical or warning`() {
        val critical = incidentPossibleSeparationState()
        assertEquals(AlarmRejectReason.NOT_SUPPORTED, incidentAction(critical, AlarmUserAction.SnoozeWarning(i1, 60_000)).rejected)
        val warn = incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.RADIO_OFF)).state
        val step = incidentAction(warn, AlarmUserAction.SnoozeWarning(i1, 60_000))
        assertEquals(AlarmRejectReason.NOT_SUPPORTED, step.rejected)
        assertEquals(warn.incidents, step.state.incidents)
        assertEquals(AlarmRejectReason.UNKNOWN_INCIDENT, incidentAction(AlarmState.EMPTY, AlarmUserAction.SnoozeWarning(i1, 1)).rejected)
    }

    @Test
    fun `ALM-T30 attestation resolves with USER_ATTESTATION stops all channels and is audited as ATTESTED`() {
        val s = incidentPossibleSeparationState()
        val step = incidentAction(s, AlarmUserAction.ConfirmPhysicalCheck(incidentDevice), 9_000)
        val inc = step.state.incidents.getValue(i1)
        assertEquals(IncidentLifecycle.RESOLVED, inc.lifecycle)
        assertEquals(ResolutionKind.USER_ATTESTATION, inc.resolution?.kind)
        assertEquals(s.incidents.getValue(i1).activeChannels.keys, step.emissions.single().channels)
        assertEquals(IntentKind.ALERT_STOP, step.emissions.single().kind)
        assertTrue(step.audit.any { it.kind == AlarmAuditKind.ATTESTED && it.incidentId == i1 })
        assertTrue(step.audit.none { it.kind == AlarmAuditKind.ACKNOWLEDGED })
    }

    @Test
    fun `ALM-T38 attestation resolves clip pending after session end and sessionless hardware incidents but not battery`() {
        var s = incidentPossibleSeparationState()
        s = incidentAssess(
            s,
            incidentAssessment(ReasonCode.SESSION_ENDED_RESTRAINT_OPEN, setOf(ReasonCode.BATTERY_LOW, ReasonCode.HARDWARE_ALARM), SafetyStatus.EMPTY_OBSERVED, LocalAlarmView.ACTIVE_CURRENT, sessionId = null, revision = 2),
            listOf(incidentEnded(ReasonCode.SESSION_ENDED_RESTRAINT_OPEN)),
        ).state
        assertEquals(IncidentLifecycle.RESOLUTION_PENDING, s.incidentOf(RiskFamily.POSSIBLE_SEPARATION).single().lifecycle)
        assertNotNull(s.incidentOf(RiskFamily.HARDWARE_ALARM).single().let { assertNull(it.sessionId); it })
        val step = incidentAction(s, AlarmUserAction.ConfirmPhysicalCheck(incidentDevice))
        assertEquals(ResolutionKind.USER_ATTESTATION, step.state.incidentOf(RiskFamily.POSSIBLE_SEPARATION).single().resolution?.kind)
        assertEquals(ResolutionKind.USER_ATTESTATION, step.state.incidentOf(RiskFamily.HARDWARE_ALARM).single().resolution?.kind)
        // Batteria scarica: esclusa dall'attestazione.
        assertEquals(IncidentLifecycle.ACTIVE, step.state.incidentOf(RiskFamily.DEVICE_BATTERY_LOW).single().lifecycle)
    }

    @Test
    fun `ALM-T38 attestation also resolves monitoring degraded of the device but not another device`() {
        var s = incidentAssess(AlarmState.EMPTY, incidentAssessment(ReasonCode.RADIO_OFF)).state
        s = incidentAssess(s, incidentAssessment(ReasonCode.LINK_LOST_WITH_POSITIVE_HISTORY, device = incidentDevice2)).state
        val step = incidentAction(s, AlarmUserAction.ConfirmPhysicalCheck(incidentDevice))
        assertEquals(ResolutionKind.USER_ATTESTATION, step.state.incidentOf(RiskFamily.MONITORING_DEGRADED).single().resolution?.kind)
        assertEquals(IncidentLifecycle.ACTIVE, step.state.incidentOf(RiskFamily.POSSIBLE_SEPARATION, incidentDevice2).single().lifecycle)
    }

    @Test
    fun `ALM-T40 attested hardware alarm does not reopen until a current inactive assessment clears the mark`() {
        val active = incidentAssessment(ReasonCode.HARDWARE_ALARM, localAlarm = LocalAlarmView.ACTIVE_CURRENT, sessionId = null)
        val open = incidentAssess(AlarmState.EMPTY, active).state
        val attested = incidentAction(open, AlarmUserAction.ConfirmPhysicalCheck(incidentDevice)).state
        assertTrue(attested.devices.getValue(incidentDevice).localAlarmAttested)
        // Heartbeat e riletture con allarme ancora attivo: nessun nuovo incidente.
        val heartbeat = incidentAssess(attested, active.copy(revision = 2), ms = 1000).state
        val reread = incidentAssess(heartbeat, active.copy(revision = 3), ms = 2000).state
        assertEquals(1, reread.incidents.size)
        assertTrue(reread.incidents.values.single().lifecycle == IncidentLifecycle.RESOLVED)
        // Allarme non attivo: la marcatura si toglie, nessun incidente.
        val inactive = incidentAssess(reread, active.copy(revision = 4, localAlarm = LocalAlarmView.INACTIVE_CURRENT, primaryReason = ReasonCode.NO_ACTIVE_SESSION), ms = 3000).state
        assertTrue(!inactive.devices.getValue(incidentDevice).localAlarmAttested)
        assertEquals(1, inactive.incidents.size)
        // Di nuovo attivo: nuovo incidente.
        val again = incidentAssess(inactive, active.copy(revision = 5), ms = 4000).state
        assertEquals(2, again.incidents.size)
        assertEquals(IncidentLifecycle.ACTIVE, again.incidents.getValue(incidentId(incidentDevice, 2)).lifecycle)
    }

    @Test
    fun `ALM-T30 attestation of an unknown device is rejected without effects`() {
        val step = incidentAction(AlarmState.EMPTY, AlarmUserAction.ConfirmPhysicalCheck(incidentDevice))
        assertEquals(AlarmRejectReason.UNKNOWN_INCIDENT, step.rejected)
        assertEquals(AlarmState.EMPTY, step.state)
    }

    // --- ALERT_PATH_COMPROMISED ---

    private fun inSession(): AlarmState = incidentAssess(
        AlarmState.EMPTY, incidentAssessment(ReasonCode.OCCUPANCY_OBSERVED, status = SafetyStatus.MONITORING), listOf(incidentStarted()),
    ).state

    private fun platform(s: AlarmState, vararg c: PlatformCondition, ms: Long = 0) =
        applyPlatformChanged(s, AlarmInput.PlatformChanged(c.toSet()), incidentAt(ms), ms, incidentPolicy)

    @Test
    fun `ALM-T46 alert path condition with devices in session opens a single phone incident`() {
        var s = incidentAssess(inSession(), incidentAssessment(ReasonCode.OCCUPANCY_OBSERVED, status = SafetyStatus.MONITORING, device = incidentDevice2, sessionId = incidentSession2), listOf(incidentStarted(incidentSession2, incidentDevice2))).state
        s = platform(s, PlatformCondition.ALERT_CHANNEL_BLOCKED).state
        s = platform(s, PlatformCondition.ALERT_CHANNEL_BLOCKED, PlatformCondition.ALERT_PERMISSION_MISSING, ms = 10).state
        val path = s.incidents.values.single { it.family == RiskFamily.ALERT_PATH_COMPROMISED }
        assertEquals(IncidentId("phone:i1"), path.id)
        assertNull(path.deviceId)
        assertEquals(AlarmLevel.WARNING, path.level)
        assertEquals(2, s.nextPhoneIncidentNumber)
    }

    @Test
    fun `ALM-T46 alert path condition without devices in session opens nothing`() {
        assertTrue(platform(AlarmState.EMPTY, PlatformCondition.ALERT_PERMISSION_MISSING).state.incidents.isEmpty())
        // RADIO_OFF non e' una condizione del percorso d'avviso.
        assertTrue(platform(inSession(), PlatformCondition.RADIO_OFF).state.incidents.isEmpty())
    }

    @Test
    fun `ALM-T57 blocked receipt opens alert path out of session and for a session confirmation`() {
        val out = applyPathEvent(AlarmState.EMPTY, PathEvent.Failed(DeliveryChannel.SYSTEM_NOTIFICATION, RiskFamily.DEVICE_BATTERY_LOW), incidentAt(1), 1, incidentPolicy)
        val path = out.state.incidents.values.single()
        assertEquals(RiskFamily.ALERT_PATH_COMPROMISED, path.family)
        assertEquals(setOf(DeliveryChannel.SYSTEM_NOTIFICATION), path.blockedChannels)
        val conf = applyPathEvent(AlarmState.EMPTY, PathEvent.Failed(DeliveryChannel.VIBRATION, null), incidentAt(1), 1, incidentPolicy)
        assertEquals(1, conf.state.incidents.size)
    }

    @Test
    fun `ALM-T50 failed audio receipt adds the channel to blockedChannels and leaves the critical incident active`() {
        val s = incidentPossibleSeparationState()
        val step = applyPathEvent(s, PathEvent.Failed(DeliveryChannel.LOCAL_AUDIO, RiskFamily.POSSIBLE_SEPARATION), incidentAt(5), 5, incidentPolicy)
        assertEquals(IncidentLifecycle.ACTIVE, step.state.incidents.getValue(i1).lifecycle)
        val path = step.state.incidents.values.single { it.family == RiskFamily.ALERT_PATH_COMPROMISED }
        assertEquals(setOf(DeliveryChannel.LOCAL_AUDIO), path.blockedChannels)
        // Un secondo canale bloccato aggiorna lo stesso incidente.
        val more = applyPathEvent(step.state, PathEvent.Failed(DeliveryChannel.IN_APP, RiskFamily.POSSIBLE_SEPARATION), incidentAt(6), 6, incidentPolicy)
        assertEquals(1, more.state.incidents.values.count { it.family == RiskFamily.ALERT_PATH_COMPROMISED })
    }

    @Test
    fun `ALM-T47 failure of an alert path intent has no effect and acceptance after conditions clear resolves`() {
        var s = platform(inSession(), PlatformCondition.ALERT_CHANNEL_BLOCKED).state
        s = applyPathEvent(s, PathEvent.Failed(DeliveryChannel.SYSTEM_NOTIFICATION, RiskFamily.DEVICE_BATTERY_LOW), incidentAt(1), 1, incidentPolicy).state
        val before = s
        val recursive = applyPathEvent(s, PathEvent.Failed(DeliveryChannel.IN_APP, RiskFamily.ALERT_PATH_COMPROMISED), incidentAt(2), 2, incidentPolicy)
        assertEquals(before, recursive.state)
        // Condizioni rimosse ma canale ancora bloccato e dispositivo in sessione: non risolve.
        s = platform(s, ms = 3).state
        assertEquals(IncidentLifecycle.ACTIVE, s.incidents.values.single { it.family == RiskFamily.ALERT_PATH_COMPROMISED }.lifecycle)
        val accepted = applyPathEvent(s, PathEvent.Accepted(DeliveryChannel.SYSTEM_NOTIFICATION), incidentAt(4), 4, incidentPolicy)
        val path = accepted.state.incidents.values.single { it.family == RiskFamily.ALERT_PATH_COMPROMISED }
        assertEquals(ResolutionKind.EVIDENCE, path.resolution?.kind)
        assertEquals(1, accepted.state.incidents.values.count { it.family == RiskFamily.ALERT_PATH_COMPROMISED })
    }

    @Test
    fun `ALM-T47 acceptance with a condition still present does not resolve the alert path`() {
        var s = platform(inSession(), PlatformCondition.ALERT_CHANNEL_BLOCKED).state
        s = applyPathEvent(s, PathEvent.Failed(DeliveryChannel.SYSTEM_NOTIFICATION, null), incidentAt(1), 1, incidentPolicy).state
        val accepted = applyPathEvent(s, PathEvent.Accepted(DeliveryChannel.SYSTEM_NOTIFICATION), incidentAt(2), 2, incidentPolicy).state
        val path = accepted.incidents.values.single { it.family == RiskFamily.ALERT_PATH_COMPROMISED }
        assertEquals(IncidentLifecycle.ACTIVE, path.lifecycle)
        assertEquals(emptySet(), path.blockedChannels)
    }

    @Test
    fun `ALM-T47 conditions cleared with no device in session resolve the alert path even with blocked channels`() {
        var s = applyPathEvent(AlarmState.EMPTY, PathEvent.Failed(DeliveryChannel.SYSTEM_NOTIFICATION, RiskFamily.DEVICE_BATTERY_LOW), incidentAt(1), 1, incidentPolicy).state
        s = platform(s, ms = 2).state
        assertEquals(ResolutionKind.EVIDENCE, s.incidents.values.single().resolution?.kind)
    }

    @Test
    fun `ALM-T47 acceptance on a channel that was not blocked changes nothing`() {
        val s = platform(inSession(), PlatformCondition.ALERT_CHANNEL_BLOCKED).state
        assertEquals(s, applyPathEvent(s, PathEvent.Accepted(DeliveryChannel.VIBRATION), incidentAt(1), 1, incidentPolicy).state)
        assertEquals(AlarmState.EMPTY, applyPathEvent(AlarmState.EMPTY, PathEvent.Accepted(DeliveryChannel.VIBRATION), incidentAt(1), 1, incidentPolicy).state)
    }
}
