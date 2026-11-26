package com.hopa.sidecar.backend

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * The phone resolver against a loopback server: candidates are the online peers
 * the server also lists as `android`, first by name then id. No network, and no
 * assertion touches a token or a body.
 */
class PhoneDirectoryTest {
    @Test
    fun `a phone in peers is found`() {
        withServer(okJson(listOf(device("phone-1", "android", "Pixel"), device("pc-1", "windows", "Studio")))) { server ->
            val id = runBlocking {
                PhoneDirectory(http = OkHttpClient()).phoneId(server.gatewayUrl(), "token", listOf("phone-1", "pc-1"))
            }
            assertEquals("phone-1", id)
        }
    }

    @Test
    fun `a PC-only peer list returns null`() {
        withServer(okJson(listOf(device("pc-1", "windows", "Studio")))) { server ->
            val id = runBlocking {
                PhoneDirectory(http = OkHttpClient()).phoneId(server.gatewayUrl(), "token", listOf("pc-1"))
            }
            assertNull(id)
        }
    }

    @Test
    fun `an android device outside peers is ignored`() {
        withServer(okJson(listOf(device("phone-1", "android", "Pixel"), device("pc-1", "windows", "Studio")))) { server ->
            val id = runBlocking {
                PhoneDirectory(http = OkHttpClient()).phoneId(server.gatewayUrl(), "token", listOf("pc-1"))
            }
            assertNull(id)
        }
    }

    @Test
    fun `a 500 returns null`() {
        withServer(MockResponse().setResponseCode(500)) { server ->
            val id = runBlocking {
                PhoneDirectory(http = OkHttpClient()).phoneId(server.gatewayUrl(), "token", listOf("phone-1"))
            }
            assertNull(id)
        }
    }

    @Test
    fun `two phones resolve deterministically by name`() {
        withServer(
            okJson(
                listOf(
                    device("phone-z", "android", "Zulu"),
                    device("phone-b", "android", "Alpha"),
                    device("phone-a", "android", "Alpha"),
                ),
            ),
        ) { server ->
            // Peers listed with the largest name first; name ordering wins, and
            // the equal names are tie-broken by id ("phone-a" < "phone-b").
            val id = runBlocking {
                PhoneDirectory(http = OkHttpClient()).phoneId(
                    server.gatewayUrl(),
                    "token",
                    listOf("phone-z", "phone-b", "phone-a"),
                )
            }
            assertEquals("phone-a", id)
        }
    }

    private fun withServer(response: MockResponse, block: (MockWebServer) -> Unit) {
        val server = MockWebServer()
        server.enqueue(response)
        server.start()
        try {
            block(server)
        } finally {
            server.shutdown()
        }
    }

    private fun MockWebServer.gatewayUrl(): String = "ws://${hostName}:${port}/v1/gateway"

    private fun okJson(devices: List<JsonObject>) = MockResponse().setResponseCode(200)
        .setBody(buildJsonArray { devices.forEach { add(it) } }.toString())

    private fun device(id: String, platform: String, name: String): JsonObject = buildJsonObject {
        put("id", id)
        put("platform", platform)
        put("name", name)
    }
}
