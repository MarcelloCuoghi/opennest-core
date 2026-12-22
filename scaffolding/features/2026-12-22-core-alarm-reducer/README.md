# Feature: core-alarm, reducer `reduceAlarm` (RFC-004)

- **Stato:** in corso (primo passo concluso)
- **Data apertura:** 2026-12-22
- **Repo / moduli coinvolti:** opennest-core (`core-alarm`); issue #14
- **RFC e requisiti:** RFC-004 intera (ALM-001…022); RFC-001 (INV-009, INV-012, SAF-007); RFC-003 §8
- **Test di accettazione coperti:** ALM-T01–T04, T07, T09–T11, T13–T20, T25–T26, T28–T30, T34–T35, T41–T45, T47–T48, T50–T52, T55–T58 (unit e scenari `ReduceAlarmScenarioTest`)

## Struttura

| File | Ruolo | RFC-004 |
|---|---|---|
| `Model.kt`, `Contracts.kt` | Tipi di stato, policy, input, audit; contratti `Emission`, `PathEvent`, `StopScope` | §3, §5, §7, §8, §10, §13–§15 |
| `Incidents.kt`, `IncidentSupport.kt` | Classificazione, identità, ciclo di vita, azioni utente, `ALERT_PATH_COMPROMISED`, `SESSION_CONFIRMATION` | §4–§7 |
| `Escalation.kt`, `EscalationSupport.kt` | Step, `EMERGENCY`, presa visione e riarmo, riemissione, ripristino, `nextDeadlineAt`, validità della policy | §8, §10, §14 |
| `Delivery.kt` | Emissione degli intenti, chiavi di idempotenza, outbox, obsolescenza, ricevute | §9, §10 |
| `Reducer.kt` | Orchestrazione nell'ordine canonico di §13 | §13 |

Il lavoro è stato diviso in tre parti (incidenti; escalation; consegna) implementate in parallelo su file distinti, con i contratti tra le parti definiti prima nello scheletro.

## Decisioni prese (esito prudente sulle ambiguità)

| Data | Decisione | Motivo |
|---|---|---|
| 2026-12-22 | `REMOTE_MESSAGE` non si emette mai | Fuori dalla serie 0.x |
| 2026-12-22 | `alertPathConditions` conserva solo le tre condizioni del percorso d'avviso | `RADIO_OFF`/permesso sono già nella valutazione |
| 2026-12-22 | Ripristino di un incidente `EMERGENCY`: `critical-0-audible` non emette perché `emergency-0` (MAX) vince su audio e vibrazione | ALM-021, ALM-T52; la lettura letterale di ALM-T41 potrebbe aspettarsi un'emissione in più |
| 2026-12-22 | Una `SESSION_CONFIRMATION` ancora `QUEUED` non si elimina mai | Lettura prudente della retention |
| 2026-12-22 | Istanti di un altro boot contano come scaduti | RFC-003 §2 |
| 2026-12-22 | Ordine degli incidenti numerico (`i2` prima di `i10`) con `INCIDENT_ORDER` | Corretto dopo la review (RFC-004 §13) |

## Questioni aperte

- Test property-based e model-based sugli invarianti (INV-009, INV-012) e su sequenze casuali con crash tra commit e consegna.
- ALM-T05/T06 (snooze), T08 (tabella §6 completa), T21–T24, T27, T31–T33, T36–T40, T46, T49, T53–T54, T59–T63 solo in parte verificati end-to-end.
- Le soglie di `AlarmTestPolicy.kt` sono valori di simulazione, NON per l'uso reale.

## Esito della review (/code-review high)

Corretti (con test di regressione):

- Dopo `DeviceRemoved` e una nuova associazione dello stesso `deviceId`, il nuovo incidente riusava `<deviceId>:i1` e le stesse chiavi di idempotenza: gli `ALERT` venivano scartati come duplicati (nessun suono). Ora l'id si sceglie saltando quelli già presenti (`IncidentWork.open`). Nella pratica il `DeviceId` non si riusa mai (RFC-003 §7.1), ma il modulo non deve dipendere da questa garanzia.
- Ordinamento degli incidenti numerico (`INCIDENT_ORDER`).
- Una ricevuta identica già registrata non ha effetto (consegna at-least-once).

Aperti (non bloccanti):

- Un `Ended` che arriva insieme a una valutazione transitoria non risolve gli incidenti della sessione (le valutazioni transitorie escono prima); il caso è praticamente irraggiungibile, perché i motivi transitori richiedono una sessione aperta.
- `state.incidents` non elimina mai gli incidenti `RESOLVED` e le voci terminali di un incidente non risolto restano nell'outbox: serve una retention degli incidenti e un tetto alle riemissioni.
- Lo stato di una voce dell'outbox si sovrascrive con l'ultima ricevuta: manca un ordine tra gli stati per evitare regressioni con ricevute fuori ordine.
- Molti test unitari non portano l'ID `ALM-T` nel nome (CLAUDE.md).

## Esito

Modulo `core-alarm` implementato: `./gradlew check` verde, 150 test.
