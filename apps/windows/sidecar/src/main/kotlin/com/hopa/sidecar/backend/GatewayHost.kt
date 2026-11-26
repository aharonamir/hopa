package com.hopa.sidecar.backend

import com.hopa.backend.link.BackendClient
import com.hopa.backend.link.BackendLink
import com.hopa.backend.link.BackendState
import com.hopa.backend.pairing.BackendCredentials
import com.hopa.backend.pairing.BackendPairing
import com.hopa.sidecar.protocol.Protocol
import com.hopa.sidecar.protocol.Stdio
import com.hopa.sidecar.store.ChatStore
import com.hopa.sidecar.store.RecordStore
import com.hopa.sidecar.turn.RuntimeConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The one gateway operation the pairing flow needs. [GatewayHost] is the real
 * implementation; tests inject a stub so a pairing never touches the network.
 */
internal fun interface GatewayStarter {
    fun start(session: BackendSession, contentKey: ByteArray)

    /** The engine's view for a `backend.status` request; a stub reports nothing. */
    suspend fun status(): GatewayStatus = GatewayStatus(
        paired = false,
        deviceId = null,
        householdId = null,
        online = false,
        phoneOnline = false,
        phoneDeviceId = null,
    )
}

/**
 * Builds and starts the gateway from a stored session.
 *
 * Both the boot path and the `backend.pair` command go through this one helper,
 * so refresh, diag state and the turn adapter cannot drift between them. It now
 * also owns the gateway flags: a collector on the link's [BackendLink.state]
 * resolves the phone and writes [RuntimeConfig.setGatewayState] on every change,
 * so the engine — not the window — reports pairing and phone presence.
 */
internal class GatewayHost(
    private val io: Stdio,
    private val store: ChatStore,
    private val records: RecordStore,
    private val sessionStore: BackendSessionStore,
    private val runner: EngineTaskRunner,
    private val scope: CoroutineScope,
    private val config: RuntimeConfig,
    private val phones: PhoneDirectory,
    private val onStatus: (JsonObject) -> Unit = {},
) : GatewayStarter {
    private var current: CoroutineScope? = null

    /** The session [start] was given; null until then, so `paired` stays false. */
    @Volatile
    private var activeSession: BackendSession? = null

    /** The link [start] built; null until then. */
    @Volatile
    private var activeLink: BackendLink? = null

    /** The latest credentials, so phone resolution follows a token rotation. */
    @Volatile
    private var activeCredentials: BackendCredentials? = null

    @Synchronized
    override fun start(session: BackendSession, contentKey: ByteArray) {
        require(contentKey.size == CONTENT_KEY_BYTES) { "content key must be $CONTENT_KEY_BYTES bytes" }
        current?.cancel()
        activeSession = session
        var credentials = BackendCredentials(
            deviceId = session.deviceId,
            householdId = session.householdId,
            accessToken = session.accessToken,
            refreshToken = session.refreshToken,
            expiresAt = session.expiresAt,
            gatewayUrl = session.gatewayUrl,
        )
        activeCredentials = credentials
        val pairing = BackendPairing(session.gatewayUrl)
        val link: BackendLink = BackendClient(
            credentials = { credentials },
            pushToken = { null },
            refresh = {
                // A refresh rotates the token pair but not the identity, so the
                // stored device and household are copied back in. An unreachable
                // backend is left as a throw for the client's own backoff; only
                // a successful rotation is persisted.
                val refreshed = pairing.refresh(credentials.refreshToken)
                credentials = refreshed.copy(
                    deviceId = session.deviceId,
                    householdId = session.householdId,
                    gatewayUrl = session.gatewayUrl,
                )
                activeCredentials = credentials
                runCatching {
                    sessionStore.save(
                        session.copy(
                            accessToken = refreshed.accessToken,
                            refreshToken = refreshed.refreshToken,
                            expiresAt = refreshed.expiresAt,
                        ),
                    )
                }.onFailure { failed ->
                    io.log(
                        "backend session could not be saved (${failed.javaClass.simpleName}); " +
                            "reconnecting with memory only",
                    )
                }
                credentials
            },
            deviceName = "Windows PC",
            appVersion = Protocol.VERSION.toString(),
        )
        activeLink = link
        val gateway = BackendGateway(
            link = link,
            contentKey = contentKey,
            run = runner::run,
            onDiagState = {
                buildJsonObject {
                    put("appVersion", Protocol.VERSION.toString())
                    put("conversations", store.list(includeArchived = true).size)
                    put("runs", records.count())
                }
            },
        )
        // A fresh supervisor per start: stopping one gateway must not cancel the
        // scope the next one runs in. The state collector lives in the same
        // scope, so replacing a link also stops the old one reporting.
        val live = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        current = live
        live.launch {
            collectGatewayState(
                states = link.state,
                session = session,
                resolvePhone = { peers ->
                    val current = activeCredentials
                    if (current == null) null else phones.phoneId(current.gatewayUrl, current.accessToken, peers)
                },
                config = config,
                onStatus = onStatus,
            )
        }
        live.launch { gateway.runForever(live) }
    }

    /** The current status for a `backend.status` request; resolves the phone on demand. */
    override suspend fun status(): GatewayStatus {
        val session = activeSession
        val link = activeLink
        val state = link?.state?.value ?: BackendState.Disconnected
        val credentials = activeCredentials
        val phoneId = if (state is BackendState.Live && session != null && credentials != null) {
            phones.phoneId(credentials.gatewayUrl, credentials.accessToken, state.peers)
        } else {
            null
        }
        return gatewayStatus(session, state, phoneId)
    }

    private companion object {
        const val CONTENT_KEY_BYTES = 32
    }
}

/**
 * Follows the link's [StateFlow], resolving the phone on `Live` and writing the
 * gateway flags and a `backend.status` event on every change. `paired` is always
 * true here: this collector only runs once a session was stored and the gateway
 * started, and a disconnect must not un-pair it.
 */
internal suspend fun collectGatewayState(
    states: StateFlow<BackendState>,
    session: BackendSession,
    resolvePhone: suspend (peers: List<String>) -> String?,
    config: RuntimeConfig,
    onStatus: (JsonObject) -> Unit,
) {
    states.collect { state ->
        val phoneId = if (state is BackendState.Live) resolvePhone(state.peers) else null
        config.setGatewayState(paired = true, phoneOnline = phoneId != null)
        onStatus(Protocol.backendStatus(status = gatewayStatus(session, state, phoneId)))
    }
}
