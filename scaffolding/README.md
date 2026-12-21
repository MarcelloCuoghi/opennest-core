# scaffolding/

Area di lavoro per agenti AI e persone: piani, analisi, appunti di feature **prima** che diventino codice o documentazione pubblicata.

> Niente di quello che sta qui è documentazione ufficiale. Ciò che va pubblicato si sposta in `docs/` (o nel repo `opennest-specs`).

## Struttura

| Cartella | Contenuto | Versionata |
|---|---|---|
| `features/` | Una cartella per feature in corso: `AAAA-MM-GG-slug/` | Sì |
| `analyses/` | Analisi puntuali (bug, spike, confronto di opzioni): `AAAA-MM-GG-slug.md` o cartella | Sì |
| `archive/` | Feature e analisi concluse, spostate qui così come sono | Sì |
| `scratch/` | Appunti effimeri, output temporanei, dump | **No** (gitignored) |
| `_templates/` | Modelli da copiare | Sì |

## Convenzioni

- Nome: `AAAA-MM-GG-slug-breve` (es. `2026-12-21-simulator-adapter`).
- Una feature contiene almeno `README.md`, creato da `_templates/feature.md`. File aggiuntivi a piacere: `plan.md`, `notes.md`, `decisions.md`, `open-questions.md`.
- Collegare sempre RFC, requisiti (`SAF-*`, `INV-*`, `DEV-*`, `OBS-*`, `ALM-*`, `ENG-*`, `AND-*`, `REG-*`), hazard (`H-*`) e test (`CAP-*`, `OBS-T*`, `ALM-T*`, `ENG-T*`, `AND-T*`, `VAL-*`) di riferimento.
- A lavoro finito: decisioni durevoli → ADR o RFC in `opennest-specs`; documentazione → `docs/`; la cartella → `archive/`.
- Mai dati personali, payload BLE grezzi o materiale proprietario fuori da `opennest-research`.
