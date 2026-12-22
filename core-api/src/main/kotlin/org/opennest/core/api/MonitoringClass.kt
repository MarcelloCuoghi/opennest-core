package org.opennest.core.api

enum class MonitoringClass { OCCUPANCY, RESTRAINT, RESEARCH_ONLY }

/**
 * Classe di monitoraggio derivata dal profilo (RFC-002 §9), mai dichiarata. Vale `RESEARCH_ONLY`
 * (DEV-006) se manca una condizione comune sul segnale primario: accesso ≥ `READABLE`, firmware
 * identificato e supportato, stato dopo la connessione disponibile (DEV-008), ordinamento verificato.
 * Non è un livello di conformità: la maturità resta un concetto separato.
 */
fun monitoringClass(profile: DeviceProfile, firmwareSupported: Boolean): MonitoringClass {
    val primary = profile.primarySignal ?: return MonitoringClass.RESEARCH_ONLY
    val capability = profile.capabilities[primary] ?: return MonitoringClass.RESEARCH_ONLY

    val commonConditions =
        capability.access >= CapabilityAccess.READABLE &&
            profile.firmwareVersions != null &&
            firmwareSupported &&
            capability.semantics.stateOnConnect != StateOnConnect.NOT_AVAILABLE &&
            capability.semantics.ordering != OrderingGuarantee.UNVERIFIED
    if (!commonConditions) return MonitoringClass.RESEARCH_ONLY

    return when (primary) {
        PhysicalSignal.SEAT_OCCUPANCY -> MonitoringClass.OCCUPANCY
        PhysicalSignal.RESTRAINT_CLOSURE -> MonitoringClass.RESTRAINT
        else -> MonitoringClass.RESEARCH_ONLY
    }
}
