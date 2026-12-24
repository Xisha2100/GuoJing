package com.xisha.guojing.data

import android.util.Base64
import com.xisha.guojing.model.DeviceAccess
import com.xisha.guojing.model.DeviceActivation
import com.xisha.guojing.session.DeviceAccessStore
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.Callback
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import android.util.Base64OutputStream
import com.xisha.guojing.model.AgentRunAccepted
import com.xisha.guojing.model.AgentRunSnapshot
import com.xisha.guojing.model.AgentSessionHandle
import com.xisha.guojing.model.CapturedScreen
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okio.BufferedSink

interface AgentRepository {
    suspend fun activate(access: DeviceAccess): DeviceActivation

    suspend fun checkSession(session: AgentSessionHandle)

    suspend fun getTurn(session: AgentSessionHandle, clientTurnId: UUID): AgentRunSnapshot

    suspend fun createSession(
        clientSessionId: UUID,
        goal: String,
        targetPackage: String,
    ): AgentSessionHandle

    suspend fun createRun(
        session: AgentSessionHandle,
        clientTurnId: UUID,
        screenshot: CapturedScreen,
    ): AgentRunAccepted

    suspend fun getRun(runId: UUID, accessToken: String): AgentRunSnapshot

    fun observeRun(
        eventsEndpoint: String,
        accessToken: String,
    ): Flow<AgentRunSnapshot>

    suspend fun cancelRun(runId: UUID, accessToken: String)

    suspend fun closeSession(sessionId: UUID, accessToken: String)
}

class AgentHttpException(val statusCode: Int, val code: String? = null) : IOException("Agent request failed")

