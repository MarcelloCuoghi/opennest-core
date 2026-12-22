# Feature: core-engine, orchestrazione e porte (RFC-007)

- **Stato:** in corso
- **Data apertura:** 2026-12-22
- **Repo / moduli coinvolti:** opennest-core (`core-engine`, `test-fixtures`, `integration-tests`); issue #16
- **RFC e requisiti:** RFC-007 intera (ENG-001…015); RFC-003 §10.4; RFC-004 §10
- **Test di accettazione coperti:** ENG-T01…T23

## Struttura

| File | Ruolo | RFC-007 |
|---|---|---|
| `Ports.kt` | Porte, `PersistedState`, `StateCommit`, `LoadResult`, diagnostica | §3 |
| `Model.kt` | `EngineInput`, `EngineSnapshot`, `AuditEnvelope` | §4, §6 |
| `InputQueue.kt` | Coda FIFO, `receivedAt` atomico, accorpamento dei `Tick` | §7 |
| `Cycle.kt` | Parte pura del ciclo: instradamento, ordine canonico, scadenza, revisione del rischio | §4.1 punti 3–5 |
| `Effects.kt` | Effetti dall'outbox, in serie per corsia, `inFlight` | §4.2 |
| `OpenNestEngine.kt` | Coroutine unica: ripristino, ciclo, commit, scadenza, snapshot | §4, §5 |

Tutto lo stato mutabile appartiene a una sola coroutine; coda ed effetti hanno ciascuno il proprio lock.

## Decisioni prese (esito prudente sulle ambiguità)

| Data | Decisione | Motivo |
|---|---|---|
| 2026-12-22 | Parametro in più nel costruttore: `AuditIdentity(processId, appVersion)` | `AuditEnvelope` (§6) li richiede, la firma di §4 non li fornisce |
| 2026-12-22 | Porta facoltativa `EngineDiagnostics` | §4.1 e §7 chiedono di registrare fault diagnostici e input dopo `close()`, che non hanno posto nello stato salvato |
| 2026-12-22 | `close()` elabora tutti gli input già accettati, poi cancella gli effetti | §4 dice «l'input in corso», ENG-009 dice che la coda non scarta mai input |
| 2026-12-22 | Un'eccezione di `load()` vale come `Unreadable` | Mai trattare come primo avvio uno stato che non si riesce a leggere (OBS-018) |
| 2026-12-22 | Un primo `Configure` rifiutato non consuma `stateLost` | Altrimenti quello corretto ripartirebbe senza sessione presunta |
| 2026-12-22 | Una `CancellationException` nata dentro una porta (es. `withTimeout`) è un guasto della porta | Solo la cancellazione della coroutine dell'engine lascia la voce `QUEUED` senza ricevuta |
| 2026-12-22 | Commit di ripristino fallito: l'engine va comunque in `RUNNING`, degradato | §4.4; restare fermi significherebbe nessun allarme |
| 2026-12-22 | Un'eccezione dei reducer termina l'engine e si propaga allo scope dell'host | È un difetto del Core: non si nasconde |
| 2026-12-22 | `INCIDENT_ORDER` di `core-alarm` diventa pubblico | L'ordine di `openIncidents` è lo stesso di RFC-004 §13 |

## Questioni aperte

- **Per la RFC-007 §5:** `stateLost` vale solo «nel processo». Se il processo termina dopo il commit dello stato vuoto e prima del primo `Configure`, al riavvio lo stato risulta `Loaded` e la perdita è dimenticata: nessuna sessione presunta. Servirebbe un campo in `PersistedState`.
- La RFC non prevede un limite di tempo per `AlertDelivery.execute`: una porta che non ritorna blocca la propria corsia (non le altre).
- Fuori ambito, come da issue: serializzazione versionata di `PersistedState`.
