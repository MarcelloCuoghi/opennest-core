# Changelog

## [0.2.0](https://github.com/TherBanana/opennest-core/compare/v0.1.0...v0.2.0) (2026-12-24)


### ⚠ BREAKING CHANGES

* **core-engine:** keep a state loss until reconfiguration is complete ([#21](https://github.com/TherBanana/opennest-core/issues/21))

### Nuove funzionalità

* **core-api:** add the liveness probe to the device profile ([#28](https://github.com/TherBanana/opennest-core/issues/28)) ([6115988](https://github.com/TherBanana/opennest-core/commit/611598810152187c6b8d1bbf08b1c6c4bc2c178e53e76457bafed54cc985873f))
* **core-engine:** add OpenNestEngine, ports and recovery (RFC-007) ([#18](https://github.com/TherBanana/opennest-core/issues/18)) ([91962d1](https://github.com/TherBanana/opennest-core/commit/91962d1441d554694d6d551c9197f9018c1bcc93808f87a7e7c5b936d400eff1))
* **core-engine:** add the versioned format of PersistedState ([#22](https://github.com/TherBanana/opennest-core/issues/22)) ([1fcde1a](https://github.com/TherBanana/opennest-core/commit/1fcde1ae81da2e036176b5877703683fbd89283f4401d270323def2d9564be2f))
* **core-engine:** add the write format of the audit ([#25](https://github.com/TherBanana/opennest-core/issues/25)) ([87914e7](https://github.com/TherBanana/opennest-core/commit/87914e751aea78dd7b2c8f1d6a9238f5e9d1eb744aab3f66ed4dd1adb63e214b))
* **simulator:** add simulated pad and clip adapter (RFC-002) ([#19](https://github.com/TherBanana/opennest-core/issues/19)) ([7f02918](https://github.com/TherBanana/opennest-core/commit/7f029188bb5586a84c7e344de17c49dda51770d87cbe2c12fbb7218a80a77aec))


### Correzioni

* **core-engine:** free the lane when a delivery does not respond ([#24](https://github.com/TherBanana/opennest-core/issues/24)) ([28a6b4c](https://github.com/TherBanana/opennest-core/commit/28a6b4c67d789d2647b86b9e13fb2d692d31c9cf4dde7ea83eed4043f1292d09))
* **core-engine:** keep a state loss until reconfiguration is complete ([#21](https://github.com/TherBanana/opennest-core/issues/21)) ([88dcada](https://github.com/TherBanana/opennest-core/commit/88dcada8d513da0459ecb7176a7c8f8855fb5b5f57a475d8c72a96722587559e))
* **core-engine:** keep evaluating when the store does not respond ([#23](https://github.com/TherBanana/opennest-core/issues/23)) ([6b2431b](https://github.com/TherBanana/opennest-core/commit/6b2431b2714c9d7909cf2561e8c170a4663708ed4809c14b9fb2f4aceb195bdc))


### Documentazione

* point links and code owners to the TherBanana account ([#26](https://github.com/TherBanana/opennest-core/issues/26)) ([04d1dcd](https://github.com/TherBanana/opennest-core/commit/04d1dcd0e5f51abbb384b88022ac538414e26eda172f68d1b4eab32c93648548))

## [0.1.0](https://github.com/MarcelloCuoghi/opennest-core/compare/v0.0.2...v0.1.0) (2026-12-22)


### Nuove funzionalità

* **core-alarm:** add reduceAlarm reducer (RFC-004) ([#15](https://github.com/MarcelloCuoghi/opennest-core/issues/15)) ([036190b](https://github.com/MarcelloCuoghi/opennest-core/commit/036190bc52d4e5e4024a0a902722345b6c96fa30b0efb58d59f79a287e6e6f7e))
* **core-api:** add Gradle build and RFC-002 types ([#8](https://github.com/MarcelloCuoghi/opennest-core/issues/8)) ([92f86a8](https://github.com/MarcelloCuoghi/opennest-core/commit/92f86a8eede45031a05658417b13b06247105ef904b72fddb1763a3d7e3bbefd))
* **core-api:** add shared types of RFC-003, RFC-004 and RFC-007 ([#11](https://github.com/MarcelloCuoghi/opennest-core/issues/11)) ([6a5bc16](https://github.com/MarcelloCuoghi/opennest-core/commit/6a5bc1602b69eff377012648b22f07f2bbb2b3efcd3aefc1de41ed2bb61109e3))
* **core-safety:** add reduceSafety reducer (RFC-003) ([#13](https://github.com/MarcelloCuoghi/opennest-core/issues/13)) ([5a32769](https://github.com/MarcelloCuoghi/opennest-core/commit/5a32769901e5c2eecda630da6b8b62e7d7093ae20f50ae3556f3fd4dfb9e2f7b))

## [0.0.2](https://github.com/MarcelloCuoghi/opennest-core/compare/v0.0.1...v0.0.2) (2026-12-22)


### Documentazione

* allinea moduli e architettura alle RFC 0.2 ([#5](https://github.com/MarcelloCuoghi/opennest-core/issues/5)) ([e84f345](https://github.com/MarcelloCuoghi/opennest-core/commit/e84f3457359656895c14be460628666371b4fd16baef4f02a8626f884b75f4e1))

## 0.0.1 (2026-12-21)


### Correzioni

* **release:** start versioning at 0.0.1 ([#3](https://github.com/MarcelloCuoghi/opennest-core/issues/3)) ([5432ca3](https://github.com/MarcelloCuoghi/opennest-core/commit/5432ca306a37adf4647a5eae702066769f43f270bbef3cdeedddea94ce6bf9e0))
* **site:** use lowercase GitHub Pages host ([785a5ad](https://github.com/MarcelloCuoghi/opennest-core/commit/785a5add999845392336e10021d53a877aa4f77efea13fdefcdb911d8f3a7d8e))


### Documentazione

* add license, community and contribution guides ([aa85638](https://github.com/MarcelloCuoghi/opennest-core/commit/aa856386f57a7b1f7124d843a81480ed1decc33ba7d0b1efb7378ea438645d20))
* note SHA-256 object format requirement ([d66c215](https://github.com/MarcelloCuoghi/opennest-core/commit/d66c215101fda40f0df9863976b96214de2dad8cbf5ab1804a5c98e0d6efcc96))

## Changelog
