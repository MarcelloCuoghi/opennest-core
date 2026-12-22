package org.opennest.adapters.simulator

import org.opennest.core.api.CharacteristicRef
import org.opennest.core.api.ClosureState
import org.opennest.core.api.ExperimentalGattApi
import org.opennest.core.api.FirmwareInfo
import org.opennest.core.api.LoadState
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.SignalValue
import java.nio.ByteBuffer

/** Contatore del dispositivo: riparte solo quando cambia [epoch]. */
internal data class FrameCounter(val epoch: Int, val sequence: Long)

internal sealed interface Frame {
    val counter: FrameCounter?

    data class Value(override val counter: FrameCounter?, val value: SignalValue) : Frame

    /** Il dispositivo dichiara guasto il sensore: nessun valore da interpretare. */
    data class SensorFault(override val counter: FrameCounter?) : Frame
}

/**
 * Protocollo sintetico, inventato per il simulatore e documentato nel README del modulo.
 * Non riproduce alcun prodotto reale. Una caratteristica per segnale, una trama per emissione.
 */
@ExperimentalGattApi
internal object SimulatorProtocol {
    const val SERVICE_UUID = "0e570000-51b0-4d0c-9a5e-0be27e57da7a"
    val INFO = CharacteristicRef(SERVICE_UUID, "0e570001-51b0-4d0c-9a5e-0be27e57da7a")

    private const val FORMAT_COUNTED = 1
    private const val FORMAT_PLAIN = 2
    private const val STATUS_OK = 0
    private const val STATUS_SENSOR_FAULT = 1
    private const val COUNTER_SIZE = 6
    private const val PERCENT_ABSENT = 0xFF
    private const val INFO_SEPARATOR = '|'

    fun characteristicOf(signal: PhysicalSignal): CharacteristicRef = CharacteristicRef(
        SERVICE_UUID,
        when (signal) {
            PhysicalSignal.SEAT_OCCUPANCY -> "0e570010-51b0-4d0c-9a5e-0be27e57da7a"
            PhysicalSignal.RESTRAINT_CLOSURE -> "0e570011-51b0-4d0c-9a5e-0be27e57da7a"
            PhysicalSignal.DEVICE_BATTERY -> "0e570012-51b0-4d0c-9a5e-0be27e57da7a"
            PhysicalSignal.DEVICE_LOCAL_ALARM -> "0e570013-51b0-4d0c-9a5e-0be27e57da7a"
            else -> throw IllegalArgumentException("segnale non previsto dal protocollo simulato: $signal")
        },
    )

    fun encodeInfo(info: FirmwareInfo): ByteArray =
        listOf(info.model, info.hardwareRevision, info.firmware)
            .joinToString(INFO_SEPARATOR.toString()) { it.orEmpty() }
            .toByteArray()

    /** `null` se il payload non è decodificabile; un campo vuoto diventa `null`. */
    fun decodeInfo(payload: ByteArray): FirmwareInfo? {
        val fields = payload.decodeToString().split(INFO_SEPARATOR).map { it.ifBlank { null } }
        return if (fields.size == 3) FirmwareInfo(fields[0], fields[1], fields[2]) else null
    }

    fun encode(frame: Frame): ByteArray {
        val counter = frame.counter
        val value = when (frame) {
            is Frame.SensorFault -> byteArrayOf()
            is Frame.Value -> encodeValue(frame.value)
        }
        val body = ByteBuffer.allocate(2 + (if (counter == null) 0 else COUNTER_SIZE) + value.size)
        body.put((if (counter == null) FORMAT_PLAIN else FORMAT_COUNTED).toByte())
        body.put((if (frame is Frame.SensorFault) STATUS_SENSOR_FAULT else STATUS_OK).toByte())
        if (counter != null) body.putShort(counter.epoch.toShort()).putInt(counter.sequence.toInt())
        body.put(value)
        return body.array() + checksum(body.array())
    }

