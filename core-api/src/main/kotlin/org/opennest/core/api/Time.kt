package org.opennest.core.api

/** Identità del boot del telefono, fornita dalla porta `MonotonicClock` (RFC-003 §2, RFC-007 §3). */
@JvmInline value class BootSessionId(val value: String)

data class MonotonicInstant(val boot: BootSessionId, val elapsedMs: Long)

/**
 * Millisecondi trascorsi, oppure `null` se i due istanti appartengono a boot diversi:
 * in quel caso l'intervallo si considera scaduto da chi chiama (RFC-003 §2).
 */
fun MonotonicInstant.elapsedSince(earlier: MonotonicInstant): Long? =
    if (boot == earlier.boot) elapsedMs - earlier.elapsedMs else null

enum class DeadlineUrgency { CRITICAL_WINDOW, NORMAL }

data class Deadline(val at: MonotonicInstant, val urgency: DeadlineUrgency)
