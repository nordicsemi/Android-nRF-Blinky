package no.nordicsemi.android.blinky

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import no.nordicsemi.android.blinky.ble.BlinkyManager
import no.nordicsemi.android.blinky.di.beacon
import no.nordicsemi.android.blinky.di.blinky
import no.nordicsemi.android.blinky.di.blinkyState
import no.nordicsemi.android.blinky.di.hrm
import no.nordicsemi.android.blinky.spec.Blinky
import no.nordicsemi.android.blinky.spec.BlinkySpec
import no.nordicsemi.android.blinky.spec.exception.BlinkyException
import no.nordicsemi.kotlin.ble.client.RemoteServices
import no.nordicsemi.kotlin.ble.client.android.CentralManager
import no.nordicsemi.kotlin.ble.client.android.mock.MockCentralManager
import no.nordicsemi.kotlin.ble.client.android.mock.mock
import no.nordicsemi.kotlin.ble.environment.android.mock.MockAndroidEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Tests of [BlinkyManager] running against the simulated peripherals defined in the `mock`
 * flavor of the app (see `PeripheralSpecs.kt`).
 *
 * The tests use virtual time: the simulated peripherals run in the `backgroundScope` of the test
 * and [BlinkyManager] inherits the test dispatcher instead of using `Dispatchers.IO`.
 */
class BlinkyManagerTest {
    private lateinit var centralManager: MockCentralManager

    @Before
    fun setUp() {
        // The simulated Blinky is a singleton, make sure each test starts from the same state.
        blinkyState.buttonState.value = false
    }

    /** Creates the central manager with simulated peripherals, running in the test's background. */
    private fun TestScope.createCentralManager() {
        centralManager = CentralManager.mock(
            environment = MockAndroidEnvironment.Api31(
                isBluetoothEnabled = true,
                isBluetoothConnectPermissionGranted = true,
                isBluetoothScanPermissionGranted = true,
                isNeverForLocationFlagSet = true,
            ),
            scope = backgroundScope,
        ).apply {
            simulatePeripherals(listOf(blinky, beacon, hrm))
        }
    }

    /**
     * Creates a manager for the simulated peripheral with the given identifier.
     *
     * Simulated peripherals start advertising when scanning, so the peripheral is first scanned
     * for, as the app does.
     */
    private suspend fun managerFor(identifier: String): BlinkyManager =
        // Empty context: use the dispatcher of the test.
        BlinkyManager(centralManager, peripheralFor(identifier), context = EmptyCoroutineContext)

    /** Scans for the simulated peripheral with the given identifier, as the app does. */
    private suspend fun peripheralFor(identifier: String) = centralManager.scan(timeout = 10.seconds)
        .first { it.peripheral.identifier == identifier }
        .peripheral

    /**
     * Connects to the simulated Blinky, runs the [test] when the profile is ready and then
     * disconnects.
     */
    private fun withBlinky(test: suspend CoroutineScope.(Blinky.State) -> Unit) = runTest {
        createCentralManager()

        val ready = CompletableDeferred<Blinky.State>()
        val connection = launch {
            managerFor(BLINKY_ID).connect { state ->
                ready.complete(state)
                awaitCancellation()
            }
        }
        try {
            test(ready.await())
        } finally {
            connection.cancel()
        }
    }

    @Test
    fun `the LED and the Button are off initially`() = withBlinky { state ->
        assertFalse(state.led.value)
        assertFalse(state.button.value)
    }

    @Test
    fun `the LED state is written to the peripheral`() = withBlinky { state ->
        state.led.value = true
        blinkyState.led.first { it }

        state.led.value = false
        blinkyState.led.first { !it }
    }

    @Test
    fun `the Button state is received from the peripheral`() = withBlinky { state ->
        blinkyState.buttonState.value = true
        state.button.first { it }

        blinkyState.buttonState.value = false
        state.button.first { !it }
    }

    @Test
    fun `a button click emits the pressed event`() = withBlinky { state ->
        val pressed = async { state.buttonPressed.first() }
        // Let the collector start.
        yield()

        // The button state is a StateFlow, so a press and release in the same instant would be
        // conflated. A real click takes some time.
        blinkyState.buttonState.value = true
        delay(100.milliseconds)
        blinkyState.buttonState.value = false

        assertEquals(Unit, pressed.await())
    }

    @Test
    fun `holding the button emits the long pressed event`() = withBlinky { state ->
        val longPressed = async { state.buttonLongPressed.first() }
        // Let the collector start.
        yield()

        blinkyState.buttonState.value = true

        assertEquals(Unit, longPressed.await())
    }

    @Test
    fun `the initial Button state is known when the app is ready`() {
        blinkyState.buttonState.value = true

        withBlinky { state ->
            assertTrue(state.button.value)
        }
    }

    @Test
    fun `a link loss during initialization is reported and the app is never ready`() = runTest {
        createCentralManager()
        val peripheral = peripheralFor(BLINKY_ID)
        var ready = false
        val connection = async {
            runCatching {
                BlinkyManager(centralManager, peripheral, context = EmptyCoroutineContext).connect {
                    ready = true
                    awaitCancellation()
                }
            }
        }

        // The services are discovered, but the initial state has not been read yet.
        peripheral.services(listOf(BlinkySpec.SERVICE_UUID)).first { it is RemoteServices.Discovered }
        blinky.simulateDisconnection()

        assertIs<BlinkyException.LinkLoss>(connection.await().exceptionOrNull())
        assertFalse(ready)
    }

    @Test
    fun `a device without the LED Button Service is not supported`() = runTest {
        createCentralManager()

        assertFailsWith<BlinkyException.NotSupported> {
            managerFor(HRM_ID).connect { fail("Profile must not be ready") }
        }
    }

    private companion object {
        const val BLINKY_ID = "AA:BB:CC:DD:EE:FF"
        const val HRM_ID = "01:23:45:67:89:AB"
    }
}
