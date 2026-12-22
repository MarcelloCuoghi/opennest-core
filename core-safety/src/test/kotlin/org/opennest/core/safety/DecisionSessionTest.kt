package org.opennest.core.safety

import org.opennest.core.api.ClosureState
import org.opennest.core.api.DeviceId
import org.opennest.core.api.LoadState
import org.opennest.core.api.ObservationQuality
import org.opennest.core.api.ReasonCode
import org.opennest.core.api.RecordId
import org.opennest.core.api.SessionEvent
import org.opennest.core.api.SessionOrigin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DecisionSessionTest {
    private val policy = decisionPolicy()

    private fun run(device: DeviceSafetyMemory, nowMs: Long) =
        applySessionRules(decisionState(device), decisionAt(nowMs), policy)

    private fun SessionStep.device() = state.devices.values.single()

    @Test
    fun `OBS-T21 first current positive starts the session automatically`() {
        val device = decisionDevice(listOf(decisionRecord(1, decisionLoad(LoadState.LOAD_DETECTED), at = 1_000)))
        val step = run(device, 1_000)
        val started = step.events.single() as SessionEvent.Started
        assertEquals("dev1:s1", started.sessionId.value)
        assertEquals(SessionOrigin.EVIDENCE, started.origin)
        assertEquals(RecordId("dev1:r1"), started.recordId)
        assertEquals(2, step.device().nextSessionNumber)
        assertEquals(RecordId("dev1:r1"), step.device().session?.lastPositive)
    }

    @Test
    fun `OBS-T01 positive of any quality starts a session but cannot end one`() {
        val device = decisionDevice(
            listOf(decisionRecord(1, decisionLoad(LoadState.LOAD_DETECTED), at = 1_000, quality = ObservationQuality.INFERRED)),
        )
        assertEquals(1, run(device, 1_000).events.size)
    }

    @Test
    fun `OBS-T21 session ids follow nextSessionNumber`() {
        val device = decisionDevice(
            listOf(decisionRecord(1, decisionLoad(LoadState.LOAD_DETECTED), at = 1_000)),
            nextSessionNumber = 4,
        )
        val started = run(device, 1_000).events.single() as SessionEvent.Started
        assertEquals("dev1:s4", started.sessionId.value)
    }

    @Test
    fun `OBS-T21 no session without positive, with unknown, with no load or when historical`() {
        val cases = listOf(
            decisionDevice(),
            decisionDevice(listOf(decisionRecord(1, decisionLoad(LoadState.UNKNOWN), at = 1_000))),
            decisionDevice(listOf(decisionRecord(1, decisionLoad(LoadState.NO_LOAD), at = 1_000))),
            // clip chiusa registrata su un'altra connessione: storica
            decisionDevice(
                listOf(decisionRecord(1, decisionLoad(LoadState.LOAD_DETECTED), at = 1_000, serial = 1)),
                link = decisionConnectedLink(serial = 2),
            ),
            // collegamento perso: il record è storico
            decisionDevice(
                listOf(decisionRecord(1, decisionLoad(LoadState.LOAD_DETECTED), at = 1_000)),
                link = decisionLostLink(2_000),
            ),
            // scaduto per età (15 s)
            decisionDevice(listOf(decisionRecord(1, decisionLoad(LoadState.LOAD_DETECTED), at = 1_000))),
        )
        cases.forEachIndexed { i, d ->
            val now = if (i == cases.lastIndex) 16_000L else 1_500L
            val step = run(d, now)
            assertTrue(step.events.isEmpty(), "caso $i")
            assertNull(step.device().session, "caso $i")
        }
    }

    @Test
    fun `OBS-T21 no start when monitoring is disabled or class is research only`() {
        val record = decisionRecord(1, decisionLoad(LoadState.LOAD_DETECTED), at = 1_000)
        assertTrue(run(decisionDevice(listOf(record), enabled = false), 1_000).events.isEmpty())
        assertTrue(run(decisionDevice(listOf(record), firmwareSupported = false), 1_000).events.isEmpty())
        assertTrue(run(decisionDevice(listOf(record), profile = decisionProfile(firmwareKnown = false)), 1_000).events.isEmpty())
    }

    @Test
    fun `OBS-T03 clip closed starts a session`() {
        val clip = decisionProfile(clip = true)
        val record = decisionRecord(
            1, decisionClosure(ClosureState.CLOSED), at = 1_000, profileId = decisionClipProfileId,
        )
        val step = run(decisionDevice(listOf(record), profile = clip), 1_000)
        assertTrue(step.events.single() is SessionEvent.Started)
    }

    @Test
    fun `OBS-T02 no load direct is confirmed for sessionEndConfirmMs, then the session ends empty`() {
        val device = decisionDevice(
            listOf(decisionRecord(2, decisionLoad(LoadState.NO_LOAD), at = 1_000)),
            session = decisionSession(),
        )
        val first = run(device, 1_000)
        assertTrue(first.events.isEmpty())
        val candidate = assertNotNull(first.device().session?.endCandidate)
        assertEquals(RecordId("dev1:r2"), candidate.recordId)
        assertEquals(decisionAt(1_000), candidate.since)

        val almost = applySessionRules(first.state, decisionAt(2_999), policy)
        assertTrue(almost.events.isEmpty())

        val ended = applySessionRules(first.state, decisionAt(3_000), policy)
        val event = ended.events.single() as SessionEvent.Ended
        assertEquals(ReasonCode.SESSION_ENDED_EMPTY, event.reason)
        assertEquals("dev1:s1", event.sessionId.value)
        assertNull(ended.device().session)
    }

    @Test
    fun `OBS-T23 clip open ends with SESSION_ENDED_RESTRAINT_OPEN`() {
        val clip = decisionProfile(clip = true)
        val record = decisionRecord(
            2, decisionClosure(ClosureState.OPEN), at = 1_000, profileId = decisionClipProfileId,
        )
        val device = decisionDevice(listOf(record), profile = clip, session = decisionSession())
        val first = run(device, 1_000)
        val ended = applySessionRules(first.state, decisionAt(3_000), policy)
        assertEquals(ReasonCode.SESSION_ENDED_RESTRAINT_OPEN, (ended.events.single() as SessionEvent.Ended).reason)
    }

    @Test
    fun `end of session clears primaryGap and endCandidate`() {
        val device = decisionDevice(
            listOf(decisionRecord(2, decisionLoad(LoadState.NO_LOAD), at = 1_000)),
            session = decisionSession(endCandidate = EndCandidate(RecordId("dev1:r2"), decisionAt(1_000))),
            gap = PrimaryGap(decisionAt(0), decisionAt(8_000)),
        )
        val ended = run(device, 3_000)
        assertNull(ended.device().session)
        assertNull(ended.device().primaryGap)
    }

    @Test
    fun `OBS-T43 positive before confirmation cancels the candidate and emits no Ended`() {
        val candidate = EndCandidate(RecordId("dev1:r2"), decisionAt(1_000))
        val device = decisionDevice(
            listOf(decisionRecord(3, decisionLoad(LoadState.LOAD_DETECTED), at = 1_500)),
            session = decisionSession(endCandidate = candidate),
        )
        val step = run(device, 5_000)
        assertTrue(step.events.isEmpty())
        assertNull(step.device().session?.endCandidate)
        assertEquals(RecordId("dev1:r3"), step.device().session?.lastPositive)
    }

    @Test
    fun `OBS-T43 a new no load after a cancelled one restarts the confirmation`() {
        val device = decisionDevice(
            listOf(decisionRecord(4, decisionLoad(LoadState.NO_LOAD), at = 4_000)),
            session = decisionSession(endCandidate = null),
        )
        // il vecchio candidato (t=1000) era stato annullato: la conferma riparte da 4000
        val step = run(device, 4_500)
        assertTrue(step.events.isEmpty())
        assertEquals(decisionAt(4_000), step.device().session?.endCandidate?.since)
    }

    @Test
    fun `OBS-T24 INFERRED no load never ends the session`() {
        val device = decisionDevice(
            listOf(decisionRecord(2, decisionLoad(LoadState.NO_LOAD), at = 1_000, quality = ObservationQuality.INFERRED)),
            session = decisionSession(),
        )
        val step = run(device, 60_000_000)
        assertTrue(step.events.isEmpty())
        assertNotNull(step.device().session)
        assertNull(step.device().session?.endCandidate)
    }

    @Test
    fun `OBS-T42 no load as connect sample of an unproven profile does not start the confirmation`() {
        val profile = decisionProfile(connectSampleFresh = false)
        val sample = decisionRecord(2, decisionLoad(LoadState.NO_LOAD), at = 1_000, connectSample = true)
        val first = run(decisionDevice(listOf(sample), profile = profile, session = decisionSession()), 1_000)
        assertNull(first.device().session?.endCandidate)
        assertTrue(run(decisionDevice(listOf(sample), profile = profile, session = decisionSession()), 9_000).events.isEmpty())

        val notified = decisionRecord(3, decisionLoad(LoadState.NO_LOAD), at = 2_000)
        val second = run(decisionDevice(listOf(notified), profile = profile, session = decisionSession()), 2_000)
        assertNotNull(second.device().session?.endCandidate)
    }

    @Test
    fun `INV-008 historical no load never ends the session and drops the pending candidate`() {
        // collegamento caduto durante la conferma: il record diventa storico (OBS-T04, isteresi §7.2)
        val device = decisionDevice(
            listOf(decisionRecord(2, decisionLoad(LoadState.NO_LOAD), at = 1_000)),
            link = decisionLostLink(1_500),
            session = decisionSession(endCandidate = EndCandidate(RecordId("dev1:r2"), decisionAt(1_000))),
        )
        val step = run(device, 10_000)
        assertTrue(step.events.isEmpty())
        assertNotNull(step.device().session)
        assertNull(step.device().session?.endCandidate)
    }

    @Test
    fun `INV-008 record from another boot never ends the session`() {
        val device = decisionDevice(
            listOf(decisionRecord(2, decisionLoad(LoadState.NO_LOAD), at = 1_000, boot = decisionOtherBoot)),
            session = decisionSession(endCandidate = EndCandidate(RecordId("dev1:r2"), decisionAt(1_000, decisionOtherBoot))),
        )
        val step = applySessionRules(decisionState(device), decisionAt(500), policy)
        assertTrue(step.events.isEmpty())
        assertNotNull(step.device().session)
    }

    @Test
    fun `INV-008 stale no load (age expired) does not end the session`() {
        val device = decisionDevice(
            listOf(decisionRecord(2, decisionLoad(LoadState.NO_LOAD), at = 1_000)),
            session = decisionSession(endCandidate = EndCandidate(RecordId("dev1:r2"), decisionAt(1_000))),
        )
        val step = run(device, 16_000)
        assertTrue(step.events.isEmpty())
        assertNotNull(step.device().session)
    }

    @Test
    fun `unknown state during the session cancels the candidate and does not end it`() {
        val device = decisionDevice(
            listOf(decisionRecord(3, decisionLoad(LoadState.UNKNOWN), at = 1_500)),
            session = decisionSession(endCandidate = EndCandidate(RecordId("dev1:r2"), decisionAt(1_000))),
        )
        val step = run(device, 9_000)
        assertTrue(step.events.isEmpty())
        assertNull(step.device().session?.endCandidate)
    }

    @Test
    fun `positive during the session updates lastPositive`() {
        val device = decisionDevice(
            listOf(decisionRecord(7, decisionLoad(LoadState.LOAD_DETECTED), at = 1_000, quality = ObservationQuality.INFERRED)),
            session = decisionSession(lastPositive = RecordId("dev1:r1")),
        )
        assertEquals(RecordId("dev1:r7"), run(device, 1_000).device().session?.lastPositive)
    }

    @Test
    fun `OBS-T15 devices are independent and events follow DeviceId order`() {
        fun device(id: String, state: LoadState) = decisionDevice(
            listOf(decisionRecord(1, decisionLoad(state), at = 1_000)),
        ).let { d ->
            val did = DeviceId(id)
            d.copy(
                deviceId = did,
                latestBySignal = d.latestBySignal.mapValues { (_, r) ->
                    r.copy(
                        recordId = RecordId("$id:r1"),
                        observation = r.observation.copy(deviceId = did),
                    )
                },
            )
        }
        val b = device("devb", LoadState.LOAD_DETECTED)
        val a = device("deva", LoadState.LOAD_DETECTED)
        val c = device("devc", LoadState.NO_LOAD)
        val state = decisionState(b, c, a)
        val step = applySessionRules(state, decisionAt(1_000), policy)
        assertEquals(listOf("deva:s1", "devb:s1"), step.events.map { it.sessionId.value })
        assertNull(step.state.devices[DeviceId("devc")]?.session)
    }

    @Test
    fun `S4 resets blindSinceRecovery when the session starts`() {
        val device = decisionDevice(
            listOf(decisionRecord(1, decisionLoad(LoadState.LOAD_DETECTED), at = 1_000)),
            blind = true,
        )
        assertEquals(false, run(device, 1_000).device().blindSinceRecovery)
    }
}
