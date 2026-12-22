package org.opennest.integration

import org.opennest.core.api.CapabilityAccess
import org.opennest.core.api.CapabilityDescriptor
import org.opennest.core.api.DeviceProfile
import org.opennest.core.api.ObservationSemantics
import org.opennest.core.api.OrderingGuarantee
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.ProfileId
import org.opennest.core.api.StateOnConnect
import org.opennest.core.api.UpdateMode
import org.opennest.core.safety.SafetyPolicy
import org.opennest.testfixtures.Synthetic

/** Tipo di dispositivo associato a uno slot dell'host. */
internal enum class Kind { PAD, CLIP }

/** Dispositivi sintetici della campagna. Soglie SOLO per test e simulazione, NON per l'uso reale. */
internal object Devices {
    private fun capability(mode: UpdateMode, ordering: OrderingGuarantee, connectSampleFresh: Boolean) =
        CapabilityDescriptor(
            CapabilityAccess.READABLE,
            ObservationSemantics(
                updateMode = mode,
                heartbeatIntervalMs = if (mode == UpdateMode.HEARTBEAT) 5_000 else null,
                stateOnConnect = StateOnConnect.READ_AVAILABLE,
                ordering = ordering,
                connectSampleFresh = connectSampleFresh,
            ),
        )

    /** Cuscino con heartbeat e sequenza del dispositivo; anche allarme locale e batteria. */
    val pad: DeviceProfile = Synthetic.padProfile.copy(
        capabilities = Synthetic.padProfile.capabilities + mapOf(
            PhysicalSignal.DEVICE_LOCAL_ALARM to
                capability(UpdateMode.HEARTBEAT, OrderingGuarantee.DEVICE_SEQUENCE, connectSampleFresh = true),
            PhysicalSignal.DEVICE_BATTERY to
                capability(UpdateMode.ON_CHANGE, OrderingGuarantee.CONNECTION_ORDER, connectSampleFresh = true),
        ),
    )

    /** Stesso cuscino con un altro profilo: cambiarlo rende storici i record precedenti. */
    val padAlt: DeviceProfile = pad.copy(profileId = ProfileId("synthetic-pad/2"))

    /** Clip a notifica, ordinata dalla connessione, con campione di connessione non fresco (DEV-012). */
    val clip: DeviceProfile = Synthetic.padProfile.copy(
        profileId = ProfileId("synthetic-clip/1"),
        model = "Clip",
        primarySignal = PhysicalSignal.RESTRAINT_CLOSURE,
        capabilities = mapOf(
            PhysicalSignal.RESTRAINT_CLOSURE to
                capability(UpdateMode.ON_CHANGE, OrderingGuarantee.CONNECTION_ORDER, connectSampleFresh = false),
        ),
    )

    val safetyPolicy: SafetyPolicy = run {
        val base = Synthetic.safetyPolicy.byProfile.getValue(Synthetic.padProfileId)
        val padPolicy = base.copy(
            maxObservationAgeMs = mapOf(
                PhysicalSignal.SEAT_OCCUPANCY to Limits.MAX_AGE,
                PhysicalSignal.DEVICE_LOCAL_ALARM to Limits.MAX_AGE,
            ),
        )
        Synthetic.safetyPolicy.copy(
            byProfile = mapOf(
                pad.profileId to padPolicy,
                padAlt.profileId to padPolicy,
                clip.profileId to base.copy(maxObservationAgeMs = emptyMap()),
            ),
        )
    }

    val alarmPolicy = Synthetic.alarmPolicy

    /** Il modello usa costanti proprie: qui si verifica solo che coincidano con la policy passata all'engine. */
    fun checkLimits() {
        val profile = safetyPolicy.byProfile.values
        check(profile.all { it.linkLossGraceMs == Limits.LINK_GRACE && it.syncTimeoutMs == Limits.SYNC })
        check(profile.all { it.sessionEndConfirmMs == Limits.END_CONFIRM })
        check(safetyPolicy.recoveryGraceMs == Limits.RECOVERY_GRACE)
        check(safetyPolicy.localLossEscalationMs == Limits.LOCAL_LOSS)
        check(safetyPolicy.vehicleStopToleranceMs == Limits.STOP_TOLERANCE)
        check(safetyPolicy.coTravelMinMs == Limits.CO_TRAVEL)
        check(safetyPolicy.motionMaxAgeMs == Limits.MOTION_AGE)
        check(alarmPolicy.ackHoldMs == Limits.ACK_HOLD && alarmPolicy.emergencyAfterMs == Limits.EMERGENCY_AFTER)
        check(alarmPolicy.localAlertRetryMs == Limits.RETRY)
        check(alarmPolicy.steps.single { it.stepId == "critical-1" }.afterMs == Limits.SECOND_STEP)
    }
}

/** Tempi del simulatore (RFC-003 §4.3, RFC-004 §8), in millisecondi. NON validati. */
internal object Limits {
    const val MAX_AGE = 15_000L
    const val LINK_GRACE = 3_000L
    const val SYNC = 5_000L
    const val END_CONFIRM = 2_000L
    const val RECOVERY_GRACE = 10_000L
    const val LOCAL_LOSS = 60_000L
    const val STOP_TOLERANCE = 30_000L
    const val CO_TRAVEL = 60_000L
    const val MOTION_AGE = 30_000L
    const val ACK_HOLD = 60_000L
    const val EMERGENCY_AFTER = 60_000L
    const val RETRY = 5_000L
    const val SECOND_STEP = 10_000L
}
