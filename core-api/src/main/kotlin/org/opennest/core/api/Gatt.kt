package org.opennest.core.api

import kotlinx.coroutines.flow.Flow

/**
 * Tipi di supporto di `GattLink` e `DiscoveryFilter`: forma provvisoria (RFC-002 §7.2, §14.4),
 * da confermare con un ADR al primo adattatore reale.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.WARNING,
    message = "Forma provvisoria: sarà confermata o modificata da un ADR al primo adattatore reale.",
)
@Retention(AnnotationRetention.BINARY)
annotation class ExperimentalGattApi

/**
 * Porta di trasporto implementata dal runtime. Rappresenta una connessione già stabilita:
 * l'adattatore non apre né chiude connessioni (DEV-009). Dopo la caduta del collegamento
 * `read` e `write` restituiscono `Failed(LINK_LOST)` e `notifications()` completa.
 */
@ExperimentalGattApi
interface GattLink {
    suspend fun services(): List<GattServiceInfo>
    suspend fun read(ref: CharacteristicRef): GattResult<ByteArray>
    suspend fun write(ref: CharacteristicRef, value: ByteArray, mode: WriteMode): GattResult<Unit>

    /** Abilita il CCCD alla raccolta. */
    fun notifications(ref: CharacteristicRef): Flow<ByteArray>
}

/** Stabile, a differenza degli altri tipi GATT: fa parte del profilo e dello stato salvato. */
data class CharacteristicRef(val serviceUuid: String, val characteristicUuid: String)

@ExperimentalGattApi
data class GattServiceInfo(val uuid: String, val characteristicUuids: List<String>)

@ExperimentalGattApi
enum class WriteMode { WITH_RESPONSE, WITHOUT_RESPONSE }

@ExperimentalGattApi
sealed interface GattResult<out T> {
    data class Ok<out T>(val value: T) : GattResult<T>

    /** `platformStatus` è il codice grezzo della piattaforma, solo per la diagnostica. */
    data class Failed(val reason: GattFailure, val platformStatus: Int?) : GattResult<Nothing>
}

@ExperimentalGattApi
enum class GattFailure { LINK_LOST, TIMEOUT, NOT_PERMITTED, NOT_FOUND, BUSY, OTHER }

@ExperimentalGattApi
sealed interface DiscoveryFilter {
    data class ServiceUuid(val uuid: String) : DiscoveryFilter
    data class NamePrefix(val prefix: String) : DiscoveryFilter

    class ManufacturerData(val companyId: Int, prefix: ByteArray?) : DiscoveryFilter {
        private val prefixCopy: ByteArray? = prefix?.copyOf()

        /** Copia difensiva: un `ByteArray` in una data class confronterebbe per riferimento. */
        val prefix: ByteArray? get() = prefixCopy?.copyOf()

        override fun equals(other: Any?): Boolean =
            other is ManufacturerData && companyId == other.companyId &&
                prefixCopy.contentEquals(other.prefixCopy)

        override fun hashCode(): Int = 31 * companyId + (prefixCopy?.contentHashCode() ?: 0)

        override fun toString(): String = "ManufacturerData(companyId=$companyId, prefixSize=${prefixCopy?.size})"
    }
}
