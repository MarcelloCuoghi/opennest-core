package org.opennest.core.api

import kotlin.test.Test
import kotlin.test.assertEquals

class SignalValueTest {
    @Test
    fun `signal is derived from the value type`() {
        assertEquals(PhysicalSignal.SEAT_OCCUPANCY, SignalValue.SeatLoad(LoadState.UNKNOWN).signal)
        assertEquals(PhysicalSignal.RESTRAINT_CLOSURE, SignalValue.Restraint(ClosureState.CLOSED).signal)
        assertEquals(PhysicalSignal.DEVICE_BATTERY, SignalValue.Battery(low = false, percent = 50).signal)
        assertEquals(PhysicalSignal.DEVICE_LOCAL_ALARM, SignalValue.LocalAlarm(active = true).signal)
        assertEquals(PhysicalSignal.DEVICE_SELF_TEST, SignalValue.SelfTest(passed = true).signal)
        assertEquals(PhysicalSignal.AMBIENT_TEMPERATURE, SignalValue.TemperatureCelsius(20.0).signal)
    }
}
