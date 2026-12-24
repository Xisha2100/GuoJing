package com.xisha.guojing.model

import java.util.UUID

private val invitationFormat = Regex("[A-Za-z0-9_-]{32,128}")

internal fun validInvitation(value: String): Boolean = invitationFormat.matches(value)

/** Installation secret and invitation are never displayed or logged. */
data class DeviceAccess(
    val installationId: UUID,
    val secret: String,
    val invitation: String?,
    val deviceId: UUID? = null,
    val expiresAt: String? = null,
    val certificate: String? = null,
    val activationPending: Boolean = false,
) {
    val authorization: String? get() = deviceId?.let { "Bearer $it.$secret" }
}

data class DeviceActivation(val deviceId: UUID, val expiresAt: String)
