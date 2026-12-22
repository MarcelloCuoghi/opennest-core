package org.opennest.core.safety

import org.opennest.core.api.LinkCause
import org.opennest.core.api.LinkState
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.PhoneMotion
import org.opennest.core.api.PlatformCondition
import org.opennest.core.api.PlatformEvent

// Ingresso di collegamento, condizioni di piattaforma e contesto di viaggio (RFC-003 §5.2, §5.3, §5.5).

private val LOCAL_CONDITIONS = setOf(PlatformCondition.TRANSPORT_PERMISSION_MISSING, PlatformCondition.RADIO_OFF)

/** Ordine degli stati di un tentativo: `CONNECTING` → `CONNECTED` → terminale (§5.2). */
private fun linkRank(state: LinkState): Int = when (state) {
    LinkState.CONNECTING -> 0
    LinkState.CONNECTED -> 1
    LinkState.DISCONNECTED, LinkState.UNAVAILABLE -> 2
}

private fun isTerminal(state: LinkState): Boolean = linkRank(state) == 2

/** Regola «da `CONNECTED`» a uno stato non connesso (§5.2). La classificazione usa lo stato **prima** dell'azzeramento. */
private fun markLoss(
    device: DeviceSafetyMemory,
    newState: LinkState,
    cause: LinkCause?,
    motion: MotionStatus,
    receivedAt: MonotonicInstant,
    policy: SafetyPolicy,
): DeviceSafetyMemory = device.copy(
    link = device.link.copy(
        state = newState,
        lastLossCause = cause ?: LinkCause.UNKNOWN,
        connectedSince = null,
        notConnectedSince = receivedAt,
        graceFrom = receivedAt,
        graceOrigin = GraceOrigin.LOSS,
        lostInTransit = classifyLossInTransit(device, motion, receivedAt, policy),
    ),
)

/** Regola «verso `CONNECTED`» da uno stato non connesso (§5.2). */
private fun markConnected(device: DeviceSafetyMemory, connectionId: Long?, receivedAt: MonotonicInstant): DeviceSafetyMemory =
    device.copy(
        link = device.link.copy(
            state = LinkState.CONNECTED,
            runtimeConnectionId = connectionId ?: device.link.runtimeConnectionId,
            connectionSerial = device.link.connectionSerial + 1,
            connectedSince = receivedAt,
            notConnectedSince = null,
            graceFrom = null,
            graceOrigin = null,
            lostInTransit = false,
        ),
        faults = emptyMap(),
        degraded = emptySet(),
        ordering = device.ordering.copy(dedupKeysThisConnection = emptyList()),
    )

internal fun ingestLinkChanged(
    state: SafetyState,
    event: PlatformEvent.LinkChanged,
    receivedAt: MonotonicInstant,
    policy: SafetyPolicy,
): IngressStep {
    val device = state.devices[event.deviceId] ?: return IngressStep.Reject(RejectReason.UNKNOWN_DEVICE)
    if (isTerminal(event.state) && event.cause == null) return IngressStep.Reject(RejectReason.SCHEMA)
    val link = device.link
    val knownId = link.runtimeConnectionId
    if (knownId != null) {
        if (event.connectionId < knownId) return IngressStep.Reject(RejectReason.OBSOLETE_SEQUENCE)
        if (event.connectionId == knownId) {
            // Stesso stato, oppure un terminale dopo un terminale: idempotente, senza effetti.
            if (event.state == link.state || (isTerminal(event.state) && isTerminal(link.state))) return IngressStep.Ok(state)
            if (linkRank(event.state) < linkRank(link.state)) return IngressStep.Reject(RejectReason.OBSOLETE_SEQUENCE)
        }
    }
    val wasConnected = link.state == LinkState.CONNECTED
    var updated = device
    if (event.state == LinkState.CONNECTED) {
        // Disconnessione non segnalata (H-25): perdita con causa UNKNOWN e subito dopo la nuova connessione.
        if (wasConnected) updated = markLoss(updated, LinkState.DISCONNECTED, null, state.motion, receivedAt, policy)
        updated = markConnected(updated, event.connectionId, receivedAt)
    } else if (wasConnected) {
        updated = markLoss(updated, event.state, event.cause, state.motion, receivedAt, policy)
            .let { it.copy(link = it.link.copy(runtimeConnectionId = event.connectionId)) }
    } else {
        // Tra stati non connessi gli istanti restano invariati: un tentativo fallito non è una nuova perdita (H-26).
        updated = updated.copy(
            link = link.copy(
                state = event.state,
                runtimeConnectionId = event.connectionId,
                lastLossCause = event.cause ?: link.lastLossCause,
            ),
        )
    }
    return IngressStep.Ok(state.withDevice(updated))
}

