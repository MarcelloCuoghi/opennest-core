# Feature: limiti di tempo dello store

- **Stato:** concluso, da revisionare con la RFC-007 0.3 (`opennest-specs`, branch `feat/rfc-007-store-timeouts`)
- **Data apertura:** 2026-12-23
- **Repo / moduli coinvolti:** opennest-core (`core-engine`)
- **RFC e requisiti:** RFC-007 §4.4, §5; ENG-006, ENG-013, ENG-017; H-24
- **Test di accettazione coperti:** ENG-T26, ENG-T27, ENG-T28

## Obiettivo

Un `commit` o un `load()` che non ritorna non deve fermare la valutazione né impedire l'allarme locale.

## Decisioni prese

| Data | Decisione | Motivo |
|---|---|---|
| 2026-12-23 | `commitMs` 2 s, `loadMs` 5 s per tentativo, `commitRetryMs` 10 s, come parametri | Un commit normale dovrebbe durare molto meno; 2 s è il ritardo massimo aggiunto al primo allarme. Valori da confermare su telefoni reali |
| 2026-12-23 | Mai due commit in corso | Un commit in ritardo non può sovrascrivere uno stato più recente, senza chiedere nulla allo store |
| 2026-12-23 | Attesa dopo un commit scaduto | Con uno store bloccato ogni input aspetterebbe 2 s e la coda si allungherebbe |
| 2026-12-23 | Ritentativo anche senza input | Altrimenti una sessione appena aperta potrebbe restare non salvata a lungo |
| 2026-12-23 | Chiamate allo store in una coroutine propria | Il limite vale anche se la porta ignora la cancellazione |

## Questioni aperte

- `AlertDelivery.execute` non ha un limite: se non ritorna blocca la propria corsia, compreso l'`ALERT_STOP`.
- Uno store che ignora la cancellazione impedisce ogni salvataggio fino al suo termine, e `close()` lo attende.
- La campagna model-based non genera commit bloccati oltre il limite: sono coperti da `EngineStoreTimeoutTest`.

## Verifica

`./gradlew check` verde. Togliendo il divieto di commit concorrenti, oppure l'attesa dopo il blocco, i test falliscono.
