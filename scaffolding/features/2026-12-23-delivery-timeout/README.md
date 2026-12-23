# Feature: limite di tempo degli avvisi

- **Stato:** concluso, da revisionare con la RFC-007 0.4 (`opennest-specs`, branch `feat/rfc-007-delivery-timeout`)
- **Data apertura:** 2026-12-23
- **Repo / moduli coinvolti:** opennest-core (`core-engine`)
- **RFC e requisiti:** RFC-007 §4.2; RFC-004 §8, §9; ENG-012, ENG-015, ENG-018; ALM-020
- **Test di accettazione coperti:** ENG-T29, ENG-T30

## Obiettivo

Un `AlertDelivery.execute` che non ritorna non deve bloccare per sempre la propria corsia, `ALERT_STOP` compreso.

## Decisioni prese

| Data | Decisione | Motivo |
|---|---|---|
| 2026-12-23 | Alla scadenza ricevuta `UNKNOWN`, codice `timeout` | L'avviso potrebbe essere partito; `core-alarm` riemette già un allarme continuo critico con esito incerto |
| 2026-12-23 | 5 s, come parametro | Più lungo dell'avvio normale di un suono; da confermare su telefoni reali |
| 2026-12-23 | La chiamata scaduta si annulla solo quando parte la voce successiva della corsia | Annullandola subito, su un telefono lento l'allarme non suonerebbe mai |
| 2026-12-23 | La porta ignora gli intenti con `intentSeq` superato | L'engine non può fermare una chiamata che ignora la cancellazione |
| 2026-12-23 | L'engine annuncia agli effetti lo stato prima del commit | La campagna ha trovato avvisi avviati quando il commit appena riuscito li aveva già resi obsoleti |

## Limiti

- Un suono che impiega più di 5 s più `localAlertRetryMs` ad avviarsi è annullato dalla riemissione.
- Un `ALERT_STOP` scaduto non si ritenta: il suono può continuare.
- Un avviso non continuo scaduto resta solo nell'audit, senza aprire `ALERT_PATH_COMPROMISED` (RFC-004 §9).
- La regola su `intentSeq` spetta a `PlatformAlarmDelivery`: qui non è verificabile.
- La campagna model-based non fa scadere le consegne: le copre `EngineDeliveryTimeoutTest`.

## Verifica

`./gradlew check` verde; 25.000 sequenze casuali (seed da 14000000) senza violazioni. I test falliscono togliendo l'annullamento della chiamata scaduta, oppure annullandola subito.
