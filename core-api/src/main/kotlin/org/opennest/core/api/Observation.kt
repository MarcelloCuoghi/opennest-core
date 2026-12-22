package org.opennest.core.api

/** Valore tipizzato: il segnale si deriva dal tipo, non esistono osservazioni incoerenti (RFC-002 §5). */
sealed interface SignalValue {
    val signal: PhysicalSignal

    data class SeatLoad(val state: LoadState) : SignalValue {
        override val signal: PhysicalSignal get() = PhysicalSignal.SEAT_OCCUPANCY
    }

    data class Restraint(val state: ClosureState) : SignalValue {
        override val signal: PhysicalSignal get() = PhysicalSignal.RESTRAINT_CLOSURE
    }

    data class Battery(val low: Boolean, val percent: Int?) : SignalValue {
        override val signal: PhysicalSignal get() = PhysicalSignal.DEVICE_BATTERY
    }

    data class LocalAlarm(val active: Boolean) : SignalValue {
        override val signal: PhysicalSignal get() = PhysicalSignal.DEVICE_LOCAL_ALARM
    }

    data class SelfTest(val passed: Boolean) : SignalValue {
        override val signal: PhysicalSignal get() = PhysicalSignal.DEVICE_SELF_TEST
    }

    data class TemperatureCelsius(val value: Double) : SignalValue {
        override val signal: PhysicalSignal get() = PhysicalSignal.AMBIENT_TEMPERATURE
    }
}

/** `UNKNOWN` non si converte mai in `NO_LOAD` (DEV-004). */
enum class LoadState { LOAD_DETECTED, NO_LOAD, UNKNOWN }

enum class ClosureState { CLOSED, OPEN, UNKNOWN }

enum class ObservationQuality { DIRECT, INFERRED, DEGRADED }

/**
 * Osservazione prodotta da un adattatore. Identificativo, istante di ricezione, connessione e
 * sessione di boot li assegna il Core all'ingresso (DEV-003, DEV-007), non questo tipo.
 */
data class DeviceObservation(
    val deviceId: DeviceId,
    val value: SignalValue,
    val quality: ObservationQuality,
    /** Dal protocollo, se esiste; obbligatorio con `DEVICE_SEQUENCE`. */
    val deviceSequence: Long?,
    /** Cambia quando la sequenza del dispositivo può ripartire. */
    val deviceEpoch: String?,
    /** Unica per emissione del dispositivo, mai derivata dal solo contenuto. */
    val dedupKey: String?,
    /** Millisecondi, origine definita dal dispositivo; solo informativo. */
    val deviceTimestamp: Long?,
)
