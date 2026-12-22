package org.opennest.integration

import org.opennest.core.api.LinkState
import kotlin.test.Test

/** Sequenze minime trovate dalla campagna. Un test rosso qui è un difetto accertato (vedi [KnownViolation]). */
class EngineRegressionTest {
    private val enabled = Op.Configure(slot = 0, setup = Setup.ENABLED, confirmed = false)
    private val connected = Op.Link(slot = 0, state = LinkState.CONNECTED, cause = null, id = ConnId.NEW)
    private val hardwareAlarm = Op.Observe(slot = 0, signal = Sig.ALARM, value = Tri.POSITIVE)

    /**
     * RFC-004 §8 (condizione 7) e §10 passo 4. Il secondo ripristino lascia la valutazione a `RECOVERY_GAP`,
     * non transitoria ma identica alla precedente: non arriva nessun `AssessmentChanged`, l'attesa non finisce
     * e l'incidente non riceve più `critical-1` né passa a `EMERGENCY`.
     */
    @Test
    fun `ALM-T16 a second recovery with an unchanged assessment still allows EMERGENCY`() {
        Campaign.run(
            listOf(
                enabled, connected, hardwareAlarm,
                Op.Crash(newBoot = false), Op.Crash(newBoot = false),
                Op.Advance(60_000),
            ),
        )
    }

    /** Controprova: con un solo ripristino la valutazione cambia e l'escalation prosegue. */
    @Test
    fun `ALM-T16 a single recovery allows EMERGENCY after the non transient assessment`() {
        Campaign.run(listOf(enabled, connected, hardwareAlarm, Op.Crash(newBoot = false), Op.Advance(60_000)))
    }

    /**
     * RFC-004 §4 e §14 (`MONITORING_DEGRADED` non si sopprime durante una sessione). La stessa valutazione porta
     * l'allarme hardware in `RESOLUTION_PENDING` e scopre `OBSERVATION_STALE`: le aperture precedono le
     * transizioni (§13), quindi il critico risulta ancora `ACTIVE` e l'avviso di degrado non si apre più.
     */
    @Test
    fun `ALM-T31 a hardware alarm that ends does not hide a degraded monitoring`() {
        Campaign.run(
            listOf(
                enabled, connected,
                Op.Observe(slot = 0, signal = Sig.PRIMARY, value = Tri.POSITIVE),
                hardwareAlarm,
                Op.Advance(15_000),
                Op.Observe(slot = 0, signal = Sig.ALARM, value = Tri.END),
            ),
        )
    }

    /**
     * RFC-004 §6: un `HARDWARE_ALARM` in `RESOLUTION_PENDING` torna `ACTIVE` con `localAlarm = ACTIVE_CURRENT`,
     * senza condizioni sulla classe (§4 la pone solo per l'apertura). Con la sessione aperta e il firmware diventato
     * non supportato l'incidente resta invece `RESOLUTION_PENDING`, senza suono, mentre l'allarme è attivo.
     */
    @Test
    fun `ALM-T44 a hardware alarm active again returns ACTIVE even if the profile became research only`() {
        Campaign.run(
            listOf(
                enabled, connected,
                Op.Observe(slot = 0, signal = Sig.PRIMARY, value = Tri.POSITIVE),
                hardwareAlarm,
                Op.Observe(slot = 0, signal = Sig.ALARM, value = Tri.END),
                Op.Configure(slot = 0, setup = Setup.FIRMWARE_UNSUPPORTED, confirmed = false),
                hardwareAlarm,
            ),
        )
    }
}
