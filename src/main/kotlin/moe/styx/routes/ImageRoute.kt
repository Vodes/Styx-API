package moe.styx.routes

import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import moe.styx.common.config.UnifiedConfig
import moe.styx.respondStyx
import java.io.File

fun Route.imageFile() {
    val config = UnifiedConfig.current.base
    get("/i/{file}") {
        val fileParameter = call.parameters["file"]
        if (fileParameter == null ||
            fileParameter != File(fileParameter).name ||
            File(fileParameter).extension.lowercase() !in setOf("webp", "png", "jpg")
        ) {
            call.respondStyx(HttpStatusCode.BadRequest, "No image file requested!")
            return@get
        }
        val root = File(config.imageDir()).canonicalFile
        val file = File(root, fileParameter).canonicalFile
        if (!file.toPath().startsWith(root.toPath()) || !file.exists() || !file.isFile) {
            call.respondStyx(HttpStatusCode.NotFound, "File not found!")
            return@get
        }
        call.response.header(
            HttpHeaders.ContentDisposition,
            ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, file.name).toString()
        )
        call.respondFile(file)
    }
}
