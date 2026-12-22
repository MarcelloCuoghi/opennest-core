# Feature: configurazione Gradle e tipi di core-api

- **Stato:** in corso
- **Data apertura:** 2026-12-22
- **Repo / moduli coinvolti:** opennest-core (build, `core-api`); issue #7
- **RFC e requisiti:** RFC-002 §3–§9, §13; DEV-001, DEV-004, DEV-006, DEV-008, DEV-012, DEV-013; INV-007; RFC-003 §2 (tempo)
- **Test di accettazione:** CAP-07, CAP-13, CAP-19, CAP-22; OBS-T11, OBS-T12

## Obiettivo

Rendere compilabile il repo (Gradle, catalogo versioni, convention plugin) e introdurre i tipi di RFC-002 in `core-api` con la sola logica ammessa.

## Non-obiettivi

Tipi condivisi di RFC-003 §8, RFC-004 §9, RFC-007 §3; altri moduli; wrapper Gradle (richiede un JDK/Gradle locale).

## Piano

1. Build: `settings.gradle.kts`, `gradle/libs.versions.toml`, `build-logic` (convention plugin), `core-api/build.gradle.kts`.
2. Tipi RFC-002 e tempo RFC-003 §2.
3. `monitoringClass`, `isOperational`, `elapsedSince` con test.

## Decisioni prese

| Data | Decisione | Motivo |
|---|---|---|
| 2026-12-22 | `GattLink` e tipi di supporto con `@RequiresOptIn` sperimentale | RFC-002 §7.2: forma provvisoria |
| 2026-12-22 | `ObservationSemantics` e `DeviceProfile` senza validazione nei costruttori | La validazione §4.1 è di `Configure` (RFC-003 §12), non di `core-api` |

## Questioni aperte

- JDK e Gradle non sono installati sulla macchina: build e test non ancora eseguiti (nessun `gradlew` nel repo, quindi la CI salta il build).

## Esito

Scritti build (Gradle, catalogo, convention plugin) e tipi RFC-002 + tempo RFC-003 §2 con test CAP-07/10/13/19/22 e OBS-T11/T12. Da fare: generare il wrapper, eseguire `./gradlew check`, correggere gli errori di compilazione, versioni da verificare.
