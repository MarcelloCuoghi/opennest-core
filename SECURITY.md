# Sicurezza e segnalazioni riservate

## Cosa segnalare in privato

Non aprire una issue pubblica per:

- **problemi di safety**: comportamenti che possono causare un **mancato allarme**, un falso stato «sicuro», la perdita silenziosa del monitoraggio, la risoluzione impropria di un allarme;
- **vulnerabilità software**: esecuzione di codice, accesso non autorizzato, esposizione di dati;
- **dati personali** finiti per errore nel repository o nei log.

## Come segnalare

Usa la segnalazione privata di GitHub: **Security → Report a vulnerability** ([link diretto](https://github.com/__GITHUB_OWNER__/opennest-core/security/advisories/new)).

Includi, se possibile: versione o commit, passi per riprodurre, dispositivo/firmware/telefono, impatto atteso. Non allegare dati personali.

## Cosa succede dopo

Il progetto è mantenuto da volontari: non ci sono tempi di risposta garantiti, ma le segnalazioni di safety hanno la priorità su tutto il resto. Il processo segue RFC-006 §12: classificazione, eventuale ritiro del supporto di un adattatore, advisory pubblico dopo la correzione, test di regressione.

## Versioni supportate

Solo l'ultima versione `0.x`. Il progetto è sperimentale e **non deve essere usato come unica protezione antiabbandono**.
