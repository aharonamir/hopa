package com.hopa.sidecar.backend

import com.hopa.backend.crypto.PayloadCipher
import com.hopa.backend.link.BackendLink
import com.hopa.backend.link.BackendState
import com.hopa.backend.wire.BackendEnvelope
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The gateway against a fake link (R30): the socket/reconnect behaviour is
 * already covered by `core/backend`, so this proves the frame handling, the
 * ciphertext both ways and the diagnostic exemption.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BackendGatewayTest {
    private val contentKey = ByteArray(32) { (it + 1).toByte() }

    @Test
    fun `an encrypted create is acked once and answered with an encrypted result`() = runBlocking {
        val link = FakeLink()
        val sealed = seal("""{"goal":"open settings"}""")
        val gateway = BackendGateway(
            link = link,
            contentKey = contentKey,
            run = { goal -> "opened $goal" },
            clock = { 1_000 },
            newId = { "reply-1" },
        )
        gateway.attach()

        link.onTask!!.invoke(taskCreate(sealed))

        assertEquals(1, link.acked.size)
        assertEquals("task-1", link.acked.single().task)
        val reply = link.sent.single()
        assertEquals("task.result", reply.type)
        assertEquals("reply-1", reply.id)
        assertEquals(1_000, reply.ts)
        assertEquals("task-1", reply.task)
        assertEquals("phone-1", reply.to)
        assertEquals(TRACE, reply.trace)
        assertEquals("opened open settings", openText(reply))
    }

    @Test
    fun `a tampered ciphertext is an error and the next frame still runs`() = runBlocking {
        val link = FakeLink()
        val tampered = seal("""{"goal":"open settings"}""").also { sealed ->
            sealed[12] = (sealed[12].toInt() xor 0x01).toByte()
        }
        val gateway = BackendGateway(
            link = link,
            contentKey = contentKey,
            run = { "done" },
            clock = { 1_000 },
            newId = { "reply" },
        )
        gateway.attach()

        link.onTask!!.invoke(taskCreate(tampered, task = "task-1"))
        link.onTask!!.invoke(taskCreate(seal("""{"goal":"second"}"""), task = "task-2"))

        assertEquals(2, link.acked.size)
        assertEquals(2, link.sent.size)
        val error = link.sent[0]
        assertEquals("task.error", error.type)
        assertEquals("E_DECRYPT", error.body["code"]!!.jsonPrimitive.content)
        assertEquals("task-1", error.task)
        val recovered = link.sent[1]
        assertEquals("task.result", recovered.type)
        assertEquals("done", openText(recovered))
    }

    @Test
    fun `a body that is not a sealed envelope is a schema error and never runs`() = runBlocking {
        val link = FakeLink()
        var runs = 0
        val gateway = BackendGateway(link, contentKey, run = { runs++; "never" }, clock = { 1_000 }, newId = { "reply" })
        gateway.attach()

        link.onTask!!.invoke(
            BackendEnvelope(
                id = "m1",
                type = "task.create",
                ts = 1,
                from = "phone-1",
                to = "pc-1",
                task = "task-1",
                body = buildJsonObject { put("goal", "plaintext must not be accepted") },
            ),
        )

        val error = link.sent.single()
        assertEquals("task.error", error.type)
        assertEquals("E_SCHEMA", error.body["code"]!!.jsonPrimitive.content)
        assertEquals(0, runs)
    }

    @Test
    fun `a non-string sealed body is a schema error and never runs`() = runBlocking {
        val link = FakeLink()
        var runs = 0
        val gateway = BackendGateway(link, contentKey, run = { runs++; "never" }, clock = { 1_000 }, newId = { "reply" })
        gateway.attach()

        link.onTask!!.invoke(
            BackendEnvelope(
                id = "m1",
                type = "task.create",
                ts = 1,
                from = "phone-1",
                to = "pc-1",
                task = "task-1",
                body = buildJsonObject { put("sealed", 42) },
            ),
        )

        assertEquals("E_SCHEMA", link.sent.single().body["code"]!!.jsonPrimitive.content)
        assertEquals(0, runs)
    }

    @Test
    fun `diag ping echoes the body in plaintext with a pong`() = runBlocking {
        val link = FakeLink()
        val gateway = BackendGateway(link, contentKey, run = { "never" }, clock = { 4_242 }, newId = { "reply" })
        gateway.attach()

        link.onDiagnostic!!.invoke(diag("diag.ping", "diag-1", buildJsonObject { put("probe", "one") }))

        val reply = link.sent.single()
        assertEquals("task.result", reply.type)
        assertEquals("diag-1", reply.task)
        assertEquals("server", reply.to)
        assertTrue(reply.body["sealed"] == null)
        assertEquals("one", reply.body["probe"]!!.jsonPrimitive.content)
        assertEquals(4_242, reply.body["pong"]!!.jsonPrimitive.long)
        assertEquals(1, link.acked.size)
    }

    @Test
    fun `diag state reports the injected state and the windows platform`() = runBlocking {
        val link = FakeLink()
        val gateway = BackendGateway(
            link = link,
            contentKey = contentKey,
            run = { "never" },
            onDiagState = { buildJsonObject { put("conversations", 3) } },
            clock = { 1_000 },
            newId = { "reply" },
        )
        gateway.attach()

        link.onDiagnostic!!.invoke(diag("diag.state", "diag-2"))

        val body = link.sent.single().body
        assertEquals(3, body["conversations"]!!.jsonPrimitive.int)
        assertEquals("windows", body["platform"]!!.jsonPrimitive.content)
    }

    @Test
    fun `diag reset is accepted without a destructive action`() = runBlocking {
        val link = FakeLink()
        var runs = 0
        val gateway = BackendGateway(link, contentKey, run = { runs++; "never" }, clock = { 1_000 }, newId = { "reply" })
        gateway.attach()

        link.onDiagnostic!!.invoke(diag("diag.reset", "diag-3"))

        assertEquals("accepted", link.sent.single().body["reset"]!!.jsonPrimitive.content)
        assertEquals(0, runs)
    }

    @Test
    fun `a plaintext admin action runs and answers status-only`() = runBlocking {
        val link = FakeLink()
        var ran = ""
        val gateway = BackendGateway(
            link = link,
            contentKey = contentKey,
            run = { ran = it; "opened settings" },
            clock = { 1_000 },
            newId = { "reply-1" },
        )
        gateway.attach()

        link.onTask!!.invoke(adminAction("open settings", task = "task-1"))

        assertEquals(1, link.acked.size)
        assertEquals("task-1", link.acked.single().task)
        val reply = link.sent.single()
        assertEquals("task.result", reply.type)
        assertEquals("reply-1", reply.id)
        assertEquals(1_000, reply.ts)
        assertEquals("task-1", reply.task)
        assertEquals("server", reply.to)
        assertEquals(TRACE, reply.trace)
        assertEquals("true", reply.body["plaintext"]!!.jsonPrimitive.content)
        assertTrue(reply.body["summary"] == null, "the answer text must not be relayed")
        assertTrue(reply.body["text"] == null)
        assertTrue(reply.body["sealed"] == null)
        assertEquals("open settings", ran)
    }

    @Test
    fun `a throwing admin action run is a task error without the answer`() = runBlocking {
        val link = FakeLink()
        val gateway = BackendGateway(
            link = link,
            contentKey = contentKey,
            run = { throw IllegalStateException("model failed with secret-token") },
            clock = { 1_000 },
            newId = { "reply" },
        )
        gateway.attach()

        link.onTask!!.invoke(adminAction("open settings"))

        val error = link.sent.single()
        assertEquals("task.error", error.type)
        assertEquals("E_AGENT", error.body["code"]!!.jsonPrimitive.content)
        assertTrue(!error.body.toString().contains("secret-token"))
    }

    @Test
    fun `an admin action with a blank goal is a schema error and never runs`() = runBlocking {
        val link = FakeLink()
        var runs = 0
        val gateway = BackendGateway(link, contentKey, run = { runs++; "never" }, clock = { 1_000 }, newId = { "reply" })
        gateway.attach()

        link.onTask!!.invoke(adminAction("   ", task = "task-1"))

        val error = link.sent.single()
        assertEquals("task.error", error.type)
        assertEquals("E_SCHEMA", error.body["code"]!!.jsonPrimitive.content)
        assertEquals(0, runs)
    }

    @Test
    fun `an admin action with no goal is a schema error and never runs`() = runBlocking {
        val link = FakeLink()
        var runs = 0
        val gateway = BackendGateway(link, contentKey, run = { runs++; "never" }, clock = { 1_000 }, newId = { "reply" })
        gateway.attach()

        link.onTask!!.invoke(adminAction(null, task = "task-1"))

        assertEquals("E_SCHEMA", link.sent.single().body["code"]!!.jsonPrimitive.content)
        assertEquals(0, runs)
    }

    @Test
    fun `non-task frames are ignored without a send`() = runBlocking {
        val link = FakeLink()
        val gateway = BackendGateway(link, contentKey, run = { "never" }, clock = { 1_000 }, newId = { "reply" })
        gateway.attach()

        val ignored = listOf("task.ack", "task.progress", "task.result", "task.error", "presence", "device.hello.ack", "error", "device.hello")
        ignored.forEachIndexed { index, type ->
            link.onTask!!.invoke(
                BackendEnvelope(
                    id = "m$index",
                    type = type,
                    ts = 1,
                    from = "peer",
                    to = "pc-1",
                    task = "task-$index",
                ),
            )
        }

        assertTrue(link.sent.isEmpty())
        assertTrue(link.acked.isEmpty())
    }

    @Test
    fun `a throwing run is a task error rather than a dead handler`() = runBlocking {
        val link = FakeLink()
        val gateway = BackendGateway(
            link = link,
            contentKey = contentKey,
            run = { throw IllegalStateException("model failed with secret-token") },
            clock = { 1_000 },
            newId = { "reply" },
        )
        gateway.attach()

        link.onTask!!.invoke(taskCreate(seal("""{"goal":"open settings"}""")))

        val error = link.sent.single()
        assertEquals("task.error", error.type)
        assertEquals("E_AGENT", error.body["code"]!!.jsonPrimitive.content)
        assertTrue(!error.body.toString().contains("secret-token"))
    }

    @Test
    fun `a failed reply send leaves the task unacked and the handler alive`() = runBlocking {
        val link = FakeLink().apply { sendFailures = 1 }
        val gateway = BackendGateway(link, contentKey, run = { "done" }, clock = { 1_000 }, newId = { "reply" })
        val stderr = ByteArrayOutputStream()
        val original = System.err
        System.setErr(PrintStream(stderr, true, StandardCharsets.UTF_8))
        try {
            gateway.attach()

            link.onTask!!.invoke(taskCreate(seal("""{"goal":"first"}"""), task = "task-1"))
            assertTrue(link.acked.isEmpty(), "a task whose reply never left must not be acked")
            assertTrue(link.sent.isEmpty())

            link.onTask!!.invoke(taskCreate(seal("""{"goal":"second"}"""), task = "task-2"))
            assertEquals(1, link.sent.size)
            assertEquals(1, link.acked.size)
            assertEquals("task-2", link.acked.single().task)
            assertTrue(stderr.toString(StandardCharsets.UTF_8).contains("send task.create task=task-1"))
        } finally {
            System.setErr(original)
        }
    }

    @Test
    fun `a failed ack still keeps the delivered reply and the handler alive`() = runBlocking {
        val link = FakeLink().apply { ackFailures = 1 }
        val gateway = BackendGateway(link, contentKey, run = { "done" }, clock = { 1_000 }, newId = { "reply" })
        val stderr = ByteArrayOutputStream()
        val original = System.err
        System.setErr(PrintStream(stderr, true, StandardCharsets.UTF_8))
        try {
            gateway.attach()

            link.onTask!!.invoke(taskCreate(seal("""{"goal":"first"}"""), task = "task-1"))
            link.onTask!!.invoke(taskCreate(seal("""{"goal":"second"}"""), task = "task-2"))

            assertEquals(2, link.sent.size)
            assertEquals(1, link.acked.size)
            assertEquals("task-2", link.acked.single().task)
            assertTrue(stderr.toString(StandardCharsets.UTF_8).contains("task.ack task.create task=task-1"))
        } finally {
            System.setErr(original)
        }
    }

    @Test
    fun `runForever attaches the handler and starts the link`() = runTest {
        val link = FakeLink()
        val gateway = BackendGateway(link, contentKey, run = { "never" })
        val scope = this

        val job = launch { gateway.runForever(scope) }
        runCurrent()

        assertEquals(1, link.starts)
        assertTrue(link.onTask != null)
        assertTrue(link.onDiagnostic != null)

        job.cancel()
        runCurrent()
    }

    @Test
    fun `a relayed approval allow true completes the ask`() = runTest {
        val link = FakeLink()
        val gateway = BackendGateway(
            link = link,
            contentKey = contentKey,
            run = { "never" },
            deviceId = { "pc-1" },
            phoneId = { "phone-1" },
            clock = { 1_000 },
            newId = { "task-1" },
        )
        gateway.attach()

        val ask = async { gateway.askApproval(approvalBody(), timeoutMs = 5_000) }
        runCurrent()

        val sent = link.sent.single()
        assertEquals("task.needs_approval", sent.type)
        assertEquals("pc-1", sent.from)
        assertEquals("phone-1", sent.to)
        assertEquals("task-1", sent.task)
        assertEquals(1_000, sent.ts)
        assertEquals(approvalBody(), sent.body)

        // The server reassigns the task id (acceptance ack), then the phone answers.
        link.onReply!!.invoke(serverAck("srv-1"))
        link.onReply!!.invoke(approvalResult("srv-1", allow = true))
        assertTrue(ask.await())
        assertFalse(gateway.hasPendingApproval())
    }

    @Test
    fun `a relayed approval allow false completes the ask false`() = runTest {
        val link = FakeLink()
        val gateway = BackendGateway(link, contentKey, run = { "never" }, deviceId = { "pc-1" }, phoneId = { "phone-1" })
        gateway.attach()

        val ask = async { gateway.askApproval(approvalBody(), timeoutMs = 5_000) }
        runCurrent()

        link.onReply!!.invoke(serverAck("srv-1"))
        link.onReply!!.invoke(approvalResult("srv-1", allow = false))
        assertFalse(ask.await())
        assertFalse(gateway.hasPendingApproval())
    }

    @Test
    fun `a mismatched task id with no ack never completes the ask`() = runTest {
        val link = FakeLink()
        val gateway = BackendGateway(link, contentKey, run = { "never" }, deviceId = { "pc-1" }, phoneId = { "phone-1" })
        gateway.attach()

        val ask = async { gateway.askApproval(approvalBody(), timeoutMs = 100) }
        runCurrent()

        // No acceptance ack, so the result's id is never learned and must not be adopted.
        link.onReply!!.invoke(approvalResult("srv-9", allow = true))
        assertFalse(ask.await())
    }

    @Test
    fun `a missing task id with no ack never completes the ask`() = runTest {
        val link = FakeLink()
        val gateway = BackendGateway(link, contentKey, run = { "never" }, deviceId = { "pc-1" }, phoneId = { "phone-1" })
        gateway.attach()

        val ask = async { gateway.askApproval(approvalBody(), timeoutMs = 100) }
        runCurrent()

        link.onReply!!.invoke(
            BackendEnvelope(
                id = "r-null",
                type = "task.result",
                ts = 1,
                from = "phone-1",
                to = "pc-1",
                task = null,
                body = buildJsonObject { put("approval", buildJsonObject { put("allow", true) }) },
            ),
        )
        assertFalse(ask.await())
    }

    @Test
    fun `a result from a different device is ignored and the ask times out`() = runTest {
        val link = FakeLink()
        val gateway = BackendGateway(link, contentKey, run = { "never" }, deviceId = { "pc-1" }, phoneId = { "phone-1" })
        gateway.attach()

        val ask = async { gateway.askApproval(approvalBody(), timeoutMs = 100) }
        runCurrent()

        link.onReply!!.invoke(serverAck("srv-1"))
        link.onReply!!.invoke(
            result(
                "srv-1",
                buildJsonObject { put("approval", buildJsonObject { put("allow", true) }) },
                from = "other-device",
            ),
        )
        assertFalse(ask.await())
    }

    @Test
    fun `a late reply from a timed-out ask does not complete the next ask`() = runTest {
        val link = FakeLink()
        val gateway = BackendGateway(link, contentKey, run = { "never" }, deviceId = { "pc-1" }, phoneId = { "phone-1" })
        gateway.attach()

        // Ask A times out and clears the slot.
        val askA = async { gateway.askApproval(approvalBody(), timeoutMs = 100) }
        runCurrent()
        link.onReply!!.invoke(serverAck("srv-A"))
        assertFalse(askA.await())

        // Ask B starts fresh, with no ack yet.
        val askB = async { gateway.askApproval(approvalBody(), timeoutMs = 100) }
        runCurrent()

        // A's late result (srv-A) arrives during B: it must not complete B.
        link.onReply!!.invoke(approvalResult("srv-A", allow = true))
        runCurrent()
        assertFalse(askB.isCompleted, "a late result from a previous ask must not complete the next one")
        assertFalse(askB.await())
    }

    @Test
    fun `a timeout returns false and clears the pending entry`() = runTest {
        val link = FakeLink()
        val gateway = BackendGateway(link, contentKey, run = { "never" }, deviceId = { "pc-1" }, phoneId = { "phone-1" })
        gateway.attach()

        assertFalse(gateway.askApproval(approvalBody(), timeoutMs = 100))
        assertFalse(gateway.hasPendingApproval())
    }

    @Test
    fun `a progress or ack for the same task id does not complete the ask`() = runTest {
        val link = FakeLink()
        val gateway = BackendGateway(link, contentKey, run = { "never" }, deviceId = { "pc-1" }, phoneId = { "phone-1" })
        gateway.attach()

        val ask = async { gateway.askApproval(approvalBody(), timeoutMs = 5_000) }
        runCurrent()

        link.onReply!!.invoke(progressReply("srv-1"))
        link.onReply!!.invoke(ackReply("srv-1"))
        runCurrent()
        assertFalse(ask.isCompleted, "progress/ack must not complete the ask")

        // The server's acceptance ack remaps the id; a real answer then completes it.
        link.onReply!!.invoke(serverAck("srv-1"))
        link.onReply!!.invoke(approvalResult("srv-1", allow = true))
        assertTrue(ask.await())
    }

    @Test
    fun `a malformed approval body never completes the ask as allow`() = runTest {
        val link = FakeLink()
        val gateway = BackendGateway(link, contentKey, run = { "never" }, deviceId = { "pc-1" }, phoneId = { "phone-1" })
        gateway.attach()

        // approval missing: the ask must stay incomplete, then a valid deny still answers.
        val missing = async { gateway.askApproval(approvalBody(), timeoutMs = 5_000) }
        runCurrent()
        link.onReply!!.invoke(serverAck("srv-1"))
        link.onReply!!.invoke(result("srv-1", buildJsonObject { put("summary", "done") }))
        runCurrent()
        assertFalse(missing.isCompleted, "a result without approval must not complete the ask")
        link.onReply!!.invoke(approvalResult("srv-1", allow = false))
        assertFalse(missing.await())

        // allow not a boolean (a string)
        val stringy = async { gateway.askApproval(approvalBody(), timeoutMs = 5_000) }
        runCurrent()
        link.onReply!!.invoke(serverAck("srv-2"))
        link.onReply!!.invoke(result("srv-2", buildJsonObject { put("approval", buildJsonObject { put("allow", "true") }) }))
        runCurrent()
        assertFalse(stringy.isCompleted, "a non-boolean allow must not complete the ask")
        link.onReply!!.invoke(approvalResult("srv-2", allow = false))
        assertFalse(stringy.await())

        // allow not a boolean (a number)
        val numeric = async { gateway.askApproval(approvalBody(), timeoutMs = 5_000) }
        runCurrent()
        link.onReply!!.invoke(serverAck("srv-3"))
        link.onReply!!.invoke(result("srv-3", buildJsonObject { put("approval", buildJsonObject { put("allow", 1) }) }))
        runCurrent()
        assertFalse(numeric.isCompleted, "a numeric allow must not complete the ask")
        link.onReply!!.invoke(approvalResult("srv-3", allow = false))
        assertFalse(numeric.await())
    }

    @Test
    fun `a send failure returns false and leaves no pending entry`() = runTest {
        val link = FakeLink().apply { sendFailures = 1 }
        val gateway = BackendGateway(link, contentKey, run = { "never" }, deviceId = { "pc-1" }, phoneId = { "phone-1" })
        gateway.attach()

        assertFalse(gateway.askApproval(approvalBody(), timeoutMs = 100))
        assertTrue(link.sent.isEmpty())
        assertFalse(gateway.hasPendingApproval())
    }

    @Test
    fun `no phone returns false before sending`() = runTest {
        val link = FakeLink()
        val gateway = BackendGateway(link, contentKey, run = { "never" }, deviceId = { "pc-1" }, phoneId = { null })
        gateway.attach()

        assertFalse(gateway.askApproval(approvalBody(), timeoutMs = 100))
        assertTrue(link.sent.isEmpty())
        assertFalse(gateway.hasPendingApproval())
    }

    private fun approvalBody(): JsonObject = buildJsonObject {
        put("goal", "Pay the bill?")
        put(
            "approval",
            buildJsonObject {
                put("title", "Pay the bill?")
                put("body", "The bank app is open.")
                put("isPayment", true)
                put("action", buildJsonObject { put("kind", "payment.pay") })
            },
        )
    }

    private fun approvalResult(task: String, allow: Boolean): BackendEnvelope = result(
        task,
        buildJsonObject {
            put("approval", buildJsonObject { put("allow", allow) })
            put("summary", if (allow) "approved" else "denied")
        },
    )

    private fun progressReply(task: String): BackendEnvelope = BackendEnvelope(
        id = "r-$task",
        type = "task.progress",
        ts = 1,
        from = "phone-1",
        to = "pc-1",
        task = task,
        body = buildJsonObject { put("note", "working") },
    )

    private fun ackReply(task: String): BackendEnvelope = BackendEnvelope(
        id = "r-$task",
        type = "task.ack",
        ts = 1,
        from = "phone-1",
        to = "pc-1",
        task = task,
        body = buildJsonObject { put("state", "delivered") },
    )

    /** The server's acceptance ack: the reassigned id lives in the body, no envelope `task`. */
    private fun serverAck(serverTask: String): BackendEnvelope = BackendEnvelope(
        id = "ack-$serverTask",
        type = "task.ack",
        ts = 1,
        to = "pc-1",
        body = buildJsonObject {
            put("task", serverTask)
            put("state", "delivered")
            put("duplicate", false)
        },
    )

    private fun result(task: String, body: JsonObject, from: String = "phone-1"): BackendEnvelope = BackendEnvelope(
        id = "r-$task",
        type = "task.result",
        ts = 1,
        from = from,
        to = "pc-1",
        task = task,
        body = body,
    )

    private fun taskCreate(sealed: ByteArray, task: String = "task-1"): BackendEnvelope = BackendEnvelope(
        id = "m1",
        type = "task.create",
        ts = 1,
        trace = TRACE,
        from = "phone-1",
        to = "pc-1",
        task = task,
        body = buildJsonObject { put("sealed", base64Url(sealed)) },
    )

    private fun diag(type: String, task: String, body: JsonObject = JsonObject(emptyMap())): BackendEnvelope =
        BackendEnvelope(
            id = "m-$task",
            type = type,
            ts = 1,
            trace = TRACE,
            from = "server",
            to = "pc-1",
            task = task,
            body = body,
        )

    private fun adminAction(goal: String?, task: String = "task-1"): BackendEnvelope = BackendEnvelope(
        id = "m-$task",
        type = "admin.action",
        ts = 1,
        trace = TRACE,
        from = "server",
        to = "pc-1",
        task = task,
        body = if (goal == null) JsonObject(emptyMap()) else buildJsonObject { put("goal", goal) },
    )

    private fun seal(plaintext: String): ByteArray =
        PayloadCipher.seal(contentKey, plaintext.toByteArray(Charsets.UTF_8))

    private fun openText(reply: BackendEnvelope): String {
        val sealed = Base64.getUrlDecoder().decode(reply.body["sealed"]!!.jsonPrimitive.content)
        val plaintext = PayloadCipher.open(contentKey, sealed)
        return Json.parseToJsonElement(String(plaintext, Charsets.UTF_8))
            .jsonObject["text"]!!.jsonPrimitive.content
    }

    private fun base64Url(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private class FakeLink : BackendLink {
        private val _state = MutableStateFlow<BackendState>(BackendState.Disconnected)
        override val state: StateFlow<BackendState> = _state
        override var onTask: (suspend (BackendEnvelope) -> Unit)? = null
        override var onDiagnostic: (suspend (BackendEnvelope) -> Unit)? = null
        override var onApproval: (suspend (BackendEnvelope) -> Unit)? = null
        override var onReply: (suspend (BackendEnvelope) -> Unit)? = null
        val sent = mutableListOf<BackendEnvelope>()
        val acked = mutableListOf<BackendEnvelope>()
        var starts = 0
        var sendFailures = 0
        var ackFailures = 0

        override fun start(scope: CoroutineScope) {
            starts++
        }

        override suspend fun stop() = Unit

        override suspend fun send(frame: BackendEnvelope) {
            if (sendFailures > 0) {
                sendFailures--
                throw IllegalStateException("the gateway link is not open")
            }
            sent += frame
        }

        override suspend fun ack(task: BackendEnvelope) {
            if (ackFailures > 0) {
                ackFailures--
                throw IllegalStateException("the gateway link is not open")
            }
            acked += task
        }

        override suspend fun ping() = Unit
    }

    private companion object {
        const val TRACE = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01"
    }
}
