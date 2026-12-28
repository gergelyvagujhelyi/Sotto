package com.sotto.app.data.remote

import com.sotto.app.BuildConfig
import com.sotto.app.crypto.KeyManager
import com.sotto.app.crypto.PqcProvider
import com.sotto.app.data.remote.dto.AckRequest
import com.sotto.app.data.remote.dto.BootstrapRequest
import com.sotto.app.data.remote.dto.BootstrapResponse
import com.sotto.app.data.remote.dto.CallSignalRequest
import com.sotto.app.data.remote.dto.CallSignalResponse
import com.sotto.app.data.remote.dto.IceServersResponse
import com.sotto.app.data.remote.dto.InviteDto
import com.sotto.app.data.remote.dto.KeyBundleDto
import com.sotto.app.data.remote.dto.KeyRotationRequest
import com.sotto.app.data.remote.dto.KeyRotationResponse
import com.sotto.app.data.remote.dto.MemberCodeRequest
import com.sotto.app.data.remote.dto.PendingMessageDto
import com.sotto.app.data.remote.dto.PushTokenRequest
import com.sotto.app.data.remote.dto.RelayHealthDto
import com.sotto.app.data.remote.dto.ResolveShareCodeResponse
import com.sotto.app.data.remote.dto.SendMessageRequest
import com.sotto.app.data.remote.dto.SendMessageResponse
import com.sotto.app.update.AppUpdates
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.parameter
import android.util.Base64
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logging
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Production API client that communicates with the Python FastAPI relay server.
 *
 * Authenticated requests include an Authorization header with a signed token:
 * ``Bearer <user_id>.<timestamp_ms>.<ed25519_b64>.<mldsa_b64>``
 *
 * The server verifies both signatures against the public signing keys stored at
 * bootstrap, proving the caller holds both private keys (KeyManager.generateAuthToken).
 */
