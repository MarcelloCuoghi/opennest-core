package org.opennest.core.api

/** Generato da Nido a ogni associazione: mai il MAC, mai riusato. */
@JvmInline value class DeviceId(val value: String)

@JvmInline value class AdapterId(val value: String)

/** Es. `"simulator-pad/1"`. */
@JvmInline value class ProfileId(val value: String)

/**
 * Metadato statico e versionato dichiarato da un adattatore (RFC-002 §4).
 * La validazione di §4.1 spetta a `Configure` (RFC-003 §12), non a questo tipo.
 */
data class DeviceProfile(
    val profileId: ProfileId,
    val adapterId: AdapterId,
    val adapterVersion: String,
    val manufacturer: String,
    val model: String,
    /** `null` = non identificate. */
    val hardwareRevisions: Set<String>?,
    /** `null` = non identificate, quindi `RESEARCH_ONLY`. */
    val firmwareVersions: Set<String>?,
    val transports: Set<Transport>,
    val transportRequirements: TransportRequirements,
    /** `SEAT_OCCUPANCY` o `RESTRAINT_CLOSURE`; `null` = nessuno. */
    val primarySignal: PhysicalSignal?,
    val capabilities: Map<PhysicalSignal, CapabilityDescriptor>,
    /** Obbligatorio se `AMBIENT_TEMPERATURE` è tra le capacità. */
    val temperatureRangeCelsius: TemperatureRange?,
    val maturity: MaturityLevel,
    val limitations: Set<String> = emptySet(),
)

data class CapabilityDescriptor(
    val access: CapabilityAccess,
    val semantics: ObservationSemantics,
)

data class ObservationSemantics(
    val updateMode: UpdateMode,
    /** Obbligatorio se `updateMode = HEARTBEAT`. */
    val heartbeatIntervalMs: Long?,
    val stateOnConnect: StateOnConnect,
    val ordering: OrderingGuarantee,
    /** DEV-012: `false` finché non è provato al gate G0. */
    val connectSampleFresh: Boolean,
)

enum class UpdateMode { HEARTBEAT, ON_CHANGE, READ_ON_DEMAND }

enum class StateOnConnect { READ_AVAILABLE, SENT_ON_SUBSCRIBE, HEARTBEAT_ONLY, NOT_AVAILABLE }

enum class OrderingGuarantee { DEVICE_SEQUENCE, CONNECTION_ORDER, UNVERIFIED }

data class TemperatureRange(val minCelsius: Double, val maxCelsius: Double)

data class TransportRequirements(
    /** `null` = non verificato. */
    val requiresBonding: Boolean?,
    val addressRotation: AddressRotation,
    /** Il sensore è rilevabile anche a seduta vuota? `null` = non verificato. */
    val advertisesWhenIdle: Boolean?,
    /** Coesistenza con l'app originale. `null` = non verificato. */
    val maxConcurrentCentrals: Int?,
    val requiresContinuousConnection: Boolean,
    /**
     * Caratteristica da leggere per provare che la periferica risponde (RFC-005, AND-017); la lettura non ne cambia lo
     * stato. `null` = non verificata: un profilo `ON_CHANGE` senza una prova documentata non supera il G0 (RFC-002 §4).
     */
    val livenessProbe: CharacteristicRef?,
)

enum class AddressRotation { NONE, RESOLVABLE, NON_RESOLVABLE, UNKNOWN }
