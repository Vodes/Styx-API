package moe.styx.routes

import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import moe.styx.common.data.gateway.GATEWAY_PROTOCOL_VERSION
import moe.styx.common.data.gateway.GatewayActivity
import moe.styx.common.data.gateway.GatewayClientMessage
import moe.styx.common.data.gateway.GatewayDecodeResult
import moe.styx.common.data.gateway.GatewayErrorCodes
import moe.styx.common.data.gateway.GatewayServerMessage
import moe.styx.common.data.gateway.decodeGatewayClientMessage
import moe.styx.common.data.gateway.encodeGatewayServerMessage
import moe.styx.common.util.Log
import moe.styx.gateway.GatewayRegistry
import moe.styx.gateway.MAX_MEDIA_ENTRY_ID_LENGTH
import java.util.UUID

private const val DEFAULT_IDENTIFY_TIMEOUT_MS = 10_000L
private const val OUTBOUND_QUEUE_CAPACITY = 64
private const val DEFAULT_ACTIVITY_RATE_LIMIT_MAX = 10
private const val DEFAULT_ACTIVITY_RATE_LIMIT_WINDOW_MS = 5_000L

private class SlidingWindowRateLimiter(
    private val maxEvents: Int,
    private val windowMs: Long,
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private val timestamps = ArrayDeque<Long>()

    fun tryAcquire(): Boolean {
        val now = clockMs()
        val cutoff = now - windowMs
        while (timestamps.isNotEmpty() && timestamps.first() <= cutoff) {
            timestamps.removeFirst()
        }
        if (timestamps.size >= maxEvents) {
            return false
        }
        timestamps.addLast(now)
        return true
    }
}

fun Route.gateway(
    registry: GatewayRegistry = GatewayRegistry.shared,
    authenticate: suspend (String) -> TokenAuthResult = { token -> authenticateTokenDeviceUser(token) },
    identifyTimeoutMs: Long = DEFAULT_IDENTIFY_TIMEOUT_MS,
    activityRateLimitMax: Int = DEFAULT_ACTIVITY_RATE_LIMIT_MAX,
    activityRateLimitWindowMs: Long = DEFAULT_ACTIVITY_RATE_LIMIT_WINDOW_MS
) {
    webSocket("/gateway") {
        val identify = awaitIdentify(identifyTimeoutMs) ?: return@webSocket

        if (identify.protocolVersion != GATEWAY_PROTOCOL_VERSION) {
            sendFatalErrorAndClose(
                code = GatewayErrorCodes.UNSUPPORTED_VERSION,
                message = "Unsupported protocol version ${identify.protocolVersion}; expected $GATEWAY_PROTOCOL_VERSION.",
                closeCode = CloseReason.Codes.PROTOCOL_ERROR
            )
            return@webSocket
        }

        if (!isActivityValid(identify.activity)) {
            sendFatalErrorAndClose(
                code = GatewayErrorCodes.INVALID_MESSAGE,
                message = "Activity mediaEntryId exceeds maximum length of $MAX_MEDIA_ENTRY_ID_LENGTH.",
                closeCode = CloseReason.Codes.PROTOCOL_ERROR
            )
            return@webSocket
        }

        val auth = authenticate(identify.token)
        val (user, device) = when (auth) {
            is TokenAuthResult.Authenticated -> auth.user to auth.device

            TokenAuthResult.MissingToken -> {
                sendFatalErrorAndClose(
                    code = GatewayErrorCodes.UNAUTHORIZED,
                    message = "Missing access token.",
                    closeCode = CloseReason.Codes.VIOLATED_POLICY
                )
                return@webSocket
            }

            is TokenAuthResult.Unauthorized -> {
                sendFatalErrorAndClose(
                    code = GatewayErrorCodes.UNAUTHORIZED,
                    message = auth.reason,
                    closeCode = CloseReason.Codes.VIOLATED_POLICY
                )
                return@webSocket
            }

            TokenAuthResult.Banned -> {
                sendFatalErrorAndClose(
                    code = GatewayErrorCodes.BANNED,
                    message = "You are banned.",
                    closeCode = CloseReason.Codes.VIOLATED_POLICY
                )
                return@webSocket
            }
        }

        val sessionId = UUID.randomUUID().toString()
        val outbound = Channel<GatewayServerMessage>(capacity = OUTBOUND_QUEUE_CAPACITY)
        val activityRateLimiter = SlidingWindowRateLimiter(activityRateLimitMax, activityRateLimitWindowMs)
        val writerJob = launch {
            try {
                for (message in outbound) {
                    send(Frame.Text(encodeGatewayServerMessage(message)))
                }
            } catch (_: CancellationException) {
                // Normal session shutdown.
            } catch (ex: Exception) {
                Log.d("GatewayRoute") { "Writer stopped for device ${device.GUID}: ${ex.message}" }
                outbound.close()
                this@webSocket.cancel("Gateway writer failed", ex)
            }
        }

        try {
            registry.registerSession(
                sessionId = sessionId,
                user = user,
                device = device,
                capabilities = identify.capabilities,
                initialActivity = identify.activity,
                outbound = outbound,
                closeCallback = { reason -> close(reason) },
                cancelSession = { this@webSocket.cancel() }
            )

            for (frame in incoming) {
                if (frame !is Frame.Text) continue
                when (val decoded = decodeGatewayClientMessage(frame.readText())) {
                    is GatewayDecodeResult.Decoded -> when (val msg = decoded.message) {
                        is GatewayClientMessage.ActivityChanged -> {
                            if (!isActivityValid(msg.activity)) {
                                outbound.sendNonFatalError(
                                    GatewayErrorCodes.INVALID_MESSAGE,
                                    "Activity mediaEntryId exceeds maximum length of $MAX_MEDIA_ENTRY_ID_LENGTH."
                                )
                            } else if (!activityRateLimiter.tryAcquire()) {
                                outbound.sendNonFatalError(
                                    GatewayErrorCodes.RATE_LIMITED,
                                    "Too many activity updates."
                                )
                            } else {
                                registry.updateActivity(device.GUID, sessionId, msg.activity)
                            }
                        }

                        is GatewayClientMessage.Identify -> {
                            outbound.sendNonFatalError(
                                GatewayErrorCodes.INVALID_MESSAGE,
                                "Session is already identified."
                            )
                        }

                        is GatewayClientMessage.PlaybackStateChanged,
                        is GatewayClientMessage.Follow,
                        GatewayClientMessage.Unfollow,
                        is GatewayClientMessage.ClockSyncRequest -> {
                            outbound.sendNonFatalError(
                                GatewayErrorCodes.UNSUPPORTED_OPERATION,
                                "Watch Together is not enabled on this server yet."
                            )
                        }
                    }

                    is GatewayDecodeResult.UnknownType -> {
                        outbound.sendNonFatalError(
                            GatewayErrorCodes.UNSUPPORTED_OPERATION,
                            "Unsupported message type '${decoded.type}'."
                        )
                    }

                    is GatewayDecodeResult.Malformed -> {
                        outbound.sendNonFatalError(
                            GatewayErrorCodes.INVALID_MESSAGE,
                            decoded.reason
                        )
                    }
                }
            }
        } catch (_: CancellationException) {
            // Connection closed/cancelled.
        } catch (ex: Exception) {
            Log.d("GatewayRoute") { "Gateway connection ended for device ${device.GUID}: ${ex.message}" }
        } finally {
            withContext(NonCancellable) {
                registry.unregisterSession(device.GUID, sessionId)
            }
            outbound.close()
            writerJob.cancel()
        }
    }
}

