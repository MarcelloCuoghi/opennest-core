package org.opennest.core.safety

import org.opennest.core.api.LinkCause
import org.opennest.core.api.LinkState
import org.opennest.core.api.MonitoringClass
import org.opennest.core.api.MonotonicInstant

// `ProcessRecovered` (RFC-003 §10.2).

internal fun ingestProcessRecovered(state: SafetyState, now: MonotonicInstant, policy: SafetyPolicy): IngressStep {
    val devices = state.devices.mapValues { (_, device) -> recoverDevice(device, now, policy) }
    // Le condizioni restano quelle salvate; con boot cambiato l'istante di presenza diventa `now`.
    val platform = state.platform.mapValues { (_, since) -> if (since.boot == now.boot) since else now }
    // Il contesto di viaggio riparte da UNKNOWN (H-34); `lostInTransit` è già falso in ogni dispositivo.
    return IngressStep.Ok(state.copy(devices = devices, platform = platform, motion = MotionStatus.UNKNOWN))
}

private fun recoverDevice(device: DeviceSafetyMemory, now: MonotonicInstant, policy: SafetyPolicy): DeviceSafetyMemory {
    val link = device.link
    val keepsLossInstant = link.state != LinkState.CONNECTED && link.notConnectedSince?.boot == now.boot
    val recoveredLink = link.copy(
        state = LinkState.DISCONNECTED,
        runtimeConnectionId = null,
        lastLossCause = LinkCause.UNKNOWN,
        connectedSince = null,
        notConnectedSince = if (keepsLossInstant) link.notConnectedSince else now,
        graceFrom = now,
        graceOrigin = GraceOrigin.RECOVERY,
        lostInTransit = false,
    )
    val session = device.session
    // Un `primaryGap` salvato nello stesso boot resta invariato, così un ripristino non riapre la finestra transitoria.
    val gap = if (session == null) {
        null
    } else {
        device.primaryGap?.takeIf { it.since.boot == now.boot && it.transientUntil.boot == now.boot }
            ?: PrimaryGap(now, now.plusMs(policy.recoveryGraceMs + syncTimeoutMs(device, policy)))
    }
    return device.copy(
        link = recoveredLink,
        faults = emptyMap(),
        degraded = emptySet(),
        ordering = device.ordering.copy(dedupKeysThisConnection = emptyList()),
        session = session?.copy(endCandidate = null),
        primaryGap = gap,
        blindSinceRecovery = session == null && device.config.monitoringEnabled &&
            device.config.monitoringClass != MonitoringClass.RESEARCH_ONLY,
    )
}
