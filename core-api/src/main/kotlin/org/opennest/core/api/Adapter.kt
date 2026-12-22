package org.opennest.core.api

import kotlinx.coroutines.flow.Flow

/**
 * Contratto dell'adattatore (RFC-002 §7.1): protocollo nell'adattatore, radio nel runtime.
 * L'adattatore produce osservazioni ed eventi, mai valutazioni (DEV-001).
 */
@ExperimentalGattApi
interface DeviceAdapter {
    val adapterId: AdapterId
    val profiles: List<DeviceProfile>

    /** Filtri per scansione e associazione: UUID di servizio, manufacturer data, prefisso nome. */
    fun discoveryFilters(): List<DiscoveryFilter>

    /** A ogni connessione: legge modello, revisione e firmware e sceglie il profilo. Non lancia eccezioni. */
    suspend fun identify(link: GattLink): Identification

    /**
     * Flusso freddo, raccolto una sola volta per connessione. All'avvio esegue la procedura di
     * sincronizzazione del profilo e pubblica lo stato corrente del segnale primario, poi le
     * notifiche. Termina quando il collegamento cade. Non emette mai eventi di collegamento.
     */
    fun attach(deviceId: DeviceId, profile: DeviceProfile, link: GattLink): Flow<AdapterEvent>
}

data class FirmwareInfo(val model: String?, val hardwareRevision: String?, val firmware: String?)

sealed interface Identification {
    val info: FirmwareInfo

    data class Supported(override val info: FirmwareInfo, val profileId: ProfileId) : Identification

    data class Unsupported(override val info: FirmwareInfo, val reason: String) : Identification
}
