package org.opennest.adapters.simulator

import org.opennest.core.api.AdapterId
import org.opennest.core.api.AddressRotation
import org.opennest.core.api.CapabilityAccess
import org.opennest.core.api.CapabilityDescriptor
import org.opennest.core.api.DeviceProfile
import org.opennest.core.api.MaturityLevel
import org.opennest.core.api.ObservationSemantics
import org.opennest.core.api.OrderingGuarantee
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.ProfileId
import org.opennest.core.api.StateOnConnect
import org.opennest.core.api.Transport
import org.opennest.core.api.TransportRequirements
import org.opennest.core.api.UpdateMode

val SIMULATOR_ADAPTER_ID: AdapterId = AdapterId("simulator")

/** Semantica del segnale primario di un profilo simulato. [name] distingue modello e `ProfileId`. */
data class SimulatorVariant(
    val name: String,
    val updateMode: UpdateMode,
    val stateOnConnect: StateOnConnect,
    /** Valore di laboratorio; obbligatorio con `HEARTBEAT` (RFC-002 §4.1). */
    val heartbeatIntervalMs: Long? = null,
    val ordering: OrderingGuarantee = OrderingGuarantee.DEVICE_SEQUENCE,
    /** DEV-012: `false` finché non è provato al gate G0, anche per il simulatore. */
    val connectSampleFresh: Boolean = false,
)

/** Profili `SIMULATED` (RFC-002 §4): mai operativi, da mostrare sempre come «simulazione». */
object SimulatorProfiles {
    /** Varianti pronte all'uso. [heartbeatIntervalMs] è un valore di laboratorio scelto da chi chiama. */
    fun standardVariants(heartbeatIntervalMs: Long): List<SimulatorVariant> = listOf(
        SimulatorVariant("change-read", UpdateMode.ON_CHANGE, StateOnConnect.READ_AVAILABLE),
        SimulatorVariant("change-subscribe", UpdateMode.ON_CHANGE, StateOnConnect.SENT_ON_SUBSCRIBE),
        SimulatorVariant("change-nostate", UpdateMode.ON_CHANGE, StateOnConnect.NOT_AVAILABLE),
        SimulatorVariant("heartbeat-read", UpdateMode.HEARTBEAT, StateOnConnect.READ_AVAILABLE, heartbeatIntervalMs),
        SimulatorVariant("heartbeat-only", UpdateMode.HEARTBEAT, StateOnConnect.HEARTBEAT_ONLY, heartbeatIntervalMs),
        SimulatorVariant("on-demand", UpdateMode.READ_ON_DEMAND, StateOnConnect.READ_AVAILABLE),
    )

    /** Cuscino a pressione: `SEAT_OCCUPANCY` primario. */
    fun pad(variant: SimulatorVariant): DeviceProfile = profile("pad", PhysicalSignal.SEAT_OCCUPANCY, variant)

    /** Clip: `RESTRAINT_CLOSURE` primario; non dichiara né emette mai `SEAT_OCCUPANCY`. */
    fun clip(variant: SimulatorVariant): DeviceProfile = profile("clip", PhysicalSignal.RESTRAINT_CLOSURE, variant)

    private fun profile(kind: String, primary: PhysicalSignal, variant: SimulatorVariant): DeviceProfile {
        // Batteria e allarme locale: sempre a ogni cambiamento e leggibili; stesso ordinamento del primario.
        val secondary = ObservationSemantics(
            updateMode = UpdateMode.ON_CHANGE,
            heartbeatIntervalMs = null,
            stateOnConnect = StateOnConnect.READ_AVAILABLE,
            ordering = variant.ordering,
            connectSampleFresh = variant.connectSampleFresh,
        )
        val primarySemantics = ObservationSemantics(
            updateMode = variant.updateMode,
            heartbeatIntervalMs = variant.heartbeatIntervalMs,
            stateOnConnect = variant.stateOnConnect,
            ordering = variant.ordering,
            connectSampleFresh = variant.connectSampleFresh,
        )
        return DeviceProfile(
            profileId = ProfileId("simulator-$kind-${variant.name}/1"),
            adapterId = SIMULATOR_ADAPTER_ID,
            adapterVersion = "1",
            manufacturer = "OpenNest",
            model = "simulator-$kind-${variant.name}",
            hardwareRevisions = setOf("sim-hw-1"),
            firmwareVersions = setOf("sim-fw-1"),
            transports = setOf(Transport.SIMULATED),
            transportRequirements = TransportRequirements(
                requiresBonding = false,
                addressRotation = AddressRotation.NONE,
                advertisesWhenIdle = true,
                maxConcurrentCentrals = 1,
                requiresContinuousConnection = true,
                livenessProbe = null, // nessun GATT da provare
            ),
            primarySignal = primary,
            capabilities = mapOf(
                primary to CapabilityDescriptor(CapabilityAccess.TESTED, primarySemantics),
                PhysicalSignal.DEVICE_BATTERY to CapabilityDescriptor(CapabilityAccess.TESTED, secondary),
                PhysicalSignal.DEVICE_LOCAL_ALARM to CapabilityDescriptor(CapabilityAccess.TESTED, secondary),
            ),
            temperatureRangeCelsius = null,
            maturity = MaturityLevel.SIMULATED,
            limitations = setOf("Dispositivo simulato: nessun sensore reale."),
        )
    }
}
