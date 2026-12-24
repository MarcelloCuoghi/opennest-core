package org.opennest.core.engine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.opennest.core.alarm.Acknowledgement
import org.opennest.core.alarm.ActiveAlert
import org.opennest.core.alarm.AlarmDeviceContext
import org.opennest.core.alarm.AlarmIncident
import org.opennest.core.alarm.AlarmState
import org.opennest.core.alarm.OutboxEntry
import org.opennest.core.alarm.Resolution
import org.opennest.core.api.AdapterId
import org.opennest.core.api.AlarmIntent
import org.opennest.core.api.BootSessionId
import org.opennest.core.api.CapabilityDescriptor
import org.opennest.core.api.CharacteristicRef
import org.opennest.core.api.DeliveryReceipt
import org.opennest.core.api.DeviceId
import org.opennest.core.api.DeviceObservation
import org.opennest.core.api.DeviceProfile
import org.opennest.core.api.EvidenceId
import org.opennest.core.api.IncidentId
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.ObservationSemantics
import org.opennest.core.api.ProfileId
import org.opennest.core.api.RecordId
import org.opennest.core.api.SafetyAssessment
import org.opennest.core.api.SessionId
import org.opennest.core.api.SignalValue
import org.opennest.core.api.TemperatureRange
import org.opennest.core.api.TransportRequirements
import org.opennest.core.safety.DeviceConfig
import org.opennest.core.safety.DeviceSafetyMemory
import org.opennest.core.safety.EndCandidate
import org.opennest.core.safety.IngressRecord
import org.opennest.core.safety.LinkStatus
import org.opennest.core.safety.MonitoringSession
import org.opennest.core.safety.MotionStatus
import org.opennest.core.safety.OrderingMemory
import org.opennest.core.safety.PrimaryGap
import org.opennest.core.safety.SafetyState
import org.opennest.core.safety.SequenceMark
import org.opennest.core.safety.SignalFault
import java.util.zip.CRC32

/**
 * Formato versionato di [PersistedState] (RFC-007 §3), per gli store che lo conservano come blob.
 *
 * Prima riga `opennest-state <versione> <crc32>`, poi JSON in ASCII. La mappatura è scritta campo per campo:
 * rinominare una classe non cambia il formato. Ogni modifica del formato richiede una nuova
 * [PersistedState.CURRENT_SCHEMA_VERSION] e la lettura delle versioni precedenti.
 *
 * La lettura è severa: un campo mancante, sconosciuto o non valido rende illeggibile l'intero stato. Uno stato
 * ricostruito in parte potrebbe perdere in silenzio un incidente; uno illeggibile apre sessioni presunte (§5, H-30).
 * Il CRC rileva le corruzioni accidentali, non le manomissioni.
 */
object PersistedStateCodec {
    sealed interface Decoded {
        data class Success(val state: PersistedState) : Decoded

        /**
         * Lo store restituisce [LoadResult.Unreadable] con [schemaVersion] e conserva i byte originali.
         * [reason] è solo diagnostico e non riporta valori letti.
         */
        data class Failure(val schemaVersion: Int?, val reason: String) : Decoded
    }

    fun encode(state: PersistedState): ByteArray {
        require(state.schemaVersion == PersistedState.CURRENT_SCHEMA_VERSION) { "si scrive solo la versione corrente" }
        val body = ascii(writeState(state).toString())
        return "$MAGIC ${state.schemaVersion} ${checksum(state.schemaVersion, body)}\n$body".toByteArray(Charsets.US_ASCII)
    }

