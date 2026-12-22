# Sicurezza e segnalazioni riservate

## Cosa segnalare in privato

Non aprire una issue pubblica per:

- **problemi di safety**: comportamenti che possono causare un **mancato allarme**, un falso stato «sicuro», la perdita silenziosa del monitoraggio, la risoluzione impropria di un allarme;
- **vulnerabilità software**: esecuzione di codice, accesso non autorizzato, esposizione di dati;
- **dati personali** finiti per errore nel repository o nei log.

## Come segnalare

Usa la segnalazione privata di GitHub: **Security → Report a vulnerability** ([link diretto](https://github.com/MarcelloCuoghi/opennest-core/security/advisories/new)).

Includi, se possibile: versione o commit, passi per riprodurre, dispositivo/firmware/telefono, impatto atteso. Non allegare dati personali.

## Cosa succede dopo

Il progetto è mantenuto da volontari: non ci sono tempi di risposta garantiti, ma le segnalazioni di safety hanno la priorità su tutto il resto. Il processo segue RFC-006 §12: classificazione, eventuale ritiro del supporto di un adattatore, advisory pubblico dopo la correzione, test di regressione.

## Versioni supportate

Solo l'ultima versione `0.x`.

**Progetto sperimentale: non usarlo come protezione antiabbandono, né da solo né in aggiunta al dispositivo del produttore, e mai con un bambino a bordo** ([RFC-006 §6](https://github.com/MarcelloCuoghi/opennest-specs/blob/master/docs/rfcs/RFC-006-validation-compliance.md)). Le prove si fanno solo con carichi rappresentativi e mai su un dispositivo usato come protezione reale: con Nido connessa, il sistema del produttore può non dare l'allarme (H-13).
