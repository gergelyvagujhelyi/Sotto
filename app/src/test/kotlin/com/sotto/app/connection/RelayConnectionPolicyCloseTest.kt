package com.sotto.app.connection

import android.app.Activity
import android.app.Application
import com.sotto.app.call.CallManager
import com.sotto.app.data.remote.WAKE_LINGER_MS
import com.sotto.app.data.remote.WAKE_SIGN_IN_MS
import com.sotto.app.data.remote.WebSocketClient
import com.sotto.app.data.remote.closeWaitMs
import com.sotto.app.data.remote.pushWorkLeft
import com.sotto.app.domain.model.CallDirection
import com.sotto.app.domain.model.CallState
import com.sotto.app.domain.model.CallStatus
import com.sotto.app.domain.model.PrivacySettings
import com.sotto.app.domain.repository.SettingsRepository
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * When the connection policy closes the relay socket, on the test's clock: the socket is a
 * stand-in that answers as the real one would (WebSocketClient.closeIfClosable, by the same rule).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RelayConnectionPolicyCloseTest {
    private val dispatcher = StandardTestDispatcher()
    private val scope = TestScope(dispatcher)

    private val sessionEpoch = MutableStateFlow(0L)
    private val callState = MutableStateFlow<CallState?>(null)
    private val settings = MutableSharedFlow<PrivacySettings>(replay = 1)
    private val transfers = ActiveTransfers()
    private val defaultNetwork = MutableStateFlow<Long?>(null)

    /**
     * The stand-in socket: whether its loop runs, since when, when it signed in (null: not), and
     * when the last push came whose work isn't over (null: none).
     */
    private var trying = false
    private var tryingSince = 0L
    private var signedInAt: Long? = null
    private var pushAt: Long? = null

    private fun pushWorkLeftNow(): Long {
        val left = pushWorkLeft(
            trying = trying, sincePushMs = pushAt?.let { now() - it },
            signedInForMs = signedInAt?.let { now() - it }, tryingForMs = now() - tryingSince,
        )
        if (left <= 0) pushAt = null
        return left
    }

    /** As the real socket: a session that ends having served the push settles it. */
    private fun sessionDrops() {
        pushWorkLeftNow()
        signedInAt = null
        tryingSince = now()
    }

    private val socket = mockk<WebSocketClient>(relaxed = true)
    private lateinit var policy: RelayConnectionPolicy

    /** Run once, just before the policy next looks whether anything keeps the socket. */
    private var beforeNextKeepCheck: (() -> Unit)? = null
    private val watchedCallState = object : kotlinx.coroutines.flow.StateFlow<CallState?> by callState {
        override val value: CallState?
            get() {
                val hook = beforeNextKeepCheck
                beforeNextKeepCheck = null
                hook?.invoke()
                return callState.value
            }
    }

    private fun now() = scope.testScheduler.currentTime

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        io.mockk.mockkStatic(android.util.Log::class)
        every { android.util.Log.i(any(), any()) } returns 0
        every { socket.sessionEpoch } returns sessionEpoch
        every { socket.disconnect() } answers {
            trying = false
            signedInAt = null
            pushAt = null
        }
        every { socket.closeIfClosable() } answers {
            val sincePush = pushAt?.let { now() - it }
            val wait = closeWaitMs(
                trying = trying,
                signedInForMs = signedInAt?.let { minOf(now() - it, sincePush ?: Long.MAX_VALUE) },
                tryingForMs = minOf(now() - tryingSince, sincePush ?: Long.MAX_VALUE),
            )
            if (wait <= 0) socket.disconnect()
            wait
        }
        every { socket.pushWorkLeftMs() } answers { pushWorkLeftNow() }
        every { socket.closeUnlessPushWork() } answers {
            val left = pushWorkLeftNow()
            if (left <= 0) socket.disconnect()
            left
        }
        // A push: the socket connects if it wasn't (its loop runs from now), and remembers the push.
        every { socket.connectForWake(any()) } answers {
            if (!trying) {
                trying = true
                tryingSince = now()
            }
            pushAt = now()
        }
        val settingsRepository = mockk<SettingsRepository> { every { getPrivacySettings() } returns settings }
        val callManager = mockk<CallManager> { every { callState } returns watchedCallState }
        val network = mockk<DefaultNetworkMonitor> { every { defaultNetwork } returns this@RelayConnectionPolicyCloseTest.defaultNetwork }
        policy = RelayConnectionPolicy(socket, settingsRepository, { callManager }, network, transfers)
    }

    @After
    fun tearDown() {
        io.mockk.unmockkStatic(android.util.Log::class)
        Dispatchers.resetMain()
    }

    /** SottoApp.onCreate: the socket starts connecting, then the policy starts. */
    private fun appStarts(backgroundConnection: Boolean = false) {
        trying = true
        tryingSince = now()
        policy.start(mockk<Application>(relaxed = true))
        settings.tryEmit(PrivacySettings(backgroundConnection = backgroundConnection))
    }

    private fun signIn() {
        signedInAt = now()
        sessionEpoch.value += 1
    }

    private fun ringing() = CallState(
        callId = "c1", peerId = "peer", peerDisplayName = "Astrid",
        direction = CallDirection.INCOMING, status = CallStatus.RINGING,
    )

    @Test
    fun `a start in the background leaves a connection that is still signing in alone`() = scope.runTest {
        appStarts()
        // The old close time, and well past it: the sign-in is slow (a weak network, a busy relay).
        advanceTimeBy(5_000)
        verify(exactly = 0) { socket.disconnect() }

        signIn()
        // The relay hands over what it kept (a call) right after the sign-in: the session stays for it.
        advanceTimeBy(WAKE_LINGER_MS - 1)
        verify(exactly = 0) { socket.disconnect() }
        advanceTimeBy(2)
        verify(exactly = 1) { socket.disconnect() }
    }

    @Test
    fun `a socket that never signs in is given up after the time to sign in`() = scope.runTest {
        appStarts()
        advanceTimeBy(WAKE_SIGN_IN_MS - 1)
        verify(exactly = 0) { socket.disconnect() }
        advanceTimeBy(2)
        verify(exactly = 1) { socket.disconnect() }
    }

    @Test
    fun `settings read after the sign-in don't cut the new session short`() = scope.runTest {
        trying = true
        tryingSince = now()
        policy.start(mockk<Application>(relaxed = true))
        advanceTimeBy(800)
        signIn()
        advanceTimeBy(300)
        // The settings file is read only now ("no background connection"): this asked for a
        // close 2 s later, which cut the session to 2.3 s.
        settings.tryEmit(PrivacySettings(backgroundConnection = false))
        advanceTimeBy(WAKE_LINGER_MS - 300 - 1)
        verify(exactly = 0) { socket.disconnect() }
        advanceTimeBy(2)
        verify(exactly = 1) { socket.disconnect() }
    }

    @Test
    fun `leaving the screen closes a long-lived session two seconds later`() = scope.runTest {
        appStarts()
        policy.onActivityStarted(mockk<Activity>())
        signIn()
        advanceTimeBy(10 * 60_000)
        verify(exactly = 0) { socket.disconnect() }

        policy.onActivityStopped(mockk<Activity>())
        advanceTimeBy(1_999)
        verify(exactly = 0) { socket.disconnect() }
        advanceTimeBy(2)
        verify(exactly = 1) { socket.disconnect() }
    }

    @Test
    fun `leaving the screen closes a socket that is still connecting two seconds later, as before`() = scope.runTest {
        appStarts()
        policy.onActivityStarted(mockk<Activity>())
        advanceTimeBy(3_000) // a weak network: not signed in yet
        policy.onActivityStopped(mockk<Activity>())
        advanceTimeBy(1_999)
        verify(exactly = 0) { socket.disconnect() }
        // Not left to sign in: Android pauses the app soon, and nobody would read that socket.
        advanceTimeBy(2)
        verify(exactly = 1) { socket.disconnect() }
    }

    @Test
    fun `a call's end closes the socket two seconds later even if it is reconnecting`() = scope.runTest {
        appStarts()
        signIn()
        runCurrent()
        callState.value = ringing()
        advanceTimeBy(20_000)
        // The socket dropped and is connecting again as the call ends.
        sessionDrops()
        callState.value = null
        advanceTimeBy(2_001)
        verify(exactly = 1) { socket.disconnect() }
    }

    @Test
    fun `coming back on screen within the two seconds keeps the socket`() = scope.runTest {
        appStarts()
        policy.onActivityStarted(mockk<Activity>())
        signIn()
        advanceTimeBy(60_000)
        policy.onActivityStopped(mockk<Activity>())
        advanceTimeBy(1_000)
        policy.onActivityStarted(mockk<Activity>())
        advanceTimeBy(60_000)
        verify(exactly = 0) { socket.disconnect() }
    }

    @Test
    fun `a call that starts ringing keeps the socket, and its end closes it`() = scope.runTest {
        appStarts()
        advanceTimeBy(1_000)
        signIn()
        advanceTimeBy(500)
        callState.value = ringing() // the offer came with the sign-in
        advanceTimeBy(60_000)
        verify(exactly = 0) { socket.disconnect() }

        callState.value = null
        advanceTimeBy(2_001)
        verify(exactly = 1) { socket.disconnect() }
    }

    @Test
    fun `a call connects the socket once as it starts, not at every change of the call`() = scope.runTest {
        appStarts()
        signIn()
        runCurrent()
        callState.value = ringing()
        runCurrent()
        callState.value = ringing().copy(status = CallStatus.CONNECTING)
        runCurrent()
        callState.value = ringing().copy(status = CallStatus.CONNECTED, isMuted = true)
        runCurrent()
        // Once: a second connect while the socket waits out a retry would start it over each time.
        verify(exactly = 1) { socket.connectUnlessWorking() }

        callState.value = null
        runCurrent()
        callState.value = ringing().copy(callId = "c2")
        runCurrent()
        verify(exactly = 2) { socket.connectUnlessWorking() }
    }

    @Test
    fun `the background connection keeps the socket`() = scope.runTest {
        appStarts(backgroundConnection = true)
        signIn()
        advanceTimeBy(30 * 60_000)
        verify(exactly = 0) { socket.disconnect() }
    }

    @Test
    fun `a file transfer keeps the socket until it's over`() = scope.runTest {
        appStarts()
        signIn()
        val transfer = CompletableDeferred<Unit>()
        val running = backgroundScope.launch { transfers.during { transfer.await() } }
        advanceTimeBy(60_000)
        verify(exactly = 0) { socket.disconnect() }

        transfer.complete(Unit)
        running.join()
        advanceTimeBy(2_001)
        verify(exactly = 1) { socket.disconnect() }
    }

    @Test
    fun `a push with nothing keeping the socket connects for the wake and holds the socket`() = scope.runTest {
        policy.start(mockk<Application>(relaxed = true))
        settings.tryEmit(PrivacySettings(backgroundConnection = false))
        advanceTimeBy(60_000) // long in the background, the socket closed
        clearMocks(socket, answers = false, recordedCalls = true)

        policy.wake(forCall = false)
        verify(exactly = 1) { socket.connectForWake(false) }
        verify(exactly = 0) { socket.connectUnlessWorking() }

        advanceTimeBy(9_000) // a slow sign-in
        verify(exactly = 0) { socket.disconnect() }
        signIn()
        advanceTimeBy(WAKE_LINGER_MS - 1)
        verify(exactly = 0) { socket.disconnect() }
        advanceTimeBy(2)
        verify(exactly = 1) { socket.disconnect() }
    }

    @Test
    fun `a push's connection that never signs in is given up, also long after the app's start`() = scope.runTest {
        policy.start(mockk<Application>(relaxed = true))
        settings.tryEmit(PrivacySettings(backgroundConnection = false))
        advanceTimeBy(60_000) // long in the background, the socket closed
        clearMocks(socket, answers = false, recordedCalls = true)

        // No sign-in ever comes (the relay is down): nothing else would close this connection,
        // and it would go on trying for as long as Android lets Sotto run.
        policy.wake(forCall = false)
        advanceTimeBy(WAKE_SIGN_IN_MS - 1)
        verify(exactly = 0) { socket.disconnect() }
        advanceTimeBy(2)
        verify(exactly = 1) { socket.disconnect() }
    }

    @Test
    fun `a push while Sotto is on screen leaves the socket to work`() = scope.runTest {
        appStarts()
        policy.onActivityStarted(mockk<Activity>())
        signIn()
        advanceTimeBy(10 * 60_000)
        clearMocks(socket, answers = false, recordedCalls = true)

        policy.wake(forCall = false)
        advanceTimeBy(60_000)
        verify(exactly = 1) { socket.connectForWake(false) }
        verify(exactly = 0) { socket.disconnect() }
    }

    @Test
    fun `a call's push is passed on to the socket as one`() = scope.runTest {
        appStarts()
        signIn()
        policy.wake(forCall = true)
        verify(exactly = 1) { socket.connectForWake(true) }
        verify(exactly = 0) { socket.connectForWake(false) }
    }

    @Test
    fun `a push that was served and closed is forgotten`() = scope.runTest {
        appStarts()
        policy.wake(forCall = false)
        advanceTimeBy(1_000)
        signIn()
        advanceTimeBy(WAKE_LINGER_MS + 1)
        verify(exactly = 1) { socket.disconnect() } // its work done, the socket closed

        // The user taps the notification 20 s after the push, on a slow network, and leaves
        // again 2 s later: that connection isn't the push's, and closes 2 s after leaving.
        advanceTimeBy(13_000)
        trying = true
        tryingSince = now()
        policy.onActivityStarted(mockk<Activity>())
        advanceTimeBy(2_000)
        policy.onActivityStopped(mockk<Activity>())
        advanceTimeBy(2_001)
        verify(exactly = 2) { socket.disconnect() }
    }

    @Test
    fun `a push that comes as a close is about to act keeps the session for its work`() = scope.runTest {
        appStarts()
        policy.onActivityStarted(mockk<Activity>())
        signIn()
        advanceTimeBy(60_000)
        policy.onActivityStopped(mockk<Activity>())
        runCurrent()
        // The push's thread runs just as the close for leaving the screen is about to act: it
        // finds a session that works and leaves it. The close used to take that session then,
        // and nothing connected again.
        beforeNextKeepCheck = { policy.wake(forCall = false) }
        advanceTimeBy(2_001)
        verify(exactly = 0) { socket.disconnect() }
        org.junit.Assert.assertTrue("no connection was left after the push", trying)
        // The session stays for the push's work (6 s from the push), then closes.
        advanceTimeBy(WAKE_LINGER_MS - 10)
        verify(exactly = 0) { socket.disconnect() }
        advanceTimeBy(20)
        verify(exactly = 1) { socket.disconnect() }
    }

    @Test
    fun `a push that comes just after a close finds no connection and makes one`() = scope.runTest {
        appStarts()
        policy.onActivityStarted(mockk<Activity>())
        signIn()
        advanceTimeBy(60_000)
        policy.onActivityStopped(mockk<Activity>())
        advanceTimeBy(2_001)
        verify(exactly = 1) { socket.disconnect() }
        org.junit.Assert.assertFalse(trying)

        policy.wake(forCall = false)
        org.junit.Assert.assertTrue(trying)
        advanceTimeBy(20_000) // a slow sign-in
        verify(exactly = 1) { socket.disconnect() }
    }

    @Test
    fun `a transfer ending while a push's socket signs in doesn't cut it off`() = scope.runTest {
        appStarts()
        advanceTimeBy(1_000)
        policy.wake(forCall = false) // a call's push; the sign-in is slow
        val transfer = CompletableDeferred<Unit>()
        val running = backgroundScope.launch { transfers.during { transfer.await() } }
        advanceTimeBy(2_000)
        transfer.complete(Unit) // the fetch job's download is done: "close in 2 s"
        running.join()
        advanceTimeBy(5_000)
        verify(exactly = 0) { socket.disconnect() }

        signIn()
        advanceTimeBy(WAKE_LINGER_MS - 1)
        verify(exactly = 0) { socket.disconnect() }
        advanceTimeBy(2)
        verify(exactly = 1) { socket.disconnect() }
    }

    @Test
    fun `leaving the screen long after a push closes two seconds later`() = scope.runTest {
        appStarts()
        policy.wake(forCall = false)
        policy.onActivityStarted(mockk<Activity>())
        signIn()
        advanceTimeBy(5 * 60_000)
        // The socket dropped and is reconnecting as Sotto leaves the screen.
        sessionDrops()
        policy.onActivityStopped(mockk<Activity>())
        advanceTimeBy(2_001)
        verify(exactly = 1) { socket.disconnect() }
    }

    @Test
    fun `leaving the screen soon after a push whose work is done closes two seconds later`() = scope.runTest {
        appStarts()
        policy.wake(forCall = false) // a message's push
        advanceTimeBy(1_000)
        signIn()
        advanceTimeBy(2_000)
        policy.onActivityStarted(mockk<Activity>()) // opened from the notification
        advanceTimeBy(11_000)
        // The line drops and the socket is reconnecting when the user leaves, 15 s after the push.
        sessionDrops()
        advanceTimeBy(1_000)
        policy.onActivityStopped(mockk<Activity>())
        advanceTimeBy(1_999)
        verify(exactly = 0) { socket.disconnect() }
        // Not left to connect for the push's sake: its session was open long enough. Android
        // pauses the app soon, and a socket that signed in then would be one nobody reads.
        advanceTimeBy(2)
        verify(exactly = 1) { socket.disconnect() }
    }

    @Test
    fun `a push that comes during a transfer still protects the sign-in once the transfer ends`() = scope.runTest {
        appStarts()
        val transfer = CompletableDeferred<Unit>()
        val running = backgroundScope.launch { transfers.during { transfer.await() } }
        signIn()
        advanceTimeBy(10 * 60_000) // a long transfer kept the socket
        sessionDrops() // the line dropped: connecting again
        advanceTimeBy(1_000)
        policy.wake(forCall = false) // a call's push, while the transfer still keeps the socket
        advanceTimeBy(1_000)
        transfer.complete(Unit)
        running.join()
        advanceTimeBy(10_000)
        verify(exactly = 0) { socket.disconnect() } // "at it for ten minutes" closed it mid sign-in

        signIn()
        advanceTimeBy(WAKE_LINGER_MS - 1)
        verify(exactly = 0) { socket.disconnect() }
        advanceTimeBy(2)
        verify(exactly = 1) { socket.disconnect() }
    }

    @Test
    fun `a sign-in that lands just after Sotto left the screen doesn't keep the socket longer`() = scope.runTest {
        appStarts()
        policy.onActivityStarted(mockk<Activity>())
        advanceTimeBy(3_000) // still connecting
        policy.onActivityStopped(mockk<Activity>())
        advanceTimeBy(1_000)
        signIn()
        advanceTimeBy(999)
        verify(exactly = 0) { socket.disconnect() }
        advanceTimeBy(2)
        verify(exactly = 1) { socket.disconnect() } // 2 s after leaving, not 6 s after the sign-in
    }

    @Test
    fun `the background connection read late connects again`() = scope.runTest {
        // A slow start: the socket signed in and was closed before the setting was read.
        trying = true
        tryingSince = now()
        policy.start(mockk<Application>(relaxed = true))
        signIn()
        advanceTimeBy(WAKE_LINGER_MS + 1)
        verify(exactly = 1) { socket.disconnect() }
        verify(exactly = 0) { socket.connectUnlessWorking() }

        settings.tryEmit(PrivacySettings(backgroundConnection = true))
        runCurrent()
        verify(exactly = 1) { socket.connectUnlessWorking() }
    }

    @Test
    fun `a socket a push is waiting on moves to a new network, one nobody waits on doesn't`() = scope.runTest {
        appStarts()
        defaultNetwork.value = 100L // the first network seen
        advanceTimeBy(60 * 60_000) // long in the background, nothing pending
        defaultNetwork.value = 200L // Wi-Fi to mobile
        runCurrent()
        verify(exactly = 0) { socket.ensureConnected(any()) }

        policy.wake(forCall = false) // a push: its sign-in goes out on the mobile network
        runCurrent()
        defaultNetwork.value = 300L // and the phone is back on Wi-Fi before the relay answered
        runCurrent()
        verify(exactly = 1) { socket.ensureConnected(false) }

        // Signed in on Wi-Fi, done and closed: a change of network 20 s after the push opens nothing.
        signIn()
        advanceTimeBy(WAKE_LINGER_MS + 1)
        verify(exactly = 2) { socket.disconnect() } // the start's close long ago, and this one
        advanceTimeBy(10_000)
        defaultNetwork.value = 400L
        runCurrent()
        verify(exactly = 1) { socket.ensureConnected(any()) }
    }

    @Test
    fun `a second push gives the session its time again`() = scope.runTest {
        appStarts()
        signIn()
        advanceTimeBy(4_000)
        policy.wake(forCall = false) // another message, 4 s after the first push's sign-in
        advanceTimeBy(WAKE_LINGER_MS - 1)
        verify(exactly = 0) { socket.disconnect() }
        advanceTimeBy(2)
        verify(exactly = 1) { socket.disconnect() }
    }
}
