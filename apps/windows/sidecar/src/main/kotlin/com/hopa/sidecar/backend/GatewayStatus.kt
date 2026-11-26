package com.hopa.sidecar.backend

import com.hopa.backend.link.BackendState

/**
 * What the engine reports about its own gateway. Identifiers only — never a
 * token, a key or a link.
 *
 * `paired` means a session is stored and the gateway was started; `online`
 * means the link is [BackendState.Live]; `phoneOnline` means a phone id
 * resolved. These stay true after a disconnect while the session persists.
 */
data class GatewayStatus(
    val paired: Boolean,
    val deviceId: String?,
    val householdId: String?,
    val online: Boolean,
    val phoneOnline: Boolean,
    val phoneDeviceId: String?,
)

/**
 * The pure computation behind `backend.status`, so it is testable without a
 * socket. A null [session] means nothing was paired; [phoneDeviceId] null means
 * no phone resolved.
 */
internal fun gatewayStatus(
    session: BackendSession?,
    state: BackendState,
    phoneDeviceId: String?,
): GatewayStatus = GatewayStatus(
    paired = session != null,
    deviceId = session?.deviceId,
    householdId = session?.householdId,
    online = state is BackendState.Live,
    phoneOnline = phoneDeviceId != null,
    phoneDeviceId = phoneDeviceId,
)
