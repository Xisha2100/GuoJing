package com.xisha.guojing.session

import com.xisha.guojing.model.DeviceAccess
import java.util.UUID

/** Safe for the maintenance screen. No keys, invitations or bearer credentials. */
data class PairingInfo(
    val installationId: UUID,
    val fingerprint: String,
    val certificateExpiresAt: String? = null,
    val renewSoon: Boolean = false,
)

data class PairingRequest(val info: PairingInfo, val csr: String)

/** All operations are local to this installation. */
interface DevicePairing {
    suspend fun request(access: DeviceAccess): PairingRequest
    suspend fun check(access: DeviceAccess): PairingInfo
    fun discardConnections()
}

interface PairingDocuments {
    suspend fun writeRequest(destination: String, csr: String)
    suspend fun readCertificate(source: String): String
}
