package org.opennest.core.api

import kotlin.test.Test
import kotlin.test.assertEquals

class MonitoringClassTest {
    private val semantics = ObservationSemantics(
        updateMode = UpdateMode.HEARTBEAT,
        heartbeatIntervalMs = 1_000,
        stateOnConnect = StateOnConnect.HEARTBEAT_ONLY,
        ordering = OrderingGuarantee.CONNECTION_ORDER,
        connectSampleFresh = false,
    )

    private fun profile(
        primary: PhysicalSignal? = PhysicalSignal.SEAT_OCCUPANCY,
        access: CapabilityAccess = CapabilityAccess.READABLE,
        semantics: ObservationSemantics = this.semantics,
        firmwareVersions: Set<String>? = setOf("1.0"),
    ) = DeviceProfile(
        profileId = ProfileId("test-pad/1"),
        adapterId = AdapterId("test"),
        adapterVersion = "0.0.0",
        manufacturer = "Test",
        model = "Pad",
        hardwareRevisions = null,
        firmwareVersions = firmwareVersions,
        transports = setOf(Transport.SIMULATED),
        transportRequirements = TransportRequirements(
            requiresBonding = null,
            addressRotation = AddressRotation.UNKNOWN,
            advertisesWhenIdle = null,
            maxConcurrentCentrals = null,
            requiresContinuousConnection = false,
            livenessProbe = null,
        ),
        primarySignal = primary,
        capabilities = primary?.let { mapOf(it to CapabilityDescriptor(access, semantics)) } ?: emptyMap(),
        temperatureRangeCelsius = null,
        maturity = MaturityLevel.SIMULATED,
    )

    @Test
    fun `CAP-07 primary signal only DECLARED is research only`() {
        val p = profile(access = CapabilityAccess.DECLARED)
        assertEquals(MonitoringClass.RESEARCH_ONLY, monitoringClass(p, firmwareSupported = true))
    }

    @Test
    fun `CAP-07 primary signal only DISCOVERED is research only`() {
        val p = profile(access = CapabilityAccess.DISCOVERED)
        assertEquals(MonitoringClass.RESEARCH_ONLY, monitoringClass(p, firmwareSupported = true))
    }

    @Test
    fun `CAP-13 state on connect NOT_AVAILABLE is research only`() {
        val p = profile(semantics = semantics.copy(stateOnConnect = StateOnConnect.NOT_AVAILABLE))
        assertEquals(MonitoringClass.RESEARCH_ONLY, monitoringClass(p, firmwareSupported = true))
    }

    @Test
    fun `CAP-19 primary with UNVERIFIED ordering is research only`() {
        val p = profile(semantics = semantics.copy(ordering = OrderingGuarantee.UNVERIFIED))
        assertEquals(MonitoringClass.RESEARCH_ONLY, monitoringClass(p, firmwareSupported = true))
    }

    @Test
    fun `CAP-10 unsupported firmware is research only`() {
        assertEquals(MonitoringClass.RESEARCH_ONLY, monitoringClass(profile(), firmwareSupported = false))
    }

    @Test
    fun `unidentified firmware is research only`() {
        val p = profile(firmwareVersions = null)
        assertEquals(MonitoringClass.RESEARCH_ONLY, monitoringClass(p, firmwareSupported = true))
    }

    @Test
    fun `profile without primary signal is research only`() {
        assertEquals(MonitoringClass.RESEARCH_ONLY, monitoringClass(profile(primary = null), firmwareSupported = true))
    }

    @Test
    fun `primary signal missing from capabilities is research only`() {
        val p = profile().copy(capabilities = emptyMap())
        assertEquals(MonitoringClass.RESEARCH_ONLY, monitoringClass(p, firmwareSupported = true))
    }

    @Test
    fun `battery as primary signal is research only`() {
        val p = profile(primary = PhysicalSignal.DEVICE_BATTERY)
        assertEquals(MonitoringClass.RESEARCH_ONLY, monitoringClass(p, firmwareSupported = true))
    }

    @Test
    fun `seat occupancy readable is OCCUPANCY`() {
        assertEquals(MonitoringClass.OCCUPANCY, monitoringClass(profile(), firmwareSupported = true))
    }

    @Test
    fun `restraint closure readable is RESTRAINT and never OCCUPANCY`() {
        val p = profile(primary = PhysicalSignal.RESTRAINT_CLOSURE, access = CapabilityAccess.TESTED)
        assertEquals(MonitoringClass.RESTRAINT, monitoringClass(p, firmwareSupported = true))
    }
}
