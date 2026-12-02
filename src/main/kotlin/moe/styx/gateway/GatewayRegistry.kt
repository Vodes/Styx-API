package moe.styx.gateway

import io.ktor.websocket.*
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import moe.styx.common.data.ActiveUser
import moe.styx.common.data.Device
import moe.styx.common.data.MediaActivity
import moe.styx.common.data.User
import moe.styx.common.data.gateway.GATEWAY_PROTOCOL_VERSION
import moe.styx.common.data.gateway.GatewayActivity
import moe.styx.common.data.gateway.GatewayCapabilities
import moe.styx.common.data.gateway.GatewayErrorCodes
import moe.styx.common.data.gateway.GatewayServerMessage
import moe.styx.common.data.gateway.PresenceEntry
import moe.styx.common.data.gateway.coarseEquals
import moe.styx.common.extension.currentUnixSeconds
import moe.styx.common.util.Log
import moe.styx.common.util.launchGlobal

const val MAX_MEDIA_ENTRY_ID_LENGTH = 128

class GatewayRegistry(
    private val clockSeconds: () -> Long = ::currentUnixSeconds,
    private val legacyTtlSeconds: Long = 45L
) {
    private val mutex = Mutex()
    private val sessions = LinkedHashMap<String, GatewaySessionEntry>()
    private val legacyPresence = LinkedHashMap<String, LegacyPresenceEntry>()

    suspend fun registerSession(
        sessionId: String,
        user: User,
        device: Device,
        capabilities: Set<String>,
        initialActivity: GatewayActivity?,
        outbound: Channel<GatewayServerMessage>,
        closeCallback: suspend (CloseReason) -> Unit,
        cancelSession: () -> Unit = {}
    ) {
        val deviceKey = normalizeKey(device.GUID)
        val sanitizedUser = user.sanitizedForPresence()
        val sanitizedCapabilities = capabilities.filterTo(LinkedHashSet()) { it in GatewayCapabilities.known }
        val normalizedActivity = normalizeActivity(initialActivity)
        val presence = buildPresenceEntry(sanitizedUser, device, normalizedActivity, sanitizedCapabilities)
        val newEntry = GatewaySessionEntry(
            sessionId = sessionId,
            user = sanitizedUser,
            tokenExpiry = device.tokenExpiry,
            presence = presence,
            outbound = outbound,
            closeCallback = closeCallback,
            cancelSession = cancelSession
        )

        val readyMessage = GatewayServerMessage.Ready(
            sessionId = sessionId,
            protocolVersion = GATEWAY_PROTOCOL_VERSION,
            userId = sanitizedUser.GUID,
            deviceId = device.GUID,
            serverCapabilities = serverCapabilities
        )

        val toClose = mutableListOf<PendingClose>()

        mutex.withLock {
            val now = clockSeconds()
            val expiredLegacyIds = sweepExpiredLegacyLocked(now)
            sessions.remove(deviceKey)?.let { old ->
                toClose.add(PendingClose(old, CloseReason(CloseReason.Codes.NORMAL, "Superseded by newer session")))
            }
            legacyPresence.remove(deviceKey)

            val snapshotDevices = buildPresenceSnapshotLocked() + presence
            // Enqueue Ready + PresenceSnapshot before inserting into sessions so no broadcast can precede them.
            outbound.trySend(readyMessage)
            outbound.trySend(GatewayServerMessage.PresenceSnapshot(snapshotDevices))

            val otherSessions = sessions.values.toList()
            sessions[deviceKey] = newEntry

            for (expiredId in expiredLegacyIds) {
                broadcastLocked(otherSessions, GatewayServerMessage.PresenceRemoved(expiredId), toClose)
            }
            broadcastLocked(otherSessions, GatewayServerMessage.PresenceUpdated(presence), toClose)
        }

        closeAllAsync(toClose)
    }

    suspend fun updateActivity(deviceId: String, sessionId: String, activity: GatewayActivity?) {
        val deviceKey = normalizeKey(deviceId)
        val normalized = normalizeActivity(activity)
        val toClose = mutableListOf<PendingClose>()

        mutex.withLock {
            val entry = sessions[deviceKey] ?: return
            if (entry.sessionId != sessionId) return
            if (entry.presence.activity == normalized) return

            entry.presence = entry.presence.copy(activity = normalized)
            broadcastLocked(sessions.values.toList(), GatewayServerMessage.PresenceUpdated(entry.presence), toClose)
        }

        closeAllAsync(toClose)
    }

    suspend fun unregisterSession(deviceId: String, sessionId: String) {
        val deviceKey = normalizeKey(deviceId)
        val toClose = mutableListOf<PendingClose>()

        mutex.withLock {
            val current = sessions[deviceKey] ?: return
            if (current.sessionId != sessionId) return
            sessions.remove(deviceKey)
            broadcastLocked(sessions.values.toList(), GatewayServerMessage.PresenceRemoved(current.presence.deviceId), toClose)
        }

        closeAllAsync(toClose)
    }

    suspend fun disconnectDevice(deviceId: String, reason: String = "Logged out") {
        val deviceKey = normalizeKey(deviceId)
        val toClose = mutableListOf<PendingClose>()

        mutex.withLock {
            val removedSession = sessions.remove(deviceKey)
            val removedLegacy = legacyPresence.remove(deviceKey)
            removedSession?.let { toClose.add(PendingClose(it, CloseReason(CloseReason.Codes.NORMAL, reason))) }
            val removedDeviceId = removedSession?.presence?.deviceId ?: removedLegacy?.presence?.deviceId
            if (removedDeviceId != null) {
                broadcastLocked(sessions.values.toList(), GatewayServerMessage.PresenceRemoved(removedDeviceId), toClose)
            }
        }

        closeAllAsync(toClose)
    }

    suspend fun disconnectUser(userId: String, reason: String = "Disconnected") {
        val toClose = mutableListOf<PendingClose>()

        mutex.withLock {
            val removedIds = mutableListOf<String>()
            val sessionIter = sessions.entries.iterator()
            while (sessionIter.hasNext()) {
                val entry = sessionIter.next().value
                if (entry.user.GUID.equals(userId, ignoreCase = true)) {
                    removedIds.add(entry.presence.deviceId)
                    toClose.add(PendingClose(entry, CloseReason(CloseReason.Codes.VIOLATED_POLICY, reason)))
                    sessionIter.remove()
                }
            }
            val legacyIter = legacyPresence.entries.iterator()
            while (legacyIter.hasNext()) {
                val entry = legacyIter.next().value
                if (entry.user.GUID.equals(userId, ignoreCase = true)) {
                    removedIds.add(entry.presence.deviceId)
                    legacyIter.remove()
                }
            }
            if (removedIds.isNotEmpty()) {
                val targets = sessions.values.toList()
                for (id in removedIds) {
                    broadcastLocked(targets, GatewayServerMessage.PresenceRemoved(id), toClose)
                }
            }
        }

        closeAllAsync(toClose)
    }

    suspend fun recordLegacyHeartbeat(
        user: User,
        device: Device,
        mediaActivity: MediaActivity?,
        listeningTo: String?
    ): List<ActiveUser> {
        val deviceKey = normalizeKey(device.GUID)
        val sanitizedUser = user.sanitizedForPresence()
        val normalizedActivity = mediaActivity?.takeIf { it.mediaEntry.isNotBlank() }?.let {
            normalizeActivity(GatewayActivity(it.mediaEntry, it.playing, it.time))
        }

        val toClose = mutableListOf<PendingClose>()
        val mergedActiveUsers: List<ActiveUser>

        mutex.withLock {
            val now = clockSeconds()
            val expiredLegacyIds = sweepExpiredLegacyLocked(now)
            var broadcastUpdate: PresenceEntry? = null

            if (deviceKey !in sessions) {
                val previous = legacyPresence[deviceKey]
                val presence = buildPresenceEntry(sanitizedUser, device, normalizedActivity, emptySet())
                legacyPresence[deviceKey] = LegacyPresenceEntry(
                    user = sanitizedUser,
                    presence = presence,
                    lastPingSeconds = now,
                    listeningTo = listeningTo
                )
                if (previous == null || !previous.presence.activity.coarseEquals(presence.activity)) {
                    broadcastUpdate = presence
                }
            }

            val targets = sessions.values.toList()
            for (expiredId in expiredLegacyIds) {
                broadcastLocked(targets, GatewayServerMessage.PresenceRemoved(expiredId), toClose)
            }
            broadcastUpdate?.let { presence ->
                broadcastLocked(targets, GatewayServerMessage.PresenceUpdated(presence), toClose)
            }

            mergedActiveUsers = buildLegacyActiveUsersLocked(now)
        }

        closeAllAsync(toClose)
        return mergedActiveUsers
    }

    suspend fun sweepExpiredLegacy() {
        val toClose = mutableListOf<PendingClose>()

        mutex.withLock {
            val expiredIds = sweepExpiredLegacyLocked(clockSeconds())
            if (expiredIds.isNotEmpty()) {
                val targets = sessions.values.toList()
                for (expiredId in expiredIds) {
                    broadcastLocked(targets, GatewayServerMessage.PresenceRemoved(expiredId), toClose)
                }
            }
        }

        closeAllAsync(toClose)
    }

    suspend fun disconnectExpiredSessions() {
        val toClose = mutableListOf<PendingClose>()

        mutex.withLock {
            val now = clockSeconds()
            val expiredIds = mutableListOf<String>()
            val iterator = sessions.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next().value
                if (entry.tokenExpiry <= now) {
                    entry.outbound.trySend(
                        GatewayServerMessage.GatewayError(
                            code = GatewayErrorCodes.UNAUTHORIZED,
                            message = "Access token expired.",
                            fatal = true
                        )
                    )
                    expiredIds.add(entry.presence.deviceId)
                    toClose.add(PendingClose(entry, CloseReason(CloseReason.Codes.VIOLATED_POLICY, GatewayErrorCodes.UNAUTHORIZED)))
                    iterator.remove()
                }
            }
            if (expiredIds.isNotEmpty()) {
                val targets = sessions.values.toList()
                for (id in expiredIds) {
                    broadcastLocked(targets, GatewayServerMessage.PresenceRemoved(id), toClose)
                }
            }
        }

        closeAllAsync(toClose)
    }

    suspend fun shutdown() {
        val activeSessions: List<GatewaySessionEntry>
        mutex.withLock {
            activeSessions = sessions.values.toList()
            sessions.clear()
            legacyPresence.clear()
        }
        coroutineScope {
            activeSessions.map { session ->
                async {
                    session.closeBounded(CloseReason(CloseReason.Codes.GOING_AWAY, "Server shutting down"))
                }
            }.awaitAll()
        }
    }

    suspend fun currentPresenceSnapshot(): List<PresenceEntry> = mutex.withLock {
        sweepExpiredLegacyLocked(clockSeconds())
        buildPresenceSnapshotLocked()
    }

    private fun sweepExpiredLegacyLocked(now: Long): List<String> {
        val expired = mutableListOf<String>()
        val iterator = legacyPresence.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (entry.lastPingSeconds <= now - legacyTtlSeconds) {
                expired.add(entry.presence.deviceId)
                iterator.remove()
            }
        }
        return expired
    }

    private fun buildPresenceSnapshotLocked(): List<PresenceEntry> {
        val result = ArrayList<PresenceEntry>(sessions.size + legacyPresence.size)
        sessions.values.forEach { result.add(it.presence) }
        legacyPresence.forEach { (key, entry) ->
            if (key !in sessions) {
                result.add(entry.presence)
            }
        }
        return result
    }

    private fun buildLegacyActiveUsersLocked(now: Long): List<ActiveUser> {
        val result = ArrayList<ActiveUser>(sessions.size + legacyPresence.size)
        sessions.values.forEach { session ->
            result.add(toActiveUser(session.user, session.presence, now, session.presence.followingDeviceId))
        }
        legacyPresence.forEach { (key, legacy) ->
            if (key !in sessions) {
                result.add(toActiveUser(legacy.user, legacy.presence, legacy.lastPingSeconds, legacy.listeningTo))
            }
        }
        return result
    }

    // Must be called while holding [mutex] so per-session outbound channels observe strict FIFO ordering.
    private fun broadcastLocked(
        targets: List<GatewaySessionEntry>,
        message: GatewayServerMessage,
        toClose: MutableList<PendingClose>
    ) {
        val slowEvictedIds = mutableListOf<String>()
        for (target in targets) {
            val result = target.outbound.trySend(message)
            if (result.isFailure && !result.isClosed) {
                val deviceKey = normalizeKey(target.presence.deviceId)
                if (sessions[deviceKey]?.sessionId == target.sessionId) {
                    Log.w("GatewayRegistry") {
                        "Outbound queue saturated for device ${target.presence.deviceId}; evicting slow consumer."
                    }
                    sessions.remove(deviceKey)
                    slowEvictedIds.add(target.presence.deviceId)
                    toClose.add(PendingClose(target, CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Slow consumer")))
                }
            }
        }
        if (slowEvictedIds.isNotEmpty()) {
            val remaining = sessions.values.toList()
            for (evictedId in slowEvictedIds) {
                for (target in remaining) {
                    target.outbound.trySend(GatewayServerMessage.PresenceRemoved(evictedId))
                }
            }
        }
    }

    private fun closeAllAsync(pendingCloses: List<PendingClose>) {
        if (pendingCloses.isEmpty()) return
        for (pending in pendingCloses) {
            pending.session.outbound.close()
            launchGlobal {
                pending.session.closeBounded(pending.reason)
            }
        }
    }

    private fun buildPresenceEntry(
        sanitizedUser: User,
        device: Device,
        activity: GatewayActivity?,
        capabilities: Set<String>
    ): PresenceEntry = PresenceEntry(
        userId = sanitizedUser.GUID,
        userName = sanitizedUser.name,
        deviceId = device.GUID,
        deviceType = device.deviceInfo.type,
        deviceName = device.name.ifBlank { device.deviceInfo.name },
        activity = activity,
        capabilities = capabilities
    )

    private fun toActiveUser(
        user: User,
        presence: PresenceEntry,
        lastPing: Long,
        listeningTo: String?
    ): ActiveUser {
        val activity = presence.activity?.let {
            MediaActivity(it.mediaEntryId, it.positionSeconds ?: 0L, it.playing)
        }
        return ActiveUser(
            user = user,
            deviceID = presence.deviceId,
            deviceType = presence.deviceType,
            lastPing = lastPing,
            mediaActivity = activity,
            listeningTo = listeningTo
        )
    }

    private fun normalizeActivity(activity: GatewayActivity?): GatewayActivity? =
        activity?.takeIf { it.mediaEntryId.isNotBlank() && it.mediaEntryId.length <= MAX_MEDIA_ENTRY_ID_LENGTH }

    private fun User.sanitizedForPresence(): User = copy(anilistData = null, malData = null)

    private fun normalizeKey(deviceId: String): String = deviceId.lowercase()

    private class PendingClose(
        val session: GatewaySessionEntry,
        val reason: CloseReason
    )

    private class GatewaySessionEntry(
        val sessionId: String,
        val user: User,
        val tokenExpiry: Long,
        var presence: PresenceEntry,
        val outbound: Channel<GatewayServerMessage>,
        val closeCallback: suspend (CloseReason) -> Unit,
        val cancelSession: () -> Unit
    ) {
        suspend fun closeBounded(reason: CloseReason) {
            outbound.close()
            val closed = withTimeoutOrNull(1_000L) {
                runCatching { closeCallback(reason) }
                true
            }
            if (closed == null) {
                cancelSession()
            }
        }
    }

    private class LegacyPresenceEntry(
        val user: User,
        val presence: PresenceEntry,
        var lastPingSeconds: Long,
        var listeningTo: String?
    )

    companion object {
        val shared: GatewayRegistry = GatewayRegistry()
        val serverCapabilities: Set<String> = setOf(GatewayCapabilities.PRESENCE)
    }
}
