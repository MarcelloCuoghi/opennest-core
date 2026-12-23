package org.opennest.adapters.simulator

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.opennest.core.api.AdapterEvent
import org.opennest.core.api.BootSessionId
import org.opennest.core.api.DeviceId
import org.opennest.core.api.DeviceProfile
import org.opennest.core.api.GattLink
import org.opennest.core.api.Identification
import org.opennest.core.api.LinkCause
import org.opennest.core.api.LinkState
import org.opennest.core.api.MonotonicInstant
import org.opennest.core.api.OrderingGuarantee
import org.opennest.core.api.PlatformEvent
import org.opennest.core.api.SafetyAssessment
import org.opennest.core.api.SignalValue
import org.opennest.core.api.StateOnConnect
import org.opennest.core.api.UpdateMode
import org.opennest.core.safety.ProfilePolicy
import org.opennest.core.safety.RejectReason
import org.opennest.core.safety.SafetyInput
import org.opennest.core.safety.SafetyPolicy
import org.opennest.core.safety.SafetyReduction
import org.opennest.core.safety.SafetyState
import org.opennest.core.safety.reduceSafety

// Valori di laboratorio (RFC-003 §4.3): solo per i test.
internal const val HEARTBEAT_MS = 5_000L
internal const val READ_INTERVAL_MS = 4_000L

internal val deviceA = DeviceId("sim-a")

internal fun variant(
    updateMode: UpdateMode = UpdateMode.ON_CHANGE,
    stateOnConnect: StateOnConnect = StateOnConnect.READ_AVAILABLE,
    ordering: OrderingGuarantee = OrderingGuarantee.DEVICE_SEQUENCE,
) = SimulatorVariant(
    name = "test",
    updateMode = updateMode,
    stateOnConnect = stateOnConnect,
    heartbeatIntervalMs = HEARTBEAT_MS.takeIf { updateMode == UpdateMode.HEARTBEAT },
    ordering = ordering,
)

internal fun adapterFor(vararg profiles: DeviceProfile) = SimulatorAdapter(profiles.toList(), READ_INTERVAL_MS)

internal fun List<AdapterEvent>.values(): List<SignalValue> =
    filterIsInstance<AdapterEvent.Observation>().map { it.data.value }

internal fun List<AdapterEvent>.faults(): List<AdapterEvent.Fault> = filterIsInstance<AdapterEvent.Fault>()

/** Raccoglie `attach` come farebbe il runtime; gli eventi già pronti sono in [events] al ritorno. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class Attached(scope: TestScope, profile: DeviceProfile, link: GattLink, id: DeviceId = deviceA) {
    val events = mutableListOf<AdapterEvent>()
    val job: Job = scope.backgroundScope.launch {
        adapterFor(profile).attach(id, profile, link).collect { events += it }
    }

    init {
        scope.runCurrent()
    }
}

/**
 * Runtime minimo di prova: `Configure`, `LinkChanged`, `identify`, poi `attach` verso `reduceSafety`,
 * nell'ordine di RFC-005 §7.2. Il tempo è quello virtuale di `runTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class Pipeline(private val scope: TestScope) {
    var state: SafetyState = SafetyState.EMPTY
    val events = mutableListOf<AdapterEvent>()
    val rejections = mutableListOf<RejectReason>()
    var attachCount = 0
    private var profiles = emptyMap<DeviceId, DeviceProfile>()
    private val connectionIds = mutableMapOf<DeviceId, Long>()

    private val now get() = MonotonicInstant(BootSessionId("boot"), scope.testScheduler.currentTime)

    private val policy
        get() = SafetyPolicy(
            version = "simulator-test",
            recoveryGraceMs = 10_000,
            localLossEscalationMs = 60_000,
            vehicleStopToleranceMs = 30_000,
            coTravelMinMs = 60_000,
            motionMaxAgeMs = 30_000,
            byProfile = profiles.values.associate {
                it.profileId to ProfilePolicy(
                    maxObservationAgeMs = it.capabilities.keys.associateWith { 15_000L },
                    linkLossGraceMs = 3_000,
                    syncTimeoutMs = 5_000,
                    sessionEndConfirmMs = 2_000,
                )
            },
        )

    fun apply(input: SafetyInput): SafetyReduction {
        val reduction = reduceSafety(state, input, now, wallClockMs = 0, policy = policy)
        state = reduction.state
        reduction.rejected?.let { rejections += it }
        return reduction
    }

    fun configure(profile: DeviceProfile, id: DeviceId = deviceA, firmwareSupported: Boolean = true): SafetyReduction {
        profiles = profiles + (id to profile)
        return apply(
            SafetyInput.Configure(
                id, profile, monitoringEnabled = true, firmwareSupported = firmwareSupported,
                riskReviewConfirmed = false, stateLost = false, receivedAt = now,
            ),
        )
    }

    suspend fun connect(device: SimulatedDevice, id: DeviceId = deviceA) {
        val profile = profiles.getValue(id)
        val link = device.connect()
        connectionIds.merge(id, 1L, Long::plus)
        linkChanged(id, LinkState.CONNECTED, null)
        val adapter = adapterFor(profile)
        if (adapter.identify(link) is Identification.Unsupported) {
            configure(profile, id, firmwareSupported = false)
            return
        }
        attachCount += 1
        scope.backgroundScope.launch {
            adapter.attach(id, profile, link).collect {
                events += it
                apply(SafetyInput.Adapter(it, now))
            }
        }
        scope.runCurrent()
    }

    fun disconnect(device: SimulatedDevice, id: DeviceId = deviceA) {
        device.dropLink()
        scope.runCurrent()
        linkChanged(id, LinkState.DISCONNECTED, LinkCause.TIMEOUT)
    }

    fun advance(ms: Long) {
        scope.advanceTimeBy(ms)
        scope.runCurrent()
        apply(SafetyInput.Tick)
    }

    fun memory(id: DeviceId = deviceA) = state.devices.getValue(id)

    fun assessment(id: DeviceId = deviceA): SafetyAssessment = memory(id).assessment!!

    private fun linkChanged(id: DeviceId, linkState: LinkState, cause: LinkCause?) = apply(
        SafetyInput.Platform(PlatformEvent.LinkChanged(id, linkState, cause, connectionIds.getValue(id)), now),
    )
}
