# Feature: core-engine, orchestrazione e porte (RFC-007)

- **Stato:** concluso, da revisionare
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
| 2026-12-22 | Se `load()` lancia si ritenta; poi si riparte come con `Unreadable`, ma senza commit per tutto il processo (`persistenceDegraded`) | I dati potrebbero essere validi: non si sovrascrivono incidenti aperti (ENG-014, OBS-018) |
| 2026-12-22 | Al ripristino si inviano a `reduceAlarm` tutte le valutazioni, non solo quelle cambiate | RFC-004 §10 mette ogni dispositivo in attesa di una valutazione: con una invariata l'escalation resterebbe ferma |
| 2026-12-22 | Se `scheduleAt` lancia, gli effetti partono comunque e la scadenza passa a un timer del processo | Un guasto della porta non deve impedire l'allarme (spirito di ENG-006) |
| 2026-12-22 | Audit non salvato limitato a 1000 voci, con un marcatore `Audit.Truncated:<n>` | Un guasto lungo non deve esaurire la memoria del processo |
| 2026-12-22 | Un primo `Configure` rifiutato non consuma `stateLost` | Altrimenti quello corretto ripartirebbe senza sessione presunta |
| 2026-12-22 | Una `CancellationException` nata dentro una porta (es. `withTimeout`) è un guasto della porta | Solo la cancellazione della coroutine dell'engine lascia la voce `QUEUED` senza ricevuta |
| 2026-12-22 | Commit di ripristino fallito: l'engine va comunque in `RUNNING`, degradato | §4.4; restare fermi significherebbe nessun allarme |
| 2026-12-22 | Un'eccezione dei reducer termina l'engine e si propaga allo scope dell'host | È un difetto del Core: non si nasconde |
| 2026-12-22 | `INCIDENT_ORDER` di `core-alarm` diventa pubblico | L'ordine di `openIncidents` è lo stesso di RFC-004 §13 |

## Questioni aperte

- **Per la RFC-007 §5:** `stateLost` vale solo «nel processo». Se il processo termina dopo il commit dello stato vuoto e prima del primo `Configure`, al riavvio lo stato risulta `Loaded` e la perdita è dimenticata: nessuna sessione presunta. Servirebbe un campo in `PersistedState`.
- **Per la RFC-007 §3:** nessun limite di tempo per le porte. Un `execute` che non ritorna blocca la propria corsia; un `commit` che non ritorna ferma ogni valutazione, senza `persistenceDegraded`.
- **Per la RFC-007 §4.1:** con più input in coda, il primo si valuta con `now` e può aprire R6 anche se una riconnessione arrivata in tempo è già in coda (falso allarme, non mancato).
- **Per la RFC-007 §4.1 punto 4:** un `CLOCK_VIOLATION` su una `Receipt` perde la ricevuta; la voce resta `QUEUED` fino al riavvio.
- `diagnosticRef` e `schemaVersion` di `Unreadable` non finiscono nell'audit.
- Fuori ambito, come da issue: serializzazione versionata di `PersistedState`.

## Esito della review

Review e test di accettazione affidati a due agenti diversi da chi ha scritto l'engine. Corretti, con test in `EngineReviewRegressionTest`:

- un'eccezione dello scheduler, dell'ora civile o della diagnostica terminava l'engine dopo il commit e prima dell'allarme;
- un errore momentaneo di `load()` faceva sovrascrivere uno stato valido;
- dopo due riavvii un `HARDWARE_ALARM` senza sessione non saliva più a `EMERGENCY`;
- un engine terminato poteva risultare `RUNNING`, e con `supervisorScope` l'errore non era visibile;
- `updates` non si riprendeva dopo un errore, e un suo esito `QUEUED` rieseguiva la voce senza fine;
- `close()` annullata lasciava l'engine attivo ma sordo.

## Test model-based

`integration-tests` pilota l'engine con sequenze casuali a seed e confronta l'esito con un modello scritto dalle RFC. Ha trovato due difetti di `core-alarm`, corretti qui:

- la fine di un allarme hardware nascondeva un monitoraggio degradato fino alla valutazione successiva. **Per la RFC-004 §13:** l'apertura di `MONITORING_DEGRADED` va valutata anche dopo le transizioni;
- un allarme hardware in `RESOLUTION_PENDING` non tornava `ACTIVE` se la classe era diventata `RESEARCH_ONLY`. **Per la RFC-004 §6:** scrivere che la classe limita solo l'apertura.

## Esito

`./gradlew check` verde; campagna ampia di 35.000 sequenze (seed da 5000000) senza violazioni.
