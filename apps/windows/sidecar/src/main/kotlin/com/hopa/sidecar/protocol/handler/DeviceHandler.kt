package com.hopa.sidecar.protocol.handler

import com.hopa.sidecar.device.HostDevice
import com.hopa.sidecar.protocol.Protocol.text
import com.hopa.sidecar.protocol.Stdio
import kotlinx.serialization.json.JsonObject

/**
 * The device answers a question the engine asked (`device.result`). Gateway
 * pairing and phone presence are owned by the engine now, so this handler no
 * longer accepts the window's `gateway.state`.
 */
internal class DeviceHandler(
    private val io: Stdio,
    private val device: HostDevice,
) : MessageHandler {
    override fun handle(type: String, message: JsonObject): Boolean {
        when (type) {
            "device.result" -> device.resolve(message.text("id"), message)

            else -> {
                io.log("unknown device message: $type")
                return false
            }
        }
        return true
    }
}
