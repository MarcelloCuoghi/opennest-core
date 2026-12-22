package org.opennest.integration

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Test model-based sull'intera pipeline (RFC-003 §14, RFC-004 §16, RFC-001 §7). Vedi il README del modulo. */
class EngineModelBasedTest {
    private val sequences = Integer.getInteger("opennest.model.sequences", 400)
    private val firstSeed = java.lang.Long.getLong("opennest.model.seed", 1L)

    @Test
    fun `random sequences satisfy the invariants of RFC-001 and reach the interesting states`() {
        Devices.checkLimits()
        val total = sortedMapOf<String, Int>()
        val failures = mutableListOf<SequenceFailure>()
        val known = sortedMapOf<String, Int>()
        for (seed in firstSeed until firstSeed + sequences) {
            try {
                Campaign.runSeed(seed).coverage.forEach { (k, v) -> total.merge(k, v, Int::plus) }
            } catch (e: SequenceFailure) {
                if (e.oracle in KnownViolation.all) known.merge(e.oracle, 1, Int::plus) else failures += e
            }
        }
        println("Copertura su $sequences sequenze dal seed $firstSeed: $total")
        println("Sequenze interrotte da violazioni note: $known")
        if (failures.isNotEmpty()) {
            // Per ogni oracolo violato, la sequenza minima più corta tra quelle trovate.
            val byOracle = failures.groupBy { it.oracle }
            val report = byOracle.map { (oracle, all) ->
                "$oracle: ${all.size} sequenze, seed ${all.take(5).map { it.seed }}\n${all.minBy { it.steps }.message}"
            }
            throw AssertionError(report.joinToString("\n"), failures.first())
        }
        val missing = REQUIRED_COVERAGE.filter { (total[it] ?: 0) == 0 }
        assertTrue(missing.isEmpty(), "Il generatore non raggiunge: $missing")
    }

    @Test
    fun `ENG-T08 the same seed gives the same trace and the same persisted state`() {
        for (seed in firstSeed until firstSeed + 25) {
            val ops = Generator(seed).sequence()
            assertEquals(ops, Generator(seed).sequence(), "seed $seed")
            val (first, second) = List(2) { Harness(ops) }
            // Se un oracolo fallisce lo segnala la campagna: qui conta che fallisca allo stesso modo.
            val outcomes = listOf(first, second).map { runCatching { it.run() }.exceptionOrNull()?.message }
            assertEquals(outcomes[0], outcomes[1], "seed $seed")
            assertEquals(first.trace, second.trace, "seed $seed")
            assertEquals(first.savedState, second.savedState, "seed $seed")
        }
    }

    private companion object {
        val REQUIRED_COVERAGE = listOf(
            "sessioni aperte",
            "fine:SESSION_ENDED_EMPTY", "fine:SESSION_ENDED_RESTRAINT_OPEN", "fine:SESSION_ENDED_BY_ATTESTATION",
            "fine:MONITORING_DISABLED",
            "critico:CRITICAL/ACTIVE", "critico:EMERGENCY/ACTIVE", "critico:CRITICAL/RESOLUTION_PENDING",
            "critico con persistenza degradata",
            "risoluzione:EVIDENCE", "risoluzione:USER_ATTESTATION", "risoluzione:MONITORING_DISABLED",
            "risoluzione:DEVICE_REMOVED",
            "motivo:EMPTY_SEAT_OBSERVED", "motivo:OCCUPANCY_OBSERVED", "motivo:RESTRAINT_CLOSED_ONLY",
            "motivo:SESSION_END_PENDING", "motivo:LINK_INTERRUPTED", "motivo:LINK_LOST_WITH_POSITIVE_HISTORY",
            "motivo:LINK_LOST_IN_TRANSIT", "motivo:RADIO_OFF", "motivo:PERMISSION_MISSING", "motivo:SYNC_PENDING",
            "motivo:SENSOR_STATE_UNKNOWN", "motivo:OBSERVATION_STALE", "motivo:NEGATIVE_EVIDENCE_UNVERIFIED",
            "motivo:RECOVERY_GAP", "motivo:DEVICE_FAULT", "motivo:FIRMWARE_UNSUPPORTED", "motivo:HARDWARE_ALARM",
            "motivo:PROFILE_RESEARCH_ONLY", "motivo:MONITORING_DISABLED", "motivo:NO_ACTIVE_SESSION",
            "ripristino nello stesso boot", "ripristino con boot nuovo", "stato illeggibile",
            "crash durante il commit", "crash con stato non salvato", "crash con consegna in corso",
            "commit falliti", "tick mancati", "prese visione", "rimozioni", "duplicati", "allarmi interrotti da soli",
            "sequenza:OLD", "sequenza:SAME_SEQUENCE_NEW_KEY", "sequenza:NEW_EPOCH", "sequenza:RETIRED_EPOCH",
            "consegna:FAIL", "consegna:BLOCK", "consegna:THROW", "consegna:HANG",
            "eseguiti:SESSION_CONFIRMATION", "eseguiti:ALERT", "eseguiti:ALERT_UPDATE", "eseguiti:ALERT_STOP",
        )
    }
}
