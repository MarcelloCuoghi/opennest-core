# opennest-core

Librerie Kotlin/JVM di OpenNest, **senza dipendenze Android**: contratti, valutazione della sicurezza, policy di allarme, adattatori e simulator.

> Prototipo sperimentale. Nessun adattatore è validato per l'uso reale (livelli in `opennest-specs/docs/devices`).

## Moduli

| Modulo | Ruolo | RFC |
|---|---|---|
| `core-api/` | Tipi e contratti: capability, observation, adapter, eventi | RFC-002 |
| `core-safety/` | Ingress, journal, observation store, evidence, `SafetyAssessment` (reducer puro) | RFC-001, RFC-003 |
| `core-alarm/` | `AlarmPolicyEngine`, incidenti, escalation, outbox, idempotenza | RFC-004 |
| `adapters/simulator/` | Pad e clip simulati, fake transport, P0 | RFC-002 §15 |
| `adapters/chicco-bebecare/` | Adattatore di ricerca (L0), **non compatibile** | — |
| `adapters/qshino/` | Adattatore di ricerca (L0), **non compatibile** | — |
| `test-fixtures/` | Clock e scheduler virtuali, builder di eventi, generatori property-based | RFC-003 §11 |
| `integration-tests/` | Test end-to-end della pipeline adapter → safety → alarm, model-based | RFC-003 §14, RFC-004 §16 |
| `scenarios/` | Scenari dichiarativi (YAML) riusati dai test, indicizzati per ID (`CAP-*`, `OBS-T*`, `ALM-T*`) | — |

## Test

- **Unit** in `<modulo>/src/test/kotlin` (JUnit 5 / Kotest).
- **Property-based** per gli invarianti INV-001…008 in `core-safety` e `core-alarm`.
- **Integrazione / model-based** in `integration-tests/`, con fixture da `test-fixtures/` e dati da `scenarios/`.

## Build

_Da creare:_ `settings.gradle.kts`, `gradle/libs.versions.toml`, convention plugin. `nido-android` consumerà questo repo come composite build (`includeBuild("../opennest-core")`).

## Contribuire

Segnalazioni, idee e contributi sono benvenuti: leggi [CONTRIBUTING.md](CONTRIBUTING.md) e il [Codice di condotta](CODE_OF_CONDUCT.md). Problemi di sicurezza o che possono causare un mancato allarme: **non** aprire una issue pubblica, segui [SECURITY.md](SECURITY.md).

## Rilasci

Versioni [SemVer](https://semver.org/lang/it/) `0.x`. Il [CHANGELOG](CHANGELOG.md) è generato automaticamente dai Conventional Commits; i rilasci li decide il curatore ([RELEASING.md](RELEASING.md)).

## Licenza

[Apache-2.0](LICENSE).
