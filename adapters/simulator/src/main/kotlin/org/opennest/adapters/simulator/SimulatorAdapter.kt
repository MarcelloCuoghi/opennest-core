package org.opennest.adapters.simulator

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.opennest.core.api.AdapterEvent
import org.opennest.core.api.AdapterId
import org.opennest.core.api.CharacteristicRef
import org.opennest.core.api.DeviceAdapter
import org.opennest.core.api.DeviceId
import org.opennest.core.api.DeviceObservation
import org.opennest.core.api.DeviceProfile
import org.opennest.core.api.DiscoveryFilter
import org.opennest.core.api.ExperimentalGattApi
import org.opennest.core.api.FaultCode
import org.opennest.core.api.FirmwareInfo
import org.opennest.core.api.GattFailure
import org.opennest.core.api.GattLink
import org.opennest.core.api.GattResult
import org.opennest.core.api.Identification
import org.opennest.core.api.ObservationQuality
import org.opennest.core.api.OrderingGuarantee
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.StateOnConnect
import org.opennest.core.api.UpdateMode

/**
 * Adattatore del dispositivo simulato (RFC-002 §7.1). Parla con il dispositivo solo tramite [GattLink]
 * e non emette mai eventi di collegamento: quelli spettano al runtime (INV-011).
 *
 * [readIntervalMs]: intervallo tra due letture dei segnali `READ_ON_DEMAND`; valore di laboratorio.
 * Il contratto non prevede una richiesta di lettura dal Core, quindi il ritmo lo tiene l'adattatore.
 */
