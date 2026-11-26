package com.hopa.sidecar.protocol.handler

import com.hopa.backend.crypto.KeyWrap
import com.hopa.backend.pairing.X25519Keys
import com.hopa.sidecar.backend.BackendAdmission
import com.hopa.sidecar.backend.BackendSession
import com.hopa.sidecar.backend.BackendSessionStore
import com.hopa.sidecar.backend.GatewayStarter
import com.hopa.sidecar.backend.GatewayStatus
import com.hopa.sidecar.protocol.Protocol.text
import com.hopa.sidecar.protocol.Protocol.type
import com.hopa.sidecar.protocol.Stdio
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Base64
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The pairing command end to end through the handler: the immediate accept
 * reply, the QR and result events, the one-at-a-time gate, cancellation, and
 * the rule that no log line ever carries the pairing link. The admission runs
 * against a loopback [FakeBackend] (no external network), and the gateway is a
 * stub behind [GatewayStarter], so nothing here opens a socket.
 */
class BackendHandlerTest {
    @Test
    fun `backend pair replies accepted with the id before the admission finishes`() = runBlocking {
        val release = CompletableDeferred<Unit>()
        Harness(vouched = false, sleep = { release.await() }).use { harness ->
            assertTrue(harness.handler.handle("backend.pair", pairMessage("p-1", harness.backend.url())))

            // The accept reply is sent synchronously, before the admission runs.
            val accept = harness.messages.first { it.type() == "backend.pair" }
            assertEquals("p-1", accept.text("id"))
            assertEquals("true", accept.text("accepted"))
            assertTrue(harness.messages.none { it.type() == "backend.pair.result" })
        }
    }

    @Test
    fun `the admission emits a backend qr event whose png is a real PNG`() = runBlocking {
        Harness(vouched = true, sleep = { }).use { harness ->
            harness.handler.handle("backend.pair", pairMessage("p-1", harness.backend.url()))

            awaitUntil { harness.messages.any { it.type() == "backend.qr" } }
            val qr = harness.messages.first { it.type() == "backend.qr" }
            assertEquals("hopa://pair?v=1&s=secret-1&u=wss://example.test/v1/gateway", qr.text("link"))
            assertTrue(qr.text("fingerprint").isNotBlank())
            assertTrue(qr.text("expiresAt").isNotBlank())

            val png = Base64.getDecoder().decode(qr.text("png"))
            assertTrue(png.size > 8)
            assertArrayEquals(
                byteArrayOf(0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte()),
                png.copyOfRange(0, 4),
            )
        }
    }

    @Test
    fun `success emits backend pair result with the device and household ids`() = runBlocking {
        Harness(vouched = true, sleep = { }).use { harness ->
            harness.handler.handle("backend.pair", pairMessage("p-1", harness.backend.url()))

            awaitUntil { harness.messages.any { it.type() == "backend.pair.result" } }
            val result = harness.messages.first { it.type() == "backend.pair.result" }
            assertEquals("true", result.text("ok"))
            assertEquals("d1", result.text("deviceId"))
            assertEquals("h1", result.text("householdId"))

            assertEquals(1, harness.startedSessions.size)
            assertEquals("d1", harness.startedSessions.single().deviceId)
            assertEquals("h1", harness.startedSessions.single().householdId)
        }
    }

    @Test
    fun `a failed admission emits backend pair result with an error class name`() = runBlocking {
        Harness(vouched = false, sleep = { }, failMint = true).use { harness ->
            harness.handler.handle("backend.pair", pairMessage("p-1", harness.backend.url()))

            awaitUntil { harness.messages.any { it.type() == "backend.pair.result" } }
            val result = harness.messages.first { it.type() == "backend.pair.result" }
            assertEquals("false", result.text("ok"))
            assertEquals("IllegalStateException", result.text("error"))
            assertTrue(harness.startedSessions.isEmpty())
        }
    }

