package org.opennest.core.engine

import org.opennest.core.alarm.AlarmAuditRecord
import org.opennest.core.alarm.AlarmIncident
import org.opennest.core.alarm.AlarmUserAction
import org.opennest.core.api.AdapterEvent
import org.opennest.core.api.BootSessionId
import org.opennest.core.api.DeliveryReceipt
import org.opennest.core.api.DeviceId
import org.opennest.core.api.DeviceProfile
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.PlatformEvent
import org.opennest.core.api.SafetyAssessment
import org.opennest.core.safety.MonitoringSession
import org.opennest.core.safety.SafetyAuditRecord

/** Input dell'engine (RFC-007 §4). */
sealed interface EngineInput {
    data class FromAdapter(val event: AdapterEvent) : EngineInput

    data class FromPlatform(val event: PlatformEvent) : EngineInput

    data class Configure(
        val deviceId: DeviceId,
        /** `null` = rimozione. */
        val profile: DeviceProfile?,
        val monitoringEnabled: Boolean,
        val firmwareSupported: Boolean,
        val riskReviewConfirmed: Boolean,
    ) : EngineInput

    /**
     * Il runtime ha inviato il `Configure` di tutti i dispositivi associati. Chiude una perdita di stato (§5):
     * senza questo input la perdita resta dichiarata anche dopo un riavvio.
     */
    data object ConfigurationCompleted : EngineInput

    data class User(val action: AlarmUserAction) : EngineInput

    data object Tick : EngineInput

    /** Interno: generato dall'engine, non inviato dall'host. */
    data class Receipt(val receipt: DeliveryReceipt) : EngineInput
}

enum class EnginePhase { STARTING, RUNNING, CLOSED }

/**
 * Stato letto dall'interfaccia (RFC-007 §6). Riflette solo stato salvato, salvo [persistenceDegraded]
 * (ENG-008). In `STARTING` l'assenza di incidenti non significa «nessun rischio».
 */
data class EngineSnapshot(
    val phase: EnginePhase,
    val assessments: Map<DeviceId, SafetyAssessment>,
    val sessions: Map<DeviceId, MonitoringSession>,
    /** Non `RESOLVED`, per livello decrescente e poi `IncidentId`. */
    val openIncidents: List<AlarmIncident>,
    val persistenceDegraded: Boolean,
    /** Lo stato salvato è andato perso e la riconfigurazione dei dispositivi non è ancora conclusa (§5). */
    val stateLost: Boolean,
    val lastCommitAt: MonotonicInstant?,
) {
    companion object {
        val STARTING: EngineSnapshot = EngineSnapshot(
            phase = EnginePhase.STARTING,
            assessments = emptyMap(),
            sessions = emptyMap(),
            openIncidents = emptyList(),
            persistenceDegraded = false,
            stateLost = false,
            lastCommitAt = null,
        )
    }
}

/** Audit di un input (RFC-007 §6). Niente dati personali. */
data class AuditEnvelope(
    val processId: String,
    val boot: BootSessionId,
    val at: MonotonicInstant,
    val wallClockMs: Long,
    val appVersion: String,
    /** Per esempio `"Platform.LinkChanged"`, `"User.Acknowledge"`, `"Recovery.Unreadable"`. */
    val inputKind: String,
    val safety: List<SafetyAuditRecord>,
    val alarm: List<AlarmAuditRecord>,
)

internal fun kindOf(input: EngineInput): String = when (input) {
    is EngineInput.FromAdapter -> when (input.event) {
        is AdapterEvent.Observation -> "Adapter.Observation"
        is AdapterEvent.CapabilityChanged -> "Adapter.CapabilityChanged"
        is AdapterEvent.Fault -> "Adapter.Fault"
    }
    is EngineInput.FromPlatform -> when (input.event) {
        is PlatformEvent.LinkChanged -> "Platform.LinkChanged"
        is PlatformEvent.ConditionsChanged -> "Platform.ConditionsChanged"
        is PlatformEvent.MotionChanged -> "Platform.MotionChanged"
    }
    is EngineInput.Configure -> "Configure"
    EngineInput.ConfigurationCompleted -> "ConfigurationCompleted"
    is EngineInput.User -> when (input.action) {
        is AlarmUserAction.Acknowledge -> "User.Acknowledge"
        is AlarmUserAction.ConfirmPhysicalCheck -> "User.ConfirmPhysicalCheck"
        is AlarmUserAction.SnoozeWarning -> "User.SnoozeWarning"
    }
    EngineInput.Tick -> "Tick"
    is EngineInput.Receipt -> "Receipt"
}