    /** Non lancia mai per un contenuto non valido. */
    fun decode(bytes: ByteArray): Decoded {
        var version: Int? = null
        return try {
            // Un byte fuori da ASCII non è mai scritto da `encode`: diventa un carattere che il CRC rifiuta.
            val text = String(bytes, Charsets.ISO_8859_1)
            val header = text.substringBefore('\n', missingDelimiterValue = "").split(' ')
            if (header.size != 3 || header[0] != MAGIC) return Decoded.Failure(null, "intestazione non valida")
            version = header[1].toIntOrNull() ?: return Decoded.Failure(null, "intestazione non valida")
            if (version !in FIRST_VERSION..PersistedState.CURRENT_SCHEMA_VERSION) return Decoded.Failure(version, "versione non supportata")
            val body = text.substringAfter('\n')
            if (header[2] != checksum(version, body)) return Decoded.Failure(version, "checksum errato")
            Decoded.Success(readState(Node(Json.parseToJsonElement(body), "stato", version)))
        } catch (e: InvalidStateException) {
            Decoded.Failure(version, e.message.orEmpty())
        } catch (e: Exception) {
            // Il messaggio del parser riporta parti del contenuto: si tiene solo il tipo.
            Decoded.Failure(version, "contenuto non valido (${e::class.java.simpleName})")
        }
    }

    private const val MAGIC = "opennest-state"
    private const val FIRST_VERSION = 1

    private fun checksum(version: Int, body: String): String {
        val crc = CRC32()
        crc.update("$version\n$body".toByteArray(Charsets.ISO_8859_1))
        return crc.value.toString(16).padStart(8, '0')
    }

    /** Fuori dai testi il JSON è già ASCII; con gli escape si conserva anche un surrogato isolato. */
    private fun ascii(json: String): String = buildString(json.length) {
        for (c in json) if (c.code < 0x80) append(c) else append("\\u").append(c.code.toString(16).padStart(4, '0'))
    }
}

// --- Stato ---

private fun writeState(s: PersistedState) = obj(
    "safety" to writeSafety(s.safety),
    "alarm" to writeAlarm(s.alarm),
    "lastCommitAt" to s.lastCommitAt.orNull(::writeInstant),
    "stateLost" to bool(s.stateLost),
)

/** In memoria lo stato è sempre alla versione corrente: il commit successivo lo riscrive così. */
private fun readState(n: Node) = n.fields {
    PersistedState(
        schemaVersion = PersistedState.CURRENT_SCHEMA_VERSION,
        safety = readSafety(get("safety")),
        alarm = readAlarm(get("alarm")),
        lastCommitAt = get("lastCommitAt").orNull(::readInstant),
        stateLost = get("stateLost").boolean(),
    )
}

private fun writeInstant(i: MonotonicInstant) = obj("boot" to str(i.boot.value), "elapsedMs" to num(i.elapsedMs))

private fun readInstant(n: Node) = n.fields { MonotonicInstant(BootSessionId(get("boot").string()), get("elapsedMs").long()) }

private fun deviceId(n: Node) = DeviceId(n.string())
private fun recordId(n: Node) = RecordId(n.string())
private fun sessionId(n: Node) = SessionId(n.string())
private fun incidentId(n: Node) = IncidentId(n.string())
private fun evidenceId(n: Node) = EvidenceId(n.string())
private inline fun <reified E : Enum<E>> enumSet(n: Node): Set<E> = n.set { it.enum<E>() }

// --- core-safety ---

private fun writeSafety(s: SafetyState) = obj(
    "devices" to s.devices.dict({ it.value }, ::writeDevice),
    "platform" to s.platform.dict({ it.name }, ::writeInstant),
    "motion" to writeMotion(s.motion),
    "retiredDevices" to s.retiredDevices.arr { str(it.value) },
    "lastInputAt" to s.lastInputAt.orNull(::writeInstant),
)

private fun readSafety(n: Node) = n.fields {
    SafetyState(
        devices = get("devices").map(::deviceId, ::readDevice),
        platform = get("platform").map({ it.enum() }, ::readInstant),
        motion = readMotion(get("motion")),
        retiredDevices = get("retiredDevices").set(::deviceId),
        lastInputAt = get("lastInputAt").orNull(::readInstant),
    )
}

private fun writeMotion(m: MotionStatus) = obj(
    "motion" to name(m.motion),
    "since" to m.since.orNull(::writeInstant),
    "confirmedAt" to m.confirmedAt.orNull(::writeInstant),
    "travelSince" to m.travelSince.orNull(::writeInstant),
)