    @Test
    fun `a second pair is refused while one runs and accepted after it finishes`() = runBlocking {
        val release = CompletableDeferred<Unit>()
        Harness(vouched = false, sleep = { release.await() }).use { harness ->
            harness.handler.handle("backend.pair", pairMessage("p-1", harness.backend.url()))
            harness.handler.handle("backend.pair", pairMessage("p-2", harness.backend.url()))

            val refused = harness.messages.first { it.type() == "backend.pair" && it.text("id") == "p-2" }
            assertEquals("false", refused.text("accepted"))
            assertEquals("already pairing", refused.text("error"))

            // Let the first admission vouch and finish, which frees the gate.
            harness.backend.vouched = true
            release.complete(Unit)
            awaitUntil { harness.messages.any { it.type() == "backend.pair.result" } }

            harness.handler.handle("backend.pair", pairMessage("p-3", harness.backend.url()))
            val accepted = harness.messages.first { it.type() == "backend.pair" && it.text("id") == "p-3" }
            assertEquals("true", accepted.text("accepted"))
        }
    }

    @Test
    fun `cancelling mid-admission reports cancelled and emits no result`() = runBlocking {
        val release = CompletableDeferred<Unit>() // never completed; the admission stays live
        Harness(vouched = false, sleep = { release.await() }).use { harness ->
            harness.handler.handle("backend.pair", pairMessage("p-1", harness.backend.url()))
            harness.handler.handle("backend.pair.cancel", cancelMessage("p-1"))

            val cancelled = harness.messages.first { it.type() == "backend.pair.cancel" }
            assertEquals("p-1", cancelled.text("id"))
            assertEquals("true", cancelled.text("cancelled"))
            assertTrue(harness.messages.none { it.type() == "backend.pair.result" })
            assertTrue(harness.startedSessions.isEmpty())

            // The gate is released synchronously by cancel.
            harness.handler.handle("backend.pair", pairMessage("p-2", harness.backend.url()))
            val accepted = harness.messages.first { it.type() == "backend.pair" && it.text("id") == "p-2" }
            assertEquals("true", accepted.text("accepted"))
        }
    }

    @Test
    fun `a cancelled admission that was superseded never frees the newer pair's gate`() = runBlocking {
        val release = CompletableDeferred<Unit>() // never completed; both admissions stay live
        Harness(vouched = false, sleep = { release.await() }).use { harness ->
            harness.handler.handle("backend.pair", pairMessage("p-1", harness.backend.url()))
            val job1 = harness.scopeJob.children.single()

            harness.handler.handle("backend.pair.cancel", cancelMessage("p-1"))
            harness.handler.handle("backend.pair", pairMessage("p-2", harness.backend.url()))
            val accepted = harness.messages.first { it.type() == "backend.pair" && it.text("id") == "p-2" }
            assertEquals("true", accepted.text("accepted"))

            // Let pair-1's cancelled coroutine unwind through its finally. Its
            // identity CAS must fail (job now points at pair-2), so it must NOT
            // release pair-2's gate.
            job1.join()

            harness.handler.handle("backend.pair", pairMessage("p-3", harness.backend.url()))
            val refused = harness.messages.first { it.type() == "backend.pair" && it.text("id") == "p-3" }
            assertEquals("false", refused.text("accepted"))
            assertEquals("already pairing", refused.text("error"))
        }
    }

    @Test
    fun `the window path emits the link on the qr event and never on stderr`() = runBlocking {
        Harness(vouched = true, sleep = { }, useDefaultAdmission = true).use { harness ->
            harness.handler.handle("backend.pair", pairMessage("p-1", harness.backend.url()))
            awaitUntil { harness.messages.any { it.type() == "backend.pair.result" } }

            // The default admissionFor suppresses `out`, so the link rides the
            // protocol channel (stdout) via backend.qr and never reaches stderr.
            assertTrue(harness.messages.any { it.type() == "backend.qr" && it.text("link").contains("hopa://pair") })
            assertFalse(harness.logText.contains("hopa://pair"))
            assertFalse(harness.logText.contains("secret-1"))
        }
    }