    /**
     * Decodifica totale: `null` per qualunque trama non conforme (formato, lunghezza, controllo, codice
     * ignoto). [counted] viene dall'ordinamento del profilo: il formato inatteso non si interpreta.
     */
    fun decode(signal: PhysicalSignal, payload: ByteArray, counted: Boolean): Frame? {
        val headerSize = 2 + if (counted) COUNTER_SIZE else 0
        if (payload.size < headerSize + 1) return null
        val body = payload.copyOf(payload.size - 1)
        if (checksum(body) != payload.last()) return null
        val buffer = ByteBuffer.wrap(body)
        if (buffer.get().toInt() != (if (counted) FORMAT_COUNTED else FORMAT_PLAIN)) return null
        val status = buffer.get().toInt()
        val counter = if (counted) {
            FrameCounter(buffer.getShort().toInt() and 0xFFFF, buffer.getInt().toLong() and 0xFFFFFFFFL)
        } else {
            null
        }
        val value = body.drop(headerSize).map { it.toInt() and 0xFF }
        return when (status) {
            STATUS_OK -> decodeValue(signal, value)?.let { Frame.Value(counter, it) }
            STATUS_SENSOR_FAULT -> if (value.isEmpty()) Frame.SensorFault(counter) else null
            else -> null
        }
    }

    // Codice 0 = «stato non determinato» dichiarato dal dispositivo: diventa UNKNOWN, mai NO_LOAD (DEV-004).
    private fun encodeValue(value: SignalValue): ByteArray = when (value) {
        is SignalValue.SeatLoad -> bytes(
            when (value.state) {
                LoadState.UNKNOWN -> 0
                LoadState.NO_LOAD -> 1
                LoadState.LOAD_DETECTED -> 2
            },
        )
        is SignalValue.Restraint -> bytes(
            when (value.state) {
                ClosureState.UNKNOWN -> 0
                ClosureState.OPEN -> 1
                ClosureState.CLOSED -> 2
            },
        )
        is SignalValue.Battery -> bytes(if (value.low) 1 else 0, value.percent ?: PERCENT_ABSENT)
        is SignalValue.LocalAlarm -> bytes(if (value.active) 1 else 0)
        else -> throw IllegalArgumentException("valore non previsto dal protocollo simulato: ${value.signal}")
    }

    private fun decodeValue(signal: PhysicalSignal, value: List<Int>): SignalValue? = when (signal) {
        PhysicalSignal.SEAT_OCCUPANCY -> when (value.singleOrNull()) {
            0 -> LoadState.UNKNOWN
            1 -> LoadState.NO_LOAD
            2 -> LoadState.LOAD_DETECTED
            else -> null
        }?.let(SignalValue::SeatLoad)
        PhysicalSignal.RESTRAINT_CLOSURE -> when (value.singleOrNull()) {
            0 -> ClosureState.UNKNOWN
            1 -> ClosureState.OPEN
            2 -> ClosureState.CLOSED
            else -> null
        }?.let(SignalValue::Restraint)
        PhysicalSignal.DEVICE_BATTERY ->
            // La percentuale fuori intervallo passa com'è: la rifiuta il Core con OUT_OF_RANGE (RFC-002 §5).
            if (value.size == 2 && value[0] in 0..1) {
                SignalValue.Battery(low = value[0] == 1, percent = value[1].takeIf { it != PERCENT_ABSENT })
            } else {
                null
            }
        PhysicalSignal.DEVICE_LOCAL_ALARM -> when (value.singleOrNull()) {
            0 -> SignalValue.LocalAlarm(active = false)
            1 -> SignalValue.LocalAlarm(active = true)
            else -> null
        }
        else -> null
    }

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    private fun checksum(body: ByteArray): Byte = body.fold(0x5A) { acc, b -> acc xor (b.toInt() and 0xFF) }.toByte()
}
