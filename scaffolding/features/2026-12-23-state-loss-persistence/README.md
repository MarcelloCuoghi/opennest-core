# Feature: perdita di stato persistente (RFC-007 0.2 §5)

- **Stato:** concluso; da unire dopo la RFC-007 0.2 (`opennest-specs`)
- **Data apertura:** 2026-12-23
- **Repo / moduli coinvolti:** opennest-core (`core-engine`, `core-safety`, `integration-tests`)
- **RFC e requisiti:** RFC-007 §3, §4, §5; ENG-014, ENG-016; H-30
- **Test di accettazione coperti:** ENG-T14 (precisato), ENG-T24, ENG-T25, OBS-T49 esteso; rinominati ALM-T64 e ALM-T65

## Obiettivo

Con la RFC-007 0.1, un processo terminato dopo il commit dello stato vuoto e prima di tutti i `Configure` faceva dimenticare la perdita: nessuna sessione presunta e possibile mancato allarme.

## Decisioni prese

| Data | Decisione | Motivo |
|---|---|---|
| 2026-12-23 | `stateLost` in `PersistedState`, senza elenco di dispositivi | Un dispositivo già configurato è nello stato di sicurezza: l'elenco sarebbe un duplicato |
| 2026-12-23 | Nuovo input `ConfigurationCompleted` | L'engine non sa quanti dispositivi sono associati. Senza una fine, ogni dispositivo aggiunto in seguito partirebbe con una sessione presunta |
| 2026-12-23 | Un `Configure` rifiutato blocca la chiusura della perdita | Quel dispositivo non ha ancora la sua sessione presunta |
| 2026-12-23 | Se `load()` lancia, `ConfigurationCompleted` non chiude la perdita | In quel processo non si salva nulla (ENG-016) |
| 2026-12-23 | Nuovo evento diagnostico `StateUnreadable` | Lo snapshot può tornare a `stateLost = false` prima che l'interfaccia lo osservi |
| 2026-12-23 | `CURRENT_SCHEMA_VERSION` resta 1 | Nessuna serializzazione è ancora stata pubblicata |

## Compatibilità

`PersistedState` ha un parametro in più e `EngineInput` un caso in più: i `when` esaustivi degli host vanno aggiornati. Un host che non invia `ConfigurationCompleted` ottiene l'esito prudente (perdita ancora dichiarata).

## Verifica

`./gradlew check` verde. Campagna di 35.000 sequenze (seed da 7000000) senza violazioni, con 1.742 crash a perdita aperta. Tolto il ripristino del campo, oppure il blocco dopo un rifiuto, i test falliscono.

Dopo le correzioni della review: `check` verde e altre 20.000 sequenze (seed da 8000000) senza violazioni. Il generatore non produce `Configure` rifiutati per profilo o policy: quel caso è coperto solo da `EngineRecoveryTest`.

## Decisioni del curatore (2026-12-23)

- Sessione presunta per **ogni** dispositivo abilitato, anche `RESEARCH_ONLY`: prima un incidente critico su un firmware non più supportato poteva essere dimenticato. I testi delle RFC divergevano; ora valgono OBS-018 e VAL-39. Prezzo accettato: più falsi allarmi, e per quella classe la sessione si chiude solo con attestazione, disattivazione o rimozione, finché la classe non torna idonea.
- RFC-007 0.2 e RFC-004 0.3 approvate.
