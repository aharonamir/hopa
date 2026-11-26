package com.hopa.backend.tasks

import com.hopa.backend.auth.DeviceIdentity
import com.hopa.backend.admin.AdminActionSender
import com.hopa.backend.gateway.DeviceRegistry
import com.hopa.backend.harness.FakeDevice
import com.hopa.backend.harness.MapAuth
import com.hopa.backend.harness.MapDirectory
import com.hopa.backend.harness.bodyString
import com.hopa.backend.log.EventLog
import com.hopa.backend.module
import com.hopa.backend.protocol.Envelope
import com.hopa.backend.push.PushPort
import com.hopa.backend.trace.TraceRecorder
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TaskRoutingTest {
    private val identities = listOf(
        DeviceIdentity("dev-phone", "hh-1", "mem-1"),
        DeviceIdentity("dev-pc", "hh-1", "mem-1"),
        DeviceIdentity("dev-other", "hh-2", "mem-2"),
    )

    private fun config() = com.hopa.backend.ServerConfig(
        version = "0.1.0",
        auth = MapAuth(identities.associate { "tok-${it.deviceId}" to it }),
        devices = MapDirectory(identities.associateBy { it.deviceId }),
    )

    private fun hello(deviceId: String) = Envelope(
        v = 1,
        id = UUID.randomUUID().toString(),
        type = "device.hello",
        ts = 0,
        from = deviceId,
        body = buildJsonObject {
            put("platform", "android")
            put("name", "Pixel 9")
            put("appVersion", "0.1.0")
        },
    )

    private fun create(to: String, id: String = UUID.randomUUID().toString()) = Envelope(
        v = 1,
        id = id,
        type = "task.create",
        ts = 1,
        to = to,
        body = buildJsonObject { put("goal", "open the settings app") },
    )

    private fun needsApproval(to: String, id: String = UUID.randomUUID().toString()) = Envelope(
        v = 1,
        id = id,
        type = "task.needs_approval",
        ts = 1,
        to = to,
        body = buildJsonObject {
            put("goal", "approve the payment")
            put(
                "approval",
                buildJsonObject {
                    put("title", "Confirm payment")
                    put("isPayment", true)
                    put("action", buildJsonObject { put("kind", "payment.pay") })
                },
            )
        },
    )

    @Test
    fun `a task is delivered to the target and acked to the sender`() = testApplication {
        application { module(config()) }
        val http = createClient { install(WebSockets) }
        val phone = FakeDevice("dev-phone", "tok-dev-phone")
        val pc = FakeDevice("dev-pc", "tok-dev-pc")
        phone.connect(http)
        phone.send(hello("dev-phone"))
        phone.expect("device.hello.ack")
        pc.connect(http)
        pc.send(hello("dev-pc"))
        pc.expect("device.hello.ack")
        phone.expect("presence")

        val message = create("dev-pc")
        phone.send(message)

        val ack = phone.expect("task.ack")
        assertEquals("delivered", ack.bodyString("state"))
        assertEquals("false", ack.bodyString("duplicate"))

        val delivered = pc.expect("task.create")
        assertEquals(message.id, delivered.id)
        assertEquals(ack.bodyString("task"), delivered.task)
        assertEquals(message.body, delivered.body)
        assertEquals("dev-phone", delivered.from)
    }

    @Test
    fun `the same message id sent three times creates one task and one delivery`() = testApplication {
        application { module(config()) }
        val http = createClient { install(WebSockets) }
        val phone = FakeDevice("dev-phone", "tok-dev-phone")
        val pc = FakeDevice("dev-pc", "tok-dev-pc")
        phone.connect(http)
        phone.send(hello("dev-phone"))
        phone.expect("device.hello.ack")
        pc.connect(http)
        pc.send(hello("dev-pc"))
        pc.expect("device.hello.ack")
        phone.expect("presence")

        val message = create("dev-pc")
        phone.send(message)
        val first = phone.expect("task.ack")
        val taskId = first.bodyString("task")
        pc.expect("task.create")

        phone.send(message)
        val second = phone.expect("task.ack")
        phone.send(message)
        val third = phone.expect("task.ack")

        assertEquals(taskId, second.bodyString("task"))
        assertEquals(taskId, third.bodyString("task"))
        assertEquals("true", second.bodyString("duplicate"))
        pc.expectNothing("task.create")
    }

    @Test
    fun `a task already sent on the live socket is not delivered again by the hello catch-up`() =
        runBlocking {
            val phone = identities.first { it.deviceId == "dev-phone" }
            val pc = identities.first { it.deviceId == "dev-pc" }
            val registry = DeviceRegistry()
            val frames = Channel<String>(Channel.UNLIMITED)
            registry.join(DeviceRegistry.Session(pc, frames))
            val router = TaskRouter(
                store = InMemoryTaskStore(),
                registry = registry,
                devices = MapDirectory(mapOf("dev-pc" to pc)),
            )

            val routed = router.route(phone, create("dev-pc"))
            assertFalse((routed as RouteResult.Accepted).duplicate)
            assertNotNull(frames.tryReceive().getOrNull())

            // The hello catch-up runs after the hello ack, so on a slow runner
            // it can see the task `delivered` while the client already has the
            // frame: the same socket must not get a second task.create.
            router.deliverPending("dev-pc", "hh-1")
            assertNull(
                frames.tryReceive().getOrNull(),
                "the task was delivered twice on one socket",
            )
        }

    @Test
    fun `a target in another household is refused and never delivered`() = testApplication {
        application { module(config()) }
        val http = createClient { install(WebSockets) }
        val phone = FakeDevice("dev-phone", "tok-dev-phone")
        val other = FakeDevice("dev-other", "tok-dev-other")
        phone.connect(http)
        phone.send(hello("dev-phone"))
        phone.expect("device.hello.ack")
        other.connect(http)
        other.send(hello("dev-other"))
        other.expect("device.hello.ack")

        phone.send(create("dev-other"))

        assertEquals("E_TENANT", phone.expect("error").bodyString("code"))
        other.expectNothing("task.create")
    }

    @Test
    fun `a task for an offline device is queued and delivered on hello`() = testApplication {
        application { module(config()) }
        val http = createClient { install(WebSockets) }
        val phone = FakeDevice("dev-phone", "tok-dev-phone")
        val pc = FakeDevice("dev-pc", "tok-dev-pc")
        phone.connect(http)
        phone.send(hello("dev-phone"))
        phone.expect("device.hello.ack")

        phone.send(create("dev-pc"))
        val ack = phone.expect("task.ack")
        assertEquals("queued", ack.bodyString("state"))
        val taskId = ack.bodyString("task")

        pc.connect(http)
        pc.send(hello("dev-pc"))
        pc.expect("device.hello.ack")
        val delivered = pc.expect("task.create")
        assertEquals(taskId, delivered.task)
    }

    @Test
    fun `a task is redelivered until the target acks it`() = testApplication {
        application { module(config()) }
        val http = createClient { install(WebSockets) }
        val phone = FakeDevice("dev-phone", "tok-dev-phone")
        val pc = FakeDevice("dev-pc", "tok-dev-pc")
        phone.connect(http)
        phone.send(hello("dev-phone"))
        phone.expect("device.hello.ack")
        pc.connect(http)
        pc.send(hello("dev-pc"))
        pc.expect("device.hello.ack")
        phone.expect("presence")

        phone.send(create("dev-pc"))
        val taskId = phone.expect("task.ack").bodyString("task")
        assertEquals(taskId, pc.expect("task.create").task)

        // The PC drops before it can ack: the task must not be lost.
        pc.close()
        val again = FakeDevice("dev-pc", "tok-dev-pc")
        again.connect(http)
        again.send(hello("dev-pc"))
        again.expect("device.hello.ack")
        assertEquals(taskId, again.expect("task.create").task)

        again.send(
            Envelope(
                v = 1,
                id = UUID.randomUUID().toString(),
                type = "task.ack",
                ts = 2,
                to = "dev-phone",
                task = taskId,
                body = buildJsonObject { put("state", "delivered") },
            ),
        )
        // Wait for the relay: the ack must be processed before the socket closes.
        assertEquals(taskId, phone.expect("task.ack").task)
        again.close()

        val third = FakeDevice("dev-pc", "tok-dev-pc")
        third.connect(http)
        third.send(hello("dev-pc"))
        third.expect("device.hello.ack")
        third.expectNothing("task.create")
    }

    @Test
    fun `a late ack after a result leaves the task done`() = runBlocking {
        val phone = identities.first { it.deviceId == "dev-phone" }
        val pc = identities.first { it.deviceId == "dev-pc" }
        val store = InMemoryTaskStore()
        val router = TaskRouter(
            store = store,
            registry = DeviceRegistry(),
            devices = MapDirectory(mapOf("dev-pc" to pc)),
        )
        val created = router.route(phone, create("dev-pc")) as RouteResult.Accepted
        val taskId = created.task.id

        val result = router.route(
            pc,
            Envelope(
                v = 1,
                id = UUID.randomUUID().toString(),
                type = "task.result",
                ts = 2,
                to = "dev-phone",
                task = taskId,
                body = buildJsonObject { put("summary", "done") },
            ),
        )
        assertTrue(result is RouteResult.Accepted)
        assertEquals("done", store.find(taskId, "hh-1")!!.state)

        val lateAck = router.route(
            pc,
            Envelope(
                v = 1,
                id = UUID.randomUUID().toString(),
                type = "task.ack",
                ts = 3,
                to = "dev-phone",
                task = taskId,
                body = buildJsonObject { put("state", "delivered") },
            ),
        )
        assertTrue(lateAck is RouteResult.Accepted)
        assertEquals("done", store.find(taskId, "hh-1")!!.state)
    }

    @Test
    fun `a replayed task does not get a second queued copy`() = testApplication {
        application { module(config()) }
        val http = createClient { install(WebSockets) }
        val phone = FakeDevice("dev-phone", "tok-dev-phone")
        val pc = FakeDevice("dev-pc", "tok-dev-pc")
        phone.connect(http)
        phone.send(hello("dev-phone"))
        phone.expect("device.hello.ack")

        val message = create("dev-pc")
        phone.send(message)
        phone.send(message)
        val first = phone.expect("task.ack")
        val second = phone.expect("task.ack")
        assertEquals("true", second.bodyString("duplicate"))
        assertEquals(first.bodyString("task"), second.bodyString("task"))

        pc.connect(http)
        pc.send(hello("dev-pc"))
        pc.expect("device.hello.ack")
        pc.expect("task.create")
        pc.expectNothing("task.create")
    }

    @Test
    fun `an approval request reaches the phone and its decision returns to the pc`() = testApplication {
        application { module(config()) }
        val http = createClient { install(WebSockets) }
        val phone = FakeDevice("dev-phone", "tok-dev-phone")
        val pc = FakeDevice("dev-pc", "tok-dev-pc")
        phone.connect(http)
        phone.send(hello("dev-phone"))
        phone.expect("device.hello.ack")
        pc.connect(http)
        pc.send(hello("dev-pc"))
        pc.expect("device.hello.ack")
        phone.expect("presence")

        pc.send(needsApproval("dev-phone"))
        val ack = pc.expect("task.ack")
        val taskId = ack.bodyString("task")
        val request = phone.expect("task.needs_approval")
        assertEquals(taskId, request.task)
        assertEquals("approve the payment", request.bodyString("goal"))

        phone.send(
            Envelope(
                v = 1,
                id = UUID.randomUUID().toString(),
                type = "task.result",
                ts = 2,
                to = "dev-pc",
                task = taskId,
                body = buildJsonObject {
                    put("approval", buildJsonObject { put("allow", true) })
                    put("summary", "approved")
                },
            ),
        )

        val result = pc.expect("task.result")
        assertEquals(taskId, result.task)
        assertEquals("approved", result.bodyString("summary"))
    }

    // -- server-authored actions -------------------------------------------

    @Test
    fun `an admin action is accepted and audited with ids only`() = runBlocking {
        val target = identities.first { it.deviceId == "dev-pc" }
        val events = mutableListOf<Pair<String, Map<String, String>>>()
        val router = TaskRouter(
            store = InMemoryTaskStore(),
            registry = DeviceRegistry(),
            devices = MapDirectory(identities.associateBy { it.deviceId }),
            log = EventLog { name, fields -> events += name to fields },
        )

        val goal = "open Settings and tell me the build number"
        val result = router.createServerAction("admin-1", target, goal, UUID.randomUUID().toString())
        assertTrue(result is RouteResult.Accepted)
        val accepted = result as RouteResult.Accepted
        assertFalse(accepted.duplicate)
        assertEquals("admin.action", accepted.task.type)
        assertEquals(goal, accepted.task.body["goal"]!!.jsonPrimitive.content)
        assertEquals("queued", accepted.task.state)

        val audits = events.filter { it.first == "admin.action.send" }
        assertEquals(1, audits.size)
        val fields = audits.single().second
        assertEquals(setOf("admin_id", "household_id", "device_id", "task_id", "trace"), fields.keys)
        assertEquals("admin-1", fields["admin_id"])
        assertEquals(target.householdId, fields["household_id"])
        assertEquals(target.deviceId, fields["device_id"])
        assertEquals(accepted.task.id, fields["task_id"])
        assertFalse(fields.values.any { it.contains(goal) }, "the audit must never carry the goal")
    }

    @Test
    fun `a blank or oversized goal is refused`() = runBlocking {
        val target = identities.first { it.deviceId == "dev-pc" }
        val router = TaskRouter(
            store = InMemoryTaskStore(),
            registry = DeviceRegistry(),
            devices = MapDirectory(identities.associateBy { it.deviceId }),
        )

        val blank = router.createServerAction("admin-1", target, "   ", UUID.randomUUID().toString())
        assertTrue(blank is RouteResult.Refused)
        assertEquals("E_SCHEMA", (blank as RouteResult.Refused).error.code)

        val oversized = router.createServerAction("admin-1", target, "a".repeat(2_001), UUID.randomUUID().toString())
        assertTrue(oversized is RouteResult.Refused)
        assertEquals("E_SCHEMA", (oversized as RouteResult.Refused).error.code)

        val boundary = router.createServerAction("admin-1", target, "a".repeat(2_000), UUID.randomUUID().toString())
        assertTrue(boundary is RouteResult.Accepted)
    }

    @Test
    fun `a repeated action nonce returns the same task and writes no second row`() = runBlocking {
        val target = identities.first { it.deviceId == "dev-pc" }
        val store = InMemoryTaskStore()
        val router = TaskRouter(
            store = store,
            registry = DeviceRegistry(),
            devices = MapDirectory(identities.associateBy { it.deviceId }),
        )

        val nonce = UUID.randomUUID().toString()
        val first = router.createServerAction("admin-1", target, "goal one", nonce) as RouteResult.Accepted
        assertFalse(first.duplicate)
        val second = router.createServerAction("admin-1", target, "goal two", nonce) as RouteResult.Accepted
        assertTrue(second.duplicate)
        assertEquals(first.task.id, second.task.id)
        assertEquals(
            1,
            store.pendingFor(target.deviceId, target.householdId, System.currentTimeMillis()).size,
        )
    }

    @Test
    fun `a same-nonce create that loses the remember still returns the same task id`() = runBlocking {
        val target = identities.first { it.deviceId == "dev-pc" }
        val store = RacingStore()
        val router = TaskRouter(
            store = store,
            registry = DeviceRegistry(),
            devices = MapDirectory(identities.associateBy { it.deviceId }),
        )

        val nonce = UUID.randomUUID().toString()
        val first = router.createServerAction("admin-1", target, "goal one", nonce) as RouteResult.Accepted
        assertFalse(first.duplicate)

        // Simulate a concurrent create: the recall that pre-checks idempotency
        // ran before the first insert committed (sees nothing), then its own
        // remember lost the window. The router must recall again and return the
        // winning task instead of a 400 E_QUEUE.
        store.hideNextRecall = true
        val second = router.createServerAction("admin-1", target, "goal two", nonce) as RouteResult.Accepted
        assertTrue(second.duplicate)
        assertEquals(first.task.id, second.task.id)
    }

    @Test
    fun `the action sender enforces tenancy and writes no row`() {
        val events = mutableListOf<Pair<String, Map<String, String>>>()
        val sender = AdminActionSender(
            devices = MapDirectory(identities.associateBy { it.deviceId }),
            tasks = InMemoryTaskStore(),
            registry = DeviceRegistry(),
            log = EventLog { name, fields -> events += name to fields },
            push = PushPort.None,
            traces = TraceRecorder.None,
        )

        // dev-phone lives in hh-1; asking on behalf of hh-2 must refuse.
        val result = sender.send("admin-1", "dev-phone", "hh-2", "goal", UUID.randomUUID().toString())
        assertTrue(result is AdminActionSender.Result.Refused)
        val refused = result as AdminActionSender.Result.Refused
        assertEquals(HttpStatusCode.Forbidden, refused.status)
        assertEquals("E_TENANT", refused.code)
        assertTrue(events.none { it.first == "admin.action.send" }, "no row may be written")
    }
}

