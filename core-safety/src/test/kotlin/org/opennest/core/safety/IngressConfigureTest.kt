package org.opennest.core.safety

import org.opennest.core.api.CapabilityAccess
import org.opennest.core.api.CapabilityDescriptor
import org.opennest.core.api.DeviceId
import org.opennest.core.api.LinkState
import org.opennest.core.api.LoadState
import org.opennest.core.api.MonitoringClass
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.SessionEvent
import org.opennest.core.api.SessionId
import org.opennest.core.api.SessionOrigin
import org.opennest.core.api.StateOnConnect
import org.opennest.core.api.UpdateMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IngressConfigureTest {
    private fun rejectedReason(result: IngressResult): RejectReason = assertIs<IngressResult.Rejected>(result).reason

    @Test
    fun `invalid profile is rejected SCHEMA and leaves the state untouched`() {
        val h = IngressHarness()
        val noPrimaryInCapabilities = ingressProfile(primary = PhysicalSignal.RESTRAINT_CLOSURE)
        assertEquals(RejectReason.SCHEMA, rejectedReason(h.configure(profile = noPrimaryInCapabilities)))
        val reserved = ingressProfile(
            extra = mapOf(PhysicalSignal.MOTION to ingressProfile().capabilities.getValue(PhysicalSignal.DEVICE_BATTERY)),
        )
        assertEquals(RejectReason.SCHEMA, rejectedReason(h.configure(profile = reserved)))
        val heartbeatWithoutInterval = ingressProfile(
            extra = mapOf(
                PhysicalSignal.DEVICE_SELF_TEST to CapabilityDescriptor(
                    CapabilityAccess.READABLE,
                    ingressProfile().capabilities.getValue(PhysicalSignal.SEAT_OCCUPANCY).semantics.copy(heartbeatIntervalMs = null),
                ),
            ),
        )
        assertEquals(RejectReason.SCHEMA, rejectedReason(h.configure(profile = heartbeatWithoutInterval)))
        val heartbeatOnlyOnChange = ingressProfile(
            extra = mapOf(
                PhysicalSignal.DEVICE_SELF_TEST to CapabilityDescriptor(
                    CapabilityAccess.READABLE,
                    ingressProfile().capabilities.getValue(PhysicalSignal.DEVICE_BATTERY).semantics
                        .copy(stateOnConnect = StateOnConnect.HEARTBEAT_ONLY, updateMode = UpdateMode.ON_CHANGE),
                ),
            ),
        )
        assertEquals(RejectReason.SCHEMA, rejectedReason(h.configure(profile = heartbeatOnlyOnChange)))
        assertEquals(SafetyState.EMPTY, h.state)
        assertEquals(RejectReason.SCHEMA, rejectedReason(h.configure(id = DeviceId("phone"))))
        assertEquals(RejectReason.SCHEMA, rejectedReason(h.configure(id = DeviceId("bad id!"))))
    }

    @Test
    fun `temperature capability without a valid range is rejected SCHEMA`() {
        val h = IngressHarness()
        assertEquals(RejectReason.SCHEMA, rejectedReason(h.configure(profile = ingressProfile().copy(temperatureRangeCelsius = null))))
    }

    @Test
    fun `profile without a profile policy or heartbeat age is rejected POLICY_MISSING`() {
        val h = IngressHarness()
        val other = ingressProfile(profileId = org.opennest.core.api.ProfileId("ingress-other/1"))
        assertEquals(RejectReason.POLICY_MISSING, rejectedReason(h.configure(profile = other)))

        val noAge = IngressHarness(policy = ingressPolicy().let { p ->
            p.copy(byProfile = p.byProfile.mapValues { (_, v) -> v.copy(maxObservationAgeMs = emptyMap()) })
        })
        assertEquals(RejectReason.POLICY_MISSING, rejectedReason(noAge.configure()))

        // L'età massima deve superare l'intervallo dell'heartbeat (5 s).
        val tooShort = IngressHarness(policy = ingressPolicy().let { p ->
            p.copy(byProfile = p.byProfile.mapValues { (_, v) -> v.copy(maxObservationAgeMs = mapOf(PhysicalSignal.SEAT_OCCUPANCY to 5_000L)) })
        })
        assertEquals(RejectReason.POLICY_MISSING, rejectedReason(tooShort.configure()))

        val zeroTolerance = IngressHarness(policy = ingressPolicy().copy(coTravelMinMs = 0))
        assertEquals(RejectReason.POLICY_MISSING, rejectedReason(zeroTolerance.configure()))
        assertEquals(SafetyState.EMPTY, zeroTolerance.state)
    }

    @Test
    fun `OBS-T19 unsupported firmware yields RESEARCH_ONLY and no session`() {
        val h = IngressHarness()
        val result = assertIs<IngressResult.Accepted>(h.configure(firmwareSupported = false))
        assertEquals(MonitoringClass.RESEARCH_ONLY, h.device().config.monitoringClass)
        assertNull(h.device().session)
        assertTrue(result.sessionEvents.isEmpty())
    }

    @Test
    fun `reconfiguration keeps session and link, recomputes class and does not close the session`() {
        val h = IngressHarness()
        h.connectedDevice(ingressAt(0))
        h.openSession(ingressAt(0))
        assertEquals(MonitoringClass.OCCUPANCY, h.device().config.monitoringClass)
        val result = assertIs<IngressResult.Accepted>(h.configure(firmwareSupported = false, at = ingressAt(100)))
        assertEquals(MonitoringClass.RESEARCH_ONLY, h.device().config.monitoringClass)
        assertNotNull(h.device().session)
        assertEquals(LinkState.CONNECTED, h.device().link.state)
        assertTrue(result.sessionEvents.isEmpty())
    }

    @Test
    fun `OBS-T55 profile change opens primaryGap at the Configure instant`() {
        val h = IngressHarness()
        h.connectedDevice(ingressAt(0))
        h.openSession(ingressAt(0))
        h.observation(ingressLoad(), 1, ingressAt(100))
        assertNull(h.device().primaryGap)
        h.configure(profile = ingressProfile(profileId = ingressProfileId2), at = ingressAt(5_000))
        assertEquals(PrimaryGap(ingressAt(5_000), ingressAt(13_000)), h.device().primaryGap)
        // Un record UNKNOWN sul nuovo profilo non chiude il gap: il primario resta inutilizzabile.
        h.observation(ingressLoad(LoadState.UNKNOWN), 2, ingressAt(6_000), epoch = "e1")
        assertEquals(PrimaryGap(ingressAt(5_000), ingressAt(13_000)), h.device().primaryGap)
    }

    @Test
    fun `OBS-T45 disabling or removing with an open session needs the risk review`() {
        val h = IngressHarness()
        h.connectedDevice(ingressAt(0))
        h.openSession(ingressAt(0))
        h.rejected(
            SafetyInput.Configure(ingressDevice, ingressProfile(), false, true, false, false, ingressAt(10)),
            ingressAt(10), RejectReason.RISK_REVIEW_REQUIRED,
        )
        h.rejected(
            SafetyInput.Configure(ingressDevice, null, false, true, false, false, ingressAt(10)),
            ingressAt(10), RejectReason.RISK_REVIEW_REQUIRED,
        )
        assertNotNull(h.device().session)
    }

    @Test
    fun `OBS-T34 confirmed disabling ends the session with MONITORING_DISABLED`() {
        val h = IngressHarness()
        h.connectedDevice(ingressAt(0))
        h.openSession(ingressAt(0))
        val result = assertIs<IngressResult.Accepted>(h.configure(enabled = false, review = true, at = ingressAt(50)))
        assertNull(h.device().session)
        assertNull(h.device().primaryGap)
        val ended = assertIs<SessionEvent.Ended>(result.sessionEvents.single())
        assertEquals(ReasonCode.MONITORING_DISABLED, ended.reason)
        assertEquals(SessionId("ingress-dev-1:s1"), ended.sessionId)
        assertEquals(ingressAt(50), ended.at)
    }

    @Test
    fun `disabling without a session needs no review`() {
        val h = IngressHarness()
        h.connectedDevice(ingressAt(0))
        val result = assertIs<IngressResult.Accepted>(h.configure(enabled = false, at = ingressAt(10)))
        assertTrue(result.sessionEvents.isEmpty())
        assertEquals(false, h.device().config.monitoringEnabled)
    }

    @Test
    fun `OBS-T56 removal retires the device id and a later Configure is rejected DEVICE_RETIRED`() {
        val h = IngressHarness()
        h.connectedDevice(ingressAt(0))
        h.openSession(ingressAt(0))
        val removal = assertIs<IngressResult.Accepted>(h.configure(profile = null, review = true, at = ingressAt(10)))
        assertEquals(listOf(ingressDevice), removal.removedDevices)
        assertEquals(ReasonCode.MONITORING_DISABLED, assertIs<SessionEvent.Ended>(removal.sessionEvents.single()).reason)
        assertTrue(h.state.devices.isEmpty())
        assertEquals(setOf(ingressDevice), h.state.retiredDevices)
        h.rejected(
            SafetyInput.Configure(ingressDevice, ingressProfile(), true, true, false, false, ingressAt(20)),
            ingressAt(20), RejectReason.DEVICE_RETIRED,
        )
    }

    @Test
    fun `removal of an unknown device is rejected UNKNOWN_DEVICE`() {
        val h = IngressHarness()
        assertEquals(RejectReason.UNKNOWN_DEVICE, rejectedReason(h.configure(profile = null)))
    }

    @Test
    fun `OBS-T49 stateLost creates a presumed STATE_LOSS session in recovery grace`() {
        val h = IngressHarness()
        val result = assertIs<IngressResult.Accepted>(h.configure(stateLost = true, at = ingressAt(1_000)))
        val session = assertNotNull(h.device().session)
        assertEquals(SessionOrigin.STATE_LOSS, session.origin)
        assertNull(session.lastPositive)
        assertEquals(GraceOrigin.RECOVERY, h.device().link.graceOrigin)
        assertEquals(PrimaryGap(ingressAt(1_000), ingressAt(16_000)), h.device().primaryGap)
        val started = assertIs<SessionEvent.Started>(result.sessionEvents.single())
        assertEquals(SessionOrigin.STATE_LOSS, started.origin)
        assertNull(started.recordId)
        assertEquals(session.sessionId, started.sessionId)
    }

    @Test
    fun `stateLost creates no session when disabled`() {
        val h = IngressHarness()
        val result = assertIs<IngressResult.Accepted>(h.configure(stateLost = true, enabled = false))
        assertNull(h.device().session)
        assertTrue(result.sessionEvents.isEmpty())
    }

    @Test
    fun `OBS-T49 stateLost presumes a session also for an enabled device that is not eligible`() {
        val h = IngressHarness()
        h.configure(stateLost = true, firmwareSupported = false)
        assertEquals(SessionOrigin.STATE_LOSS, assertNotNull(h.device().session).origin)
    }

    @Test
    fun `OBS-T27 attestation with a lost link ends the session`() {
        val h = IngressHarness()
        h.connectedDevice(ingressAt(0))
        h.openSession(ingressAt(0))
        h.observation(ingressLoad(), 1, ingressAt(100))
        h.link(LinkState.DISCONNECTED, 1, ingressAt(200))
        val result = h.accepted(SafetyInput.Attestation(ingressDevice, ingressAt(300)), ingressAt(300))
        assertNull(h.device().session)
        val ended = assertIs<SessionEvent.Ended>(result.sessionEvents.single())
        assertEquals(ReasonCode.SESSION_ENDED_BY_ATTESTATION, ended.reason)
        assertNull(h.device().primaryGap)
    }

    @Test
    fun `OBS-T28 attestation with a current positive primary keeps the session open`() {
        val h = IngressHarness()
        h.connectedDevice(ingressAt(0))
        h.openSession(ingressAt(0))
        h.observation(ingressLoad(), 1, ingressAt(100))
        val result = h.accepted(SafetyInput.Attestation(ingressDevice, ingressAt(200)), ingressAt(200))
        assertNotNull(h.device().session)
        assertTrue(result.sessionEvents.isEmpty())
    }

    @Test
    fun `attestation with a current UNKNOWN primary ends the session, without session it changes nothing`() {
        val h = IngressHarness()
        h.connectedDevice(ingressAt(0))
        h.openSession(ingressAt(0))
        h.observation(ingressLoad(LoadState.UNKNOWN), 1, ingressAt(100))
        h.accepted(SafetyInput.Attestation(ingressDevice, ingressAt(200)), ingressAt(200))
        assertNull(h.device().session)

        val before = h.state
        val noSession = h.accepted(SafetyInput.Attestation(ingressDevice, ingressAt(300)), ingressAt(300))
        assertTrue(noSession.sessionEvents.isEmpty())
        assertEquals(before.devices, h.state.devices)
    }

    @Test
    fun `attestation of an unknown device is rejected UNKNOWN_DEVICE`() {
        val h = IngressHarness()
        h.rejected(SafetyInput.Attestation(ingressDevice, ingressAt(0)), ingressAt(0), RejectReason.UNKNOWN_DEVICE)
    }
}
