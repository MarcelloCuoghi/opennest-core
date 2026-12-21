# core-api

Tipi e contratti stabili tra hardware e Core (RFC-002 §3–7): `DeviceId`, `PhysicalSignal`, `Transport`, `CapabilityAccess`, `DeviceProfile`, `CapabilityDescriptor`, `ObservationSemantics`, `SignalValue`, `DeviceObservation`, `AdapterEvent`, `PlatformEvent`, `DeviceAdapter`, `Identification`, `GattLink` e i suoi tipi di supporto (provvisori, annotati come sperimentali), `MonitoringClass`.

Contiene anche i tipi condivisi da più moduli:

- `MonotonicInstant`, `Deadline`, `DeadlineUrgency` (RFC-003 §2);
- `SafetyAssessment`, `LocalAlarmView`, `ReasonCode`, `SessionEvent` (RFC-003 §8);
- `AlarmIntent`, `DeliveryOutcome`, `DeliveryReceipt` (RFC-004 §9);
- `RecoveryGap`, `TerminationCause` (RFC-007 §3).

L'unica logica ammessa sono le funzioni pure `monitoringClass`, `MaturityLevel.isOperational` e `MonotonicInstant.elapsedSince`: le prime due coperte dai test CAP, la terza da OBS-T11 e OBS-T12 (confronto nello stesso boot e tra boot diversi). Dipende da `kotlinx-coroutines-core` per `Flow`; Kotlin ≥ 1.9.
