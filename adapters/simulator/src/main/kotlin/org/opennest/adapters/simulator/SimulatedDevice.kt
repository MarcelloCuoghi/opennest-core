package org.opennest.adapters.simulator

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.opennest.core.api.CharacteristicRef
import org.opennest.core.api.ClosureState
import org.opennest.core.api.DeviceProfile
import org.opennest.core.api.ExperimentalGattApi
import org.opennest.core.api.FirmwareInfo
import org.opennest.core.api.GattFailure
import org.opennest.core.api.GattLink
import org.opennest.core.api.GattResult
import org.opennest.core.api.GattServiceInfo
import org.opennest.core.api.LoadState
import org.opennest.core.api.OrderingGuarantee
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.SignalValue
import org.opennest.core.api.StateOnConnect
import org.opennest.core.api.UpdateMode
import org.opennest.core.api.WriteMode

/**
 * Dispositivo simulato, comandato dal codice di test. Stato e contatore sopravvivono alle connessioni;
 * ogni [connect] crea un nuovo [GattLink]. I `PlatformEvent` di connessione e disconnessione non li
 * produce questa classe: spettano al runtime (INV-011), nei test al codice di prova.
 *
 * Il tempo non è simulato: gli heartbeat partono solo con [emitHeartbeat].
 */
