package org.opennest.core.safety

import org.opennest.core.api.DeviceId
import org.opennest.core.api.DeviceObservation
import org.opennest.core.api.DeviceProfile
import org.opennest.core.api.EvidenceId
import org.opennest.core.api.FaultCode
import org.opennest.core.api.LinkCause
import org.opennest.core.api.LinkState
import org.opennest.core.api.MonitoringClass
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.PhoneMotion
import org.opennest.core.api.PhysicalSignal
import org.opennest.core.api.PlatformCondition
import org.opennest.core.api.ProfileId
import org.opennest.core.api.RecordId
import org.opennest.core.api.SafetyAssessment
import org.opennest.core.api.SessionId
import org.opennest.core.api.SessionOrigin

// Tipi di stato di RFC-003 §3, §5.5, §6, §7.1. Sono dati: la logica sta nelle altre unità del modulo.

/** Motivi di rifiuto di un input (RFC-003 §3). */
enum class RejectReason {
    SCHEMA, OUT_OF_RANGE, UNKNOWN_DEVICE, SIGNAL_NOT_IN_PROFILE,
    DUPLICATE, OBSOLETE_SEQUENCE, SEQUENCE_CONFLICT, CLOCK_VIOLATION,
    POLICY_MISSING, RISK_REVIEW_REQUIRED, DEVICE_RETIRED,
}

/** Record accettato. La validità non si memorizza: si calcola a ogni valutazione (RFC-003 §4). */
data class IngressRecord(
    val recordId: RecordId,
    val ingressSequence: Long,
    val receivedAt: MonotonicInstant,
    /** Connessione del Core su cui è arrivato; `null` se non connesso. */
    val connectionSerial: Long?,
    /** Primo record del segnale su quella connessione. */
    val connectSample: Boolean,
    val profileId: ProfileId,
    val observation: DeviceObservation,
)

enum class EvidenceKind {
    SEAT_LOAD_PRESENT, SEAT_LOAD_ABSENT, SEAT_STATE_UNKNOWN,
    RESTRAINT_CLOSED, RESTRAINT_OPEN, RESTRAINT_STATE_UNKNOWN,
    LINK_INTERRUPTED, LINK_LOST, PLATFORM_BLOCKED,
    DEVICE_FAULT, HARDWARE_ALARM, BATTERY_LOW,
    USER_ATTESTATION,

    /** Riservato: nessuna fonte validata nella serie 0.x. */
    SEPARATION_CONFIRMED,
}

enum class EvidenceValidity { CURRENT, STALE, HISTORICAL }

data class Evidence(
    val id: EvidenceId,
    val deviceId: DeviceId,
    val kind: EvidenceKind,
    val validity: EvidenceValidity,
    /** RFC-003 §4.2. */
    val canReduceRisk: Boolean,
    val sourceRecordIds: Set<RecordId>,
    val limitations: Set<String> = emptySet(),
)

data class EndCandidate(val recordId: RecordId, val since: MonotonicInstant)

data class MonitoringSession(
    val sessionId: SessionId,
    val origin: SessionOrigin,
    val startedAt: MonotonicInstant,
    /** `null` solo con `origin = STATE_LOSS`, finché non arriva un positivo. */
    val lastPositive: RecordId?,
    /** Evidenza di fine sessione in attesa di conferma. */
    val endCandidate: EndCandidate?,
)

enum class GraceOrigin { LOSS, RECOVERY, LOCAL_CAUSE_CLEARED }

data class LinkStatus(
    val state: LinkState,
    val runtimeConnectionId: Long?,
    /** Da 0; +1 a ogni `CONNECTED` accettato; persistito e mai azzerato. */
    val connectionSerial: Long,
    val lastLossCause: LinkCause?,
    /** Solo in `CONNECTED`. */
    val connectedSince: MonotonicInstant?,
    /** Istante della perdita; `null` in `CONNECTED`. */
    val notConnectedSince: MonotonicInstant?,
    /** Inizio della grazia corrente; `null` in `CONNECTED`. */
    val graceFrom: MonotonicInstant?,
    val graceOrigin: GraceOrigin?,
    /** Perdita classificata «in viaggio» e non ancora interrotta (RFC-003 §5.5). */
    val lostInTransit: Boolean,
)

