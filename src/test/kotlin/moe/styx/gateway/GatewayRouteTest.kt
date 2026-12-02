package moe.styx.gateway

import io.ktor.client.plugins.websocket.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.compression.zstd.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import moe.styx.common.data.AnilistData
import moe.styx.common.data.Device
import moe.styx.common.data.DeviceInfo
import moe.styx.common.data.MediaActivity
import moe.styx.common.data.User
import moe.styx.common.data.gateway.GATEWAY_PROTOCOL_VERSION
import moe.styx.common.data.gateway.GatewayActivity
import moe.styx.common.data.gateway.GatewayCapabilities
import moe.styx.common.data.gateway.GatewayClientMessage
import moe.styx.common.data.gateway.GatewayDecodeResult
import moe.styx.common.data.gateway.GatewayErrorCodes
import moe.styx.common.data.gateway.GatewayServerMessage
import moe.styx.common.data.gateway.decodeGatewayServerMessage
import moe.styx.common.data.gateway.encodeGatewayClientMessage
import moe.styx.common.http.getHttpClient
import moe.styx.routes.TokenAuthResult
import moe.styx.routes.gateway
import moe.styx.routes.watch.WatchTrafficHandler
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class GatewayRouteTest {

    private fun testUser(id: String, name: String, permissions: Int = 0): User = User(
        GUID = id,
        name = name,
        discordID = "discord-$id",
        added = 1_700_000_000L,
        lastLogin = 1_700_000_000L,
        permissions = permissions,
        anilistData = AnilistData("secret-al", "secret-al-refresh", 9999L, name, 1)
    )

    private fun testDevice(id: String, userId: String, type: String = "PC", name: String = "Desktop"): Device = Device(
        GUID = id,
        userID = userId,
        name = name,
        deviceInfo = DeviceInfo(
            type = type,
            name = name,
            model = null,
            cpu = null,
            gpu = null,
            os = "Windows",
            osVersion = "11",
            jvm = "21",
            jvmVersion = "21",
            appSecret = ""
        ),
        lastUsed = 1_700_000_000L,
        accessToken = "token-$id",
        watchToken = "watch-$id",
        refreshToken = "refresh-$id",
        tokenExpiry = 2_000_000_000L,
        added = 1_700_000_000L,
        isDevDevice = 0
    )

    private suspend fun DefaultClientWebSocketSession.receiveGatewayMessage(): GatewayServerMessage {
        val frame = withTimeout(5_000L) { incoming.receive() }
        val text = assertIs<Frame.Text>(frame).readText()
        val decoded = decodeGatewayServerMessage(text)
        return assertIs<GatewayDecodeResult.Decoded<GatewayServerMessage>>(decoded).message
    }

    private suspend fun DefaultClientWebSocketSession.sendGatewayMessage(msg: GatewayClientMessage) {
        send(Frame.Text(encodeGatewayClientMessage(msg)))
    }

    @Test
    fun rejectsUnauthorizedBannedBadVersionAndTimeout() = testApplication {
        val registry = GatewayRegistry()
        val alice = testUser("USER-A", "Alice")
        val aliceDevice = testDevice("DEV-A", alice.GUID)
        install(io.ktor.server.websocket.WebSockets)
        routing {
            gateway(
                registry = registry,
                identifyTimeoutMs = 250L,
                authenticate = { token ->
                    when (token) {
                        "valid" -> TokenAuthResult.Authenticated(alice, aliceDevice)
                        "banned" -> TokenAuthResult.Banned
                        else -> TokenAuthResult.Unauthorized("Invalid token.")
                    }
                }
            )
        }

        val wsClient = createClient { install(io.ktor.client.plugins.websocket.WebSockets) }

        wsClient.webSocket("/gateway") {
            sendGatewayMessage(GatewayClientMessage.Identify(token = "nope"))
            val error = assertIs<GatewayServerMessage.GatewayError>(receiveGatewayMessage())
            assertEquals(GatewayErrorCodes.UNAUTHORIZED, error.code)
            assertTrue(error.fatal)
        }

        wsClient.webSocket("/gateway") {
            sendGatewayMessage(GatewayClientMessage.Identify(token = "banned"))
            val error = assertIs<GatewayServerMessage.GatewayError>(receiveGatewayMessage())
            assertEquals(GatewayErrorCodes.BANNED, error.code)
            assertTrue(error.fatal)
        }

        wsClient.webSocket("/gateway") {
            sendGatewayMessage(GatewayClientMessage.Identify(token = "valid", protocolVersion = 999))
            val error = assertIs<GatewayServerMessage.GatewayError>(receiveGatewayMessage())
            assertEquals(GatewayErrorCodes.UNSUPPORTED_VERSION, error.code)
            assertTrue(error.fatal)
        }

        wsClient.webSocket("/gateway") {
            sendGatewayMessage(GatewayClientMessage.ActivityChanged(null))
            val error = assertIs<GatewayServerMessage.GatewayError>(receiveGatewayMessage())
            assertEquals(GatewayErrorCodes.NOT_IDENTIFIED, error.code)
            assertTrue(error.fatal)
        }

        wsClient.webSocket("/gateway") {
            val error = assertIs<GatewayServerMessage.GatewayError>(receiveGatewayMessage())
            assertEquals(GatewayErrorCodes.IDENTIFY_TIMEOUT, error.code)
            assertTrue(error.fatal)
        }
    }

    @Test
    fun multiClientPresenceUpdatesAndUnsupportedWatchTogether() = testApplication {
        val registry = GatewayRegistry()
        val alice = testUser("USER-A", "Alice")
        val bob = testUser("USER-B", "Bob")
        val devA = testDevice("DEV-A", alice.GUID, type = "PC", name = "Alice-PC")
        val devB = testDevice("DEV-B", bob.GUID, type = "PHONE", name = "Bob-Phone")

        install(io.ktor.server.websocket.WebSockets)
        routing {
            gateway(
                registry = registry,
                authenticate = { token ->
                    when (token) {
                        "token-a" -> TokenAuthResult.Authenticated(alice, devA)
                        "token-b" -> TokenAuthResult.Authenticated(bob, devB)
                        else -> TokenAuthResult.Unauthorized("Invalid")
                    }
                }
            )
        }

        val wsClient = createClient { install(io.ktor.client.plugins.websocket.WebSockets) }
        val sessionA = wsClient.webSocketSession("/gateway")
        try {
            sessionA.sendGatewayMessage(
                GatewayClientMessage.Identify(
                    token = "token-a",
                    capabilities = setOf(GatewayCapabilities.PRESENCE)
                )
            )
            val readyA = assertIs<GatewayServerMessage.Ready>(sessionA.receiveGatewayMessage())
            assertEquals("USER-A", readyA.userId)
            assertEquals("DEV-A", readyA.deviceId)
            assertEquals(GATEWAY_PROTOCOL_VERSION, readyA.protocolVersion)

            val snapA = assertIs<GatewayServerMessage.PresenceSnapshot>(sessionA.receiveGatewayMessage())
            assertEquals(1, snapA.devices.size)
            assertEquals("Alice", snapA.devices.single().userName)

            val sessionB = wsClient.webSocketSession("/gateway")
            sessionB.sendGatewayMessage(
                GatewayClientMessage.Identify(
                    token = "token-b",
                    activity = GatewayActivity("ENTRY-1", playing = true)
                )
            )
            val readyB = assertIs<GatewayServerMessage.Ready>(sessionB.receiveGatewayMessage())
            assertEquals("DEV-B", readyB.deviceId)
            val snapB = assertIs<GatewayServerMessage.PresenceSnapshot>(sessionB.receiveGatewayMessage())
            assertEquals(setOf("DEV-A", "DEV-B"), snapB.devices.map { it.deviceId }.toSet())

            val joinedForA = assertIs<GatewayServerMessage.PresenceUpdated>(sessionA.receiveGatewayMessage())
            assertEquals("DEV-B", joinedForA.device.deviceId)
            assertEquals(GatewayActivity("ENTRY-1", playing = true), joinedForA.device.activity)

            // Watch Together & unknown messages return non-fatal UNSUPPORTED_OPERATION without dropping connection.
            sessionA.sendGatewayMessage(GatewayClientMessage.Follow("DEV-B"))
            val wtError = assertIs<GatewayServerMessage.GatewayError>(sessionA.receiveGatewayMessage())
            assertEquals(GatewayErrorCodes.UNSUPPORTED_OPERATION, wtError.code)
            assertFalse(wtError.fatal)

            sessionA.send(Frame.Text("""{"type":"future_command","foo":"bar"}"""))
            val futureError = assertIs<GatewayServerMessage.GatewayError>(sessionA.receiveGatewayMessage())
            assertEquals(GatewayErrorCodes.UNSUPPORTED_OPERATION, futureError.code)
            assertFalse(futureError.fatal)

            // Connection is still alive and broadcasts activity changes.
            val activityA = GatewayActivity("ENTRY-42", playing = false)
            sessionA.sendGatewayMessage(GatewayClientMessage.ActivityChanged(activityA))

            val updates = coroutineScope {
                listOf(
                    async { assertIs<GatewayServerMessage.PresenceUpdated>(sessionA.receiveGatewayMessage()) },
                    async { assertIs<GatewayServerMessage.PresenceUpdated>(sessionB.receiveGatewayMessage()) }
                ).awaitAll()
            }
            updates.forEach { update ->
                assertEquals("DEV-A", update.device.deviceId)
                assertEquals(activityA, update.device.activity)
            }

            sessionB.close()
            val removedForA = assertIs<GatewayServerMessage.PresenceRemoved>(sessionA.receiveGatewayMessage())
            assertEquals("DEV-B", removedForA.deviceId)
        } finally {
            sessionA.close()
        }
    }

    @Test
    fun supersedesDuplicateDeviceAndBlendsLegacyHeartbeat() = testApplication {
        var now = 1_700_000_000L
        val registry = GatewayRegistry(clockSeconds = { now }, legacyTtlSeconds = 45L)
        val alice = testUser("USER-A", "Alice")
        val legacyUser = testUser("USER-L", "LegacyBob")
        val devA = testDevice("DEV-A", alice.GUID)
        val devL = testDevice("DEV-L", legacyUser.GUID, type = "TV")

        install(io.ktor.server.websocket.WebSockets)
        routing {
            gateway(
                registry = registry,
                authenticate = { token ->
                    if (token == "token-a") TokenAuthResult.Authenticated(alice, devA)
                    else TokenAuthResult.Unauthorized("Invalid")
                }
            )
        }

        val wsClient = createClient { install(io.ktor.client.plugins.websocket.WebSockets) }
        val firstSession = wsClient.webSocketSession("/gateway")
        firstSession.sendGatewayMessage(GatewayClientMessage.Identify(token = "token-a"))
        assertIs<GatewayServerMessage.Ready>(firstSession.receiveGatewayMessage())
        assertIs<GatewayServerMessage.PresenceSnapshot>(firstSession.receiveGatewayMessage())

        // Same device reconnects: first session should be closed, presence stays active.
        val secondSession = wsClient.webSocketSession("/gateway")
        try {
            secondSession.sendGatewayMessage(GatewayClientMessage.Identify(token = "token-a"))
            assertIs<GatewayServerMessage.Ready>(secondSession.receiveGatewayMessage())
            val snap = assertIs<GatewayServerMessage.PresenceSnapshot>(secondSession.receiveGatewayMessage())
            assertEquals(listOf("DEV-A"), snap.devices.map { it.deviceId })

            // Legacy /heartbeat blends bidirectionally and strips sensitive User fields.
            val merged = registry.recordLegacyHeartbeat(
                user = legacyUser,
                device = devL,
                mediaActivity = MediaActivity("ENTRY-9", 120L, true),
                listeningTo = null
            )
            assertEquals(setOf("DEV-A", "DEV-L"), merged.map { it.deviceID }.toSet())
            assertTrue(merged.all { it.user.anilistData == null && it.user.malData == null })

            val legacyUpdate = assertIs<GatewayServerMessage.PresenceUpdated>(secondSession.receiveGatewayMessage())
            assertEquals("DEV-L", legacyUpdate.device.deviceId)
            assertEquals("ENTRY-9", legacyUpdate.device.activity?.mediaEntryId)

            // Expiry sweep removes stale legacy presence and notifies gateway clients.
            now += 50L
            registry.sweepExpiredLegacy()
            val legacyRemoved = assertIs<GatewayServerMessage.PresenceRemoved>(secondSession.receiveGatewayMessage())
            assertEquals("DEV-L", legacyRemoved.deviceId)

            // Explicit disconnectDevice (logout) removes presence cleanly.
            registry.disconnectDevice("DEV-A", "Logged out")
            assertTrue(registry.currentPresenceSnapshot().isEmpty())
        } finally {
            firstSession.close()
            secondSession.close()
        }
    }

    @Test
    fun filtersCapabilitiesValidatesActivityRateLimitsAndDisconnectsExpiredSessions() = testApplication {
        var now = 1_700_000_000L
        val registry = GatewayRegistry(clockSeconds = { now })
        val alice = testUser("USER-A", "Alice")
        val devA = testDevice("DEV-A", alice.GUID).copy(tokenExpiry = now + 60L)

        install(io.ktor.server.websocket.WebSockets)
        routing {
            gateway(
                registry = registry,
                activityRateLimitMax = 2,
                activityRateLimitWindowMs = 60_000L,
                authenticate = { token ->
                    if (token == "token-a") TokenAuthResult.Authenticated(alice, devA)
                    else TokenAuthResult.Unauthorized("Invalid")
                }
            )
        }

        val wsClient = createClient { install(io.ktor.client.plugins.websocket.WebSockets) }
        val session = wsClient.webSocketSession("/gateway")
        try {
            session.sendGatewayMessage(
                GatewayClientMessage.Identify(
                    token = "token-a",
                    capabilities = setOf(GatewayCapabilities.PRESENCE, "evil.untrusted.cap")
                )
            )
            assertIs<GatewayServerMessage.Ready>(session.receiveGatewayMessage())
            val snap = assertIs<GatewayServerMessage.PresenceSnapshot>(session.receiveGatewayMessage())
            assertEquals(setOf(GatewayCapabilities.PRESENCE), snap.devices.single().capabilities)

            // Oversized mediaEntryId returns non-fatal INVALID_MESSAGE.
            session.sendGatewayMessage(GatewayClientMessage.ActivityChanged(GatewayActivity("x".repeat(200), playing = true)))
            val invalidError = assertIs<GatewayServerMessage.GatewayError>(session.receiveGatewayMessage())
            assertEquals(GatewayErrorCodes.INVALID_MESSAGE, invalidError.code)
            assertFalse(invalidError.fatal)

            // First two valid updates succeed; third hits RATE_LIMITED.
            session.sendGatewayMessage(GatewayClientMessage.ActivityChanged(GatewayActivity("ENTRY-1", playing = true)))
            assertIs<GatewayServerMessage.PresenceUpdated>(session.receiveGatewayMessage())
            session.sendGatewayMessage(GatewayClientMessage.ActivityChanged(GatewayActivity("ENTRY-1", playing = false)))
            assertIs<GatewayServerMessage.PresenceUpdated>(session.receiveGatewayMessage())
            session.sendGatewayMessage(GatewayClientMessage.ActivityChanged(GatewayActivity("ENTRY-2", playing = true)))
            val rateError = assertIs<GatewayServerMessage.GatewayError>(session.receiveGatewayMessage())
            assertEquals(GatewayErrorCodes.RATE_LIMITED, rateError.code)
            assertFalse(rateError.fatal)

            // Advancing clock past tokenExpiry disconnects the session with fatal UNAUTHORIZED.
            now += 120L
            registry.disconnectExpiredSessions()
            val expiredError = assertIs<GatewayServerMessage.GatewayError>(session.receiveGatewayMessage())
            assertEquals(GatewayErrorCodes.UNAUTHORIZED, expiredError.code)
            assertTrue(expiredError.fatal)
            assertTrue(registry.currentPresenceSnapshot().isEmpty())
        } finally {
            session.close()
        }
    }

    @Test
    fun okHttpZstdClientUpgradesAgainstNettyCompressionAndTrafficHandler() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val registry = GatewayRegistry()
        val alice = testUser("USER-A", "Alice")
        val devA = testDevice("DEV-A", alice.GUID)

        val server = embeddedServer(
            Netty,
            environment = applicationEnvironment {},
            configure = {
                connector {
                    host = "127.0.0.1"
                    this.port = port
                }
                channelPipelineConfig = {
                    if (get("http1") != null) {
                        addBefore("http1", "watchTrafficTracker", WatchTrafficHandler(recordTraffic = false))
                    }
                }
            },
            module = {
                install(Compression) {
                    gzip {
                        priority = 0.5
                        matchContentType(ContentType.Text.Any, ContentType.Application.Json)
                    }
                    zstd {
                        priority = 1.0
                        minimumSize(1048)
                        matchContentType(ContentType.Text.Any, ContentType.Application.Json, ContentType.Application.Xml)
                    }
                }
                install(io.ktor.server.websocket.WebSockets) {
                    pingPeriod = 20.seconds
                    timeout = 15.seconds
                }
                routing {
                    gateway(
                        registry = registry,
                        authenticate = { token ->
                            if (token == "token-a") TokenAuthResult.Authenticated(alice, devA)
                            else TokenAuthResult.Unauthorized("Invalid")
                        }
                    )
                }
            }
        ).start(wait = false)

        val client = getHttpClient("Styx-Test", enableZstd = true)
        try {
            val session = client.webSocketSession("ws://127.0.0.1:$port/gateway")
            try {
                session.send(Frame.Text(encodeGatewayClientMessage(GatewayClientMessage.Identify("token-a"))))
                val readyFrame = withTimeout(5_000L) { session.incoming.receive() }
                val ready = assertIs<GatewayDecodeResult.Decoded<GatewayServerMessage>>(
                    decodeGatewayServerMessage(assertIs<Frame.Text>(readyFrame).readText())
                ).message
                assertIs<GatewayServerMessage.Ready>(ready)

                val snapFrame = withTimeout(5_000L) { session.incoming.receive() }
                val snap = assertIs<GatewayDecodeResult.Decoded<GatewayServerMessage>>(
                    decodeGatewayServerMessage(assertIs<Frame.Text>(snapFrame).readText())
                ).message
                assertEquals(1, assertIs<GatewayServerMessage.PresenceSnapshot>(snap).devices.size)
                assertNull(snap.devices.single().activity)
            } finally {
                session.close()
            }
        } finally {
            client.close()
            server.stop(500, 1000)
        }
    }
}
