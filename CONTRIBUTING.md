# Contribuire a opennest-core

- Ogni modifica di comportamento cita la RFC e gli ID di requisito/test interessati.
- Il codice di `core-*` è puro: nessun accesso a Bluetooth, ora civile, rete, filesystem o UI. Il tempo arriva da un `Clock` iniettato.
- Nessuna logica specifica di produttore fuori da `adapters/<nome>`.
- Un nuovo comportamento di sicurezza richiede test negativi (cosa **non** deve succedere) oltre a quelli positivi.
- Niente payload BLE reali o identificativi reali nelle fixture: usare dati sintetici.
