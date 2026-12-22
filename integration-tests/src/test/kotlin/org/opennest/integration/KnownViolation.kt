package org.opennest.integration

/**
 * Violazioni già accertate e non ancora corrette. Ognuna ha un test in [EngineRegressionTest], rosso finché il
 * difetto resta. La campagna le conta e prosegue, così un difetto noto non ne nasconde altri: il nome si assegna
 * solo quando ricorre la situazione precisa del difetto. Quando il test diventa verde, togliere la voce.
 */
internal object KnownViolation {
    const val STUCK_AFTER_RECOVERY = "ATTESA_DOPO_RIPRISTINO"
    const val DEGRADED_AFTER_HARDWARE = "DEGRADO_DOPO_ALLARME_HARDWARE"
    const val SILENT_HARDWARE_RETURN = "ALLARME_HARDWARE_NON_RIATTIVATO"

    val all = setOf(STUCK_AFTER_RECOVERY, DEGRADED_AFTER_HARDWARE, SILENT_HARDWARE_RETURN)
}
