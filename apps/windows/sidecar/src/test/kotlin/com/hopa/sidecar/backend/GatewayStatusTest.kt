package com.hopa.sidecar.backend

import com.hopa.backend.link.BackendState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The pure status computation, no socket involved. */
class GatewayStatusTest {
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
    fun `paired and live with a phone fills every field`() {
        val status = gatewayStatus(session, BackendState.Live("pc-1", 0, listOf("phone-1")), "phone-1")

        assertTrue(status.paired)
        assertEquals("pc-1", status.deviceId)
        assertEquals("h1", status.householdId)
        assertTrue(status.online)
        assertTrue(status.phoneOnline)
        assertEquals("phone-1", status.phoneDeviceId)
    }

    @Test
    fun `no session is not paired`() {
        val status = gatewayStatus(null, BackendState.Live("pc-1", 0, emptyList()), null)

        assertFalse(status.paired)
        assertNull(status.deviceId)
        assertNull(status.householdId)
    }

    @Test
    fun `live with no phone peer is offline to the phone`() {
        val status = gatewayStatus(session, BackendState.Live("pc-1", 0, emptyList()), null)

        assertTrue(status.online)
        assertFalse(status.phoneOnline)
        assertNull(status.phoneDeviceId)
    }

    @Test
    fun `disconnect drops online but keeps paired`() {
        val status = gatewayStatus(session, BackendState.Failed("closed", false), null)

        assertTrue(status.paired)
        assertEquals("pc-1", status.deviceId)
        assertFalse(status.online)
        assertFalse(status.phoneOnline)
    }
}
