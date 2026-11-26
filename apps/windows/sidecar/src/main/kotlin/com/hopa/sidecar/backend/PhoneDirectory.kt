package com.hopa.sidecar.backend

import com.hopa.backend.pairing.BackendUrls
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Resolves which household device is the phone.
 *
 * `GET /v1/devices` lists the household's devices; the online devices are the
 * gateway's `peers`. The phone is the online device whose `platform` is
 * `android`, first by `name` and tie-broken by `id`. This lookup is sidecar-only:
 * the core has no client for it and no backend route is added.
 *
 * Nothing here throws into the caller, and nothing here logs a token or a body.
 */
class PhoneDirectory(
    private val http: OkHttpClient = defaultHttp(),
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    suspend fun phoneId(gatewayUrl: String, accessToken: String, peers: List<String>): String? {
        if (peers.isEmpty()) return null
        return withContext(dispatcher) {
            val request = Request.Builder()
                .url("${BackendUrls.httpBase(gatewayUrl)}/v1/devices")
                .header("Authorization", "Bearer $accessToken")
                .build()
            val devices = runCatching {
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val body = response.body?.string() ?: return@use null
                    parse(body)
                }
            }.getOrNull()
            resolve(devices, peers)
        }
    }

    /** The online peers that the server also lists as android. */
    private fun resolve(devices: List<Device>?, peers: List<String>): String? {
        if (devices == null) return null
        val byId = devices.associateBy { it.id }
        return peers.asSequence()
            .mapNotNull { byId[it] }
            .filter { it.platform == "android" }
            .minWithOrNull(compareBy({ it.name }, { it.id }))
            ?.id
    }

    /** Null on a malformed body; an id or platform that is not a string fails closed. */
    private fun parse(body: String): List<Device>? = runCatching {
        json.parseToJsonElement(body).jsonArray.map { element ->
            val entry = element as JsonObject
            val id = entry["id"]?.jsonPrimitive?.contentOrNull ?: error("device without id")
            val platform = entry["platform"]?.jsonPrimitive?.contentOrNull ?: error("device without platform")
            Device(id, platform, entry["name"]?.jsonPrimitive?.contentOrNull.orEmpty())
        }
    }.getOrNull()

    private data class Device(val id: String, val platform: String, val name: String)

    private companion object {
        val json = Json { ignoreUnknownKeys = true }

        fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
