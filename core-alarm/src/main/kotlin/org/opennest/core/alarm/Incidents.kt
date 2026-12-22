package org.opennest.core.alarm

import org.opennest.core.api.MonotonicInstant

/** Risultato di un passo del reducer: nuovo stato, emissioni richieste e audit. */
internal data class AlarmStep(
    val state: AlarmState,
    val emissions: List<Emission> = emptyList(),
    val rejected: AlarmRejectReason? = null,
    val audit: List<AlarmAuditRecord> = emptyList(),
)

/**
 * Valutazione cambiata (RFC-004 §4–§6, §13 passo 1). In quest'ordine: risoluzioni per disattivazione;
 * aperture e ritorni ad `ACTIVE` (con la sostituzione dei `MONITORING_DEGRADED`, che prevale sulla loro
 * risoluzione per evidenza); aggiornamenti e altre transizioni di ciclo di vita. Gestisce anche
 * `SessionEvent` (conferma di sessione `SESSION_CONFIRMATION`, `openSessionId`, `confirmedSessions`),
 * `localAlarmAttested`, il contesto del dispositivo e le emissioni della tabella §9
 * (apertura/riarmo li emette l'escalation: qui `ALERT_UPDATE`, `ALERT_STOP`, `SESSION_CONFIRMATION`).
 */
internal fun applyAssessment(
    state: AlarmState,
    input: AlarmInput.AssessmentChanged,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
): AlarmStep = TODO("assegnato: incidenti")

/** Rimozione di un dispositivo: incidenti `RESOLVED` con `DEVICE_REMOVED` (§6). */
internal fun applyDeviceRemoved(
    state: AlarmState,
    input: AlarmInput.DeviceRemoved,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
): AlarmStep = TODO("assegnato: incidenti")

/** Condizioni del percorso d'avviso (§4 `ALERT_PATH_COMPROMISED`, §6). */
internal fun applyPlatformChanged(
    state: AlarmState,
    input: AlarmInput.PlatformChanged,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
): AlarmStep = TODO("assegnato: incidenti")

/** Presa visione, attestazione, snooze riservato (§7). */
internal fun applyUserAction(
    state: AlarmState,
    input: AlarmInput.UserAction,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
): AlarmStep = TODO("assegnato: incidenti")

/** Effetto di una ricevuta `BLOCKED`/`FAILED`/`ACCEPTED` su `ALERT_PATH_COMPROMISED` (§4, §6, §9). */
internal fun applyPathEvent(
    state: AlarmState,
    event: PathEvent,
    now: MonotonicInstant,
    wallClockMs: Long,
    policy: AlarmPolicyConfig,
): AlarmStep = TODO("assegnato: incidenti")
