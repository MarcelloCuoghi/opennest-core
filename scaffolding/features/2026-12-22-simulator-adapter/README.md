# Feature: adattatore simulato (`adapters/simulator`)

- **Stato:** conclusa
- **Data apertura:** 2026-12-22
- **Repo / moduli coinvolti:** opennest-core (`adapters/simulator`)
- **RFC e requisiti:** RFC-002 §4, §4.1, §5, §7, §9, §13; DEV-001, DEV-004, DEV-008, DEV-009, DEV-012; INV-011
- **Test di accettazione coperti:** CAP-01, 02, 03, 04, 05, 07, 09, 10, 13, 14, 15, 17, 18, 19, 20

## Obiettivo

Un dispositivo simulato, cuscino o clip, che percorre il contratto reale (`DeviceAdapter` su `GattLink`) e permette di provare la pipeline senza hardware.

## Non-obiettivi

- Produrre `PlatformEvent`: spettano al runtime.
- Simulare il tempo del dispositivo o imitare un prodotto reale.
- Temperatura, `SelfTest`, cuscino con clip supplementare.

## Decisioni prese

| Data | Decisione | Motivo |
|---|---|---|
| 2026-12-22 | Iscrizione prima della lettura, pubblicazione dopo | Con l'ordine inverso un cambiamento tra le due si perderebbe e un `ON_CHANGE` resterebbe corrente ma sbagliato |
| 2026-12-22 | Le notifiche accodate durante la lettura si inoltrano tutte | Le più vecchie le scarta il Core con la sequenza; con `CONNECTION_ORDER` l'ultima resta comunque la più recente |
| 2026-12-22 | Lettura fallita → `Fault(SYNC_FAILED)` o `AUTH_FAILED`, senza nuovi tentativi | La RFC non indica né codice né retry; il segnale resta non corrente finché non arriva un dato |
| 2026-12-22 | Il fault di un'iscrizione rotta segue lo stato letto | Nell'ordine inverso il valore cancellerebbe il fault e resterebbe corrente senza più notifiche |
| 2026-12-22 | `READ_ON_DEMAND`: l'adattatore rilegge ogni `readIntervalMs` | Il contratto non ha una richiesta di lettura |
| 2026-12-22 | `identify` fallita per errore di trasporto → `Unsupported` | Unico esito negativo disponibile; prudente, ma vedi le questioni aperte |
| 2026-12-22 | `identify` e `attach` propagano la cancellazione di chi chiama, non quella nata nel trasporto | La cancellazione strutturata non è un errore; ingoiare l'altra lascerebbe un segnale muto |
| 2026-12-22 | `connectSampleFresh = false` per default, parametrizzabile | DEV-012; gli esempi di RFC-003 §15 usano `true` |
| 2026-12-22 | `GattLink` finto nel modulo e non in `test-fixtures` | README del modulo e RFC-002 §7.1; RFC-002 §13 cita entrambi |

## Questioni aperte

Per la RFC-002 e `core-api`:

- `GattLink.services()` non può segnalare un errore e il suo esito dopo la caduta non è definito (qui: elenco vuoto).
- `GattLink.notifications()` non dice quando il CCCD è attivo né come segnalare un'abilitazione fallita. L'adattatore si affida all'ordine delle operazioni: con la porta Android va verificato che la lettura sia accodata dopo la scrittura del CCCD.
- `Identification` non distingue firmware non supportato da lettura fallita: un timeout porta a `RESEARCH_ONLY` con `FIRMWARE_UNSUPPORTED` fino all'identificazione successiva. Fuori sessione il dispositivo non è monitorato.
- Chi decide il ritmo di lettura di `READ_ON_DEMAND`, e il legame con `maxObservationAgeMs`, non è specificato.
- §4.1 non esclude `READ_ON_DEMAND` con `SENT_ON_SUBSCRIBE`, combinazione senza significato.
- Dopo un `SYNC_FAILED` su un profilo `ON_CHANGE` lo stato manca fino al prossimo cambiamento: decidere se ritentare spetti all'adattatore o al runtime.

Test non coperti qui: CAP-06 (persistenza), CAP-11 (nessuna temperatura), CAP-12 (`core-alarm`), CAP-16 (l'adattatore emette solo `DIRECT`), CAP-21 (l'adattatore non omette mai la sequenza), CAP-22 (`core-api`). CAP-08 è spostato su AND-T05.

## Esito

Modulo e protocollo sono documentati in `adapters/simulator/README.md`. I test comprendono una pipeline adattatore → `reduceSafety` con un runtime minimo di prova; i test end-to-end con l'engine spettano a `integration-tests/`.
