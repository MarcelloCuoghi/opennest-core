package org.opennest.core.alarm

import org.opennest.core.api.AlertIntensity
import org.opennest.core.api.DeliveryChannel
import org.opennest.core.api.DeviceId
import org.opennest.core.api.IncidentId
import org.opennest.core.api.IntentKind
import org.opennest.core.api.SessionId

/**
 * Richiesta di emissione di intenti (RFC-004 §9, tabella normativa). Ogni `Emission` è **una** emissione:
 * incrementa `intentSeq` dell'incidente di 1 e tutti i suoi canali condividono la sequenza.
 * Le producono incidenti ed escalation; le trasforma in `AlarmIntent` e voci di outbox la consegna.
 */
data class Emission(
    val kind: IntentKind,
    /** `null` solo per `SESSION_CONFIRMATION`. */
    val incidentId: IncidentId?,
    /** Per `SESSION_CONFIRMATION`. */
    val deviceId: DeviceId? = null,
    val sessionId: SessionId? = null,
    /** Canali della riga. Per `ALERT_STOP` sono quelli da fermare, calcolati dal produttore. */
    val channels: Set<DeliveryChannel>,
    val intensity: AlertIntensity = AlertIntensity.NORMAL,
)

/**
 * Esito di una ricevuta rilevante per `ALERT_PATH_COMPROMISED` (RFC-004 §4, §9, §6): lo produce la
 * consegna e lo consuma la gestione degli incidenti.
 */
sealed interface PathEvent {
    /**
     * Ricevuta `BLOCKED` o `FAILED`. [family] è la famiglia dell'incidente dell'intento, `null` per un
     * `SESSION_CONFIRMATION`. Per le famiglie `ALERT_PATH_COMPROMISED` non ha effetto (nessuna ricorsione).
     */
    data class Failed(val channel: DeliveryChannel, val family: RiskFamily?) : PathEvent

    /** Ricevuta `ACCEPTED_BY_PLATFORM` su [channel]: lo toglie da `blockedChannels` (qualunque intento). */
    data class Accepted(val channel: DeliveryChannel) : PathEvent
}

/** Insieme di canali da fermare per un `ALERT_STOP`: audio e vibrazione, o tutti i canali attivi. */
enum class StopScope { AUDIO_AND_VIBRATION, ALL }

internal val CONTINUOUS_CAPABLE: Set<DeliveryChannel> = setOf(DeliveryChannel.LOCAL_AUDIO, DeliveryChannel.VIBRATION)

/** Canali da fermare per [incident] (RFC-004 §9): quelli presenti in `activeChannels`. */
internal fun stopChannels(incident: AlarmIncident, scope: StopScope): Set<DeliveryChannel> = when (scope) {
    StopScope.ALL -> incident.activeChannels.keys
    StopScope.AUDIO_AND_VIBRATION -> incident.activeChannels.keys.intersect(CONTINUOUS_CAPABLE)
}