private fun readMotion(n: Node) = n.fields {
    MotionStatus(
        motion = get("motion").enum(),
        since = get("since").orNull(::readInstant),
        confirmedAt = get("confirmedAt").orNull(::readInstant),
        travelSince = get("travelSince").orNull(::readInstant),
    )
}

private fun writeDevice(d: DeviceSafetyMemory) = obj(
    "deviceId" to str(d.deviceId.value),
    "config" to writeConfig(d.config),
    "nextIngressSequence" to num(d.nextIngressSequence),
    "nextSessionNumber" to num(d.nextSessionNumber),
    "ordering" to writeOrdering(d.ordering),
    "latestBySignal" to d.latestBySignal.dict({ it.name }, ::writeRecord),
    "link" to writeLink(d.link),
    "primaryGap" to d.primaryGap.orNull(::writeGap),
    "faults" to d.faults.dict({ it.name }, ::writeFault),
    "session" to d.session.orNull(::writeSession),
    "blindSinceRecovery" to bool(d.blindSinceRecovery),
    "assessment" to d.assessment.orNull(::writeAssessment),
    "degraded" to d.degraded.arr(::name),
)

private fun readDevice(n: Node) = n.fields {
    DeviceSafetyMemory(
        deviceId = deviceId(get("deviceId")),
        config = readConfig(get("config")),
        nextIngressSequence = get("nextIngressSequence").long(),
        nextSessionNumber = get("nextSessionNumber").long(),
        ordering = readOrdering(get("ordering")),
        latestBySignal = get("latestBySignal").map({ it.enum() }, ::readRecord),
        link = readLink(get("link")),
        primaryGap = get("primaryGap").orNull(::readGap),
        faults = get("faults").map({ it.enum() }, ::readFault),
        session = get("session").orNull(::readSession),
        blindSinceRecovery = get("blindSinceRecovery").boolean(),
        assessment = get("assessment").orNull(::readAssessment),
        degraded = enumSet(get("degraded")),
    )
}

private fun writeConfig(c: DeviceConfig) = obj(
    "profile" to writeProfile(c.profile),
    "monitoringEnabled" to bool(c.monitoringEnabled),
    "firmwareSupported" to bool(c.firmwareSupported),
    "monitoringClass" to name(c.monitoringClass),
)

private fun readConfig(n: Node) = n.fields {
    DeviceConfig(
        profile = readProfile(get("profile")),
        monitoringEnabled = get("monitoringEnabled").boolean(),
        firmwareSupported = get("firmwareSupported").boolean(),
        monitoringClass = get("monitoringClass").enum(),
    )
}

private fun writeOrdering(o: OrderingMemory) = obj(
    "currentEpoch" to str(o.currentEpoch),
    "retiredEpochs" to o.retiredEpochs.arr(::str),
    "lastSequenceBySignal" to o.lastSequenceBySignal.dict({ it.name }) {
        obj("sequence" to num(it.sequence), "connectionSerial" to num(it.connectionSerial))
    },
    "dedupKeysThisConnection" to o.dedupKeysThisConnection.arr(::str),
)

private fun readOrdering(n: Node) = n.fields {
    OrderingMemory(
        currentEpoch = get("currentEpoch").orNull(Node::string),
        retiredEpochs = get("retiredEpochs").list(Node::string),
        lastSequenceBySignal = get("lastSequenceBySignal").map({ it.enum() }) { mark ->
            mark.fields { SequenceMark(get("sequence").long(), get("connectionSerial").orNull(Node::long)) }
        },
        dedupKeysThisConnection = get("dedupKeysThisConnection").list(Node::string),
    )
}

private fun writeRecord(r: IngressRecord) = obj(
    "recordId" to str(r.recordId.value),
    "ingressSequence" to num(r.ingressSequence),
    "receivedAt" to writeInstant(r.receivedAt),
    "connectionSerial" to num(r.connectionSerial),
    "connectSample" to bool(r.connectSample),
    "profileId" to str(r.profileId.value),
    "observation" to writeObservation(r.observation),
)

