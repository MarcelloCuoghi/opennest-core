package org.opennest.integration

/** Fallimento di una sequenza generata, già ridotta. */
internal class SequenceFailure(val seed: Long, val oracle: String, val steps: Int, message: String, cause: Throwable) :
    AssertionError(message, cause)

/** Esecuzione e riduzione delle sequenze, con messaggi che riportano seed e passi. */
internal object Campaign {
    fun run(ops: List<Op>): Harness.Result = Harness(ops).run()

    fun runSeed(seed: Long): Harness.Result {
        val ops = Generator(seed).sequence()
        try {
            return run(ops)
        } catch (e: OracleViolation) {
            val minimal = reduce(ops, e.oracle)
            val again = violation(minimal)!!
            throw SequenceFailure(
                seed, e.oracle, minimal.size,
                buildString {
                    appendLine("Oracolo ${e.oracle} violato con seed $seed")
                    appendLine("Sequenza minima (${minimal.size} passi): ${again.message}")
                    minimal.forEachIndexed { i, op -> appendLine("  $i. $op") }
                    appendLine("Sequenza originale (${ops.size} passi): ${e.message}")
                    ops.forEachIndexed { i, op -> appendLine("  $i. $op") }
                },
                again,
            )
        }
    }

    private fun violation(ops: List<Op>): OracleViolation? = try {
        run(ops)
        null
    } catch (e: OracleViolation) {
        e
    }

    /** Toglie blocchi di passi, poi passi singoli, finché lo stesso oracolo continua a fallire. */
    fun reduce(ops: List<Op>, oracle: String): List<Op> {
        var current = ops
        var chunk = maxOf(1, current.size / 2)
        while (true) {
            var index = 0
            var removed = false
            while (index < current.size) {
                val candidate = current.take(index) + current.drop(index + chunk)
                if (violation(candidate)?.oracle == oracle) {
                    current = candidate
                    removed = true
                } else {
                    index += chunk
                }
            }
            if (chunk == 1 && !removed) return current
            if (chunk > 1) chunk /= 2
        }
    }
}
