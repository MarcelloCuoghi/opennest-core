package org.opennest.integration

import org.opennest.core.api.LinkCause
import org.opennest.core.api.LinkState
import org.opennest.core.api.ObservationQuality
import org.opennest.core.api.PhoneMotion
import org.opennest.core.api.PlatformCondition
import org.opennest.core.api.RuntimeAvailability
import kotlin.random.Random

/** Segnali generati. */
internal enum class Sig { PRIMARY, ALARM, BATTERY }

/** Sequenza e chiave dell'osservazione rispetto a quelle già inviate dal dispositivo. */
internal enum class Seq { NEXT, DUPLICATE, OLD, SAME_SEQUENCE_NEW_KEY, NEW_EPOCH, RETIRED_EPOCH }

internal enum class ConnId { NEW, SAME, OLD }

internal enum class Outcome { ACCEPT, FAIL, BLOCK, THROW, HANG }

internal enum class Target { ALL, AUDIO, NOTIFICATION }

internal enum class Setup { ENABLED, ALT_PROFILE, FIRMWARE_UNSUPPORTED, DISABLED, REMOVED }

/**
 * Passo di una sequenza. I riferimenti sono relativi (slot, «stesso id», indice di un incidente aperto): si
 * risolvono all'esecuzione, così una sequenza resta eseguibile anche dopo aver tolto passi (riduzione).
 */
internal sealed interface Op {
    data class Configure(val slot: Int, val setup: Setup, val confirmed: Boolean) : Op
    data class Link(val slot: Int, val state: LinkState, val cause: LinkCause?, val id: ConnId) : Op
    data class Observe(
        val slot: Int,
        val signal: Sig,
        val value: Tri,
        val quality: ObservationQuality = ObservationQuality.DIRECT,
        val seq: Seq = Seq.NEXT,
    ) : Op

    /** [signal] nullo = tutti i segnali del profilo. */
    data class Fault(val slot: Int, val signal: Sig?) : Op
    data class Capability(val slot: Int, val signal: Sig, val availability: RuntimeAvailability) : Op
    data class Conditions(val present: Set<PlatformCondition>) : Op
    data class Motion(val motion: PhoneMotion) : Op

    /** Con [ticks] falso le scadenze passano senza `Tick`. */
    data class Advance(val ms: Long, val ticks: Boolean = true) : Op

    /** L'[index]-esimo incidente aperto, o un identificativo inesistente se non ce ne sono. */
    data class Acknowledge(val index: Int) : Op
    data class ConfirmPhysicalCheck(val slot: Int) : Op
    data class Delivery(val outcome: Outcome, val target: Target) : Op

    /** L'[index]-esimo allarme continuo in corso termina da solo (ENG-015). */
    data class AlarmStopsByItself(val index: Int) : Op
    data class Commits(val fail: Boolean) : Op

    /**
     * Fine brusca del processo e riavvio. [during]: il processo muore mentre il commit di quell'input è in
     * corso (ENG-T02). [early]: i `Configure` del runtime arrivano prima della fine dell'avvio.
     * [interruptedAfter]: il primo riavvio muore dopo quel numero di `Configure`, prima di
     * `ConfigurationCompleted` (ENG-T24).
     */
    data class Crash(
        val newBoot: Boolean,
        val downMs: Long = 1_000,
        val unreadable: Boolean = false,
        val during: Op? = null,
        val early: Boolean = false,
        val interruptedAfter: Int? = null,
    ) : Op
}

/** Generatore a seed: metà passi singoli, metà frasi che portano negli stati rari. */
internal class Generator(seed: Long) {
    private val random = Random(seed)
    private val out = mutableListOf<Op>()

    fun sequence(): List<Op> {
        repeat(2) { slot -> if (chance(90)) out += Op.Configure(slot, Setup.ENABLED, confirmed = false) }
        val phrases = random.nextInt(6, 22)
        repeat(phrases) { if (chance(45)) out += single() else phrase() }
        return out.toList()
    }

    private fun chance(percent: Int) = random.nextInt(100) < percent
    private fun <T> pick(items: List<T>): T = items[random.nextInt(items.size)]
    private inline fun <reified E : Enum<E>> any(): E = pick(enumValues<E>().toList())
    private fun slot() = if (chance(65)) 0 else 1
    // Anche valori un millisecondo prima dei confini.
    private fun delay() = pick(
        listOf(
            0L, 1L, 500L, 1_000L, 1_999L, 2_000L, 2_999L, 3_000L,
            5_000L, 7_000L, 10_000L, 15_000L, 30_000L, 60_000L,
        ),
    )
    private fun advance(ms: Long = delay()) = Op.Advance(ms, ticks = chance(85))
    private fun quality() = if (chance(75)) ObservationQuality.DIRECT else any<ObservationQuality>()
    private fun lossCause() = pick(LinkCause.entries)
    private fun connect(slot: Int) = Op.Link(slot, LinkState.CONNECTED, null, ConnId.NEW)
    private fun lose(slot: Int) =
        Op.Link(slot, pick(listOf(LinkState.DISCONNECTED, LinkState.UNAVAILABLE)), lossCause(), ConnId.SAME)