private fun readRecord(n: Node) = n.fields {
    IngressRecord(
        recordId = recordId(get("recordId")),
        ingressSequence = get("ingressSequence").long(),
        receivedAt = readInstant(get("receivedAt")),
        connectionSerial = get("connectionSerial").orNull(Node::long),
        connectSample = get("connectSample").boolean(),
        profileId = ProfileId(get("profileId").string()),
        observation = readObservation(get("observation")),
    )
}

private fun writeLink(l: LinkStatus) = obj(
    "state" to name(l.state),
    "runtimeConnectionId" to num(l.runtimeConnectionId),
    "connectionSerial" to num(l.connectionSerial),
    "lastLossCause" to name(l.lastLossCause),
    "connectedSince" to l.connectedSince.orNull(::writeInstant),
    "notConnectedSince" to l.notConnectedSince.orNull(::writeInstant),
    "graceFrom" to l.graceFrom.orNull(::writeInstant),
    "graceOrigin" to name(l.graceOrigin),
    "lostInTransit" to bool(l.lostInTransit),
)

private fun readLink(n: Node) = n.fields {
    LinkStatus(
        state = get("state").enum(),
        runtimeConnectionId = get("runtimeConnectionId").orNull(Node::long),
        connectionSerial = get("connectionSerial").long(),
        lastLossCause = get("lastLossCause").orNull { it.enum() },
        connectedSince = get("connectedSince").orNull(::readInstant),
        notConnectedSince = get("notConnectedSince").orNull(::readInstant),
        graceFrom = get("graceFrom").orNull(::readInstant),
        graceOrigin = get("graceOrigin").orNull { it.enum() },
        lostInTransit = get("lostInTransit").boolean(),
    )
}

private fun writeGap(g: PrimaryGap) = obj("since" to writeInstant(g.since), "transientUntil" to writeInstant(g.transientUntil))

private fun readGap(n: Node) = n.fields { PrimaryGap(readInstant(get("since")), readInstant(get("transientUntil"))) }

private fun writeFault(f: SignalFault) =
    obj("kind" to name(f.kind), "code" to name(f.code), "ingressSequence" to num(f.ingressSequence))

private fun readFault(n: Node) = n.fields {
    SignalFault(get("kind").enum(), get("code").orNull { it.enum() }, get("ingressSequence").long())
}

private fun writeSession(s: MonitoringSession) = obj(
    "sessionId" to str(s.sessionId.value),
    "origin" to name(s.origin),
    "startedAt" to writeInstant(s.startedAt),
    "lastPositive" to str(s.lastPositive?.value),
    "endCandidate" to s.endCandidate.orNull { obj("recordId" to str(it.recordId.value), "since" to writeInstant(it.since)) },
)

private fun readSession(n: Node) = n.fields {
    MonitoringSession(
        sessionId = sessionId(get("sessionId")),
        origin = get("origin").enum(),
        startedAt = readInstant(get("startedAt")),
        lastPositive = get("lastPositive").orNull(Node::string)?.let(::RecordId),
        endCandidate = get("endCandidate").orNull { end ->
            end.fields { EndCandidate(recordId(get("recordId")), readInstant(get("since"))) }
        },
    )
}

// --- core-api ---

private fun writeObservation(o: DeviceObservation) = obj(
    "deviceId" to str(o.deviceId.value),
    "value" to writeValue(o.value),
    "quality" to name(o.quality),
    "deviceSequence" to num(o.deviceSequence),
    "deviceEpoch" to str(o.deviceEpoch),
    "dedupKey" to str(o.dedupKey),
    "deviceTimestamp" to num(o.deviceTimestamp),
)

private fun readObservation(n: Node) = n.fields {
    DeviceObservation(
        deviceId = deviceId(get("deviceId")),
        value = readValue(get("value")),
        quality = get("quality").enum(),
        deviceSequence = get("deviceSequence").orNull(Node::long),
        deviceEpoch = get("deviceEpoch").orNull(Node::string),
        dedupKey = get("dedupKey").orNull(Node::string),
        deviceTimestamp = get("deviceTimestamp").orNull(Node::long),
    )
}

