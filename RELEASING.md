# Rilasci

I rilasci sono **manuali**: li decide il curatore del repository. La parte meccanica (versione, CHANGELOG, tag, GitHub Release) è automatizzata con [release-please](https://github.com/googleapis/release-please).

## Come funziona

1. Ogni merge su `master` fa partire il workflow `release-please`.
2. Se dall'ultimo rilascio ci sono commit `feat`, `fix`, `perf` o breaking change, release-please apre (o aggiorna) una PR chiamata **`chore(master): release X.Y.Z`** che contiene la nuova versione e le voci del `CHANGELOG.md`.
3. La PR resta aperta e si aggiorna a ogni merge. **Quando il curatore decide di rilasciare**, la rivede e la unisce.
4. A quel punto vengono creati automaticamente:
   - il tag `vX.Y.Z`;
   - la **GitHub Release** con le note e l'archivio dei sorgenti (zip/tar.gz, generati da GitHub);
   - la pubblicazione del **sito di documentazione** su GitHub Pages.

Le build binarie (es. APK) verranno aggiunte come allegati della release quando esisteranno.

## Versioni

[SemVer](https://semver.org/lang/it/). Finché siamo in `0.x`: `feat` → minor (`0.2.0`), `fix` → patch (`0.2.1`), breaking → minor. Il passaggio a `1.0.0` è una decisione esplicita.

La prima release è `0.0.1` (`initial-version` in `release-please-config.json`). Per forzare una versione specifica, aggiungi a un commit su `master` il footer:

```text
Release-As: 0.1.0
```

## Checklist del curatore prima del merge della release PR

- [ ] Il CHANGELOG descrive bene le modifiche (se serve correggi i titoli delle PR, non il file a mano).
- [ ] CI verde su `master`.
- [ ] Nessuna issue `type: safety` aperta che blocchi il rilascio.
- [ ] Le note non contengono affermazioni vietate da RFC-006 §11 («omologata», «certificata», «sicura», «garantita», «funziona sempre in background»).

> Un rilascio software **non** è un rilascio safety: i gate G0–G4 di RFC-006 restano separati e richiedono approvazione umana documentata.
