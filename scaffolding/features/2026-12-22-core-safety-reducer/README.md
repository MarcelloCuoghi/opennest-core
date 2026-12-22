# Feature: core-safety, reducer `reduceSafety` (RFC-003)

- **Stato:** in corso (primo passo concluso)
- **Data apertura:** 2026-12-22
- **Repo / moduli coinvolti:** opennest-core (`core-safety`); issue #12
- **RFC e requisiti:** RFC-003 intera; RFC-001 (INV-001…012, SAF-007); RFC-002 §9
- **Test di accettazione coperti:** OBS-T01–T10, T11, T14, T15, T17–T22, T24, T26–T29, T33, T34, T36–T41, T43–T46, T49, T51–T64, T66–T68 (unit e scenari end-to-end); vedi i test `Ingress*`, `Decision*`, `Deadlines*`, `Predicates*`, `ReducerScenarioTest`

## Struttura

| File | Ruolo | RFC-003 |
|---|---|---|
| `Model.kt`, `Policy.kt`, `Input.kt` | Tipi di stato, policy, input, riduzione, audit | §3–§7, §12–§13 |
| `Predicates.kt` | Validità, capacità di ridurre il rischio, viaggio, perdita locale, grazia | §4, §5.5, §7.1, §8.2 |
| `Ingress*.kt` | Ingresso: osservazioni, collegamento, condizioni, fault, movimento, `Configure`, `Attestation`, `ProcessRecovered`, `primaryGap` | §5, §10, §12 |
| `Decision.kt`, `DecisionRules.kt`, `Evidence.kt` | Regole di sessione S3/S4, evidenze, procedura R0–R14 | §6–§8 |
| `Deadlines.kt`, `Audit.kt` | `nextEvaluationAt`, record di audit | §11, §13 |
| `Reducer.kt` | Orchestrazione: clock, ingresso, sessione, rivalutazione di tutti i dispositivi, revisioni | §2, §12 |

Il lavoro è stato diviso in tre parti indipendenti (ingresso; sessione e decisione; scadenze, audit e test dei predicati), implementate in parallelo su file distinti e poi unite.

## Decisioni prese

| Data | Decisione | Motivo |
|---|---|---|
| 2026-12-22 | Senza `primaryGap` in sessione con collegamento perso vale R6, non R5 | Esito prudente (SAF-007); il gap lo apre l'ingresso |
| 2026-12-22 | `SESSION_STARTED` è secondario solo nella valutazione che avvia la sessione; il primo input successivo incrementa la revisione | RFC-003 §8.3 |
| 2026-12-22 | Temperatura senza `temperatureRangeCelsius` → `OUT_OF_RANGE` | Esito prudente |
| 2026-12-22 | `Fault`/`UNAVAILABLE` sostituisce `DEGRADED`; `DEGRADED` non declassa un fault | `SignalFault` ha un solo slot per segnale |
| 2026-12-22 | R2 (`SEPARATION_CONFIRMED`) iniettabile solo da un punto `internal` del modulo | Nessun input della 0.x può produrla (RFC-003 §6); OBS-T16 resta testabile |
| 2026-12-22 | `auditProcessRecovered` non registra `RecoveryGap.detail` | Testo libero, potrebbe contenere dati personali |

## Questioni aperte

- ~~R2 / OBS-T16~~ risolta (scelta fatta in sessione su delega del curatore, da confermare): `SEPARATION_CONFIRMED` si inietta solo da `reduceSafetyWith` (`internal`, usato dai test); `reduceSafety` pubblico non ha parametri per produrla.
- `blindSinceRecovery`: l'RFC non dice chi lo azzera; lo fa la manutenzione dell'ingresso quando il primario è utilizzabile.
- `stateLost` su un dispositivo già configurato è ignorato (§10.4 parla del primo `Configure`).
- Manca la verifica indipendente delle scelte prudenti prese dagli agenti sulle ambiguità della RFC (vedi i commenti nel codice).

## Esito della review (/code-review high)

Corretti (con test di regressione in `ReviewRegressionTest`):

- `DEGRADED` condivideva lo slot dei fault: un `Fault` seguito da un nuovo record lo cancellava e il segnale tornava a poter ridurre il rischio. Ora la marcatura sta in `DeviceSafetyMemory.degraded`, cancellata solo da `AVAILABLE` o da una nuova connessione. Nota per la RFC-003 §7.1: lo slot unico di `SignalFault` è un difetto del modello; `SignalFaultKind.DEGRADED` resta nell'enum ma non è più usato.
- Un `Fault` con un segnale ignoto veniva rifiutato per intero (fail-open sul primario): ora si applica ai segnali noti e si rifiuta solo se nessuno è noto.
- `blindSinceRecovery` si azzera al primo primario corrente (§8.3), non solo se utilizzabile.
- `Configure` rifiuta con `POLICY_MISSING` grazie e conferme negative.

Aperti (non bloccanti):

- La rimozione di un dispositivo non produce un record `DEVICE_CONFIGURED` di audit.
- `ProcessRecovered` non registra l'intervallo non osservato (§10.5): `lastCommitAt` non è usato dal reducer.
- Circa metà dei test unitari non porta un ID `OBS-T`/`CAP-` nel nome (CLAUDE.md).
- `reduceSafetyWith` è `internal` ma nel bytecode JVM è pubblico: la garanzia su R2 dipende dalla visibilità Kotlin. Valutare di spostare l'iniezione in `test-fixtures` quando esisterà.
- Zero resta ammesso per `sessionEndConfirmMs` e le grazie: l'RFC non lo vieta.
- I merge commit degli agenti spariscono con lo squash della PR.

## Esito

Modulo `core-safety` completo nelle sue parti: `./gradlew check` verde, 253 test. Restano: i test property-based sugli invarianti INV-001…012 e quelli model-based su sequenze casuali (RFC-003 §14, ultima riga), gli esempi §15 come scenari.
