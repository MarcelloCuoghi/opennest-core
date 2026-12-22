# Contribuire

Grazie per l'interesse! Questo documento spiega come proporre modifiche a **opennest-core**.

## Come aiutare

- **Segnalare bug** e incoerenze, con il modulo *Bug* delle issue.
- **Proporre idee** con il modulo *Idea o proposta*: prima si discute, poi si implementa.
- **Migliorare la documentazione**: anche la correzione di una riga è utile.
- **Fare test** su telefoni e dispositivi reali, documentando le condizioni (RFC-006).
- **Revisionare** PR e RFC aperte.

Problemi di sicurezza o che possono causare un mancato allarme: **non** in issue pubbliche, vedi [SECURITY.md](SECURITY.md).

## Prima di iniziare

1. Per modifiche non banali apri (o cerca) una issue e attendi la label `status: accepted`.
2. Clona il repo ed esegui una volta `sh tools/setup-dev.sh`: attiva gli hook che controllano messaggi di commit, commit diretti su `master` e file non ammessi.
3. Il repository usa il formato di hash **SHA-256**: serve git 2.29 o successivo (meglio una versione recente). Alcuni strumenti basati su librerie git alternative (es. libgit2) potrebbero non leggerlo ancora; il client git ufficiale e Android Studio lo supportano.

## Flusso di lavoro (GitHub Flow)

- `master` è sempre stabile e protetto: nessun commit diretto.
- Ogni attività ha il suo branch, creato da `master` aggiornato:

  | Prefisso | Uso |
  |---|---|
  | `feat/` | nuova funzionalità |
  | `fix/` | correzione |
  | `docs/` | documentazione |
  | `refactor/`, `test/`, `ci/`, `build/`, `chore/` | il resto |

  Nome: `<prefisso>/<numero-issue>-<descrizione-breve>`, es. `feat/12-simulator-adapter`.
- Si apre una **Pull Request verso `master`**. Serve la CI verde; il merge è **squash**, quindi il **titolo della PR** diventa il commit su `master`.
- Il branch viene cancellato dopo il merge.

## Conventional Commits

Messaggi di commit e titoli delle PR seguono [Conventional Commits](https://www.conventionalcommits.org/it/v1.0.0/):

```text
<tipo>(<scope opzionale>)!: <descrizione>

<corpo opzionale>

<footer opzionali, es. Closes #12 / BREAKING CHANGE: ...>
```

| Tipo | Quando | Effetto sul rilascio |
|---|---|---|
| `feat` | nuova funzionalità o contenuto | versione minor |
| `fix` | correzione di un errore | versione patch |
| `perf` | prestazioni | patch |
| `docs` | solo documentazione | nessun rilascio, ma compare nel changelog |
| `refactor`, `test`, `build`, `ci`, `chore`, `style` | il resto | nessuno, non compare nel changelog |
| `!` o footer `BREAKING CHANGE:` | modifica incompatibile | minor finché siamo in `0.x`, poi major |

Scope suggeriti: core-api, core-safety, core-alarm, core-engine, simulator, adapters, fixtures, scenarios, build, ci, deps.
Descrizione all'imperativo, minuscola, senza punto finale. Es. `fix(core-safety): non ripristinare EMPTY_OBSERVED dopo il riavvio`.

## Rilasci

Il CHANGELOG è generato automaticamente; i rilasci li decide il curatore. Vedi [RELEASING.md](RELEASING.md).

## Regole specifiche di questo repo

- Ogni modifica di comportamento cita la RFC e gli ID di requisito/test interessati.
- Il codice di `core-*` è puro: nessun accesso a Bluetooth, ora civile, rete, filesystem o UI. Il tempo arriva da un `MonotonicClock` iniettato (RFC-007 §3); l'engine accede a persistenza e piattaforma solo tramite porte.
- Nessuna logica specifica di produttore fuori da `adapters/<nome>`.
- Un nuovo comportamento di sicurezza richiede test negativi (cosa **non** deve succedere) oltre a quelli positivi.
- Niente payload BLE reali o identificativi reali nelle fixture: usare dati sintetici.

## Licenza dei contributi

Inviando un contributo accetti che sia distribuito con la licenza del repository ([LICENSE](LICENSE)).

## Codice di condotta

Partecipando accetti il [Codice di condotta](CODE_OF_CONDUCT.md).
