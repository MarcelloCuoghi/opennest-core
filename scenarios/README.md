# Scenari

Sequenze di input dichiarative (eventi, tick, azioni utente) con l'esito atteso, usate dai test di `integration-tests/` e, dove utile, dai test strumentali di `nido-android`.

- `capability/`: CAP-01…22 (RFC-002 §12; CAP-08 spostato su AND-T05)
- `observation/`: OBS-T01…68 (RFC-003 §14)
- `alarm/`: ALM-T01…63 (RFC-004 §16)
- `engine/`: ENG-T01…23 (RFC-007 §8)

I test marcati come riservati (OBS-T16, ALM-T01) usano un'evidenza iniettata dal generatore di test; quelli fuori dalla 0.x (ALM-T12) restano documentati ma non si eseguono.

Un file per scenario: `<ID>-slug.yaml`. Il formato verrà fissato con il primo test e dovrà indicare i valori attesi degli identificativi deterministici (`RecordId`, `SessionId`, `IncidentId`, chiavi di idempotenza: RFC-003 §7.1, RFC-004 §10).