internal class HttpAgentRepository(
    baseUrl: String,
    private val deviceStore: DeviceAccessStore,
    private val transport: FamilyTransport,
) : AgentRepository {
    private val baseUrl = (baseUrl.trimEnd('/') + "/").toHttpUrl().also {
        require(it.isHttps && it.username.isEmpty() && it.password.isEmpty() &&
            it.encodedPath == "/" && it.query == null && it.fragment == null)
    }

    override suspend fun checkSession(session: AgentSessionHandle) {
        val request = Request.Builder()
            .url(resolve("api/v1/agent/sessions/${session.sessionId}"))
            .agentToken(session.accessToken).head().build()
        executeText(request, requiredStatus = 204)
    }

    override suspend fun activate(access: DeviceAccess): DeviceActivation {
        val body = buildJsonObject {
            put("schema_version", "1.0")
            put("invitation_code", requireNotNull(access.invitation))
            put("installation_id", access.installationId.toString())
            put("device_secret", access.secret)
        }
        val request = Request.Builder().url(resolve("api/v1/devices/activate"))
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE)).build()
        val root = Json.parseToJsonElement(executeText(request, activation = access)).jsonObject
        require(root.getValue("schema_version").jsonPrimitive.content == "1.0")
        require(root.getValue("status").jsonPrimitive.content == "active")
        return DeviceActivation(
            UUID.fromString(root.getValue("device_id").jsonPrimitive.content),
            root.getValue("expires_at").jsonPrimitive.content,
        )
    }

    override suspend fun getTurn(session: AgentSessionHandle, clientTurnId: UUID): AgentRunSnapshot {
        val request = Request.Builder()
            .url(resolve("api/v1/agent/sessions/${session.sessionId}/turns/$clientTurnId"))
            .agentToken(session.accessToken).get().build()
        return AgentProtocol.parseRun(executeText(request))
    }

    override suspend fun createSession(
        clientSessionId: UUID,
        goal: String,
        targetPackage: String,
    ): AgentSessionHandle {
        val body = AgentProtocol.createSessionBody(clientSessionId, goal, targetPackage)
        val request = Request.Builder()
            .url(resolve("api/v1/agent/sessions"))
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .header("Accept", "application/json")
            .build()
        return AgentProtocol.parseSession(executeText(request))
    }

    override suspend fun createRun(
        session: AgentSessionHandle,
        clientTurnId: UUID,
        screenshot: CapturedScreen,
    ): AgentRunAccepted {
        val request = Request.Builder()
            .url(resolve("api/v1/agent/sessions/${session.sessionId}/runs"))
            .post(ScreenshotRunRequestBody(clientTurnId, screenshot))
            .agentToken(session.accessToken)
            .header("Accept", "application/json")
            .build()
        return AgentProtocol.parseRunAccepted(executeText(request))
    }

    override suspend fun getRun(runId: UUID, accessToken: String): AgentRunSnapshot {
        val request = Request.Builder()
            .url(resolve("api/v1/agent/runs/$runId"))
            .get()
            .agentToken(accessToken)
            .header("Accept", "application/json")
            .build()
        return AgentProtocol.parseRun(executeText(request))
    }

    override fun observeRun(
        eventsEndpoint: String,
        accessToken: String,
    ): Flow<AgentRunSnapshot> = callbackFlow {
        val request = Request.Builder()
            .url(resolve(eventsEndpoint))
            .get()
            .agentToken(accessToken)
            .header("Accept", "text/event-stream")
            .build()
        val access = deviceAccess()
        val source = transport.connect(access).events.newEventSource(
            authorized(request, access),
            object : EventSourceListener() {
                override fun onEvent(
                    eventSource: EventSource,
                    id: String?,
                    type: String?,
                    data: String,
                ) {
                    try {
                        val snapshot = AgentProtocol.parseRun(data)
                        trySend(snapshot)
                        if (snapshot.status.isTerminal) close()
                    } catch (error: Exception) {
                        close(error)
                        eventSource.cancel()
                    }
                }

                override fun onClosed(eventSource: EventSource) {
                    close()
                }

                override fun onFailure(
                    eventSource: EventSource,
                    throwable: Throwable?,
                    response: Response?,
                ) {
                    close(
                        response?.let { httpError(it) }
                            ?: throwable
                            ?: IOException("Agent event stream failed"),
                    )
                }
            },
        )
        awaitClose { source.cancel() }
    }

    override suspend fun cancelRun(runId: UUID, accessToken: String) {
        executeEmpty(
            Request.Builder()
                .url(resolve("api/v1/agent/runs/$runId"))
                .delete()
                .agentToken(accessToken)
                .build(),
        )
    }

    override suspend fun closeSession(sessionId: UUID, accessToken: String) {
        executeEmpty(
            Request.Builder()
                .url(resolve("api/v1/agent/sessions/$sessionId"))
                .delete()
                .agentToken(accessToken)
                .build(),
        )
    }

    private suspend fun deviceAccess() =
        deviceStore.load() ?: throw AgentHttpException(403, "installation_denied")

    private fun authorized(request: Request, access: DeviceAccess): Request {
        val authorization = access.authorization
            ?: throw AgentHttpException(401, "device_not_activated")
        return request.newBuilder().header("Authorization", authorization).build()
    }

    private suspend fun executeText(
        request: Request,
        activation: DeviceAccess? = null,
        requiredStatus: Int? = null,
    ): String {
        val access = activation ?: deviceAccess()
        val client = transport.connect(access).client
        val call = client.newCall(if (activation == null) authorized(request, access) else request)
        // Cancellation closes the socket, including while reading the response body.
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    continuation.resumeWithException(error)
                }
                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            if (!it.isSuccessful || (requiredStatus != null && it.code != requiredStatus)) {
                                throw httpError(it)
                            }
                            val source = it.body.source()
                            if (source.request(MAX_RESPONSE_CHARS.toLong() + 1)) {
                                throw IOException("Agent response exceeds size limit")
                            }
                            source.readUtf8()
                        }
                    }
                    result.fold(continuation::resume, continuation::resumeWithException)
                }
            })
        }
    }

    private suspend fun executeEmpty(request: Request) { executeText(request) }

    private fun httpError(response: Response): AgentHttpException {
        val code = response.header("X-Guojing-Error") ?: runCatching {
            val source = response.body.source()
            if (source.request(MAX_RESPONSE_CHARS.toLong() + 1)) return@runCatching null
            Json.parseToJsonElement(source.readUtf8()).jsonObject["detail"]
                ?.jsonObject?.get("code")?.jsonPrimitive?.content
        }.getOrNull()
        return AgentHttpException(response.code, code)
    }

    private fun resolve(path: String): HttpUrl {
        val resolved = baseUrl.resolve(path) ?: throw IllegalArgumentException("Invalid API path")
        require(
            resolved.scheme == baseUrl.scheme &&
                resolved.host == baseUrl.host &&
                resolved.port == baseUrl.port && resolved.username.isEmpty() && resolved.password.isEmpty(),
        ) { "Agent endpoint must remain on the configured origin" }
        return resolved
    }

    private fun Request.Builder.agentToken(value: String): Request.Builder =
        header("X-Agent-Session-Token", value)

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val MAX_RESPONSE_CHARS = 16 * 1024
    }
}

private class ScreenshotRunRequestBody(
    private val clientTurnId: UUID,
    private val screenshot: CapturedScreen,
) : RequestBody() {
    override fun isOneShot() = true

    override fun contentType() = "application/json; charset=utf-8".toMediaType()

    override fun writeTo(sink: BufferedSink) {
        sink.writeUtf8(
            "{\"schema_version\":\"1.0\"," +
                "\"client_turn_id\":\"$clientTurnId\"," +
                "\"image_media_type\":\"image/jpeg\"," +
                "\"screen_width\":${screenshot.width}," +
                "\"screen_height\":${screenshot.height}," +
                "\"screenshot_base64\":\"",
        )
        Base64OutputStream(
            sink.outputStream(),
            Base64.NO_WRAP or Base64.NO_CLOSE,
        ).use { encoded -> encoded.write(screenshot.jpegBytes) }
        sink.writeUtf8("\"}")
    }
}
