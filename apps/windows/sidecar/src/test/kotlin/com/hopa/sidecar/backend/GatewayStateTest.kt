package com.hopa.sidecar.backend

import com.hopa.backend.link.BackendState
import com.hopa.sidecar.protocol.Protocol.text
import com.hopa.sidecar.protocol.Protocol.type
import com.hopa.sidecar.turn.RuntimeConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The state collector that owns the gateway flags: a fake [MutableStateFlow]
 * drives the same transitions the real link reports, and the fake phone
 * resolver stands in for the HTTP call.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GatewayStateTest {
    private val session = BackendSession(
        deviceId = "pc-1",
        householdId = "h1",
        accessToken = "a",
        refreshToken = "r",
        expiresAt = "t",
        gatewayUrl = "wss://example.test/v1/gateway",
        contentKeyBase64 = "k",
        privateKeyBase64 = "p",
    )

    @Test
    fun `the config flags and status events follow the link state`() = runTest {
        val states = MutableStateFlow<BackendState>(BackendState.Disconnected)
        val config = RuntimeConfig()
        val emitted = mutableListOf<JsonObject>()

        val job = launch {
            collectGatewayState(
                states = states,
                session = session,
                resolvePhone = { peers -> peers.firstOrNull() },
                config = config,
                onStatus = { emitted += it },
            )
        }
        runCurrent()

        // Start: paired, not yet online, and an event already went out.
        assertTrue(config.gatewayPaired)
        assertFalse(config.gatewayPhoneOnline)
        assertEquals(1, emitted.size)

        states.value = BackendState.Live("pc-1", 0, listOf("phone-1"))
        runCurrent()
        assertTrue(config.gatewayPhoneOnline)
        assertEquals(2, emitted.size)
        val live = emitted.last()
        assertEquals("backend.status", live.type())
        assertEquals("true", live.text("online"))
        assertEquals("true", live.text("phoneOnline"))
        assertEquals("phone-1", live.text("phoneDeviceId"))

        states.value = BackendState.Failed("closed", false)
        runCurrent()
        assertTrue(config.gatewayPaired, "a disconnect must not un-pair the gateway")
        assertFalse(config.gatewayPhoneOnline)
        assertEquals(3, emitted.size)
        assertEquals("false", emitted.last().text("online"))

        job.cancel()
        runCurrent()
    }
}
