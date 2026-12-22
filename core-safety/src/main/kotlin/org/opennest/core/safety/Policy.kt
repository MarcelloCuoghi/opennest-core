package org.opennest.core.safety

import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.ProfileId

/**
 * Parametri di policy (RFC-003 §4.3). Le soglie sono parametri, mai costanti di sicurezza: i valori
 * di laboratorio dell'RFC servono solo a test sintetici e simulatore, NON all'uso reale.
 */
data class SafetyPolicy(
    val version: String,
    /** Grazia dopo un ripristino o dopo la fine di una causa locale. */
    val recoveryGraceMs: Long,
    /** Durata massima della lettura «causa locale» in sessione. */
    val localLossEscalationMs: Long,
    /** Sosta massima che non interrompe un viaggio (§5.5). */
    val vehicleStopToleranceMs: Long,
    /** Durata minima del viaggio con il collegamento connesso (§5.5). */
    val coTravelMinMs: Long,
    /** Età massima del contesto di viaggio confermato (§5.5). */
    val motionMaxAgeMs: Long,
    val byProfile: Map<ProfileId, ProfilePolicy>,
)

data class ProfilePolicy(
    /** Obbligatoria per ogni capacità `HEARTBEAT` o `READ_ON_DEMAND`. */
    val maxObservationAgeMs: Map<PhysicalSignal, Long>,
    /** *G*: tolleranza prima di classificare il collegamento come perso. */
    val linkLossGraceMs: Long,
    /** Attesa dello stato primario dopo una connessione. */
    val syncTimeoutMs: Long,
    /** Permanenza richiesta all'evidenza di fine sessione. */
    val sessionEndConfirmMs: Long,
)
