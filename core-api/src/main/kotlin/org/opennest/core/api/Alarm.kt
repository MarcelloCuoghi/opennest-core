package org.opennest.core.api

enum class AlarmLevel { INFO, WARNING, CRITICAL, EMERGENCY }

enum class DeliveryChannel { SYSTEM_NOTIFICATION, LOCAL_AUDIO, VIBRATION, IN_APP, REMOTE_MESSAGE }

enum class AlertIntensity { NORMAL, HIGH, MAX }

enum class IntentKind { SESSION_CONFIRMATION, ALERT, ALERT_UPDATE, ALERT_STOP }

/**
 * `ACCEPTED_BY_PLATFORM` non prova che una persona abbia visto o sentito l'avviso (RFC-004 §9).
 * `ATTEMPTED` e `CONFIRMED_BY_PROVIDER` sono riservati: nessuna consegna della 0.x li produce.
 */
enum class DeliveryStatus {
    QUEUED, ATTEMPTED, ACCEPTED_BY_PLATFORM,
    CONFIRMED_BY_PROVIDER, FAILED, BLOCKED, UNKNOWN,
}

/** Intento di allarme. L'app compone i testi: il Core non produce stringhe di interfaccia. */
data class AlarmIntent(
    val idempotencyKey: String,
    val kind: IntentKind,
    val incidentId: IncidentId?,
    val sessionId: SessionId?,
    /** `null` per `ALERT_PATH_COMPROMISED`. */
    val deviceId: DeviceId?,
    val level: AlarmLevel,
    val channel: DeliveryChannel,
    val intensity: AlertIntensity,
    val continuous: Boolean,
    /** Dell'incidente al momento dell'emissione; 0 per `SESSION_CONFIRMATION`. */
    val actionRevision: Long,
    val intentSeq: Long,
    val recipientId: String?,
    val reasons: Set<ReasonCode>,
)

/** Esito di `AlertDelivery`; non porta l'istante, lo assegna l'engine nella ricevuta. */
data class DeliveryOutcome(val status: DeliveryStatus, val failureCode: String?)

data class DeliveryReceipt(
    val idempotencyKey: String,
    val status: DeliveryStatus,
    val failureCode: String?,
    /** Assegnato dall'engine. */
    val observedAt: MonotonicInstant,
)
