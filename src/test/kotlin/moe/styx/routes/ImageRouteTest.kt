package moe.styx.routes

import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.cbor.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.compression.zstd.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromByteArray
import moe.styx.common.cbor
import moe.styx.common.json
import moe.styx.respondStyx
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalSerializationApi::class)
class ImageRouteTest {

    @Test
    fun singleImageSetsImmutableCacheControl() = testApplication {
        val tempDir = Files.createTempDirectory("styx-img-route-test").toFile()
        val sampleBytes = ByteArray(256) { (it * 7).toByte() }
        File(tempDir, "cover-1.webp").writeBytes(sampleBytes)

        try {
            install(ContentNegotiation) {
                json(json)
                cbor(cbor)
            }
            routing {
                imageFile(
                    imageDirProvider = { tempDir.absolutePath },
                    tokenChecker = { _, _ -> true }
                )
            }

            val resp = client.get("/i/cover-1.webp")
            assertEquals(HttpStatusCode.OK, resp.status)
            assertEquals("public, max-age=31536000, immutable", resp.headers[HttpHeaders.CacheControl])
            assertContentEquals(sampleBytes, resp.bodyAsBytes())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun batchImageReturnsCborMapWithoutCompressionAndSkipsInvalidEntries() = testApplication {
        val tempDir = Files.createTempDirectory("styx-img-batch-test").toFile()
        val outsideFile = File(tempDir.parentFile, "secret-outside.webp")
        val bytesA = ByteArray(1500) { (it % 251).toByte() }
        val bytesB = ByteArray(1800) { ((it * 3) % 251).toByte() }
        File(tempDir, "a.webp").writeBytes(bytesA)
        File(tempDir, "b.jpg").writeBytes(bytesB)
        File(tempDir, "ignored.txt").writeText("not an image")
        outsideFile.writeBytes(ByteArray(300) { 1 })

        try {
            install(Compression) {
                zstd {
                    priority = 1.0
                    minimumSize(100)
                    matchContentType(ContentType.Application.Json, ContentType.Application.Cbor)
                }
            }
            install(ContentNegotiation) {
                json(json)
                cbor(cbor)
            }
            routing {
                imageFile(
                    imageDirProvider = { tempDir.absolutePath },
                    tokenChecker = { token, call ->
                        if (token == "valid-token") {
                            true
                        } else {
                            call.respondStyx(HttpStatusCode.Unauthorized, "Unauthorized")
                            false
                        }
                    }
                )
            }

            // Unauthorized request rejected
            val unauth = client.submitForm(
                "/i/batch",
                formParameters = Parameters.build {
                    append("token", "bad")
                    append("file", "a.webp")
                }
            )
            assertEquals(HttpStatusCode.Unauthorized, unauth.status)

            // Valid batch request returns only allowed existing files, uncompressed as octet-stream
            val resp = client.submitForm(
                "/i/batch",
                formParameters = Parameters.build {
                    append("token", "valid-token")
                    append("file", "a.webp")
                    append("file", "missing.webp")
                    append("file", "ignored.txt")
                    append("file", "../${outsideFile.name}")
                    append("file", "b.jpg")
                    append("file", "a.webp")
                }
            ) {
                header(HttpHeaders.AcceptEncoding, "zstd")
            }

            assertEquals(HttpStatusCode.OK, resp.status)
            assertEquals(ContentType.Application.OctetStream, resp.contentType()?.withoutParameters())
            assertNull(resp.headers[HttpHeaders.ContentEncoding])

            val decoded = cbor.decodeFromByteArray<Map<String, ByteArray>>(resp.bodyAsBytes())
            assertEquals(setOf("a.webp", "b.jpg"), decoded.keys)
            assertContentEquals(bytesA, decoded["a.webp"])
            assertContentEquals(bytesB, decoded["b.jpg"])
            assertFalse(decoded.containsKey("ignored.txt"))
            assertFalse(decoded.containsKey(outsideFile.name))
        } finally {
            outsideFile.delete()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun batchImageRespectsFileCap() = testApplication {
        val tempDir = Files.createTempDirectory("styx-img-cap-test").toFile()
        repeat(MAX_IMAGE_BATCH_FILES + 10) { idx ->
            File(tempDir, "img-$idx.webp").writeBytes(ByteArray(128) { idx.toByte() })
        }

        try {
            install(ContentNegotiation) {
                json(json)
                cbor(cbor)
            }
            routing {
                imageFile(
                    imageDirProvider = { tempDir.absolutePath },
                    tokenChecker = { _, _ -> true }
                )
            }

            val resp = client.submitForm(
                "/i/batch",
                formParameters = Parameters.build {
                    append("token", "ok")
                    repeat(MAX_IMAGE_BATCH_FILES + 10) { idx ->
                        append("file", "img-$idx.webp")
                    }
                }
            )

            assertEquals(HttpStatusCode.OK, resp.status)
            val decoded = cbor.decodeFromByteArray<Map<String, ByteArray>>(resp.bodyAsBytes())
            assertEquals(MAX_IMAGE_BATCH_FILES, decoded.size)
            assertTrue(decoded.containsKey("img-0.webp"))
            assertFalse(decoded.containsKey("img-$MAX_IMAGE_BATCH_FILES.webp"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