@OptIn(ExperimentalSerializationApi::class)
@Singleton
class KtorApiService @Inject constructor(
    private val keyManager: KeyManager,
    private val pqcProvider: PqcProvider,
    private val relayConfig: com.sotto.app.connection.RelayConfig,
    private val appUpdates: com.sotto.app.update.AppUpdates,
    /** Settings > Diagnostics notes a send that went through on a fresh connection. */
    private val deliveryLog: com.sotto.app.connection.DeliveryLog,
) : ApiService, java.io.Closeable {

    /**
     * A client and the connections it keeps open to the relay. Each has a pool of its own: Ktor
     * builds every OkHttp engine from one shared prototype, so clients would otherwise share
     * connections, and a hedge (sendMessage) could land on the very connection it works around.
     */
    private class Line(val pool: okhttp3.ConnectionPool, val calls: okhttp3.Dispatcher, val http: HttpClient) {
        /** Nothing on it: no request running or waiting its turn, no connection in use. */
        fun quiet(): Boolean =
            calls.runningCallsCount() == 0 && calls.queuedCallsCount() == 0 && pool.connectionCount() == pool.idleConnectionCount()
    }

    private fun newLine(): Line {
        val pool = okhttp3.ConnectionPool()
        // OkHttp's default lets 5 requests to a host run at once and queues the rest; over HTTP/2
        // they share one connection anyway. A send queued behind a group's copies and a fetch
        // could wait out the hedge's 5 s on a healthy line and go twice for nothing.
        val calls = okhttp3.Dispatcher().apply { maxRequestsPerHost = MAX_REQUESTS_PER_HOST }
        return Line(pool, calls, buildClient(pool, calls))
    }

    /** Guards [line], [spare], [hedging], [retiring] and [closed]. */
    private val lines = Any()

    /** What every request goes on. A hedge that wins puts its own line here (promote). */
    @Volatile private var line = newLine()
    private val client: HttpClient get() = line.http

    /** Which line requests go on now: tests check that a hedge that got through takes over. */
    @androidx.annotation.VisibleForTesting
    internal fun currentLine(): Any = line

    /** Fresh connections for a send whose first try seems swallowed: made when first needed, and anew once one takes over. */
    private var spare: Line? = null
    /** Second tries running now (sendMessage, sendCallSignal, getIceServers). */
    private var hedging = 0
    /** Lines a hedge replaced, closed once the requests still on them are over. */
    private val retiring = mutableListOf<Line>()
    private var closed = false
    /** Waits for replaced lines to go quiet (promote); close() ends it. */
    private val retirements = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)

    /** How long a send waits for an answer before it also goes on a fresh connection; tests shorten it. */
    internal var sendHedgeAfterMs = SEND_HEDGE_AFTER_MS

    /** The same for a call signal ([SIGNAL_HEDGE_AFTER_MS]); tests shorten it. */
    internal var signalHedgeAfterMs = SIGNAL_HEDGE_AFTER_MS

    /** The same for a call's ICE servers ([ICE_HEDGE_AFTER_MS]); tests shorten it. */
    internal var iceHedgeAfterMs = ICE_HEDGE_AFTER_MS

    /** When both tries for the ICE servers are given up ([ICE_GIVE_UP_MS]); tests shorten it. */
    internal var iceGiveUpMs = ICE_GIVE_UP_MS

    private fun buildClient(connections: okhttp3.ConnectionPool, calls: okhttp3.Dispatcher) = HttpClient(OkHttp) {
        engine {
            config {
                connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                writeTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                connectionPool(connections)
                dispatcher(calls)
                relayEngineForTests?.invoke(this)
            }
        }
        // Per request where a call needs longer than the engine's 10 s (sendMessage).
        install(io.ktor.client.plugins.HttpTimeout)
        install(ContentNegotiation) {
            json(Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
                namingStrategy = JsonNamingStrategy.SnakeCase
            })
        }
        // A blip (the relay restarting, a dropped mobile connection) shouldn't fail a
        // send: requests that are safe to repeat are tried up to twice more.
        install(HttpRequestRetry) {
            retryIf(MAX_RETRIES) { request, response ->
                response.status.value in RETRY_STATUSES && safeToRepeat(request.method, request.url.encodedPath)
            }
            // Not after a timeout: the relay may be slow, and three waits (up to 30 s each) would hold a send for minutes.
            retryOnExceptionIf(MAX_RETRIES) { request, cause ->
                cause is java.io.IOException && cause !is java.net.SocketTimeoutException &&
                    safeToRepeat(request.method, request.url.build().encodedPath)
            }
            exponentialDelay(base = 2.0, baseDelayMs = 500, maxDelayMs = 2_000, randomizationMs = 250)
            // A retry needs a new token: the relay refuses one it has already seen.
            modifyRequest { request ->
                if (request.headers.contains(HttpHeaders.Authorization)) {
                    val staged = request.attributes.getOrNull(STAGED_TOKEN) == true
                    request.headers[HttpHeaders.Authorization] = "Bearer ${keyManager.generateAuthToken(pqcProvider, staged)}"
                }
            }
        }
        // Every answer from our relay names its version and whether that app is out.
        // Only our relay's: a relay checked during setup isn't the one we use.
        install(createClientPlugin("RelayVersion") {
            onResponse { response ->
                val version = response.headers[AppUpdates.RELAY_VERSION_HEADER] ?: return@onResponse
                val relay = relayConfig.baseUrl?.trimEnd('/') ?: return@onResponse
                if (!response.call.request.url.toString().startsWith("$relay/")) return@onResponse
                appUpdates.report(version, response.headers[AppUpdates.APP_READY_HEADER] == "true")
            }
        })
        install(Logging) {
            // Use INFO (method + URL only) instead of HEADERS to avoid
            // leaking Authorization tokens to logcat in debug builds.
            level = if (BuildConfig.DEBUG) LogLevel.INFO else LogLevel.NONE
        }
        // Runs for every request, so the relay chosen at setup applies at once.
        defaultRequest {
            relayConfig.baseUrl?.let { url(it) }
            contentType(ContentType.Application.Json)
            // The relay keeps each account's latest app version and logs when it changes,
            // so its owner can see an update spreading (server/app/auth.py).
            header(AppUpdates.APP_VERSION_HEADER, BuildConfig.VERSION_NAME)
        }
    }

    override fun close() {
        val all = synchronized(lines) {
            closed = true
            listOfNotNull(line, spare) + retiring
        }
        retirements.cancel()
        all.forEach { it.http.close() }
    }

    /**
     * Runs a second try on the spare line. The first of the second tries running at once drops the
     * spare's idle connections: one left by an earlier hedge may have died the same way as the one
     * it works around. Those running beside it share the connection it opens.
     */
    private suspend fun <T> onSpare(block: suspend (Line) -> T): T {
        val (spareLine, alone) = synchronized(lines) {
            check(!closed) { "Closed" }
            val l = spare ?: newLine().also { spare = it }
            l to (hedging++ == 0)
        }
        try {
            if (alone) spareLine.pool.evictAll()
            return block(spareLine)
        } finally {
            synchronized(lines) { hedging-- }
        }
    }

    /**
     * [winner] got through where [stuck] didn't: its connections take over. Over HTTP/2 every request
     * shares one connection, which OkHttp keeps using while any request is still on it, so the old
     * line can't simply drop it. New requests go on [winner]; the old line is closed once nothing
     * has been on it for a while (a closed client would fail a retry of a request it still had).
     */
    private fun promote(stuck: Line, winner: Line) {
        val old = synchronized(lines) {
            // Another hedge may have moved on already (several sends stuck at once): keep its line.
            if (closed || line !== stuck) return
            val old = line
            line = winner
            if (spare === winner) spare = null
            retiring += old
            old
        }
        retirements.launch {
            kotlinx.coroutines.delay(RETIRE_AFTER_MS)
            // Quiet twice in a row, so a retry waiting out its backoff (at most about 2 s) isn't cut off.
            var quietChecks = 0
            var waited = RETIRE_AFTER_MS
            while (quietChecks < 2 && waited < RETIRE_GIVE_UP_MS) {
                quietChecks = if (old.quiet()) quietChecks + 1 else 0
                if (quietChecks < 2) {
                    kotlinx.coroutines.delay(RETIRE_CHECK_MS)
                    waited += RETIRE_CHECK_MS
                }
            }
            synchronized(lines) { retiring -= old }
            old.http.close()
        }
    }

    private companion object {
        /** Marks a request signed with staged keys, so a retry signs it the same way. */
        val STAGED_TOKEN = io.ktor.util.AttributeKey<Boolean>("SottoStagedToken")
        const val MAX_RETRIES = 2
        /** Relay errors that pass: a crash, or a restart behind the proxy. Not 507 (queue full). */
        val RETRY_STATUSES = setOf(500, 502, 503, 504)
        /** How long a message send or fetch may go without progress before it counts as failed. */
        const val SEND_SOCKET_TIMEOUT_MS = 30_000L

        /**
         * A small message's send that hasn't been answered after this long also goes on a fresh
         * connection (sendMessage). Sends normally take well under a second; a poor line's TCP
         * resends stall one for up to about 7 s, so some of those go twice, which costs a few KB.
         */
        const val SEND_HEDGE_AFTER_MS = 5_000L
        /**
         * The largest message that may go twice: text, not a photo or voice message. A large one
         * can still be going up on a slow line after the wait, and a second copy would halve its
         * speed; what the app can see of an upload's progress (writes into buffers that hold up to
         * a megabyte) can't tell that apart from a dead connection.
         */
        const val SEND_HEDGE_MAX_BYTES = 64 * 1024
        /**
         * A call signal that hasn't been answered after this long also goes on a fresh connection
         * (sendCallSignal). The relay answers one at once, except while it waits on the other
         * phone's stalled socket (up to 5 s): then a second copy goes as well, which does no harm.
         * Every signal is small (a few KB with its signatures). Not the call's offer: see sendCallSignal.
         */
        const val SIGNAL_HEDGE_AFTER_MS = 3_000L
        /**
         * Fetching a call's ICE servers, unanswered after this long, also goes on a fresh connection
         * (getIceServers). The relay answers at once and nothing of the call goes out before it.
         */
        const val ICE_HEDGE_AFTER_MS = 2_000L
        /**
         * Both tries together, with their retries: a call waits on this. A connection that can't be
         * opened is tried three times, 10 s each, longer than a call has to connect (30 s). A little
         * over the engine's 10 s: the first try then times out by itself, which makes OkHttp check its
         * connection before the offer goes on it, and has a moment to try again on a network just back.
         */
        const val ICE_GIVE_UP_MS = 13_000L
        /** A replaced line isn't closed before this (promote): its requests time out after 30 s without progress. */
        const val RETIRE_AFTER_MS = 60_000L
        /** How often a replaced line is checked for going quiet. */
        const val RETIRE_CHECK_MS = 5_000L
        /** A replaced line that never goes quiet is closed after this all the same. */
        const val RETIRE_GIVE_UP_MS = 10 * 60_000L
        /** Requests to the relay that run at once on a line (newLine); OkHttp's default is 5. */
        const val MAX_REQUESTS_PER_HOST = 32

        /**
         * Requests that do no harm when the relay gets them twice: reads, acks, the push
         * token, and messages (the relay keeps one copy per client message id, and a
         * control message sent twice repeats its timestamp, which the receiver refuses).
         * Not sign-up (it uses up an invite), invites, key rotation, deleting the
         * account, receipts or call signals.
         */
        fun safeToRepeat(method: HttpMethod, path: String): Boolean =
            method == HttpMethod.Get || REPEATABLE_PATHS.any { path.endsWith(it) }

        val REPEATABLE_PATHS = listOf(
            "/v1/messages/send",
            "/v1/messages/ack",
            "/v1/receipts/ack",
            "/v1/receipts/delivered/ack",
            "/v1/push/register",
        )
    }

    private fun userId(): String =
        keyManager.getUserId() ?: throw IllegalStateException("No identity — bootstrap first")

    private fun authToken(): String = keyManager.generateAuthToken(pqcProvider)

    override suspend fun bootstrapIdentity(request: BootstrapRequest): BootstrapResponse {
        val response: HttpResponse = client.post("/v1/identity/bootstrap") {
            setBody(request)
        }
        if (!response.status.isSuccess()) {
            // The relay's reason (e.g. "invite_used") is what setup shows the user.
            throw ApiHttpException(response.status.value, errorDetail(response) ?: "Bootstrap failed: ${response.status}")
        }
        return response.body()
    }

    override suspend fun createInvite(): InviteDto {
        val response: HttpResponse = client.post("/v1/invites") {
            header("Authorization", "Bearer ${authToken()}")
        }
        if (!response.status.isSuccess()) {
            throw ApiHttpException(response.status.value, errorDetail(response) ?: "Create invite failed: ${response.status}")
        }
        return response.body()
    }

    override suspend fun inviteFromMemberCode(baseUrl: String, request: MemberCodeRequest): InviteDto {
        val response: HttpResponse = client.post("$baseUrl/v1/invites/from-member-code") { setBody(request) }
        if (!response.status.isSuccess()) {
            throw ApiHttpException(response.status.value, errorDetail(response) ?: "Invite from code failed: ${response.status}")
        }
        return response.body()
    }

    override suspend fun relayHealth(baseUrl: String): RelayHealthDto {
        val response: HttpResponse = client.get("$baseUrl/health")
        if (!response.status.isSuccess()) {
            throw ApiHttpException(response.status.value, "Relay check failed: ${response.status}")
        }
        return response.body()
    }

    /** The relay's `{"detail": "..."}` reason, when it gave one as a plain string. */
    private suspend fun errorDetail(response: HttpResponse): String? = runCatching {
        Json.parseToJsonElement(response.bodyAsText()).jsonObject["detail"]?.jsonPrimitive?.contentOrNull
    }.getOrNull()

    override suspend fun fetchKeyBundle(userId: String, signWithStagedKeys: Boolean): KeyBundleDto? {
        // Signed in (since 0.7.11), so only members can look keys up; the relay requires it
        // once KEY_LOOKUP_AUTH is on.
        val response: HttpResponse = client.get("/v1/identity/$userId/keys") {
            signInIfMember(staged = signWithStagedKeys)
        }
        if (response.status.value == 404) return null
        if (!response.status.isSuccess()) throw ApiHttpException(response.status.value, "Fetch key bundle failed: ${response.status}")
        return response.body()
    }

    override suspend fun resolveShareCode(shareCode: String): ResolveShareCodeResponse? {
        val response: HttpResponse = client.get("/v1/identity/resolve/$shareCode") { signInIfMember() }
        if (response.status.value == 404) return null
        if (!response.status.isSuccess()) throw ApiHttpException(response.status.value, "Resolve share code failed: ${response.status}")
        return response.body()
    }

    /** Signs a key lookup in, once this phone has an account (before it, there's nobody to be). */
    private fun io.ktor.client.request.HttpRequestBuilder.signInIfMember(staged: Boolean = false) {
        if (keyManager.getUserId() == null) return
        if (staged) attributes.put(STAGED_TOKEN, true)
        header(HttpHeaders.Authorization, "Bearer ${keyManager.generateAuthToken(pqcProvider, staged)}")
    }

    override suspend fun sendMessage(request: SendMessageRequest): SendMessageResponse {
        // Without a client message id the relay can't tell a second copy from a new message.
        if (request.clientMessageId.isBlank() || request.bodyBytes() > SEND_HEDGE_MAX_BYTES) return postMessage(client, request)
        // A connection that died without a word swallows the send until the 30 s timeout, and
        // the message then waits for a resend: about a minute in all. After a few seconds it
        // goes on a fresh connection too, and the first answer counts (the relay keeps one copy).
        val first = line
        var second: Line? = null
        return hedged(
            waitBeforeSecond = { kotlinx.coroutines.delay(sendHedgeAfterMs) },
            first = { postMessage(first.http, request) },
            second = {
                onSpare { spare ->
                    second = spare
                    postMessage(spare.http, request)
                }
            },
            // The first line's connection is suspect: later requests go on the one that got through.
            onSecondWon = {
                deliveryLog.secondTryAnswered()
                second?.let { promote(stuck = first, winner = it) }
            },
        )
    }

    /** About how many bytes the request takes (its base64 fields: the body and its signatures). */
    private fun SendMessageRequest.bodyBytes(): Int = encryptedBody.length + signature.length + pqcSignature.length

    private suspend fun postMessage(on: HttpClient, request: SendMessageRequest): SendMessageResponse {
        val response: HttpResponse = on.post("/v1/messages/send") {
            header("Authorization", "Bearer ${authToken()}")
            setBody(request)
            // A send on a poor connection can stall for seconds and still arrive: giving up at
            // 10 s marked such messages "not delivered" while the other side had them already.
            timeout { socketTimeoutMillis = SEND_SOCKET_TIMEOUT_MS }
        }
        // The per-minute send limit (not the per-recipient queue cap, also a 429).
        if (response.status.value == 429 && response.bodyAsText().contains("Rate limit exceeded")) {
            throw RateLimitedException()
        }
        check(response.status.isSuccess()) { "Send message failed: ${response.status}" }
        return response.body()
    }

    @Volatile private var lastFetchRelayTime: Long? = null

    override fun relayTimeOfLastFetch(): Long? = lastFetchRelayTime

    override suspend fun fetchPendingMessages(): List<PendingMessageDto> = fetchPendingMessages(ApiService.PENDING_PAGE_SIZE)

    override suspend fun fetchPendingMessages(limit: Int): List<PendingMessageDto> {
        val response: HttpResponse = client.get("/v1/messages/pending") {
            header("Authorization", "Bearer ${authToken()}")
            // Small pages: each message carries kilobytes of signatures, and a phone that was
            // away pulled hundreds of KB at once, which a poor line couldn't finish in time.
            parameter("limit", limit)
            timeout { socketTimeoutMillis = SEND_SOCKET_TIMEOUT_MS }
        }
        check(response.status.isSuccess()) { "Fetch pending failed: ${response.status}" }
        // The relay's clock, to tell how long the messages waited there (LateDelivery).
        lastFetchRelayTime = response.headers[HttpHeaders.Date]?.let { date ->
            runCatching {
                java.time.ZonedDateTime.parse(date, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
            }.getOrNull()
        }
        return response.body()
    }

    override suspend fun acknowledgeMessages(request: AckRequest) {
        val response: HttpResponse = client.post("/v1/messages/ack") {
            header("Authorization", "Bearer ${authToken()}")
            setBody(request)
        }
        check(response.status.isSuccess()) { "ACK failed: ${response.status}" }
    }

    override suspend fun reserveAttachment(
        request: com.sotto.app.data.remote.dto.AttachmentReserveRequest,
    ): com.sotto.app.data.remote.dto.AttachmentReserveResponse {
        val response: HttpResponse = client.post("/v1/attachments") {
            header("Authorization", "Bearer ${authToken()}")
            setBody(request)
        }
        if (!response.status.isSuccess()) {
            throw ApiHttpException(response.status.value, errorDetail(response) ?: "Attachment refused: ${response.status}")
        }
        return response.body()
    }

    override suspend fun completeAttachment(id: String, etags: List<String>) {
        val response: HttpResponse = client.post("/v1/attachments/$id/complete") {
            header("Authorization", "Bearer ${authToken()}")
            setBody(com.sotto.app.data.remote.dto.AttachmentCompleteRequest(etags))
        }
        if (!response.status.isSuccess()) {
            throw ApiHttpException(response.status.value, errorDetail(response) ?: "Attachment not confirmed: ${response.status}")
        }
    }

    override suspend fun attachmentParts(id: String): com.sotto.app.data.remote.dto.AttachmentPartsResponse? {
        val response: HttpResponse = client.post("/v1/attachments/$id/parts") {
            header("Authorization", "Bearer ${authToken()}")
        }
        if (response.status.value == 404) return null
        if (!response.status.isSuccess()) {
            throw ApiHttpException(response.status.value, errorDetail(response) ?: "Parts unavailable: ${response.status}")
        }
        return response.body()
    }

    override suspend fun attachmentDownload(id: String): com.sotto.app.data.remote.dto.AttachmentDownloadResponse? {
        val response: HttpResponse = client.get("/v1/attachments/$id") {
            header("Authorization", "Bearer ${authToken()}")
        }
        if (response.status.value == 404) return null
        if (!response.status.isSuccess()) {
            throw ApiHttpException(response.status.value, errorDetail(response) ?: "Attachment unavailable: ${response.status}")
        }
        return response.body()
    }

    override suspend fun deleteAttachment(id: String) {
        val response: HttpResponse = client.delete("/v1/attachments/$id") {
            header("Authorization", "Bearer ${authToken()}")
        }
        if (!response.status.isSuccess() && response.status.value != 404) {
            throw ApiHttpException(response.status.value, "Attachment not deleted: ${response.status}")
        }
    }

    override suspend fun registerPushToken(request: PushTokenRequest) {
        val response: HttpResponse = client.post("/v1/push/register") {
            header("Authorization", "Bearer ${authToken()}")
            setBody(request)
        }
        check(response.status.isSuccess()) { "Register push token failed: ${response.status}" }
    }

    override suspend fun sendCallSignal(request: CallSignalRequest): CallSignalResponse {
        // A call waits on each of its signals. One that went on a connection that had died without
        // a word waited out the 10 s timeout before it was tried again: on 2026-12-19 nothing from
        // the answering phone reached the relay for 24 s, and the caller's phone kept calling.
        // After a few seconds it goes on a fresh connection too, and the first answer counts. The
        // relay may pass both copies on; the other phone drops the second (the same signature).
        // Not the offer: for a phone that isn't connected the relay answers it only after the
        // call's push has gone, which can take seconds, and a second copy would push again and
        // count twice against the relay's limit on calls. A copy held back on the stalled line and
        // arriving after the hangup would also pass for a new offer the phone never answers.
        // Nor a group call's ring, for the same reasons.
        if (request.signalType == "call_offer" || request.signalType == "group_ring") return postCallSignal(client, request)
        return alsoOnFreshLine(signalHedgeAfterMs) { postCallSignal(it, request) }
    }

    /** [request], and once more on a fresh connection if it isn't answered after [afterMs]; the first answer counts. */
    private suspend fun <T> alsoOnFreshLine(afterMs: Long, request: suspend (HttpClient) -> T): T {
        val first = line
        var second: Line? = null
        return hedged(
            waitBeforeSecond = { kotlinx.coroutines.delay(afterMs) },
            first = { request(first.http) },
            second = {
                onSpare { spare ->
                    second = spare
                    request(spare.http)
                }
            },
            // As for a message: later requests go on the connection that got through.
            onSecondWon = { second?.let { promote(stuck = first, winner = it) } },
        )
    }

    private suspend fun postCallSignal(on: HttpClient, request: CallSignalRequest): CallSignalResponse {
        val response: HttpResponse = on.post("/v1/calls/signal") {
            header("Authorization", "Bearer ${authToken()}")
            setBody(request)
        }
        if (!response.status.isSuccess()) {
            throw ApiHttpException(response.status.value, "Call signal failed: ${response.status}")
        }
        return response.body()
    }

    // The first thing a call asks for. On a connection that had died without a word it waited out the
    // 10 s timeout, "Relay unavailable" showed, and the offer after it went on the same connection
    // (most likely so on 2026-12-22, when an offer never reached the relay). When the fresh one gets through, the offer goes on it.
    override suspend fun getIceServers(): IceServersResponse =
        // A plain failure, not a cancellation: a direct call goes on without the relay.
        kotlinx.coroutines.withTimeoutOrNull(iceGiveUpMs) { alsoOnFreshLine(iceHedgeAfterMs) { fetchIceServers(it) } }
            ?: throw java.io.IOException("Get ICE servers: no answer")

    private suspend fun fetchIceServers(on: HttpClient): IceServersResponse {
        val response: HttpResponse = on.get("/v1/calls/ice-servers") {
            header("Authorization", "Bearer ${authToken()}")
        }
        check(response.status.isSuccess()) { "Get ICE servers failed: ${response.status}" }
        return response.body()
    }

    override suspend fun publishPrekeys(prekeys: com.sotto.app.data.remote.dto.PrekeysDto) {
        val response: HttpResponse = client.put("/v1/identity/me/prekeys") {
            header("Authorization", "Bearer ${authToken()}")
            setBody(prekeys)
        }
        if (!response.status.isSuccess()) throw ApiHttpException(response.status.value, "Publish prekeys failed: ${response.status}")
    }

    override suspend fun rotateKeys(request: KeyRotationRequest): KeyRotationResponse {
        val response: HttpResponse = client.put("/v1/identity/me/keys") {
            header("Authorization", "Bearer ${authToken()}")
            setBody(request)
        }
        check(response.status.isSuccess()) { "Key rotation failed: ${response.status}" }
        return response.body()
    }

    override suspend fun sendReceipt(request: com.sotto.app.data.remote.dto.ReceiptRequest) {
        val response: HttpResponse = client.post("/v1/receipts") {
            header("Authorization", "Bearer ${authToken()}")
            setBody(request)
        }
        check(response.status.isSuccess()) { "Send receipt failed: ${response.status}" }
    }

    override suspend fun fetchPendingReceipts(): List<com.sotto.app.data.remote.dto.ReceiptDto> {
        val response: HttpResponse = client.get("/v1/receipts/pending") {
            header("Authorization", "Bearer ${authToken()}")
        }
        if (response.status.value == 404) return emptyList() // server without receipts
        check(response.status.isSuccess()) { "Fetch receipts failed: ${response.status}" }
        return response.body()
    }

    override suspend fun ackReceipts(request: com.sotto.app.data.remote.dto.ReceiptAckRequest) {
        val response: HttpResponse = client.post("/v1/receipts/ack") {
            header("Authorization", "Bearer ${authToken()}")
            setBody(request)
        }
        check(response.status.isSuccess()) { "Ack receipts failed: ${response.status}" }
    }

    override suspend fun fetchDeliveryReceipts(): List<com.sotto.app.data.remote.dto.DeliveryReceiptDto> {
        val response: HttpResponse = client.get("/v1/receipts/delivered") {
            header("Authorization", "Bearer ${authToken()}")
        }
        if (response.status.value == 404) return emptyList() // relay older than 0.5.10
        check(response.status.isSuccess()) { "Fetch delivery receipts failed: ${response.status}" }
        return response.body()
    }

    override suspend fun ackDeliveryReceipts(request: com.sotto.app.data.remote.dto.ReceiptAckRequest) {
        val response: HttpResponse = client.post("/v1/receipts/delivered/ack") {
            header("Authorization", "Bearer ${authToken()}")
            setBody(request)
        }
        check(response.status.isSuccess()) { "Ack delivery receipts failed: ${response.status}" }
    }

    override suspend fun deleteIdentity() {
        val response: HttpResponse = client.delete("/v1/identity/me") {
            header("Authorization", "Bearer ${authToken()}")
        }
        // 404 means the identity was already deleted (previous call succeeded
        // but local wipe failed) — treat as success so retryServerDeletion works.
        if (response.status.value == 404) return
        check(response.status.isSuccess()) { "Identity deletion failed: ${response.status}" }
    }
}

/** The relay refused the request because of its rate limit (HTTP 429); retry later. */
class RateLimitedException : java.io.IOException("Rate limited by the relay")

/**
 * Tests set this to speak HTTP/2 to a local stand-in without TLS (prior knowledge), as the app does
 * with the relay over TLS. Null in the app.
 */
@androidx.annotation.VisibleForTesting
internal var relayEngineForTests: (okhttp3.OkHttpClient.Builder.() -> Unit)? = null
