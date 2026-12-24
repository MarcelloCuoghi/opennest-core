package org.opennest.core.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import org.opennest.core.alarm.AlarmState
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.SignalValue
import org.opennest.core.safety.SafetyState
import java.lang.reflect.Modifier
import java.util.zip.CRC32
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Formato versionato di `PersistedState` (RFC-007 §3, ENG-014, H-30). */
class PersistedStateCodecTest {
    private val sample = PersistedStateSample.state
    private val encoded = PersistedStateCodec.encode(sample)
    private val text = String(encoded, Charsets.US_ASCII)
    private val body = text.substringAfter('\n')

    private fun decoded(bytes: ByteArray) = assertIs<PersistedStateCodec.Decoded.Success>(PersistedStateCodec.decode(bytes)).state

    private fun failure(bytes: ByteArray) = assertIs<PersistedStateCodec.Decoded.Failure>(PersistedStateCodec.decode(bytes))

    /** Intestazione corretta su un contenuto qualsiasi: il CRC non deve nascondere i controlli successivi. */
    private fun sealed(json: String, version: Int = PersistedState.CURRENT_SCHEMA_VERSION): ByteArray {
        val crc = CRC32().apply { update("$version\n$json".toByteArray()) }.value.toString(16).padStart(8, '0')
        return "opennest-state $version $crc\n$json".toByteArray()
    }

    @Test
    fun `a state with every field set survives the round trip in the same order`() {
        assertEquals(sample, decoded(encoded))
        // L'uguaglianza di mappe e insiemi ignora l'ordine: la seconda scrittura no.
        assertContentEquals(encoded, PersistedStateCodec.encode(decoded(encoded)))
        assertEquals(sample.alarm.outbox.keys.toList(), decoded(encoded).alarm.outbox.keys.toList())
    }

    @Test
    fun `the empty state survives the round trip`() {
        val empty = PersistedState(PersistedState.CURRENT_SCHEMA_VERSION, SafetyState.EMPTY, AlarmState.EMPTY, lastCommitAt = null, stateLost = false)
        assertEquals(empty, decoded(PersistedStateCodec.encode(empty)))
    }

    private fun reference(version: Int): ByteArray =
        assertNotNull(javaClass.getResourceAsStream("/persisted-state-v$version.txt")).use { it.readBytes() }

    /** Uno stato salvato da una versione precedente dell'app deve restare leggibile: può contenere incidenti aperti. */
    @Test
    fun `version 1 is still readable and is written again as the current one`() {
        val device = sample.safety.devices.values.single()
        val profile = assertNotNull(device.config.profile)
        val expected = sample.copy(
            safety = sample.safety.copy(
                devices = mapOf(
                    device.deviceId to device.copy(
                        config = device.config.copy(
                            profile = profile.copy(transportRequirements = profile.transportRequirements.copy(livenessProbe = null)),
                        ),
                    ),
                ),
            ),
        )
        val migrated = decoded(reference(1))
        assertEquals(expected, migrated)
        assertEquals(expected, decoded(PersistedStateCodec.encode(migrated)))
    }

    /** Ogni versione è severa: un campo nuovo in un file vecchio, o assente in uno nuovo, è una corruzione. */
    @Test
    fun `a field of another version is not accepted`() {
        val old = String(reference(1), Charsets.US_ASCII).substringAfter('\n')
        failure(sealed(old, version = 2))
        failure(sealed(body, version = 1))
    }

    /** Se fallisce, il formato è cambiato: serve una nuova versione dello schema, non un nuovo file per la stessa. */
    @Test
    fun `the current version matches the reference file`() {
        val reference = reference(PersistedState.CURRENT_SCHEMA_VERSION)
        assertEquals(String(reference, Charsets.US_ASCII), text)
        assertEquals(sample, decoded(reference))
    }

    @Test
    fun `every stored property is written under its own name`() {
        val root = Json.parseToJsonElement(body) as JsonObject
        assertEquals(properties(sample).keys - "schemaVersion", root.keys)
        checkFields(sample.safety, root.getValue("safety"), "safety")
        checkFields(sample.alarm, root.getValue("alarm"), "alarm")
    }