internal fun ingestConditionsChanged(
    state: SafetyState,
    event: PlatformEvent.ConditionsChanged,
    receivedAt: MonotonicInstant,
    policy: SafetyPolicy,
): IngressStep {
    val previous = state.platform
    val conditions = event.conditions
    val platform = conditions.sortedBy { it.ordinal }.associateWith { previous[it] ?: receivedAt }
    val appeared = (conditions intersect LOCAL_CONDITIONS) - previous.keys
    val lastLocalCleared = previous.keys.any { it in LOCAL_CONDITIONS } && conditions.none { it in LOCAL_CONDITIONS }

    val devices = state.devices.mapValues { (_, device) ->
        when {
            // Lo stack Bluetooth può spegnersi senza callback di disconnessione (H-25).
            appeared.isNotEmpty() && device.link.state == LinkState.CONNECTED -> {
                val cause = if (PlatformCondition.TRANSPORT_PERMISSION_MISSING in appeared) {
                    LinkCause.PERMISSION_DENIED
                } else {
                    LinkCause.RADIO_OFF
                }
                markLoss(device, LinkState.DISCONNECTED, cause, state.motion, receivedAt, policy)
            }
            // Solo le perdite che erano locali con le condizioni precedenti ricevono la grazia (OBS-016).
            lastLocalCleared && device.link.state != LinkState.CONNECTED && isLocalLoss(device, previous, policy) ->
                grantLocalCauseGrace(device, receivedAt, policy)
            else -> device
        }
    }
    return IngressStep.Ok(state.copy(devices = devices, platform = platform))
}

private fun grantLocalCauseGrace(device: DeviceSafetyMemory, receivedAt: MonotonicInstant, policy: SafetyPolicy): DeviceSafetyMemory {
    val graced = device.copy(
        link = device.link.copy(
            graceOrigin = GraceOrigin.LOCAL_CAUSE_CLEARED,
            graceFrom = receivedAt,
            lastLossCause = LinkCause.UNKNOWN,
        ),
    )
    if (graced.session == null) return graced
    val end = graceEnd(graced, policy) ?: return graced
    val transientUntil = end.plusMs(syncTimeoutMs(graced, policy))
    val gap = graced.primaryGap?.copy(transientUntil = transientUntil) ?: PrimaryGap(receivedAt, transientUntil)
    return graced.copy(primaryGap = gap)
}

internal fun ingestMotionChanged(
    state: SafetyState,
    event: PlatformEvent.MotionChanged,
    receivedAt: MonotonicInstant,
    policy: SafetyPolicy,
): IngressStep {
    val previous = state.motion
    // Prima si chiudono le perdite in viaggio interrotte, con lo stato precedente a receivedAt (§5.5, OBS-T59c).
    val wasInTravel = isPhoneInTravel(previous, receivedAt, policy)
    val devices = state.devices.mapValues { (_, device) ->
        if (device.link.lostInTransit && !wasInTravel) device.copy(link = device.link.copy(lostInTransit = false)) else device
    }
    val sameCategory = previous.motion == event.motion
    val travelSince = when (event.motion) {
        PhoneMotion.VEHICLE_MOVING -> if (wasInTravel) previous.travelSince else receivedAt
        PhoneMotion.STATIONARY -> previous.travelSince
        PhoneMotion.ON_FOOT, PhoneMotion.UNKNOWN -> null
    }
    val motion = MotionStatus(
        motion = event.motion,
        since = if (sameCategory) previous.since ?: receivedAt else receivedAt,
        confirmedAt = receivedAt,
        travelSince = travelSince,
    )
    return IngressStep.Ok(state.copy(devices = devices, motion = motion))
}
