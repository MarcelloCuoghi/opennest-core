# opennest-core

Librerie Kotlin/JVM di OpenNest, **senza dipendenze Android**: contratti, valutazione della sicurezza, policy di allarme, engine con le sue porte, adattatori e simulatore.

> Prototipo sperimentale. Nessun adattatore è validato per l'uso reale (livelli in `opennest-specs/docs/devices`).

## Moduli

| Modulo | Ruolo | RFC |
|---|---|---|
| `core-api/` | Tipi e contratti: profili, capacità, osservazioni, eventi, `DeviceAdapter`, `GattLink`; tipi condivisi di RFC-003 e RFC-004 | RFC-002 |
| `core-safety/` | Validità, sessione di monitoraggio, evidenze, procedura di decisione R0–R14, `SafetyAssessment` (reducer puro `reduceSafety`) | RFC-001, RFC-003 |
| `core-alarm/` | Incidenti per famiglia di rischio, ciclo di vita, presa visione e attestazione, escalation, outbox (reducer puro `reduceAlarm`) | RFC-004 |
| `core-engine/` | Coda serializzata, porte (clock, scadenze, `StateStore`, consegna), commit atomico prima degli effetti, ripristino | RFC-007 |
| `adapters/simulator/` | Profili `SIMULATED` di cuscino e clip, `GattLink` finto | RFC-002 §7, §13 |
| `adapters/chicco-bebecare/` | Adattatore di ricerca (L0), **non compatibile** | — |
| `adapters/qshino/` | Adattatore di ricerca (L0), **non compatibile** | — |
| `test-fixtures/` | Clock e scheduler virtuali, `GattLink` e porte finte, builder di eventi, generatori property-based | RFC-007 §3 |
| `integration-tests/` | Test end-to-end della pipeline adattatore → engine → sicurezza → allarme, model-based | RFC-003 §14, RFC-004 §16, RFC-007 §8 |
| `scenarios/` | Scenari dichiarativi (YAML) riusati dai test, indicizzati per ID (`CAP-*`, `OBS-T*`, `ALM-T*`, `ENG-T*`) | — |

## Test

- **Unit** in `<modulo>/src/test/kotlin` (JUnit 5 / Kotest).
- **Property-based** per gli invarianti INV-001…012 (RFC-001 §7) in `core-safety`, `core-alarm` e `core-engine`.
- **Integrazione / model-based** in `integration-tests/`, con fixture da `test-fixtures/` e dati da `scenarios/`.

## Build

Gradle (wrapper incluso, JDK 21): `./gradlew check`. Catalogo versioni in `gradle/libs.versions.toml`, regole comuni nel convention plugin `build-logic/`. `nido-android` consumerà questo repo come composite build (`includeBuild("../opennest-core")`).

## Contribuire

Segnalazioni, idee e contributi sono benvenuti: leggi [CONTRIBUTING.md](CONTRIBUTING.md) e il [Codice di condotta](CODE_OF_CONDUCT.md). Problemi di sicurezza o che possono causare un mancato allarme: **non** aprire una issue pubblica, segui [SECURITY.md](SECURITY.md).

## Rilasci

Versioni [SemVer](https://semver.org/lang/it/) `0.x`. Il [CHANGELOG](CHANGELOG.md) è generato automaticamente dai Conventional Commits; i rilasci li decide il curatore ([RELEASING.md](RELEASING.md)).

## Licenza

[Apache-2.0](LICENSE).
