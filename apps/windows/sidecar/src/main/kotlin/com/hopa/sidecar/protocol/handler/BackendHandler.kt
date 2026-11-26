package com.hopa.sidecar.protocol.handler

import com.hopa.sidecar.PairingGate
import com.hopa.sidecar.backend.BackendAdmission
import com.hopa.sidecar.backend.BackendSessionStore
import com.hopa.sidecar.backend.GatewayStarter
import com.hopa.sidecar.backend.QrPayload
import com.hopa.sidecar.backend.backendContentKey
import com.hopa.sidecar.protocol.Protocol
import com.hopa.sidecar.protocol.Protocol.long
import com.hopa.sidecar.protocol.Protocol.text
import com.hopa.sidecar.protocol.Stdio
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

/**
 * Pairing this PC with the gateway.
 *
 * `backend.pair` replies immediately with whether the admission was accepted,
 * then runs the (up to five-minute) admission on the backend scope; the QR and
 * the outcome arrive as `backend.qr` and `backend.pair.result` events. A
 * `backend.pair.cancel` cancels the running admission. Only one admission runs
 * at a time: a second command while the first is unresolved is refused
 * immediately, so two sessions are never minted and the store is never written
 * twice.
 */
internal class BackendHandler(
    private val io: Stdio,
    private val dataDir: Path,
    private val sessionStore: BackendSessionStore,
    private val gateways: GatewayStarter,
    private val scope: CoroutineScope,
    private val pairingGate: PairingGate = PairingGate(),
    private val admissionFor: (sink: (QrPayload) -> Unit) -> BackendAdmission =
        { sink -> BackendAdmission(dataDir, qr = sink, out = {}) },
) : MessageHandler {
    /**
     * The running admission, if any. An [AtomicReference] so a finishing or
     * cancelled admission can only clear its own job (compare-and-set by
     * identity) and can never null a newer one.
     */
    private val job = AtomicReference<Job?>(null)

    override fun handle(type: String, message: JsonObject): Boolean = when (type) {
        "backend.pair" -> handlePair(message)
        "backend.pair.cancel" -> handleCancel(message)
        "backend.status" -> handleStatus(message)
        "gateway.approval.ask" -> handleApprovalAsk(message)
        else -> false
    }

    /**
     * Asks the phone to approve one step. Runs on the backend scope so the
     * (up to a couple of minutes) wait never blocks the stdin loop; the reply
     * carries the phone's answer, or `allow:false, reason:"no-phone"` when there
     * is no phone to ask. `timeoutMs` is clamped to [MIN_TIMEOUT_MS,
     * MAX_TIMEOUT_MS] so a stray value cannot hang or race the loop.
     */
    private fun handleApprovalAsk(message: JsonObject): Boolean {
        val id = message.text("id")
        val request = message["request"] as? JsonObject ?: JsonObject(emptyMap())
        val timeoutMs = clampTimeout(message.long("timeoutMs"))
        scope.launch {
            val allow = gateways.askApproval(request, timeoutMs)
            if (allow == null) {
                io.send(Protocol.gatewayApprovalAsk(id, allow = false, reason = "no-phone"))
            } else {
                io.send(Protocol.gatewayApprovalAsk(id, allow = allow))
            }
        }
        return true
    }

    private fun clampTimeout(raw: Long?): Long = when {
        raw == null -> DEFAULT_APPROVAL_TIMEOUT_MS
        raw < MIN_TIMEOUT_MS -> MIN_TIMEOUT_MS
        raw > MAX_TIMEOUT_MS -> MAX_TIMEOUT_MS
        else -> raw
    }

    private fun handleStatus(message: JsonObject): Boolean {
        val id = message.text("id")
        // `status()` may do an HTTP call; never block the stdin loop on it.
        scope.launch {
            io.send(Protocol.backendStatus(id = id, status = gateways.status()))
        }
        return true
    }

    private fun handlePair(message: JsonObject): Boolean {
        val id = message.text("id")
        val url = message.text("url").trim()
        val name = message.text("name").trim().ifBlank { "Windows PC" }
        if (!pairingGate.tryStart()) {
            io.send(Protocol.backendPair(id, accepted = false, error = "already pairing"))
            return true
        }
        if (url.isBlank()) {
            io.send(Protocol.backendPair(id, accepted = false, error = "IllegalArgumentException"))
            pairingGate.finish()
            return true
        }
        io.send(Protocol.backendPair(id, accepted = true))
        job.set(
            scope.launch {
                try {
                    admissionFor { payload -> io.send(Protocol.backendQr(payload)) }.admit(url, name)
                    val saved = sessionStore.load()
                        ?: throw IllegalStateException("admission did not store a session")
                    val key = backendContentKey(saved)
                        ?: throw IllegalStateException("admission stored an invalid content key")
                    gateways.start(saved, key)
                    io.send(
                        Protocol.backendPairResult(
                            ok = true,
                            deviceId = saved.deviceId,
                            householdId = saved.householdId,
                        ),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failed: Exception) {
                    io.log("backend pairing failed (${failed.javaClass.simpleName})")
                    io.send(Protocol.backendPairResult(ok = false, error = failed.javaClass.simpleName))
                } finally {
                    // Only release the gate if this admission still owns it: a
                    // cancelled admission that was superseded must not free a
                    // newer one's gate.
                    if (job.compareAndSet(coroutineContext[Job], null)) {
                        pairingGate.finish()
                    }
                }
            },
        )
        return true
    }

    private fun handleCancel(message: JsonObject): Boolean {
        val id = message.text("id")
        val running = job.getAndSet(null)
        val hadJob = running != null
        running?.cancel()
        pairingGate.finish()
        io.send(Protocol.backendPairCancelled(id, cancelled = hadJob))
        return true
    }

    private companion object {
        /** The window waits 100 s for the phone; a missing timeout keeps that. */
        const val DEFAULT_APPROVAL_TIMEOUT_MS = 100_000L
        const val MIN_TIMEOUT_MS = 1_000L
        const val MAX_TIMEOUT_MS = 120_000L
    }
}