    @Test
    fun `backend status echoes the request id and reports the gateway status`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val originalOut = System.out
        val originalErr = System.err
        val status = GatewayStatus(
            paired = true,
            deviceId = "d1",
            householdId = "h1",
            online = true,
            phoneOnline = true,
            phoneDeviceId = "phone-1",
        )
        val gateways = object : GatewayStarter {
            override fun start(session: BackendSession, contentKey: ByteArray) = Unit
            override suspend fun status(): GatewayStatus = status
        }
        try {
            System.setOut(PrintStream(out, true, StandardCharsets.UTF_8))
            System.setErr(PrintStream(err, true, StandardCharsets.UTF_8))
            val handler = BackendHandler(
                io = Stdio(),
                dataDir = Files.createTempDirectory("hopa-status"),
                sessionStore = BackendSessionStore(Files.createTempDirectory("hopa-status-store").resolve("session.json")),
                gateways = gateways,
                scope = scope,
            )

            assertTrue(handler.handle("backend.status", statusMessage("s-1")))

            awaitUntil {
                out.toString(StandardCharsets.UTF_8).lineSequence().any { it.contains("\"backend.status\"") }
            }
            val reply = out.toString(StandardCharsets.UTF_8).lineSequence()
                .filter { it.isNotBlank() }
                .map { Json.parseToJsonElement(it) as JsonObject }
                .first { it.type() == "backend.status" }

            assertEquals("s-1", reply.text("id"))
            assertEquals("true", reply.text("paired"))
            assertEquals("d1", reply.text("deviceId"))
            assertEquals("h1", reply.text("householdId"))
            assertEquals("true", reply.text("online"))
            assertEquals("true", reply.text("phoneOnline"))
            assertEquals("phone-1", reply.text("phoneDeviceId"))
        } finally {
            scope.cancel()
            System.setOut(originalOut)
            System.setErr(originalErr)
        }
    }

    @Test
    fun `gateway approval ask echoes the id and returns the phone's answer`() = runBlocking {
        val allow = askAnswer(true)
        assertEquals("a-1", allow.text("id"))
        assertEquals("true", allow.text("allow"))
        assertNull(allow["reason"])

        val deny = askAnswer(false)
        assertEquals("a-1", deny.text("id"))
        assertEquals("false", deny.text("allow"))
        assertNull(deny["reason"])
    }

    @Test
    fun `gateway approval ask with no phone replies allow false with a no-phone reason`() = runBlocking {
        val reply = askAnswer(null)
        assertEquals("a-1", reply.text("id"))
        assertEquals("false", reply.text("allow"))
        assertEquals("no-phone", reply.text("reason"))
    }

    @Test
    fun `gateway approval ask clamps the timeout and keeps the stdin loop responsive`() = runBlocking {
        // `clampResult` returns the timeout the gateway saw, so a clamped value
        // proves the clamp ran before the ask, and the handler returning true
        // synchronously proves the stdin loop was never blocked.
        assertEquals(120_000L, clampResult(999_999L))
        assertEquals(1_000L, clampResult(1L))
        assertEquals(100_000L, clampResult(null))
    }

    /**
     * Runs one `gateway.approval.ask` against a fake gateway answering
     * [answer] and returns the reply the handler wrote to stdout. A null
     * [answer] models "no phone".
     */
    private suspend fun askAnswer(answer: Boolean?): JsonObject {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val out = ByteArrayOutputStream()
        val originalOut = System.out
        val gateways = object : GatewayStarter {
            override fun start(session: BackendSession, contentKey: ByteArray) = Unit
            override suspend fun askApproval(request: JsonObject, timeoutMs: Long): Boolean? = answer
        }
        try {
            System.setOut(PrintStream(out, true, StandardCharsets.UTF_8))
            val handler = BackendHandler(
                io = Stdio(),
                dataDir = Files.createTempDirectory("hopa-approval"),
                sessionStore = BackendSessionStore(Files.createTempDirectory("hopa-approval-store").resolve("session.json")),
                gateways = gateways,
                scope = scope,
            )
            assertTrue(handler.handle("gateway.approval.ask", approvalAskMessage("a-1", 5_000)))
            awaitUntil { parseReplies(out).any { it.type() == "gateway.approval.ask" } }
            return parseReplies(out).first { it.type() == "gateway.approval.ask" }
        } finally {
            scope.cancel()
            System.setOut(originalOut)
        }
    }

    /** Runs one ask and returns the timeout the gateway received. */
    private suspend fun clampResult(raw: Long?): Long {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val out = ByteArrayOutputStream()
        val originalOut = System.out
        val seen = CompletableDeferred<Long>()
        val gateways = object : GatewayStarter {
            override fun start(session: BackendSession, contentKey: ByteArray) = Unit
            override suspend fun askApproval(request: JsonObject, timeoutMs: Long): Boolean? {
                seen.complete(timeoutMs)
                return true
            }
        }
        try {
            System.setOut(PrintStream(out, true, StandardCharsets.UTF_8))
            val handler = BackendHandler(
                io = Stdio(),
                dataDir = Files.createTempDirectory("hopa-approval"),
                sessionStore = BackendSessionStore(Files.createTempDirectory("hopa-approval-store").resolve("session.json")),
                gateways = gateways,
                scope = scope,
            )
            assertTrue(handler.handle("gateway.approval.ask", approvalAskMessage("a-1", raw)))
            return seen.await()
        } finally {
            scope.cancel()
            System.setOut(originalOut)
        }
    }

    private fun approvalAskMessage(id: String, timeoutMs: Long?): JsonObject = buildJsonObject {
        put("type", "gateway.approval.ask")
        put("id", id)
        put(
            "request",
            buildJsonObject {
                put("title", "Pay the bill?")
                put("body", "The bank app is open.")
                put("amount", "42.00")
                put("merchant", "CityNet")
                put("consequence", "It cannot be taken back.")
                put("isPayment", true)
                put(
                    "action",
                    buildJsonObject {
                        put("schemaVersion", "1")
                        put("kind", "ui.tap")
                        put("timeoutMs", 3000)
                    },
                )
            },
        )
        if (timeoutMs != null) put("timeoutMs", timeoutMs)
    }

    private fun parseReplies(out: ByteArrayOutputStream): List<JsonObject> =
        out.toString(StandardCharsets.UTF_8)
            .lineSequence()
            .filter { it.isNotBlank() }
            .map { Json.parseToJsonElement(it) as JsonObject }
            .toList()

    private fun pairMessage(id: String, url: String, name: String = "Studio"): JsonObject = buildJsonObject {
        put("type", "backend.pair")
        put("id", id)
        put("url", url)
        put("name", name)
    }

    private fun cancelMessage(id: String): JsonObject = buildJsonObject {
        put("type", "backend.pair.cancel")
        put("id", id)
    }

    private fun statusMessage(id: String): JsonObject = buildJsonObject {
        put("type", "backend.status")
        put("id", id)
    }

    private suspend fun awaitUntil(timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            delay(10)
        }
        throw AssertionError("condition not met within ${timeoutMs}ms")
    }

    /**
     * Wires the handler to a fake backend and a stub gateway, and captures the
     * protocol channel (stdout) and the log channel (stderr). The admission's
     * own headless output is dropped, so the log capture holds only what the
     * handler itself writes.
     */
    private class Harness(
        private val vouched: Boolean,
        private val sleep: suspend (Long) -> Unit,
        private val failMint: Boolean = false,
        private val useDefaultAdmission: Boolean = false,
    ) : AutoCloseable {
        val backend = FakeBackend(failMint).apply { start() }
        private val dataDir = Files.createTempDirectory("hopa-handler")
        private val sessionStore = BackendSessionStore(dataDir.resolve("backend-session.json"))
        val startedSessions = mutableListOf<BackendSession>()
        private val gateways = GatewayStarter { session, _ -> startedSessions += session }
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        /** The scope's job, so a test can join a cancelled admission's unwind. */
        val scopeJob: Job get() = scope.coroutineContext[Job]!!

        private val outBuffer = ByteArrayOutputStream()
        private val errBuffer = ByteArrayOutputStream()
        private val outStream = PrintStream(outBuffer, true, StandardCharsets.UTF_8)
        private val errStream = PrintStream(errBuffer, true, StandardCharsets.UTF_8)
        private val originalOut = System.out
        private val originalErr = System.err

        init {
            backend.vouched = vouched
            System.setOut(outStream)
            System.setErr(errStream)
        }

        val handler: BackendHandler = if (useDefaultAdmission) {
            BackendHandler(io = Stdio(), dataDir = dataDir, sessionStore = sessionStore, gateways = gateways, scope = scope)
        } else {
            BackendHandler(
                io = Stdio(),
                dataDir = dataDir,
                sessionStore = sessionStore,
                gateways = gateways,
                scope = scope,
                admissionFor = { sink ->
                    BackendAdmission(dataDir, out = { }, qr = sink, sleep = sleep, store = sessionStore)
                },
            )
        }

        val messages: List<JsonObject>
            get() = synchronized(outStream) {
                outBuffer.toString(StandardCharsets.UTF_8)
                    .lineSequence()
                    .filter { it.isNotBlank() }
                    .map { Json.parseToJsonElement(it) as JsonObject }
                    .toList()
            }

        val logText: String get() = synchronized(errStream) { errBuffer.toString(StandardCharsets.UTF_8) }

        override fun close() {
            scope.cancel()
            System.setOut(originalOut)
            System.setErr(originalErr)
            backend.close()
        }
    }

    /**
     * Plays the backend over loopback. The claim response wraps the household
     * content key with the real [KeyWrap] for the PC key read out of the mint,
     * exactly as the phone would, so the admission's unwrap succeeds.
     */
    private class FakeBackend(private val failMint: Boolean = false) {
        private val contentKey = KeyWrap.generateContentKey()
        private val phonePrivate = X25519Keys.generatePrivateKey()
        private val phonePublic = X25519Keys.publicKeyBytes(phonePrivate)
        private val qr = "hopa://pair?v=1&s=secret-1&u=wss://example.test/v1/gateway"
        private val server = MockWebServer()
        private var pcPublicKey = ByteArray(0)

        @Volatile
        var vouched = false

        fun start() {
            // MockWebServer logs each request at INFO; keep it off the captured
            // stderr so the "no link on stderr" assertion stays deterministic.
            Logger.getLogger("okhttp3.mockwebserver.MockWebServer").level = Level.WARNING
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                    "/v1/pair/pending" -> {
                        pcPublicKey = Base64.getUrlDecoder().decode(
                            Json.parseToJsonElement(request.body.readUtf8()).jsonObject["publicKey"]!!
                                .jsonPrimitive.content,
                        )
                        json(
                            201,
                            buildJsonObject {
                                put("sessionId", "sid")
                                put("secret", "secret-1")
                                put("qr", if (failMint) "" else qr)
                                put("expiresAt", "2026-11-17T00:05:00Z")
                            },
                        )
                    }

                    "/v1/pair/pending/resolve" -> json(
                        200,
                        buildJsonObject {
                            put("sessionId", "sid")
                            put("state", if (vouched) "vouched" else "pending")
                            put("name", "Studio")
                            put("platform", "windows")
                            put("publicKey", base64Url(pcPublicKey))
                            put("fingerprint", "00000000")
                            put("expiresAt", "2026-11-17T00:05:00Z")
                        },
                    )

                    "/v1/pair/claim" -> {
                        val wrap = KeyWrap.wrapForDevice(contentKey, pcPublicKey, phonePrivate)
                        json(
                            201,
                            buildJsonObject {
                                put("deviceId", "d1")
                                put("householdId", "h1")
                                put("accessToken", "a1")
                                put("refreshToken", "r1")
                                put("expiresAt", "2026-11-17T00:15:00Z")
                                put("wrappedKey", base64Url(wrap))
                                put("voucherPublicKey", base64Url(phonePublic))
                            },
                        )
                    }

                    else -> MockResponse().setResponseCode(404)
                }
            }
            server.start()
        }

        fun url() = "ws://${server.hostName}:${server.port}/v1/gateway"
        fun close() = server.shutdown()

        private fun json(code: Int, body: JsonObject) =
            MockResponse().setResponseCode(code).setBody(body.toString())

        private fun base64Url(bytes: ByteArray): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}