private fun writeValue(v: SignalValue): JsonElement = when (v) {
    is SignalValue.SeatLoad -> obj("type" to str("SeatLoad"), "state" to name(v.state))
    is SignalValue.Restraint -> obj("type" to str("Restraint"), "state" to name(v.state))
    is SignalValue.Battery -> obj("type" to str("Battery"), "low" to bool(v.low), "percent" to num(v.percent))
    is SignalValue.LocalAlarm -> obj("type" to str("LocalAlarm"), "active" to bool(v.active))
    is SignalValue.SelfTest -> obj("type" to str("SelfTest"), "passed" to bool(v.passed))
    is SignalValue.TemperatureCelsius -> obj("type" to str("TemperatureCelsius"), "value" to decimal(v.value))
}

private fun readValue(n: Node): SignalValue = n.fields {
    when (get("type").string()) {
        "SeatLoad" -> SignalValue.SeatLoad(get("state").enum())
        "Restraint" -> SignalValue.Restraint(get("state").enum())
        "Battery" -> SignalValue.Battery(get("low").boolean(), get("percent").orNull(Node::int))
        "LocalAlarm" -> SignalValue.LocalAlarm(get("active").boolean())
        "SelfTest" -> SignalValue.SelfTest(get("passed").boolean())
        "TemperatureCelsius" -> SignalValue.TemperatureCelsius(get("value").decimal())
        else -> n.fail("tipo di segnale")
    }
}

private fun writeProfile(p: DeviceProfile) = obj(
    "profileId" to str(p.profileId.value),
    "adapterId" to str(p.adapterId.value),
    "adapterVersion" to str(p.adapterVersion),
    "manufacturer" to str(p.manufacturer),
    "model" to str(p.model),
    "hardwareRevisions" to p.hardwareRevisions.orNull { it.arr(::str) },
    "firmwareVersions" to p.firmwareVersions.orNull { it.arr(::str) },
    "transports" to p.transports.arr(::name),
    "transportRequirements" to p.transportRequirements.let {
        obj(
            "requiresBonding" to bool(it.requiresBonding),
            "addressRotation" to name(it.addressRotation),
            "advertisesWhenIdle" to bool(it.advertisesWhenIdle),
            "maxConcurrentCentrals" to num(it.maxConcurrentCentrals),
            "requiresContinuousConnection" to bool(it.requiresContinuousConnection),
            "livenessProbe" to it.livenessProbe.orNull(::writeCharacteristic),
        )
    },
    "primarySignal" to name(p.primarySignal),
    "capabilities" to p.capabilities.dict({ it.name }, ::writeCapability),
    "temperatureRangeCelsius" to p.temperatureRangeCelsius.orNull {
        obj("minCelsius" to decimal(it.minCelsius), "maxCelsius" to decimal(it.maxCelsius))
    },
    "maturity" to name(p.maturity),
    "limitations" to p.limitations.arr(::str),
)

private fun readProfile(n: Node) = n.fields {
    DeviceProfile(
        profileId = ProfileId(get("profileId").string()),
        adapterId = AdapterId(get("adapterId").string()),
        adapterVersion = get("adapterVersion").string(),
        manufacturer = get("manufacturer").string(),
        model = get("model").string(),
        hardwareRevisions = get("hardwareRevisions").orNull { it.set(Node::string) },
        firmwareVersions = get("firmwareVersions").orNull { it.set(Node::string) },
        transports = enumSet(get("transports")),
        transportRequirements = get("transportRequirements").fields {
            TransportRequirements(
                requiresBonding = get("requiresBonding").orNull(Node::boolean),
                addressRotation = get("addressRotation").enum(),
                advertisesWhenIdle = get("advertisesWhenIdle").orNull(Node::boolean),
                maxConcurrentCentrals = get("maxConcurrentCentrals").orNull(Node::int),
                requiresContinuousConnection = get("requiresContinuousConnection").boolean(),
                livenessProbe = since(2, "livenessProbe", ::readCharacteristic),
            )
        },
        primarySignal = get("primarySignal").orNull { it.enum() },
        capabilities = get("capabilities").map({ it.enum() }, ::readCapability),
        temperatureRangeCelsius = get("temperatureRangeCelsius").orNull { range ->
            range.fields { TemperatureRange(get("minCelsius").decimal(), get("maxCelsius").decimal()) }
        },
        maturity = get("maturity").enum(),
        limitations = get("limitations").set(Node::string),
    )
}

