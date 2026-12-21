# core-alarm

Policy di allarme (RFC-004): incidenti per famiglia di rischio con le identità di §5, ciclo di vita `ACTIVE`/`RESOLUTION_PENDING`/`RESOLVED`, presa visione con riarmo (`armedAt`), attestazione `ConfirmPhysicalCheck` per dispositivo, escalation e passaggio a `EMERGENCY`, tabella normativa di emissione degli intenti, chiavi con `intentSeq`, outbox con obsolescenza, ricevute, ripristino. Reducer puro `reduceAlarm`: istante corrente e ora civile arrivano come parametri.
