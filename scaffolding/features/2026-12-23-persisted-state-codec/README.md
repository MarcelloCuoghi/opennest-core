# Feature: formato versionato di `PersistedState`

- **Stato:** concluso, da revisionare
- **Data apertura:** 2026-12-23
- **Repo / moduli coinvolti:** opennest-core (`core-engine`, `integration-tests`)
- **RFC e requisiti:** RFC-007 §3 («La serializzazione, versionata, è definita in `core-engine`»), §5; RFC-005 §10; ENG-014; H-30
- **Test di accettazione coperti:** la parte di ENG-T10 sul riconoscimento di uno stato illeggibile

## Obiettivo

Convertire lo stato in byte e viceversa, per il blob dello store Android, riconoscendo ogni contenuto che non si può leggere per intero.

## Non-obiettivi

- `RoomStateStore`, quarantena dei dati illeggibili, transazioni: spettano a `nido-android`.
- Formato dell'audit: la RFC non lo assegna a `core-engine`.
- Cifratura e protezione dalle manomissioni.

## Decisioni prese

| Data | Decisione | Motivo |
|---|---|---|
| 2026-12-23 | JSON con mappatura scritta campo per campo | Leggibile in diagnostica; rinominare una classe non cambia il formato di nascosto |
| 2026-12-23 | `kotlinx-serialization-json` 1.7.3, solo il runtime e solo in `core-engine` | Nessun plugin né annotazioni nei moduli dei reducer; versione basata su Kotlin 2.0.20 |
| 2026-12-23 | Lettura severa, nessun default | Uno stato ricostruito in parte può perdere un incidente in silenzio; uno illeggibile apre sessioni presunte (H-30) |
| 2026-12-23 | Versione nell'intestazione, fuori dal JSON | Si conosce anche quando il contenuto è rovinato o di una versione futura |
| 2026-12-23 | CRC32 su versione e contenuto | Una cifra alterata lascerebbe un JSON valido ma sbagliato |
| 2026-12-23 | Il motivo del fallimento non riporta valori | Finisce in diagnostica: niente identificativi |

## Conseguenze

- Un ritorno a una versione precedente dell'app, con uno schema più vecchio, trova uno stato illeggibile e apre sessioni presunte.
- Rinominare o togliere un valore di un enum salvato cambia il formato. Il file di riferimento copre solo i valori usati nell'esempio.

## Verifica

- Stato con ogni campo valorizzato, file di riferimento della versione 1, confronto per riflessione tra proprietà e campi scritti: un campo aggiunto e dimenticato fa fallire i test.
- Ogni byte alterato (tre maschere) e ogni troncamento dell'esempio danno `Failure`.
- 15.000 sequenze casuali (seed da 11000000) con rilettura di ogni stato da salvare: nessuna differenza. Ora il controllo è a campione, uno ogni dieci commit e a ogni crash, perché quello completo rendeva la campagna circa venti volte più lenta.
- Le prestazioni su un telefono non sono state misurate.