    private fun single(): Op = when (random.nextInt(100)) {
        in 0..5 -> Op.Configure(slot(), any<Setup>(), confirmed = chance(50))
        in 6..19 -> {
            val state = any<LinkState>()
            val cause = lossCause().takeIf { state == LinkState.DISCONNECTED || state == LinkState.UNAVAILABLE }
            Op.Link(slot(), state, cause, if (chance(60)) ConnId.NEW else any<ConnId>())
        }
        in 20..39 -> observe(slot())
        in 40..42 -> Op.Fault(slot(), if (chance(40)) null else any<Sig>())
        in 43..46 -> Op.Capability(slot(), if (chance(70)) Sig.PRIMARY else Sig.ALARM, any<RuntimeAvailability>())
        in 47..50 -> Op.Conditions(PlatformCondition.entries.filter { chance(25) }.toSet())
        in 51..54 -> Op.Motion(any<PhoneMotion>())
        in 55..73 -> advance()
        in 74..78 -> Op.Acknowledge(random.nextInt(4))
        in 79..81 -> Op.ConfirmPhysicalCheck(slot())
        in 82..86 -> Op.Delivery(if (chance(40)) Outcome.ACCEPT else any<Outcome>(), any<Target>())
        in 87..88 -> Op.AlarmStopsByItself(random.nextInt(4))
        in 89..92 -> Op.Commits(fail = chance(45))
        else -> crash()
    }

    private fun observe(slot: Int) = Op.Observe(
        slot = slot,
        signal = if (chance(70)) Sig.PRIMARY else any<Sig>(),
        value = pick(listOf(Tri.POSITIVE, Tri.POSITIVE, Tri.END, Tri.END, Tri.UNKNOWN)),
        quality = quality(),
        seq = if (chance(65)) Seq.NEXT else any<Seq>(),
    )

    private fun crash(): Op.Crash {
        val slot = slot()
        val inputs = listOf(observe(slot), lose(slot), connect(slot), Op.ConfirmPhysicalCheck(slot))
        val during = if (chance(30)) pick(inputs) else null
        return Op.Crash(
            newBoot = chance(35),
            downMs = delay(),
            unreadable = chance(12),
            during = during,
            early = chance(30),
            interruptedAfter = if (chance(20)) random.nextInt(2) else null,
        )
    }

    private fun occupied(slot: Int) {
        out += connect(slot)
        // La clip non può ridurre il rischio con il campione di connessione: spesso serve un secondo record.
        repeat(random.nextInt(1, 3)) { out += Op.Observe(slot, Sig.PRIMARY, Tri.POSITIVE) }
    }

    private fun beats(slot: Int, times: Int, value: Tri) = repeat(times) {
        out += Op.Advance(5_000)
        out += Op.Observe(slot, Sig.PRIMARY, value)
    }

    private fun phrase() {
        val slot = slot()
        when (random.nextInt(13)) {
            0, 1 -> {
                occupied(slot)
                beats(slot, random.nextInt(3), Tri.POSITIVE)
            }
            2, 3 -> { // perdita del collegamento, fino a EMERGENCY
                occupied(slot)
                out += lose(slot)
                repeat(random.nextInt(1, 5)) { out += advance() }
                if (chance(50)) occupied(slot)
            }
            4 -> { // presa visione e scadenza
                out += Op.Acknowledge(random.nextInt(3))
                out += advance()
                if (chance(50)) out += Op.Advance(60_000)
            }
            5 -> { // fine della sessione
                out += Op.Observe(slot, Sig.PRIMARY, Tri.END)
                if (chance(50)) out += Op.Observe(slot, Sig.PRIMARY, Tri.END)
                out += advance(pick(listOf(1_999L, 2_000L, 3_000L)))
            }
            6 -> { // allarme hardware, anche con ripristini ravvicinati
                if (chance(60)) out += connect(slot)
                out += Op.Observe(slot, Sig.ALARM, Tri.POSITIVE)
                repeat(random.nextInt(3)) { out += pick(listOf(crash(), advance(), Op.Acknowledge(0))) }
                if (chance(40)) out += Op.Observe(slot, Sig.ALARM, Tri.END)
            }
            7, 8 -> { // viaggio con il collegamento connesso, poi perdita
                occupied(slot)
                repeat(random.nextInt(4, 7)) {
                    out += Op.Motion(PhoneMotion.VEHICLE_MOVING)
                    out += Op.Observe(slot, Sig.PRIMARY, Tri.POSITIVE)
                    out += Op.Advance(14_000)
                }
                out += Op.Motion(PhoneMotion.VEHICLE_MOVING)
                out += lose(slot)
                out += Op.Advance(pick(listOf(2_000L, 3_000L, 10_000L)))
                out += pick(listOf(Op.Motion(any<PhoneMotion>()), advance(30_000), crash()))
                out += advance()
            }
            9 -> { // causa locale, spenta e riaccesa
                val local = pick(listOf(PlatformCondition.RADIO_OFF, PlatformCondition.TRANSPORT_PERMISSION_MISSING))
                if (chance(70)) occupied(slot)
                out += Op.Conditions(setOf(local))
                repeat(random.nextInt(1, 3)) { out += advance() }
                if (chance(60)) out += Op.Conditions(emptySet())
                out += advance()
            }
            10 -> { // persistenza guasta
                out += Op.Commits(fail = true)
                repeat(random.nextInt(1, 4)) { out += single() }
                if (chance(80)) out += Op.Commits(fail = false)
            }
            11 -> { // crash e riavvii
                repeat(random.nextInt(1, 3)) {
                    out += crash()
                    out += advance()
                }
            }
            else -> { // collegamento intermittente senza letture
                repeat(random.nextInt(2, 5)) {
                    out += connect(slot)
                    out += advance(pick(listOf(1_000L, 2_000L, 4_000L)))
                    out += lose(slot)
                    out += advance(pick(listOf(1_000L, 2_000L)))
                }
            }
        }
    }
}
