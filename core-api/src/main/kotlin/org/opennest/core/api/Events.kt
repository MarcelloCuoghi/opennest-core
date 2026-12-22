package org.opennest.core.api

/** Eventi prodotti dall'adattatore (protocollo). Mai eventi di collegamento (INV-011). */
sealed interface AdapterEvent {
    data class Observation(val data: DeviceObservation) : AdapterEvent

    data class CapabilityChanged(
        val deviceId: DeviceId,
        val signal: PhysicalSignal,
        val availability: RuntimeAvailability,
    ) : AdapterEvent

    data class Fault(
        val deviceId: DeviceId,
        val code: FaultCode,
        /** Vuoto = tutti i segnali del profilo. */
        val affectedSignals: Set<PhysicalSignal>,
        /** Solo diagnostico. */
        val recoverable: Boolean,
    ) : AdapterEvent
}

/** Eventi prodotti dal runtime di piattaforma (radio, connessione, permessi). */
sealed interface PlatformEvent {
    data class LinkChanged(
        val deviceId: DeviceId,
        val state: LinkState,
        /** Obbligatoria per `DISCONNECTED` e `UNAVAILABLE`; solo informativa. */
        val cause: LinkCause?,
        /** DEV-013: monotono per dispositivo, assegnato a ogni tentativo di connessione. */
        val connectionId: Long,
    ) : PlatformEvent

    /** Insieme completo delle condizioni presenti, non una differenza. */
    data class ConditionsChanged(val conditions: Set<PlatformCondition>) : PlatformEvent

    /** Contesto di viaggio del telefono, non del seggiolino. */
    data class MotionChanged(val motion: PhoneMotion) : PlatformEvent
}

/** Movimento del telefono: solo una categoria, mai coordinate né velocità. */
enum class PhoneMotion { VEHICLE_MOVING, STATIONARY, ON_FOOT, UNKNOWN }

enum class RuntimeAvailability { AVAILABLE, DEGRADED, UNAVAILABLE }

enum class LinkState { CONNECTING, CONNECTED, DISCONNECTED, UNAVAILABLE }

enum class LinkCause { REQUESTED, TIMEOUT, RADIO_OFF, PERMISSION_DENIED, DEVICE_ERROR, UNKNOWN }

enum class FaultCode { AUTH_FAILED, PROTOCOL_ERROR, SENSOR_ERROR, UNSUPPORTED_FIRMWARE, SYNC_FAILED, UNKNOWN }

enum class PlatformCondition {
    RADIO_OFF, TRANSPORT_PERMISSION_MISSING,
    ALERT_PERMISSION_MISSING, ALERT_CHANNEL_BLOCKED,
    BACKGROUND_EXECUTION_RESTRICTED,
}
