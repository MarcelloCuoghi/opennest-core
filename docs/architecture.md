# Architettura

Pipeline (RFC-001 §4, RFC-007 §4):

```text
AdapterEvent (adattatore) ─┐
PlatformEvent (runtime) ───┼─> OpenNestEngine: coda serializzata, receivedAt monotono   (core-engine)
Azioni utente, Tick ───────┘        │
                                    ├─> reduceSafety -> SafetyAssessment, SessionEvent    (core-safety)
                                    ├─> reduceAlarm  -> incidenti, AlarmIntent             (core-alarm)
                                    ├─> StateStore.commit (atomico, prima degli effetti)
                                    ├─> AlertDelivery.execute -> DeliveryOutcome; l'engine costruisce la DeliveryReceipt per reduceAlarm
                                    └─> DeadlineScheduler.scheduleAt -> onDeadline -> Tick   (porte implementate da nido-android)
```

_Da completare durante l'implementazione._
