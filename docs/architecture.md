# Architettura

Pipeline (RFC-003 §1, RFC-004 §1):

```text
AdapterEvent -> Ingress validation -> Ordered event journal -> Observation store
             -> Evidence evaluator -> SafetyAssessment            (core-safety)
             -> AlarmPolicyEngine -> AlarmIntent + Escalation -> AlarmOutbox   (core-alarm)
             -> DeliveryAdapters -> DeliveryReceipt               (nido-android)
```

_Da completare durante l'implementazione._
