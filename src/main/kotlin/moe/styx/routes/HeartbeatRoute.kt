package moe.styx.routes

import io.ktor.http.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import moe.styx.common.data.ActiveUser
import moe.styx.common.data.ClientHeartbeat
import moe.styx.common.json
import moe.styx.db.tables.ActiveUserTable
import moe.styx.gateway.GatewayRegistry
import moe.styx.respondStyx
import moe.styx.transaction
import kotlin.time.Clock

fun Route.heartbeat(registry: GatewayRegistry = GatewayRegistry.shared) {
    post("/heartbeat") {
        val form = call.receiveParameters()
        val token = form["token"]

        val clientHeartbeat = call.receiveGenericContent<ClientHeartbeat>(form) ?: return@post
        val (user, device) = checkTokenDeviceUser(token, call)
        if (user == null || device == null)
            return@post

        val sanitizedActivity = clientHeartbeat.mediaActivity?.takeIf { it.mediaEntry.isNotBlank() }
        transaction {
            val now = Clock.System.now().epochSeconds
            val thisUser = ActiveUser(
                user,
                device.GUID,
                device.deviceInfo.type,
                now,
                sanitizedActivity,
                clientHeartbeat.listeningTo
            )
            ActiveUserTable.upsertItem(thisUser)
        }

        val activeUsers = registry.recordLegacyHeartbeat(
            user = user,
            device = device,
            mediaActivity = sanitizedActivity,
            listeningTo = clientHeartbeat.listeningTo
        )
        call.respondStyx(HttpStatusCode.OK, json.encodeToString(activeUsers), true)
    }
}
