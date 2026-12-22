package org.opennest.core.api

/** Segnali fisici (RFC-002 §3.1). `SEAT_OCCUPANCY` è carico rilevato, non presenza certa del bambino. */
enum class PhysicalSignal {
    SEAT_OCCUPANCY, RESTRAINT_CLOSURE, DEVICE_BATTERY, DEVICE_LOCAL_ALARM, DEVICE_SELF_TEST,
    AMBIENT_TEMPERATURE, MOTION, VEHICLE_IGNITION, VEHICLE_DOOR,
}

/** Trasporti (RFC-002 §3.2). Nella serie 0.x sono specificati solo `BLE_GATT` e `SIMULATED`. */
enum class Transport {
    BLE_GATT, BLE_ADVERTISING, BLUETOOTH_CLASSIC, USB, LOCAL_BRIDGE, VENDOR_API, SIMULATED, OTHER,
}

/** Livello di evidenza statico di un segnale, in ordine crescente (RFC-002 §3.3). */
enum class CapabilityAccess { DECLARED, DISCOVERED, READABLE, TESTED }

/** Livelli di maturità (RFC-006 §6). Vietato confrontarli per ordinale: usare [isOperational]. */
enum class MaturityLevel {
    L0_RESEARCH, L1_PROTOCOL_EXPERIMENTAL, L2_FUNCTIONAL_LAB,
    L3_SYSTEM_VALIDATED, L4_RELEASE_APPROVED, SIMULATED,
}

/** Unico predicato ammesso per la maturità operativa: `SIMULATED` non è mai operativo (INV-007). */
fun MaturityLevel.isOperational(): Boolean =
    this == MaturityLevel.L3_SYSTEM_VALIDATED || this == MaturityLevel.L4_RELEASE_APPROVED
