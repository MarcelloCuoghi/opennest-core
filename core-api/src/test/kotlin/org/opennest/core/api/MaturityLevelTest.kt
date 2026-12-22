package org.opennest.core.api

import kotlin.test.Test
import kotlin.test.assertEquals

class MaturityLevelTest {
    @Test
    fun `CAP-22 isOperational is true only for L3 and L4`() {
        val expected = mapOf(
            MaturityLevel.L0_RESEARCH to false,
            MaturityLevel.L1_PROTOCOL_EXPERIMENTAL to false,
            MaturityLevel.L2_FUNCTIONAL_LAB to false,
            MaturityLevel.L3_SYSTEM_VALIDATED to true,
            MaturityLevel.L4_RELEASE_APPROVED to true,
            MaturityLevel.SIMULATED to false,
        )
        assertEquals(MaturityLevel.entries.toSet(), expected.keys, "ogni livello deve essere coperto")
        expected.forEach { (level, operational) -> assertEquals(operational, level.isOperational(), "$level") }
    }
}
