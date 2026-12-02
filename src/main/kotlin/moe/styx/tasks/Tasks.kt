package moe.styx.tasks

import kotlinx.coroutines.runBlocking
import moe.styx.common.config.UnifiedConfig
import moe.styx.common.extension.currentUnixSeconds
import moe.styx.common.extension.eqI
import moe.styx.common.extension.toBoolean
import moe.styx.common.util.Log
import moe.styx.db.tables.*
import moe.styx.gateway.GatewayRegistry
import moe.styx.libs.mal.NoRefreshMALClient
import moe.styx.routes.watch.checkTrafficBuffers
import moe.styx.transaction
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.io.File
import kotlin.time.Clock
import kotlin.time.DurationUnit
import kotlin.time.toDuration

enum class Tasks(val seconds: Int, val run: () -> Unit, val initialWait: Int = 5) {

    CLEAN_UNREGISTERED(20, { cleanUnregistered() }, 10),

    REMOVE_DEV_DEVICES(120, { removeDevDevices() }, 10),

    REMOVE_WEB_TEMP_STUFF(120, { removeExpiredWebTokens() }, 10),

    BACKUP_DATABASE(86400, { println("Wew") }),

    SYNC_TRAFFIC(15, { checkTrafficBuffers() }, 10),

    SWEEP_LEGACY_PRESENCE(
        15,
        {
            runBlocking {
                GatewayRegistry.shared.sweepExpiredLegacy()
                GatewayRegistry.shared.disconnectExpiredSessions()
            }
        },
        15
    ),

    UPDATE_MAL_TOKENS(86400, { updateRefreshTokens() }, 30),

    SPRING_CLEANING(86400, { deleteUnusedData() }, 120)
}

private fun cleanUnregistered() {
    val now = Clock.System.now().epochSeconds
    transaction {
        UnregisteredDeviceTable.deleteWhere { codeExpiry less now }
    }
}

private fun removeDevDevices() {
    val now = Clock.System.now()
    var removed = 0
    transaction {
        val devDevices = DeviceTable.query { selectAll().where { isDevDevice neq 0 }.toList() }
        for (dd in devDevices) {
            if (!dd.isDevDevice.toBoolean() || dd.added == 0L)
                continue
            if (dd.added < now.minus(3.toDuration(DurationUnit.DAYS)).epochSeconds) {
                removed += DeviceTable.deleteWhere { GUID eq dd.GUID }
            }
        }
    }
    if (removed != 0) {
        Log.i { "Removed $removed dev devices." }
    }
}

private fun removeExpiredWebTokens() {
    val now = currentUnixSeconds()
    val removedWebLinks = transaction { WebTempLinkTable.deleteWhere { expiresAt less now } }
    val removedWebTokens = transaction { WebLoginTable.deleteWhere { expiresAt less now } }

    if (removedWebLinks != 0)
        Log.i { "Deleted $removedWebLinks temp links." }
    if (removedWebTokens != 0)
        Log.i { "Deleted $removedWebTokens web login tokens." }
}

private fun updateRefreshTokens() {
    val config = UnifiedConfig.current
    if (config.webConfig.malClientID.isBlank() || config.webConfig.malClientSecret.isBlank())
        return
    val now = Clock.System.now()
    val monthDuration = 30.toDuration(DurationUnit.DAYS).inWholeSeconds
    transaction {
        val users = UserTable.query { selectAll().where { malData.isNotNull() }.toList() }
        users.forEach { u ->
            if (u.malData!!.refreshTokenExpiry < (now.epochSeconds + monthDuration)) {
                val newData = NoRefreshMALClient.refreshTokenForUser(u)
                if (newData != null) {
                    UserTable.upsertItem(u.copy(malData = newData))
                }
            }
        }
    }
}

private fun deleteUnusedData() {
    var deletedImages = 0
    transaction {
        val media = MediaTable.query { selectAll().toList() }
        val images = ImageTable.query { selectAll().toList() }

        val unused = images.filter { img -> media.find { it.thumbID eqI img.GUID || it.bannerID eqI img.GUID } == null }
        if (unused.isNotEmpty()) {
            val files = File(UnifiedConfig.current.base.imageDir()).listFiles()
                ?.filter { it.isFile && it.extension.lowercase() in arrayOf("webp", "png", "jpg", "jpeg") }
                ?: emptyList<File>()
            if (files.isNotEmpty()) {
                unused.forEach { img ->
                    val result = ImageTable.deleteWhere { GUID eq img.GUID }.toBoolean()
                    if (result) {
                        val file = files.find { it.nameWithoutExtension eqI img.GUID }
                        if (file != null && file.exists()) {
                            runCatching { file.delete() }
                        }
                        deletedImages++
                    }
                }
            }
        }
    }
    if (deletedImages != 0)
        Log.i { "Deleted unused images: $deletedImages" }
}

// private fun springCleaning() {
//    getDBClient().executeAndClose {
//        val entries = getEntries()
//        val mediaList = getMedia()
//        val users = getUsers()
//
//        var deletedFavs = 0
//        val favs = getFavourites()
//        for (fav in favs) {
//            val media = mediaList.find { it.GUID eqI fav.mediaID }
//            val user = users.find { it.GUID eqI fav.userID }
//            if (media == null || user == null)
//                delete(fav).also { deletedFavs++ }
//        }
//
//        var deletedWatched = 0
//        val watched = getMediaWatched()
//        for (wat in watched) {
//            val entry = entries.find { it.GUID eqI wat.entryID }
//            val user = users.find { it.GUID eqI wat.userID }
//            if (entry == null || user == null)
//                delete(wat).also { deletedWatched++ }
//        }
//        var deletedImages = 0
//        if (config.imageDir.isNotBlank()) {
//            val files = File(config.imageDir).listFiles()?.filter { it.isFile && it.extension.lowercase() in arrayOf("webp", "png", "jpg") }
//                ?: emptyList<File>()
//            val images = getImages()
//            for (img in images) {
//                val media = mediaList.find { it.thumbID eqI img.GUID || it.bannerID eqI img.GUID }
//                if (media != null)
//                    continue
//                delete(img)
//                val imgFile = files.find { it.nameWithoutExtension eqI img.GUID }
//                if (imgFile != null && imgFile.exists())
//                    imgFile.delete()
//                deletedImages++
//            }
//        }
//
//        if (deletedWatched != 0 || deletedFavs != 0 || deletedImages != 0)
//            println(
//                "Spring Cleaning Complete:\n\n" +
//                        "Deleted MediaWatched entries: $deletedWatched\n" +
//                        "Deleted Favourites: $deletedFavs\n" +
//                        "Deleted unused images: $deletedImages\n"
//            )
//    }
// }