private fun writeCharacteristic(c: CharacteristicRef) =
    obj("serviceUuid" to str(c.serviceUuid), "characteristicUuid" to str(c.characteristicUuid))

private fun readCharacteristic(n: Node) =
    n.fields { CharacteristicRef(get("serviceUuid").string(), get("characteristicUuid").string()) }

private fun writeCapability(c: CapabilityDescriptor) = obj(
    "access" to name(c.access),
    "semantics" to c.semantics.let {
        obj(
            "updateMode" to name(it.updateMode),
            "heartbeatIntervalMs" to num(it.heartbeatIntervalMs),
            "stateOnConnect" to name(it.stateOnConnect),
            "ordering" to name(it.ordering),
            "connectSampleFresh" to bool(it.connectSampleFresh),
        )
    },
)

private fun readCapability(n: Node) = n.fields {
    CapabilityDescriptor(
        access = get("access").enum(),
        semantics = get("semantics").fields {
            ObservationSemantics(
                updateMode = get("updateMode").enum(),
                heartbeatIntervalMs = get("heartbeatIntervalMs").orNull(Node::long),
                stateOnConnect = get("stateOnConnect").enum(),
                ordering = get("ordering").enum(),
                connectSampleFresh = get("connectSampleFresh").boolean(),
            )
        },
    )
}

private fun writeAssessment(a: SafetyAssessment) = obj(
    "deviceId" to str(a.deviceId.value),
    "revision" to num(a.revision),
    "status" to name(a.status),
    "primaryReason" to name(a.primaryReason),
    "reasons" to a.reasons.arr(::name),
    "localAlarm" to name(a.localAlarm),
    "localAlarmRecordId" to str(a.localAlarmRecordId?.value),
    "primaryCanReduceRisk" to bool(a.primaryCanReduceRisk),
    "evidenceIds" to a.evidenceIds.arr { str(it.value) },
    "sessionId" to str(a.sessionId?.value),
    "monitoringClass" to name(a.monitoringClass),
    "maturity" to name(a.maturity),
    "evaluatedAt" to writeInstant(a.evaluatedAt),
)

private fun readAssessment(n: Node) = n.fields {
    SafetyAssessment(
        deviceId = deviceId(get("deviceId")),
        revision = get("revision").long(),
        status = get("status").enum(),
        primaryReason = get("primaryReason").enum(),
        reasons = enumSet(get("reasons")),
        localAlarm = get("localAlarm").enum(),
        localAlarmRecordId = get("localAlarmRecordId").orNull(Node::string)?.let(::RecordId),
        primaryCanReduceRisk = get("primaryCanReduceRisk").boolean(),
        evidenceIds = get("evidenceIds").set(::evidenceId),
        sessionId = get("sessionId").orNull(Node::string)?.let(::SessionId),
        monitoringClass = get("monitoringClass").enum(),
        maturity = get("maturity").enum(),
        evaluatedAt = readInstant(get("evaluatedAt")),
    )
}

// --- core-alarm ---

private fun writeAlarm(a: AlarmState) = obj(
    "incidents" to a.incidents.dict({ it.value }, ::writeIncident),
    "outbox" to a.outbox.dict({ it }, ::writeOutboxEntry),
    "devices" to a.devices.dict({ it.value }, ::writeContext),
    "alertPathConditions" to a.alertPathConditions.arr(::name),
    "nextPhoneIncidentNumber" to num(a.nextPhoneIncidentNumber),
)

