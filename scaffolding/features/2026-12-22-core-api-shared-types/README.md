# Feature: tipi condivisi di core-api

- **Stato:** conclusa
- **Data apertura:** 2026-12-22
- **Repo / moduli coinvolti:** opennest-core (`core-api`); issue #10
- **RFC e requisiti:** RFC-003 §8.1, RFC-004 §3 e §9, RFC-007 §3; RFC-002 §5 (derivazione del segnale)
- **Test di accettazione:** nessun ID dedicato (solo tipi); `SignalValueTest` copre la derivazione di RFC-002 §5

## Obiettivo

Fornire a `core-safety`, `core-alarm` e `core-engine` i tipi condivisi, senza logica.

## Non-obiettivi

Logica di valutazione e di allarme; `DeliveryUpdate` e porte di RFC-007 (vanno in `core-engine`).

## Decisioni prese

| Data | Decisione | Motivo |
|---|---|---|
| 2026-12-22 | Nessun accessore `isTransient` su `SafetyAssessment` | Il README di `core-api` ammette solo tre funzioni pure; la regola di RFC-003 §8.1 va nel reducer |

## Esito

Aggiunti `Ids.kt`, `Safety.kt`, `Alarm.kt`, `Recovery.kt`. `./gradlew check` verde (16 test).