/** In sessione: da quando il primario non è utilizzabile e fino a quando i motivi restano transitori. */
data class PrimaryGap(val since: MonotonicInstant, val transientUntil: MonotonicInstant)

enum class SignalFaultKind { FAULT, UNAVAILABLE, DEGRADED }

data class SignalFault(val kind: SignalFaultKind, val code: FaultCode?, val ingressSequence: Long)

data class SequenceMark(val sequence: Long, val connectionSerial: Long?)

data class OrderingMemory(
    val currentEpoch: String?,
    /** Almeno le ultime 8. */
    val retiredEpochs: List<String>,
    val lastSequenceBySignal: Map<PhysicalSignal, SequenceMark>,
    /** Almeno le ultime 256. */
    val dedupKeysThisConnection: List<String>,
)

data class DeviceConfig(
    val profile: DeviceProfile,
    val monitoringEnabled: Boolean,
    val firmwareSupported: Boolean,
    /** Derivata (RFC-002 §9), da ricalcolare a ogni `Configure`. */
    val monitoringClass: MonitoringClass,
)

data class DeviceSafetyMemory(
    val deviceId: DeviceId,
    val config: DeviceConfig,
    /** Da 1. */
    val nextIngressSequence: Long,
    /** Da 1. */
    val nextSessionNumber: Long,
    val ordering: OrderingMemory,
    val latestBySignal: Map<PhysicalSignal, IngressRecord>,
    val link: LinkStatus,
    val primaryGap: PrimaryGap?,
    val faults: Map<PhysicalSignal, SignalFault>,
    val session: MonitoringSession?,
    /** Ripristino senza sessione, dispositivo non ancora osservato. */
    val blindSinceRecovery: Boolean,
    val assessment: SafetyAssessment?,
    /**
     * Segnali marcati `DEGRADED` (RFC-003 §5.4): non riducono il rischio. Separati da [faults] perché si
     * cancellano solo con `AVAILABLE` o con una nuova connessione, mai con un record più recente.
     */
    val degraded: Set<PhysicalSignal> = emptySet(),
)

/** Contesto di viaggio del **telefono** (RFC-003 §5.5): non prova nulla sul seggiolino. */
data class MotionStatus(
    /** `UNKNOWN` se il runtime non ha mai inviato un valore. */
    val motion: PhoneMotion,
    /** Primo `MotionChanged` con questa categoria. */
    val since: MonotonicInstant?,
    /** Ultimo `MotionChanged` con questa categoria. */
    val confirmedAt: MonotonicInstant?,
    /** Inizio del viaggio in corso; `null` se nessun viaggio. */
    val travelSince: MonotonicInstant?,
) {
    companion object {
        val UNKNOWN: MotionStatus = MotionStatus(PhoneMotion.UNKNOWN, null, null, null)
    }
}

data class SafetyState(
    /** Iterata in ordine di `DeviceId`. */
    val devices: Map<DeviceId, DeviceSafetyMemory>,
    /** Condizione → presente da. */
    val platform: Map<PlatformCondition, MonotonicInstant>,
    val motion: MotionStatus,
    /** Rimossi, mai riusati. */
    val retiredDevices: Set<DeviceId>,
    val lastInputAt: MonotonicInstant?,
) {
    companion object {
        val EMPTY: SafetyState = SafetyState(
            devices = emptyMap(),
            platform = emptyMap(),
            motion = MotionStatus.UNKNOWN,
            retiredDevices = emptySet(),
            lastInputAt = null,
        )
    }
}