private fun readAlarm(n: Node) = n.fields {
    AlarmState(
        incidents = get("incidents").map(::incidentId, ::readIncident),
        outbox = get("outbox").map(Node::string, ::readOutboxEntry),
        devices = get("devices").map(::deviceId, ::readContext),
        alertPathConditions = enumSet(get("alertPathConditions")),
        nextPhoneIncidentNumber = get("nextPhoneIncidentNumber").long(),
    )
}

private fun writeIncident(i: AlarmIncident) = obj(
    "id" to str(i.id.value),
    "deviceId" to str(i.deviceId?.value),
    "sessionId" to str(i.sessionId?.value),
    "family" to name(i.family),
    "level" to name(i.level),
    "lifecycle" to name(i.lifecycle),
    "openedAt" to writeInstant(i.openedAt),
    "openedWallClockMs" to num(i.openedWallClockMs),
    "levelReachedAt" to i.levelReachedAt.dict({ it.name }, ::writeInstant),
    "armedAt" to writeInstant(i.armedAt),
    "acknowledgement" to i.acknowledgement.orNull { obj("at" to writeInstant(it.at), "wallClockMs" to num(it.wallClockMs)) },
    "actionRevision" to num(i.actionRevision),
    "executedSteps" to i.executedSteps.arr(::str),
    "intentSeq" to num(i.intentSeq),
    "activeChannels" to i.activeChannels.dict({ it.name }) {
        obj("intentSeq" to num(it.intentSeq), "intensity" to name(it.intensity), "continuous" to bool(it.continuous))
    },
    "retryAt" to i.retryAt.dict({ it.name }, ::writeInstant),
    "blockedChannels" to i.blockedChannels.arr(::name),
    "triggerRecordId" to str(i.triggerRecordId?.value),
    "resolution" to i.resolution.orNull(::writeResolution),
    "reasons" to i.reasons.arr(::name),
    "evidenceIds" to i.evidenceIds.arr { str(it.value) },
    "firstAssessmentRevision" to num(i.firstAssessmentRevision),
    "latestAssessmentRevision" to num(i.latestAssessmentRevision),
    "policyVersion" to str(i.policyVersion),
)

private fun readIncident(n: Node) = n.fields {
    AlarmIncident(
        id = incidentId(get("id")),
        deviceId = get("deviceId").orNull(Node::string)?.let(::DeviceId),
        sessionId = get("sessionId").orNull(Node::string)?.let(::SessionId),
        family = get("family").enum(),
        level = get("level").enum(),
        lifecycle = get("lifecycle").enum(),
        openedAt = readInstant(get("openedAt")),
        openedWallClockMs = get("openedWallClockMs").long(),
        levelReachedAt = get("levelReachedAt").map({ it.enum() }, ::readInstant),
        armedAt = readInstant(get("armedAt")),
        acknowledgement = get("acknowledgement").orNull { ack ->
            ack.fields { Acknowledgement(readInstant(get("at")), get("wallClockMs").long()) }
        },
        actionRevision = get("actionRevision").long(),
        executedSteps = get("executedSteps").set(Node::string),
        intentSeq = get("intentSeq").long(),
        activeChannels = get("activeChannels").map({ it.enum() }) { alert ->
            alert.fields { ActiveAlert(get("intentSeq").long(), get("intensity").enum(), get("continuous").boolean()) }
        },
        retryAt = get("retryAt").map({ it.enum() }, ::readInstant),
        blockedChannels = enumSet(get("blockedChannels")),
        triggerRecordId = get("triggerRecordId").orNull(Node::string)?.let(::RecordId),
        resolution = get("resolution").orNull(::readResolution),
        reasons = enumSet(get("reasons")),
        evidenceIds = get("evidenceIds").set(::evidenceId),
        firstAssessmentRevision = get("firstAssessmentRevision").long(),
        latestAssessmentRevision = get("latestAssessmentRevision").long(),
        policyVersion = get("policyVersion").string(),
    )
}

private fun writeResolution(r: Resolution) = obj(
    "kind" to name(r.kind),
    "at" to writeInstant(r.at),
    "wallClockMs" to num(r.wallClockMs),
    "evidenceIds" to r.evidenceIds.arr { str(it.value) },
    "supersededBy" to str(r.supersededBy?.value),
)