private fun isActivityValid(activity: GatewayActivity?): Boolean =
    activity == null || activity.mediaEntryId.length <= MAX_MEDIA_ENTRY_ID_LENGTH

private fun Channel<GatewayServerMessage>.sendNonFatalError(code: String, message: String) {
    trySend(GatewayServerMessage.GatewayError(code = code, message = message, fatal = false))
}

private suspend fun DefaultWebSocketServerSession.awaitIdentify(timeoutMs: Long): GatewayClientMessage.Identify? {
    val firstFrameResult = try {
        withTimeout(timeoutMs) {
            var found: Frame.Text? = null
            for (frame in incoming) {
                if (frame is Frame.Text) {
                    found = frame
                    break
                }
            }
            found
        }
    } catch (_: TimeoutCancellationException) {
        sendFatalErrorAndClose(
            code = GatewayErrorCodes.IDENTIFY_TIMEOUT,
            message = "Timed out waiting for identify message.",
            closeCode = CloseReason.Codes.VIOLATED_POLICY
        )
        return null
    } ?: return null

    return when (val decoded = decodeGatewayClientMessage(firstFrameResult.readText())) {
        is GatewayDecodeResult.Decoded -> {
            val identify = decoded.message as? GatewayClientMessage.Identify
            if (identify == null) {
                sendFatalErrorAndClose(
                    code = GatewayErrorCodes.NOT_IDENTIFIED,
                    message = "First message must be identify.",
                    closeCode = CloseReason.Codes.VIOLATED_POLICY
                )
            }
            identify
        }

        is GatewayDecodeResult.UnknownType -> {
            sendFatalErrorAndClose(
                code = GatewayErrorCodes.NOT_IDENTIFIED,
                message = "First message must be identify (received '${decoded.type}').",
                closeCode = CloseReason.Codes.VIOLATED_POLICY
            )
            null
        }

        is GatewayDecodeResult.Malformed -> {
            sendFatalErrorAndClose(
                code = GatewayErrorCodes.INVALID_MESSAGE,
                message = decoded.reason,
                closeCode = CloseReason.Codes.PROTOCOL_ERROR
            )
            null
        }
    }
}

private suspend fun DefaultWebSocketServerSession.sendFatalErrorAndClose(
    code: String,
    message: String,
    closeCode: CloseReason.Codes
) {
    runCatching {
        send(
            Frame.Text(
                encodeGatewayServerMessage(
                    GatewayServerMessage.GatewayError(code = code, message = message, fatal = true)
                )
            )
        )
        close(CloseReason(closeCode, code))
    }
}
