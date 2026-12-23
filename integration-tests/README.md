# integration-tests

Test end-to-end della pipeline tramite `OpenNestEngine` (RFC-007) e model-based testing su sequenze casuali di connessione, presenza, fault, riavvio e fallimento del commit (RFC-003 §14, RFC-004 §16, invarianti di RFC-001 §7).

## Come funziona

| File | Ruolo |
|---|---|
| `Ops.kt` | Passi di una sequenza e generatore a seed (`kotlin.random.Random`) |
| `Harness.kt` | Esegue i passi su un `OpenNestEngine` vero con le porte finte di `test-fixtures`; simula host, crash, riavvii, consegne e commit guasti |
| `ReferenceModel.kt` | Esito atteso, scritto dal testo di RFC-003 e RFC-004. Non chiama i reducer: usa solo i tipi degli input |
| `Oracles.kt` | Verifiche dopo ogni passo su snapshot, commit e intenti eseguiti |
| `Campaign.kt` | Riduzione automatica della sequenza che fallisce |
| `EngineRegressionTest.kt` | Sequenze minime dei difetti trovati dalla campagna e corretti |

Le soglie sono quelle di laboratorio delle RFC: servono **solo** al test, non all'uso reale.

## Comandi

```bash
./gradlew :integration-tests:test
# campagna più ampia, da un altro seed
./gradlew :integration-tests:test -Dopennest.model.sequences=30000 -Dopennest.model.seed=100000
```

In caso di fallimento il messaggio riporta oracolo, seed, sequenza minima e sequenza originale. I passi della sequenza minima si copiano in un test di `EngineRegressionTest`.

## Limiti

- Un solo dispatcher virtuale: la concorrenza reale (ENG-T05) non è coperta.
- `CLOCK_VIOLATION`, retention dell'outbox oltre `outboxRetentionMs` e profili con ordinamento `UNVERIFIED` non sono generati.
- Il motivo principale è verificato sempre; i motivi secondari e gli identificativi delle evidenze no.
- `MONITORING_DEGRADED` e `ALERT_PATH_COMPROMISED` sono verificati con condizioni necessarie, non con un modello esatto.