    private fun properties(value: Any): Map<String, Any?> = value.javaClass.declaredFields
        .filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic }
        .associate { field -> field.name to field.apply { isAccessible = true }.get(value) }

    /** Un campo aggiunto a un tipo di stato, anche con un default, deve comparire nel formato. */
    private fun checkFields(value: Any?, json: JsonElement, path: String) {
        when {
            value == null || json is JsonPrimitive -> {
                assertTrue(value != null && json !is JsonNull, "$path: l'esempio deve valorizzare ogni campo")
            }
            value is Map<*, *> -> {
                assertTrue(value.isNotEmpty(), "$path: vuoto nell'esempio")
                value.values.zip((json as JsonObject).values).forEach { (v, j) -> checkFields(v, j, "$path{}") }
            }
            value is Collection<*> -> {
                assertTrue(value.isNotEmpty(), "$path: vuoto nell'esempio")
                value.zip(json as JsonArray).forEach { (v, j) -> checkFields(v, j, "$path[]") }
            }
            else -> {
                val fields = properties(value)
                val written = (json as JsonObject).keys - if (value is SignalValue) setOf("type") else emptySet()
                assertEquals(fields.keys, written, path)
                fields.forEach { (name, v) -> checkFields(v, json.getValue(name), "$path.$name") }
            }
        }
    }

    @Test
    fun `ENG-T10 any corrupted byte or truncation makes the state unreadable`() {
        for (i in encoded.indices) {
            for (mask in listOf(0x01, 0x20, 0x80)) {
                val damaged = encoded.copyOf().also { it[i] = (it[i].toInt() xor mask).toByte() }
                assertIs<PersistedStateCodec.Decoded.Failure>(PersistedStateCodec.decode(damaged), "byte $i, maschera $mask")
            }
            assertIs<PersistedStateCodec.Decoded.Failure>(PersistedStateCodec.decode(encoded.copyOf(i)), "troncato a $i")
        }
    }

    @Test
    fun `ENG-T10 a newer version is unreadable and reports its number`() {
        assertEquals(3, failure(sealed(body, version = 3)).schemaVersion)
        assertEquals("versione non supportata", failure(sealed(body, version = 0)).reason)
        assertFailsWith<IllegalArgumentException> { PersistedStateCodec.encode(sample.copy(schemaVersion = 1)) }
    }

    @Test
    fun `ENG-T10 a missing, unknown or invalid field is never replaced by a default`() {
        val probe = "\"livenessProbe\":{\"serviceUuid\":\"180f\",\"characteristicUuid\":\"2a19\"}"
        val edits = mapOf(
            "campo mancante" to body.replaceFirst("\"lostInTransit\":true", "\"x\":true"),
            "campo in più" to body.replaceFirst("{", "{\"extra\":1,"),
            "valore di enum sconosciuto" to body.replaceFirst("\"DANGER\"", "\"SAFE\""),
            "nullo non ammesso" to body.replaceFirst("\"stateLost\":true", "\"stateLost\":null"),
            "tipo errato" to body.replaceFirst("\"stateLost\":true", "\"stateLost\":\"true\""),
            "numero non intero" to body.replaceFirst("\"nextSessionNumber\":2", "\"nextSessionNumber\":2.5"),
            "caratteristica di tipo errato" to body.replaceFirst(probe, "\"livenessProbe\":\"180f\""),
            "caratteristica incompleta" to body.replaceFirst(probe, "\"livenessProbe\":{\"serviceUuid\":\"180f\"}"),
            "JSON troncato" to body.dropLast(1),
            "non un oggetto" to "[]",
            "vuoto" to "",
        )
        edits.forEach { (case, json) ->
            assertTrue(json != body, case)
            assertEquals(PersistedState.CURRENT_SCHEMA_VERSION, failure(sealed(json)).schemaVersion, case)
        }
        assertEquals(sample, decoded(sealed(body)), "il controllo parte da un contenuto valido")
    }

    @Test
    fun `the failure reason never reports stored values`() {
        val reasons = listOf(
            body.replaceFirst("\"family\":\"POSSIBLE_SEPARATION\"", "\"family\":\"SEGRETO\""),
            body.replaceFirst("\"dev1\":{", "\"SEGRETO\":{\"y\":1,"),
            body.replaceFirst("\"elapsedMs\":", "\"elapsedMs\":SEGRETO"),
            body + "SEGRETO",
        ).map { failure(sealed(it)).reason }
        reasons.forEach { assertTrue("SEGRETO" !in it && "dev1" !in it, it) }
    }

    @Test
    fun `text outside ASCII and non finite numbers are preserved`() {
        val dev = sample.safety.devices.values.single()
        val signal = PhysicalSignal.AMBIENT_TEMPERATURE
        val record = dev.latestBySignal.getValue(signal)
        for (value in listOf(Double.NaN, Double.NEGATIVE_INFINITY, Double.MIN_VALUE, -0.0)) {
            val observation = record.observation.copy(value = SignalValue.TemperatureCelsius(value), dedupKey = "\uD800 è \u0000")
            val device = dev.copy(latestBySignal = dev.latestBySignal + (signal to record.copy(observation = observation)))
            val state = sample.copy(safety = sample.safety.copy(devices = mapOf(dev.deviceId to device)))
            assertEquals(state, decoded(PersistedStateCodec.encode(state)))
        }
        assertTrue(encoded.all { it in 0..0x7F })
    }
}
