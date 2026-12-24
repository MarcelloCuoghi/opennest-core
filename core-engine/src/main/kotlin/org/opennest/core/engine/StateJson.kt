package org.opennest.core.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Lettura e scrittura severe di JSON per `PersistedStateCodec`: ogni campo è esplicito, anche se nullo.

/** Contenuto non valido. Il messaggio riporta solo la posizione, mai il valore letto. */
internal class InvalidStateException(message: String) : Exception(message)

internal fun obj(vararg fields: Pair<String, JsonElement>): JsonObject = JsonObject(linkedMapOf(*fields))

internal fun str(value: String?): JsonElement = JsonPrimitive(value)

internal fun num(value: Number?): JsonElement = JsonPrimitive(value)

internal fun bool(value: Boolean?): JsonElement = JsonPrimitive(value)

internal fun name(value: Enum<*>?): JsonElement = JsonPrimitive(value?.name)

/** Come testo: esatto, e valido anche per un valore non finito, che un numero JSON non può rappresentare. */
internal fun decimal(value: Double): JsonElement = JsonPrimitive(value.toString())

internal fun <T : Any> T?.orNull(write: (T) -> JsonElement): JsonElement = if (this == null) JsonNull else write(this)

/** Nell'ordine d'iterazione, che la lettura conserva. */
internal fun <T> Iterable<T>.arr(write: (T) -> JsonElement): JsonElement = JsonArray(map(write))

internal fun <K, V> Map<K, V>.dict(key: (K) -> String, write: (V) -> JsonElement): JsonElement {
    val fields = LinkedHashMap<String, JsonElement>()
    forEach { (k, v) -> check(fields.put(key(k), write(v)) == null) { "chiave ripetuta" } }
    return JsonObject(fields)
}

/**
 * Valore JSON con la sua posizione.
 * [version]: versione dello schema da cui si legge, uguale per tutto il documento.
 */
internal class Node(private val json: JsonElement, private val path: String, private val version: Int) {
    fun fail(expected: String): Nothing = throw InvalidStateException("$path: atteso $expected")

    fun <T : Any> orNull(read: (Node) -> T): T? = if (json is JsonNull) null else read(this)

    fun string(): String {
        val primitive = json as? JsonPrimitive
        return if (primitive != null && primitive.isString) primitive.content else fail("testo")
    }

    private fun literal(expected: String): String {
        val primitive = json as? JsonPrimitive
        return if (primitive != null && primitive !is JsonNull && !primitive.isString) primitive.content else fail(expected)
    }

    fun long(): Long = literal("intero").toLongOrNull() ?: fail("intero")

    fun int(): Int = literal("intero").toIntOrNull() ?: fail("intero")

    fun boolean(): Boolean = literal("booleano").toBooleanStrictOrNull() ?: fail("booleano")

    fun decimal(): Double = string().toDoubleOrNull() ?: fail("decimale")

    inline fun <reified E : Enum<E>> enum(): E {
        val name = string()
        return enumValues<E>().firstOrNull { it.name == name } ?: fail(E::class.java.simpleName)
    }

    fun <T> list(read: (Node) -> T): List<T> =
        (json as? JsonArray ?: fail("elenco")).mapIndexed { i, item -> read(Node(item, "$path[$i]", version)) }

    fun <T> set(read: (Node) -> T): Set<T> {
        val items = list(read)
        return LinkedHashSet(items).also { if (it.size != items.size) fail("elenco senza ripetizioni") }
    }

    /** Le chiavi possono contenere identificativi: nella posizione compare solo l'indice. */
    fun <K, V> map(key: (Node) -> K, read: (Node) -> V): Map<K, V> {
        val result = LinkedHashMap<K, V>()
        (json as? JsonObject ?: fail("oggetto")).entries.forEachIndexed { i, (k, v) ->
            result[key(Node(JsonPrimitive(k), "$path{$i}", version))] = read(Node(v, "$path{$i}", version))
        }
        return result
    }

    /** Tutti i campi letti da [read] devono esserci, e nessun altro. */
    fun <T> fields(read: Fields.() -> T): T {
        val source = json as? JsonObject ?: fail("oggetto")
        val fields = Fields(source, path, version)
        val value = fields.read()
        if (source.keys != fields.taken) fail("solo i campi previsti")
        return value
    }

    class Fields(private val source: JsonObject, private val path: String, private val version: Int) {
        val taken = mutableSetOf<String>()

        operator fun get(name: String): Node {
            taken += name
            return Node(source[name] ?: throw InvalidStateException("$path.$name: campo mancante"), "$path.$name", version)
        }

        /** Campo introdotto nella versione [since]: prima non c'era e vale `null`; da allora è obbligatorio come gli altri. */
        fun <T : Any> since(since: Int, name: String, read: (Node) -> T): T? = if (version < since) null else get(name).orNull(read)
    }
}