private fun readResolution(n: Node) = n.fields {
    Resolution(
        kind = get("kind").enum(),
        at = readInstant(get("at")),
        wallClockMs = get("wallClockMs").long(),
        evidenceIds = get("evidenceIds").set(::evidenceId),
        supersededBy = get("supersededBy").orNull(Node::string)?.let(::IncidentId),
    )
}

private fun writeOutboxEntry(e: OutboxEntry) = obj(
    "intent" to writeIntent(e.intent),
    "enqueuedAt" to writeInstant(e.enqueuedAt),
    "status" to name(e.status),
    "receipts" to e.receipts.arr(::writeReceipt),
    "obsolete" to bool(e.obsolete),
)

private fun readOutboxEntry(n: Node) = n.fields {
    OutboxEntry(
        intent = readIntent(get("intent")),
        enqueuedAt = readInstant(get("enqueuedAt")),
        status = get("status").enum(),
        receipts = get("receipts").list(::readReceipt),
        obsolete = get("obsolete").boolean(),
    )
}

private fun writeReceipt(r: DeliveryReceipt) = obj(
    "idempotencyKey" to str(r.idempotencyKey),
    "status" to name(r.status),
    "failureCode" to str(r.failureCode),
    "observedAt" to writeInstant(r.observedAt),
)

private fun readReceipt(n: Node) = n.fields {
    DeliveryReceipt(
        idempotencyKey = get("idempotencyKey").string(),
        status = get("status").enum(),
        failureCode = get("failureCode").orNull(Node::string),
        observedAt = readInstant(get("observedAt")),
    )
}

private fun writeIntent(i: AlarmIntent) = obj(
    "idempotencyKey" to str(i.idempotencyKey),
    "kind" to name(i.kind),
    "incidentId" to str(i.incidentId?.value),
    "sessionId" to str(i.sessionId?.value),
    "deviceId" to str(i.deviceId?.value),
    "level" to name(i.level),
    "channel" to name(i.channel),
    "intensity" to name(i.intensity),
    "continuous" to bool(i.continuous),
    "actionRevision" to num(i.actionRevision),
    "intentSeq" to num(i.intentSeq),
    "recipientId" to str(i.recipientId),
    "reasons" to i.reasons.arr(::name),
)

private fun readIntent(n: Node) = n.fields {
    AlarmIntent(
        idempotencyKey = get("idempotencyKey").string(),
        kind = get("kind").enum(),
        incidentId = get("incidentId").orNull(Node::string)?.let(::IncidentId),
        sessionId = get("sessionId").orNull(Node::string)?.let(::SessionId),
        deviceId = get("deviceId").orNull(Node::string)?.let(::DeviceId),
        level = get("level").enum(),
        channel = get("channel").enum(),
        intensity = get("intensity").enum(),
        continuous = get("continuous").boolean(),
        actionRevision = get("actionRevision").long(),
        intentSeq = get("intentSeq").long(),
        recipientId = get("recipientId").orNull(Node::string),
        reasons = enumSet(get("reasons")),
    )
}

private fun writeContext(c: AlarmDeviceContext) = obj(
    "lastAssessment" to writeAssessment(c.lastAssessment),
    "openSessionId" to str(c.openSessionId?.value),
    "confirmedSessions" to c.confirmedSessions.arr { str(it.value) },
    "awaitingNonTransient" to bool(c.awaitingNonTransient),
    "localAlarmAttested" to bool(c.localAlarmAttested),
    "nextIncidentNumber" to num(c.nextIncidentNumber),
)

private fun readContext(n: Node) = n.fields {
    AlarmDeviceContext(
        lastAssessment = readAssessment(get("lastAssessment")),
        openSessionId = get("openSessionId").orNull(Node::string)?.let(::SessionId),
        confirmedSessions = get("confirmedSessions").set(::sessionId),
        awaitingNonTransient = get("awaitingNonTransient").boolean(),
        localAlarmAttested = get("localAlarmAttested").boolean(),
        nextIncidentNumber = get("nextIncidentNumber").long(),
    )
}
