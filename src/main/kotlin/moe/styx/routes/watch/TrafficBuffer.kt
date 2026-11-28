package moe.styx.routes.watch

import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import moe.styx.common.util.Log
import moe.styx.db.tables.DeviceTrafficTable
import moe.styx.transaction
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.jdbc.upsert
import java.sql.SQLException
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock

private const val PG_FOREIGN_KEY_VIOLATION = "23503"

private val trafficBuffers = ConcurrentHashMap<String, Long>()

fun addTraffic(deviceId: String, bytes: Long) {
    if (bytes <= 0L) return
    trafficBuffers.merge(deviceId, bytes, Long::plus)
}

fun checkTrafficBuffers(
    nowProvider: () -> LocalDateTime = { Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()) },
    persist: (deviceId: String, bytes: Long, date: LocalDateTime) -> Unit = ::syncTrafficToDB
) {
    val now = nowProvider()
    for (deviceId in trafficBuffers.keys.toList()) {
        val pending = trafficBuffers.remove(deviceId) ?: continue
        if (pending <= 0L) continue
        runCatching {
            persist(deviceId, pending, now)
        }.onFailure { err ->
            if (err.isForeignKeyViolation()) {
                Log.w { "Dropping traffic for missing/deleted device ID: $deviceId ($pending bytes)" }
            } else {
                Log.e(exception = err) { "Failed to sync traffic for device ID: $deviceId; re-queuing $pending bytes" }
                addTraffic(deviceId, pending)
            }
        }
    }
}

private fun syncTrafficToDB(deviceId: String, pendingBytes: Long, now: LocalDateTime) {
    transaction {
        DeviceTrafficTable.upsert(
            onUpdate = {
                it[DeviceTrafficTable.bytes] = DeviceTrafficTable.bytes + insertValue(DeviceTrafficTable.bytes)
            }
        ) {
            it[deviceID] = deviceId
            it[year] = now.year
            it[month] = now.month.number
            it[day] = now.day
            it[bytes] = pendingBytes
        }
    }
}

private fun Throwable.isForeignKeyViolation(): Boolean {
    return generateSequence(this) { it.cause }
        .filterIsInstance<SQLException>()
        .any { it.sqlState == PG_FOREIGN_KEY_VIOLATION }
}