@ExperimentalGattApi
class SimulatedDevice(
    private val profile: DeviceProfile,
    /** Ciò che il dispositivo dichiara di essere; diverso dal profilo per simulare un aggiornamento. */
    var info: FirmwareInfo = FirmwareInfo(
        profile.model,
        profile.hardwareRevisions?.firstOrNull(),
        profile.firmwareVersions?.firstOrNull(),
    ),
) {
    private val lock = Any()
    private val signalByCharacteristic = profile.capabilities.keys.associateBy(SimulatorProtocol::characteristicOf)
    private val values = mutableMapOf<PhysicalSignal, SignalValue>()
    private val sensorFaults = mutableSetOf<PhysicalSignal>()
    private val readFailures = mutableMapOf<CharacteristicRef, GattFailure>()
    private var epoch = 1
    private var sequence = 0L
    private var link: Link? = null

    init {
        // Prima di ogni comando lo stato del primario non è noto: UNKNOWN, non «vuoto».
        listOf(
            SignalValue.SeatLoad(LoadState.UNKNOWN),
            SignalValue.Restraint(ClosureState.UNKNOWN),
            SignalValue.Battery(low = false, percent = 100),
            SignalValue.LocalAlarm(active = false),
        ).filter { it.signal in profile.capabilities }.forEach { values[it.signal] = it }
    }

    /** Nuova connessione; l'eventuale precedente cade (un solo telefono per volta). */
    fun connect(): GattLink = synchronized(lock) {
        dropLink()
        Link().also { link = it }
    }

    /** Caduta del collegamento: `read`/`write` → `LINK_LOST`, `notifications()` completa. */
    fun dropLink(): Unit = synchronized(lock) {
        link?.subscriptions?.values?.forEach { it.close() }
        link = null
    }

    /** Riavvio del dispositivo: cade il collegamento, cambia l'epoca e il contatore riparte. */
    fun restart(): Unit = synchronized(lock) {
        dropLink()
        epoch += 1
        sequence = 0
    }

    fun setLoad(state: LoadState): Unit = update(SignalValue.SeatLoad(state))

    fun setClosure(state: ClosureState): Unit = update(SignalValue.Restraint(state))

    /** [percent] può essere fuori da `0..100`, fino a 254, per provare il rifiuto del Core. */
    fun setBattery(low: Boolean, percent: Int?) {
        require(percent == null || percent in 0..254) { "percent non rappresentabile nel protocollo" }
        update(SignalValue.Battery(low, percent))
    }

    fun setLocalAlarm(active: Boolean): Unit = update(SignalValue.LocalAlarm(active))

    /** Con il guasto attivo il dispositivo dichiara `SENSOR_ERROR` al posto del valore. */
    fun setSensorFault(signal: PhysicalSignal, active: Boolean): Unit = synchronized(lock) {
        requireSignal(signal)
        val changed = if (active) sensorFaults.add(signal) else sensorFaults.remove(signal)
        if (changed) notifyChange(signal)
    }

    /** Le letture di [signal] falliscono con [failure] finché non si passa `null`. */
    fun failReads(signal: PhysicalSignal, failure: GattFailure?) {
        requireSignal(signal)
        setReadFailure(SimulatorProtocol.characteristicOf(signal), failure)
    }

    /** Come [failReads], per la lettura di modello, revisione e firmware. */
    fun failInfoReads(failure: GattFailure?): Unit = setReadFailure(SimulatorProtocol.INFO, failure)

    /** Invia lo stato corrente dei segnali `HEARTBEAT`. */
    fun emitHeartbeat(): Unit = synchronized(lock) {
        profile.capabilities.filterValues { it.semantics.updateMode == UpdateMode.HEARTBEAT }.keys
            .forEach { notify(it, sample(it)) }
    }

    /** Notifica [payload] così com'è: trame malformate, ripetute o fuori ordine. */
    fun sendRaw(signal: PhysicalSignal, payload: ByteArray): Unit = synchronized(lock) {
        requireSignal(signal)
        notify(signal, payload.copyOf())
    }

    private fun setReadFailure(ref: CharacteristicRef, failure: GattFailure?): Unit = synchronized(lock) {
        if (failure == null) readFailures.remove(ref) else readFailures[ref] = failure
    }

    private fun requireSignal(signal: PhysicalSignal) =
        require(signal in profile.capabilities) { "$signal non è nel profilo ${profile.profileId.value}" }

    private fun update(value: SignalValue): Unit = synchronized(lock) {
        requireSignal(value.signal)
        if (values.put(value.signal, value) != value) notifyChange(value.signal)
    }

    private fun notifyChange(signal: PhysicalSignal) {
        if (profile.capabilities.getValue(signal).semantics.updateMode == UpdateMode.ON_CHANGE) {
            notify(signal, sample(signal))
        }
    }

    private fun notify(signal: PhysicalSignal, payload: ByteArray) {
        link?.subscriptions?.get(signal)?.trySend(payload)
    }

    /** Ogni campione è una nuova emissione: il contatore avanza anche se il valore non cambia. */
    private fun sample(signal: PhysicalSignal): ByteArray {
        val counted = profile.capabilities.getValue(signal).semantics.ordering == OrderingGuarantee.DEVICE_SEQUENCE
        val counter = if (counted) FrameCounter(epoch, ++sequence) else null
        val frame = if (signal in sensorFaults) {
            Frame.SensorFault(counter)
        } else {
            Frame.Value(counter, values.getValue(signal))
        }
        return SimulatorProtocol.encode(frame)
    }

    private inner class Link : GattLink {
        val subscriptions = mutableMapOf<PhysicalSignal, Channel<ByteArray>>()

        private val lost: Boolean get() = link !== this

        /** Il contratto non definisce l'esito a collegamento caduto: qui elenco vuoto. */
        override suspend fun services(): List<GattServiceInfo> = synchronized(lock) {
            if (lost) return emptyList()
            val characteristics = signalByCharacteristic.keys + SimulatorProtocol.INFO
            listOf(GattServiceInfo(SimulatorProtocol.SERVICE_UUID, characteristics.map { it.characteristicUuid }))
        }

        override suspend fun read(ref: CharacteristicRef): GattResult<ByteArray> = synchronized(lock) {
            val signal = signalByCharacteristic[ref]
            val failure = readFailures[ref]
            when {
                lost -> GattResult.Failed(GattFailure.LINK_LOST, platformStatus = null)
                failure != null -> GattResult.Failed(failure, platformStatus = null)
                ref == SimulatorProtocol.INFO -> GattResult.Ok(SimulatorProtocol.encodeInfo(info))
                signal != null -> GattResult.Ok(sample(signal))
                else -> GattResult.Failed(GattFailure.NOT_FOUND, platformStatus = null)
            }
        }

        /** Il protocollo simulato non ha caratteristiche scrivibili. */
        override suspend fun write(ref: CharacteristicRef, value: ByteArray, mode: WriteMode): GattResult<Unit> =
            synchronized(lock) {
                val known = ref == SimulatorProtocol.INFO || ref in signalByCharacteristic
                val reason = when {
                    lost -> GattFailure.LINK_LOST
                    known -> GattFailure.NOT_PERMITTED
                    else -> GattFailure.NOT_FOUND
                }
                GattResult.Failed(reason, platformStatus = null)
            }

        override fun notifications(ref: CharacteristicRef): Flow<ByteArray> = flow {
            val signal = requireNotNull(signalByCharacteristic[ref]) { "caratteristica senza notifiche" }
            val queue = Channel<ByteArray>(Channel.UNLIMITED)
            val active = synchronized(lock) {
                if (!lost) {
                    check(subscriptions.put(signal, queue) == null) { "iscrizione già attiva" }
                    val semantics = profile.capabilities.getValue(signal).semantics
                    if (semantics.stateOnConnect == StateOnConnect.SENT_ON_SUBSCRIBE) queue.trySend(sample(signal))
                }
                !lost
            }
            if (!active) return@flow
            try {
                for (payload in queue) emit(payload)
            } finally {
                synchronized(lock) { subscriptions.remove(signal, queue) }
            }
        }
    }
}
