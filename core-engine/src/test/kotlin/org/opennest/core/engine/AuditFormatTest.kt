package org.opennest.core.engine

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.opennest.core.alarm.AlarmAuditRecord
import org.opennest.core.safety.SafetyAuditRecord
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class AuditFormatTest {
    private fun fieldsOf(type: Class<*>) =
        type.declaredFields.filterNot { it.isSynthetic || java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }.toSet()

    @Test
    fun `ENG-003 every audit field of a critical incident is written, one line per envelope`() = runTest {
        val host = TestHost(this)
        val p = host.started()
        p.openCritical()
        val envelopes = host.memory.audit
        assertTrue(envelopes.any { it.safety.isNotEmpty() } && envelopes.any { it.alarm.isNotEmpty() })

        for (envelope in envelopes) {
            val line = AuditFormat.encode(envelope)
            assertFalse('\n' in line)
            val json = Json.parseToJsonElement(line).jsonObject
            assertEquals(fieldsOf(AuditEnvelope::class.java) + "v", json.keys)
            assertEquals(envelope.inputKind, json.getValue("inputKind").jsonPrimitive.content)
            assertEquals(envelope.safety.size, json.getValue("safety").jsonArray.size)
            assertEquals(envelope.alarm.size, json.getValue("alarm").jsonArray.size)
            check(json.getValue("safety").jsonArray, SafetyAuditRecord::class.java)
            check(json.getValue("alarm").jsonArray, AlarmAuditRecord::class.java)
        }
    }

    /** Un campo aggiunto al record e dimenticato nel formato fa fallire il test. */
    private fun check(records: JsonArray, type: Class<*>) =
        records.forEach { assertEquals(fieldsOf(type), (it as JsonObject).keys) }
}
