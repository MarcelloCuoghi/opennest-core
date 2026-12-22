package org.opennest.core.alarm

import org.opennest.core.api.AlarmLevel
import org.opennest.core.api.AlertIntensity
import org.opennest.core.api.DeliveryChannel

/**
 * Policy di simulazione di RFC-004 §8: SOLO per testare il motore, NON valida per l'uso reale.
 * Condivisa dai test del modulo.
 */
internal fun alarmTestPolicy(
    ackHoldMs: Long = 60_000,
    emergencyAfterMs: Long = 60_000,
    localAlertRetryMs: Long = 5_000,
    outboxRetentionMs: Long = 3_600_000,
): AlarmPolicyConfig = AlarmPolicyConfig(
    version = "alarm-test",
    steps = listOf(
        EscalationStep(
            "critical-0-visual", AlarmLevel.CRITICAL, null, 0,
            setOf(DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.IN_APP), AlertIntensity.NORMAL, false,
        ),
        EscalationStep(
            "critical-0-audible", AlarmLevel.CRITICAL, null, 0,
            setOf(DeliveryChannel.LOCAL_AUDIO, DeliveryChannel.VIBRATION), AlertIntensity.NORMAL, true,
        ),
        EscalationStep(
            "critical-1", AlarmLevel.CRITICAL, null, 10_000,
            setOf(DeliveryChannel.LOCAL_AUDIO), AlertIntensity.HIGH, true,
        ),
        EscalationStep(
            "emergency-0", AlarmLevel.EMERGENCY, null, 0,
            setOf(DeliveryChannel.LOCAL_AUDIO, DeliveryChannel.VIBRATION), AlertIntensity.MAX, true,
        ),
        EscalationStep(
            "warning-0", AlarmLevel.WARNING, RiskFamily.entries.toSet() - RiskFamily.ALERT_PATH_COMPROMISED, 0,
            setOf(DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.IN_APP), AlertIntensity.NORMAL, false,
        ),
        EscalationStep(
            "path-0", AlarmLevel.WARNING, setOf(RiskFamily.ALERT_PATH_COMPROMISED), 0,
            setOf(DeliveryChannel.SYSTEM_NOTIFICATION, DeliveryChannel.IN_APP, DeliveryChannel.VIBRATION),
            AlertIntensity.NORMAL, false,
        ),
    ),
    ackHoldMs = ackHoldMs,
    emergencyAfterMs = emergencyAfterMs,
    outboxRetentionMs = outboxRetentionMs,
    localAlertRetryMs = localAlertRetryMs,
)
