package org.opennest.core.safety

import org.opennest.core.api.Deadline
import org.opennest.core.api.DeadlineUrgency
import org.opennest.core.api.LinkState
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.PhoneMotion
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.UpdateMode
import org.opennest.core.api.elapsedSince

/**
 * Prossima valutazione per timer (RFC-003 §11): minimo dei candidati dell'elenco chiuso, solo se
 * strettamente successivi a [now] e dello stesso boot. Urgenza `CRITICAL_WINDOW` se almeno un
 * candidato pendente appartiene a un dispositivo in sessione, altrimenti `NORMAL`.
 *
 * Scelte prudenti sull'elenco chiuso:
 * - «*P* non corrente» dei candidati 3 e 4 si legge come «primario non utilizzabile» (§7.1), cioè
 *   anche con stato `UNKNOWN`: il candidato in più può solo anticipare un `Tick`, mai ritardarlo;
 * - i candidati 7 e 8 valgono solo se la perdita è «in viaggio» a [now] (§5.5).
 */
internal fun nextEvaluation(state: SafetyState, now: MonotonicInstant, policy: SafetyPolicy): Deadline? {
    var earliest: MonotonicInstant? = null
    var critical = false

    fun add(candidate: MonotonicInstant?, inSession: Boolean) {
        if (candidate == null) return
        val ahead = candidate.elapsedSince(now) ?: return // altro boot: non confrontabile, non conta
        if (ahead <= 0) return // non strettamente successivo a now
        if (inSession) critical = true
        val current = earliest
        if (current == null || candidate.elapsedMs < current.elapsedMs) earliest = candidate
    }

    for (device in state.devices.values) {
        val inSession = device.session != null
        val profilePolicy = policy.byProfile[device.config.profile.profileId]
        val link = device.link
        val connected = link.state == LinkState.CONNECTED

        if (inSession) {
            if (!connected) {
                if (isLocalLoss(device, state.platform, policy)) {
                    // 1. perdita locale: fine della lettura «causa locale»
                    add(link.notConnectedSince?.plusMs(policy.localLossEscalationMs), true)
                } else {
                    // 2. non connesso senza perdita locale
                    add(graceEnd(device, policy), true)
                    add(device.primaryGap?.transientUntil, true)
                }
            } else if (!isPrimaryUsable(device, now, policy)) {
                // 3. connesso e primario non utilizzabile
                if (profilePolicy != null) add(link.connectedSince?.plusMs(profilePolicy.syncTimeoutMs), true)
                add(device.primaryGap?.transientUntil, true)
            }
            // 6. conferma della fine sessione
            val endCandidate = device.session?.endCandidate
            if (endCandidate != null && profilePolicy != null) {
                add(endCandidate.since.plusMs(profilePolicy.sessionEndConfirmMs), true)
            }
            // 7 e 8. perdita in viaggio
            if (isLossInTransit(device, state.motion, now, policy)) {
                if (state.motion.motion == PhoneMotion.STATIONARY) {
                    add(state.motion.since?.plusMs(policy.vehicleStopToleranceMs), true)
                }
                add(state.motion.confirmedAt?.plusMs(policy.motionMaxAgeMs), true)
            }
        } else if (connected && profilePolicy != null && !isPrimaryUsable(device, now, policy)) {
            // 4. nessuna sessione, connesso e primario non utilizzabile
            add(link.connectedSince?.plusMs(profilePolicy.syncTimeoutMs), false)
        }

        // 5. scadenza d'età dell'ultimo record del primario e dell'allarme locale
        val signals = listOfNotNull(device.config.profile.primarySignal, PhysicalSignal.DEVICE_LOCAL_ALARM).distinct()
        for (signal in signals) {
            val mode = device.config.profile.capabilities[signal]?.semantics?.updateMode
            if (mode != UpdateMode.HEARTBEAT && mode != UpdateMode.READ_ON_DEMAND) continue
            if (recordValidity(device, signal, now, policy) != EvidenceValidity.CURRENT) continue
            val record = device.latestBySignal[signal] ?: continue
            val maxAge = profilePolicy?.maxObservationAgeMs?.get(signal) ?: continue
            add(record.receivedAt.plusMs(maxAge), inSession)
        }
    }

    val at = earliest ?: return null
    return Deadline(at, if (critical) DeadlineUrgency.CRITICAL_WINDOW else DeadlineUrgency.NORMAL)
}
