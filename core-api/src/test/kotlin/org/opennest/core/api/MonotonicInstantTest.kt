package org.opennest.core.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MonotonicInstantTest {
    private val bootA = BootSessionId("boot-a")
    private val bootB = BootSessionId("boot-b")

    @Test
    fun `OBS-T11 elapsedSince within the same boot is the difference`() {
        assertEquals(250L, MonotonicInstant(bootA, 1_250).elapsedSince(MonotonicInstant(bootA, 1_000)))
    }

    @Test
    fun `OBS-T12 elapsedSince across boots is undefined`() {
        assertNull(MonotonicInstant(bootB, 5_000).elapsedSince(MonotonicInstant(bootA, 1_000)))
    }

    @Test
    fun `elapsedSince is not clamped when the earlier instant is later`() {
        assertEquals(-100L, MonotonicInstant(bootA, 900).elapsedSince(MonotonicInstant(bootA, 1_000)))
    }
}
