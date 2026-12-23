# adapters/simulator

Adattatore simulato, maturità `SIMULATED` (RFC-002 §4): cuscino a pressione e clip, con `GattLink` finto e controllo di collegamento, batteria, fault, `UpdateMode` e `StateOnConnect`. Base per tutti i test senza hardware.

> Nessun sensore reale: l'interfaccia mostra sempre questi profili come «simulazione».

| Tipo | Ruolo |
|---|---|
| `SimulatorProfiles`, `SimulatorVariant` | Profili di cuscino (`pad`) e clip (`clip`); `standardVariants` elenca le combinazioni pronte |
| `SimulatorAdapter` | `DeviceAdapter`: usa solo la porta `GattLink` |
| `SimulatedDevice` | Dispositivo comandato dal test; ogni `connect()` restituisce un nuovo `GattLink` |

```kotlin
val profile = SimulatorProfiles.pad(SimulatorProfiles.standardVariants(heartbeatIntervalMs = 5_000).first())
val adapter = SimulatorAdapter(listOf(profile), readIntervalMs = 4_000) // valori di laboratorio
val device = SimulatedDevice(profile)

val link = device.connect()      // il runtime (o il test) invia LinkChanged(CONNECTED)
adapter.identify(link)           // Supported
// raccogliere adapter.attach(deviceId, profile, link) in una coroutine, poi:
device.setLoad(LoadState.LOAD_DETECTED)
device.dropLink()                // attach termina; LinkChanged(DISCONNECTED) spetta al runtime
```

`SimulatedDevice` non simula il tempo (gli heartbeat partono con `emitHeartbeat()`) e non produce `PlatformEvent`.

## Protocollo sintetico

Inventato per il simulatore: UUID, formati e codici non derivano da alcun prodotto.

Servizio `0e570000-51b0-4d0c-9a5e-0be27e57da7a`; le caratteristiche cambiano solo il primo gruppo:

| Caratteristica | Contenuto | Operazioni |
|---|---|---|
| `0e570001` | `modello\|revisione hardware\|firmware`, UTF-8 | lettura |
| `0e570010` | trama `SEAT_OCCUPANCY` | lettura, notifica |
| `0e570011` | trama `RESTRAINT_CLOSURE` | lettura, notifica |
| `0e570012` | trama `DEVICE_BATTERY` | lettura, notifica |
| `0e570013` | trama `DEVICE_LOCAL_ALARM` | lettura, notifica |

Trama (interi big-endian senza segno):

| Campo | Byte | Valori |
|---|---|---|
| formato | 1 | `1` con contatore (`DEVICE_SEQUENCE`), `2` senza (`CONNECTION_ORDER`, `UNVERIFIED`) |
| stato | 1 | `0` valore presente, `1` sensore guasto (nessun valore) |
| epoca, sequenza | 2 + 4 | solo nel formato `1` |
| valore | 1 o 2 | carico: `0` non determinato, `1` nessun carico, `2` carico; clip: `0` non determinato, `1` aperta, `2` chiusa; allarme: `0`/`1`; batteria: in esaurimento `0`/`1`, poi percentuale (`255` = assente) |
| controllo | 1 | XOR dei byte precedenti, valore iniziale `0x5A` |

- Ogni lettura e ogni notifica è una nuova emissione: la sequenza avanza anche se il valore non cambia. Il contatore è unico per tutti i segnali; al riavvio (`restart()`) riparte e l'epoca cambia.
- `dedupKey = "<epoca>:<sequenza>"`. Senza contatore `deviceSequence`, `deviceEpoch` e `dedupKey` sono `null`.

## Comportamento dell'adattatore

- `attach` si iscrive alle notifiche, legge lo stato (`READ_AVAILABLE`), pubblica il primario e poi le notifiche accodate: un cambiamento avvenuto durante la lettura non si perde.
- `READ_ON_DEMAND`: rilettura ogni `readIntervalMs`, che deve restare sotto l'età massima della policy.

| Situazione | Evento |
|---|---|
| Codice `0` di carico o clip | Osservazione `UNKNOWN` |
| Trama non conforme o codice ignoto | `Fault(PROTOCOL_ERROR)` sul segnale, nessuna osservazione |
| Sensore guasto | `Fault(SENSOR_ERROR)` |
| Lettura fallita a collegamento attivo | `Fault(SYNC_FAILED)`, `AUTH_FAILED` se `NOT_PERMITTED` |
| Notifiche interrotte da un errore | `Fault(SYNC_FAILED)` |
| Collegamento caduto | Nessun evento: il flusso termina |
| Batteria fuori da `0..100` | Osservazione invariata: la rifiuta il Core |