/**
 * A store that lets a test replay the same-nonce race: one `recall` can be told
 * to hide the committed row (the pre-check running before the winner's insert),
 * after which the loser's `remember` returns false and the router must recall
 * again to find the winner's task.
 */
private class RacingStore : TaskStore {
    private val inner = InMemoryTaskStore()

    /** When true, the next [recall] returns null to mimic a recall racing the insert. */
    var hideNextRecall = false

    override fun remember(householdId: String, messageId: String, task: TaskRecord): Boolean =
        inner.remember(householdId, messageId, task)

    override fun recall(householdId: String, messageId: String): TaskRecord? {
        if (hideNextRecall) {
            hideNextRecall = false
            return null
        }
        return inner.recall(householdId, messageId)
    }

    override fun find(taskId: String, householdId: String): TaskRecord? = inner.find(taskId, householdId)

    override fun update(task: TaskRecord) = inner.update(task)

    override fun pendingFor(deviceId: String, householdId: String, now: Long): List<TaskRecord> =
        inner.pendingFor(deviceId, householdId, now)

    override fun markDelivered(taskId: String, householdId: String) = inner.markDelivered(taskId, householdId)

    override fun event(taskId: String, householdId: String, kind: String, body: JsonObject, at: Long) =
        inner.event(taskId, householdId, kind, body, at)
}
