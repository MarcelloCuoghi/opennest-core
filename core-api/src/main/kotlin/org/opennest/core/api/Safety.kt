package org.opennest.core.api

/**
 * Stato di sicurezza (RFC-003 §8.1). `EMPTY_OBSERVED` significa «seduta rilevata vuota con dato
 * fresco e diretto», non «bambino al sicuro». Lo produce solo il Core, mai un adattatore (DEV-001).
 */
enum class SafetyStatus {
    NOT_MONITORING, EMPTY_OBSERVED, MONITORING,
    ATTENTION_REQUIRED, DANGER, MONITORING_LOST,
}

enum class ReasonCode {
    // stato normale e sessione
    OCCUPANCY_OBSERVED, RESTRAINT_CLOSED_ONLY, EMPTY_SEAT_OBSERVED, NO_ACTIVE_SESSION,
    SESSION_STARTED, SESSION_END_PENDING, SESSION_ENDED_EMPTY, SESSION_ENDED_RESTRAINT_OPEN,
    SESSION_ENDED_BY_ATTESTATION, MONITORING_DISABLED, PROFILE_RESEARCH_ONLY,

    // osservabilità
    LINK_INTERRUPTED, LINK_LOST_WITH_POSITIVE_HISTORY, LINK_LOST_IN_TRANSIT,
    RADIO_OFF, PERMISSION_MISSING, SYNC_PENDING, SENSOR_STATE_UNKNOWN,
    OBSERVATION_STALE, NEGATIVE_EVIDENCE_UNVERIFIED,
    RESTART_RECOVERY, RECOVERY_GAP, STATE_LOST,

    // dispositivo e piattaforma
    DEVICE_FAULT, FIRMWARE_UNSUPPORTED, HARDWARE_ALARM, BATTERY_LOW, ALERT_PATH_BLOCKED,

    // riservato
    SEPARATION_CONFIRMED,
}

/** Vista dell'ultimo record `LocalAlarm`. `NOT_CURRENT` include l'assenza del segnale. */
enum class LocalAlarmView { ACTIVE_CURRENT, INACTIVE_CURRENT, NOT_CURRENT }

data class SafetyAssessment(
    val deviceId: DeviceId,
    /** Da 1; +1 a ogni cambiamento (RFC-003 §12). */
    val revision: Long,
    val status: SafetyStatus,
    val primaryReason: ReasonCode,
    /** Contiene [primaryReason] e i motivi secondari. */
    val reasons: Set<ReasonCode>,
    val localAlarm: LocalAlarmView,
    /** Record da cui deriva [localAlarm], se esiste. */
    val localAlarmRecordId: RecordId?,
    /** Il segnale primario è corrente e soddisfa RFC-003 §4.2; falso senza primario corrente. */
    val primaryCanReduceRisk: Boolean,
    val evidenceIds: Set<EvidenceId>,
    val sessionId: SessionId?,
    val monitoringClass: MonitoringClass,
    val maturity: MaturityLevel,
    /** Istante dell'ultimo cambiamento. */
    val evaluatedAt: MonotonicInstant,
)

sealed interface SessionEvent {
    val deviceId: DeviceId
    val sessionId: SessionId
    val at: MonotonicInstant

    data class Started(
        override val deviceId: DeviceId,
        override val sessionId: SessionId,
        override val at: MonotonicInstant,
        val origin: SessionOrigin,
        val recordId: RecordId?,
    ) : SessionEvent

    data class Ended(
        override val deviceId: DeviceId,
        override val sessionId: SessionId,
        override val at: MonotonicInstant,
        /** `SESSION_ENDED_*` o `MONITORING_DISABLED`. */
        val reason: ReasonCode,
    ) : SessionEvent
}
