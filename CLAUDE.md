# Istruzioni per agenti AI: opennest-core

Vale anche il `CLAUDE.md` del workspace (cartella superiore). Specifiche in `../opennest-specs/docs/rfcs/`.

## Prima di scrivere codice

- Leggi la RFC del modulo (vedi tabella nel README) e apri una cartella in `scaffolding/features/AAAA-MM-GG-slug/`.
- Elenca gli ID dei test di accettazione che la feature copre.

## Regole di codice

- Kotlin/JVM, nessuna dipendenza Android nei moduli `core-*`, `adapters/*`, `test-fixtures`.
- Reducer puri: `(stato, input, now, policy) -> (nuovo stato, effetti, audit)`. Effetti eseguiti fuori dal reducer.
- Tempo solo monotono (`MonotonicInstant`: identità del boot + millisecondi trascorsi, RFC-003 §2) per timeout; wall-clock solo per visualizzazione.
- Nomi dei test con l'ID di accettazione: es. `` `OBS-T09 duplicate event does not transition twice`() ``.
- Le soglie temporali sono parametri di policy, mai costanti di sicurezza.

## Comandi

`./gradlew check` compila e testa tutti i moduli (serve un JDK 21); `./gradlew :core-api:test` solo `core-api`.

## Git

- Mai commit su `master`: crea un branch `<tipo>/<n-issue>-<slug>` (vedi `CONTRIBUTING.md`).
- Messaggi in Conventional Commits; un commit = una modifica coerente.
- Non fare push, merge su `master`, tag o release senza richiesta esplicita del curatore.
- Non modificare `CHANGELOG.md` a mano: lo genera release-please.
