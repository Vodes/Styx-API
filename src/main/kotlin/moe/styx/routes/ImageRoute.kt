package moe.styx.routes

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToByteArray
import moe.styx.common.cbor
import moe.styx.common.config.UnifiedConfig
import moe.styx.respondStyx
import java.io.File

private val ALLOWED_IMAGE_EXTENSIONS = setOf("webp", "png", "jpg")
internal const val MAX_IMAGE_BATCH_FILES = 50
internal const val MAX_IMAGE_BATCH_BYTES = 16L * 1024L * 1024L

internal fun resolveImageFile(root: File, fileParameter: String?): File? {
    if (fileParameter.isNullOrBlank()) return null
    val requested = File(fileParameter)
    if (fileParameter != requested.name || requested.extension.lowercase() !in ALLOWED_IMAGE_EXTENSIONS) {
        return null
    }
    val file = File(root, fileParameter).canonicalFile
    if (!file.toPath().startsWith(root.toPath()) || !file.exists() || !file.isFile) {
        return null
    }
    return file
}

@OptIn(ExperimentalSerializationApi::class)
fun Route.imageFile(
    imageDirProvider: () -> String = { UnifiedConfig.current.base.imageDir() },
    tokenChecker: suspend (String?, ApplicationCall) -> Boolean = ::checkToken
) {
    get("/i/{file}") {
        val fileParameter = call.parameters["file"]
        if (fileParameter == null ||
            fileParameter != File(fileParameter).name ||
            File(fileParameter).extension.lowercase() !in ALLOWED_IMAGE_EXTENSIONS
        ) {
            call.respondStyx(HttpStatusCode.BadRequest, "No image file requested!")
            return@get
        }
        val root = File(imageDirProvider()).canonicalFile
        val file = resolveImageFile(root, fileParameter)
        if (file == null) {
            call.respondStyx(HttpStatusCode.NotFound, "File not found!")
            return@get
        }
        call.response.header(HttpHeaders.CacheControl, "public, max-age=31536000, immutable")
        call.response.header(
            HttpHeaders.ContentDisposition,
            ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileName, file.name).toString()
        )
        call.respondFile(file)
    }

    post("/i/batch") {
        val form = call.receiveParameters()
        if (!tokenChecker(form["token"], call)) return@post

        val requestedFiles = form.getAll("file").orEmpty()
            .ifEmpty { form["files"]?.split(',').orEmpty() }
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_IMAGE_BATCH_FILES)
            .toList()

        if (requestedFiles.isEmpty()) {
            call.respondStyx(HttpStatusCode.BadRequest, "No image files requested!")
            return@post
        }

        val root = File(imageDirProvider()).canonicalFile
        val payload = LinkedHashMap<String, ByteArray>(requestedFiles.size)
        var totalBytes = 0L

        for (fileName in requestedFiles) {
            val file = resolveImageFile(root, fileName) ?: continue
            val fileLen = file.length()
            if (fileLen <= 0L) continue
            if (totalBytes + fileLen > MAX_IMAGE_BATCH_BYTES && payload.isNotEmpty()) break
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue
            payload[file.name] = bytes
            totalBytes += bytes.size
        }

        call.respondBytes(
            bytes = cbor.encodeToByteArray(payload),
            contentType = ContentType.Application.OctetStream,
            status = HttpStatusCode.OK
        )
    }
}