@ExperimentalGattApi
class SimulatorAdapter(
    override val profiles: List<DeviceProfile>,
    private val readIntervalMs: Long,
) : DeviceAdapter {
    init {
        require(readIntervalMs > 0) { "readIntervalMs deve essere positivo" }
        require(profiles.distinctBy { it.model }.size == profiles.size) { "un solo profilo per modello simulato" }
    }

    override val adapterId: AdapterId = SIMULATOR_ADAPTER_ID

    override fun discoveryFilters(): List<DiscoveryFilter> =
        listOf(DiscoveryFilter.ServiceUuid(SimulatorProtocol.SERVICE_UUID))

    override suspend fun identify(link: GattLink): Identification = try {
        identifyOrThrow(link)
    } catch (e: Exception) {
        // Si propaga solo la cancellazione di chi chiama, non quella nata dentro il collegamento.
        currentCoroutineContext().ensureActive()
        unsupported("errore del trasporto: ${e::class.simpleName}")
    }

    private suspend fun identifyOrThrow(link: GattLink): Identification {
        val offered = link.services()
            .filter { it.uuid == SimulatorProtocol.SERVICE_UUID }
            .flatMap { it.characteristicUuids }
        if (offered.isEmpty()) return unsupported("servizio simulato assente")
        val payload = when (val result = link.read(SimulatorProtocol.INFO)) {
            is GattResult.Ok -> result.value
            is GattResult.Failed -> return unsupported("lettura delle informazioni fallita: ${result.reason}")
        }
        val info = SimulatorProtocol.decodeInfo(payload) ?: return unsupported("informazioni non decodificabili")
        val profile = profiles.find { it.model == info.model } ?: return unsupported("modello sconosciuto", info)
        if (info.hardwareRevision !in profile.hardwareRevisions.orEmpty()) {
            return unsupported("revisione hardware non supportata", info)
        }
        if (info.firmware !in profile.firmwareVersions.orEmpty()) return unsupported("firmware non supportato", info)
        if (profile.capabilities.keys.any { SimulatorProtocol.characteristicOf(it).characteristicUuid !in offered }) {
            return unsupported("caratteristiche del profilo mancanti", info)
        }
        return Identification.Supported(info, profile.profileId)
    }

    private fun unsupported(reason: String, info: FirmwareInfo = FirmwareInfo(null, null, null)) =
        Identification.Unsupported(info, reason)

    override fun attach(deviceId: DeviceId, profile: DeviceProfile, link: GattLink): Flow<AdapterEvent> {
        require(profile in profiles) { "profilo estraneo all'adattatore: ${profile.profileId.value}" }
        return channelFlow {
            val attachment = Attachment(deviceId, profile, link)
            // 1. Iscrizione prima della lettura: un cambiamento tra le due resta in coda e non si perde.
            val queues = profile.capabilities
                .filterValues { it.semantics.updateMode != UpdateMode.READ_ON_DEMAND }
                .keys.associateWith { attachment.subscribe(this, it) }
            // 2. Stato del primario, poi le notifiche; i segnali secondari non ritardano il primario.
            val primary = profile.primarySignal
            if (primary != null) attachment.synchronize(primary)?.let { send(it) }
            for (signal in profile.capabilities.keys) {
                launch {
                    if (signal != primary) attachment.synchronize(signal)?.let { send(it) }
                    val queue = queues[signal]
                    if (queue != null) {
                        for (event in queue) send(event)
                    } else {
                        // `linkEnded` interrompe l'attesa: il flusso termina senza aspettare la lettura successiva.
                        while (withTimeoutOrNull(readIntervalMs) { attachment.linkEnded.await() } == null) {
                            send(attachment.read(signal) ?: break)
                        }
                    }
                }
            }
        }
    }

    private class Attachment(
        private val deviceId: DeviceId,
        private val profile: DeviceProfile,
        private val link: GattLink,
    ) {
        /** Completato quando `notifications()` termina, cioè alla caduta del collegamento (RFC-002 §7.2). */
        val linkEnded = CompletableDeferred<Unit>()

        /** Una sola lettura in corso: la porta può rispondere `BUSY` a operazioni concorrenti. */
        private val readLock = Mutex()

        /** Coda illimitata: nessuna notifica si perde durante la sincronizzazione. */
        fun subscribe(scope: CoroutineScope, signal: PhysicalSignal): ReceiveChannel<AdapterEvent> {
            val queue = Channel<AdapterEvent>(Channel.UNLIMITED)
            // UNDISPATCHED: l'iscrizione parte prima di restituire il controllo a chi leggerà lo stato.
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    link.notifications(SimulatorProtocol.characteristicOf(signal)).collect {
                        queue.trySend(interpret(signal, it))
                    }
                    linkEnded.complete(Unit)
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    // Notifiche perse a collegamento attivo: in coda dopo lo stato letto, che così non resta corrente.
                    queue.trySend(fault(signal, FaultCode.SYNC_FAILED))
                } finally {
                    queue.close()
                }
            }
            return queue
        }

        /** Lettura iniziale; `null` se il profilo ottiene lo stato in altro modo o se il collegamento è caduto. */
        suspend fun synchronize(signal: PhysicalSignal): AdapterEvent? {
            val semantics = profile.capabilities.getValue(signal).semantics
            return if (semantics.stateOnConnect == StateOnConnect.READ_AVAILABLE) read(signal) else null
        }

        /** `null` alla caduta del collegamento, che non è un'osservazione né un fault. */
        suspend fun read(signal: PhysicalSignal): AdapterEvent? {
            val result = readLock.withLock { readSafely(SimulatorProtocol.characteristicOf(signal)) }
            return when (result) {
                is GattResult.Ok -> interpret(signal, result.value)
                is GattResult.Failed -> when (result.reason) {
                    GattFailure.LINK_LOST -> null
                    GattFailure.NOT_PERMITTED -> fault(signal, FaultCode.AUTH_FAILED)
                    else -> fault(signal, FaultCode.SYNC_FAILED)
                }
            }
        }

        private suspend fun readSafely(ref: CharacteristicRef): GattResult<ByteArray> = try {
            link.read(ref)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            GattResult.Failed(GattFailure.OTHER, platformStatus = null)
        }

        private fun interpret(signal: PhysicalSignal, payload: ByteArray): AdapterEvent {
            val ordering = profile.capabilities.getValue(signal).semantics.ordering
            val counted = ordering == OrderingGuarantee.DEVICE_SEQUENCE
            return when (val frame = SimulatorProtocol.decode(signal, payload, counted)) {
                null -> fault(signal, FaultCode.PROTOCOL_ERROR)
                is Frame.SensorFault -> fault(signal, FaultCode.SENSOR_ERROR)
                is Frame.Value -> AdapterEvent.Observation(
                    DeviceObservation(
                        deviceId = deviceId,
                        value = frame.value,
                        quality = ObservationQuality.DIRECT,
                        deviceSequence = frame.counter?.sequence,
                        deviceEpoch = frame.counter?.epoch?.toString(),
                        // Dal contatore, mai dal contenuto; assente se il protocollo non lo fornisce.
                        dedupKey = frame.counter?.let { "${it.epoch}:${it.sequence}" },
                        deviceTimestamp = null,
                    ),
                )
            }
        }

        private fun fault(signal: PhysicalSignal, code: FaultCode) =
            AdapterEvent.Fault(deviceId, code, affectedSignals = setOf(signal), recoverable = true)
    }
}
