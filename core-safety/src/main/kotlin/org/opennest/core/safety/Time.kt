package org.opennest.core.safety

import org.opennest.core.api.MonotonicInstant

internal fun MonotonicInstant.plusMs(ms: Long): MonotonicInstant = copy(elapsedMs = elapsedMs + ms)

/** Minimo tra due istanti dello stesso boot; `null` se non confrontabili. */
internal fun minOf(a: MonotonicInstant, b: MonotonicInstant): MonotonicInstant? =
    if (a.boot == b.boot) (if (a.elapsedMs <= b.elapsedMs) a else b) else null
