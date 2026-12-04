package moe.styx

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.cbor.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.compression.zstd.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromByteArray
import moe.styx.common.cbor
import moe.styx.common.data.Image
import moe.styx.common.data.Media
import moe.styx.common.data.MediaEntry
import moe.styx.common.data.MediaInfo
import moe.styx.common.data.MediaWatched
import moe.styx.common.http.getNativeClient
import moe.styx.common.json
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalSerializationApi::class)
class CborZstdNegotiationTest {

    private val sampleMedia = List(40) { idx ->
        Media(
            GUID = "media-$idx",
            name = "Sample Anime $idx",
            nameJP = "サンプルアニメ $idx",
            nameEN = "Sample Anime EN $idx",
            synopsisEN = "A detailed synopsis for sample anime $idx. ".repeat(4),
            synopsisDE = "Eine Beschreibung für Sample Anime $idx. ".repeat(4),
            thumbID = "thumb-$idx",
            bannerID = "banner-$idx",
            categoryID = "cat-1",
            genres = "Action, Drama, Sci-Fi",
            tags = "Space, Mecha",
            isSeries = 1,
            added = 1_700_000_000L + idx
        )
    }

    private val sampleEntries = List(40) { idx ->
        MediaEntry(
            GUID = "entry-$idx",
            mediaID = "media-${idx % 10}",
            timestamp = 1_700_000_000L + idx * 60,
            entryNumber = "${idx + 1}",
            nameEN = "Episode ${idx + 1}",
            nameDE = "Folge ${idx + 1}",
            synopsisEN = "Episode ${idx + 1} synopsis text. ".repeat(4),
            synopsisDE = null,
            thumbID = "entry-thumb-$idx",
            filePath = "/var/Anime/Sample/Episode_${idx + 1}.mkv",
            fileSize = 450_000_000L + idx * 1024L,
            originalName = "[SubGroup] Sample - ${idx + 1} [1080p].mkv"
        )
    }

    private val sampleMediaInfo = List(40) { idx ->
        MediaInfo(
            entryID = "entry-$idx",
            videoCodec = "HEVC",
            videoBitdepth = 10,
            videoRes = "1920x1080",
            hasEnglishDub = idx % 2,
            hasGermanDub = 0,
            hasGermanSub = 1
        )
    }

    private val sampleImages = List(40) { idx ->
        Image(
            GUID = "img-$idx",
            hasWEBP = 1,
            hasPNG = 0,
            hasJPG = 1,
            externalURL = null,
            type = 0
        )
    }

    private val sampleWatched = List(40) { idx ->
        MediaWatched(
            entryID = "entry-$idx",
            userID = "user-1",
            lastWatched = 1_700_000_000L + idx * 30,
            progress = 1200L + idx,
            progressPercent = 85.5f,
            maxProgress = 92.0f
        )
    }

    @Test
    fun negotiatesCborAndJsonWithZstdOverNetty() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val server = embeddedServer(
            Netty,
            environment = applicationEnvironment {},
            configure = {
                connector {
                    host = "127.0.0.1"
                    this.port = port
                }
            },
            module = {
                install(Compression) {
                    gzip {
                        priority = 0.5
                        matchContentType(ContentType.Text.Any, ContentType.Application.Json, ContentType.Application.Cbor)
                    }
                    zstd {
                        priority = 1.0
                        minimumSize(1048)
                        matchContentType(
                            ContentType.Text.Any,
                            ContentType.Application.Json,
                            ContentType.Application.Cbor,
                            ContentType.Application.Xml
                        )
                    }
                }
                install(ContentNegotiation) {
                    json(json)
                    cbor(cbor)
                }
                routing {
                    get("/test/media") { call.respond(HttpStatusCode.OK, sampleMedia) }
                    get("/test/entries") { call.respond(HttpStatusCode.OK, sampleEntries) }
                    get("/test/mediainfo") { call.respond(HttpStatusCode.OK, sampleMediaInfo) }
                    get("/test/images") { call.respond(HttpStatusCode.OK, sampleImages) }
                    get("/test/watched") { call.respond(HttpStatusCode.OK, sampleWatched) }
                }
            }
        ).start(wait = false)

        val baseUrl = "http://127.0.0.1:$port"
        val preferCborHeader = "${ContentType.Application.Cbor}, ${ContentType.Application.Json};q=0.9"
        try {
            getNativeClient(enableZstd = true).use { client ->
                // 1. Verify raw wire Content-Encoding: zstd for CBOR (explicit Accept-Encoding bypasses OkHttp auto-decode)
                val rawCborResp = client.get("$baseUrl/test/media") {
                    header(HttpHeaders.Accept, preferCborHeader)
                    header(HttpHeaders.AcceptEncoding, "zstd")
                }
                assertEquals(HttpStatusCode.OK, rawCborResp.status)
                assertEquals(ContentType.Application.Cbor, rawCborResp.contentType()?.withoutParameters())
                assertEquals("zstd", rawCborResp.headers[HttpHeaders.ContentEncoding])
                val compressedBytes = rawCborResp.bodyAsBytes()
                assertTrue(compressedBytes.size > 4)
                // Zstd magic number: 0x28 0xB5 0x2F 0xFD
                assertEquals(0x28.toByte(), compressedBytes[0])
                assertEquals(0xB5.toByte(), compressedBytes[1])
                assertEquals(0x2F.toByte(), compressedBytes[2])
                assertEquals(0xFD.toByte(), compressedBytes[3])

                // 2. Verify transparent OkHttp Zstd decoding for all 5 heavy CBOR types with q-value Accept header
                val cborMediaResp = client.get("$baseUrl/test/media") { header(HttpHeaders.Accept, preferCborHeader) }
                assertEquals(ContentType.Application.Cbor, cborMediaResp.contentType()?.withoutParameters())
                assertEquals(sampleMedia, cbor.decodeFromByteArray<List<Media>>(cborMediaResp.bodyAsBytes()))

                val cborEntriesResp = client.get("$baseUrl/test/entries") { header(HttpHeaders.Accept, preferCborHeader) }
                assertEquals(ContentType.Application.Cbor, cborEntriesResp.contentType()?.withoutParameters())
                assertEquals(sampleEntries, cbor.decodeFromByteArray<List<MediaEntry>>(cborEntriesResp.bodyAsBytes()))

                val cborInfoResp = client.get("$baseUrl/test/mediainfo") { header(HttpHeaders.Accept, preferCborHeader) }
                assertEquals(ContentType.Application.Cbor, cborInfoResp.contentType()?.withoutParameters())
                assertEquals(sampleMediaInfo, cbor.decodeFromByteArray<List<MediaInfo>>(cborInfoResp.bodyAsBytes()))

                val cborImagesResp = client.get("$baseUrl/test/images") { header(HttpHeaders.Accept, preferCborHeader) }
                assertEquals(ContentType.Application.Cbor, cborImagesResp.contentType()?.withoutParameters())
                assertEquals(sampleImages, cbor.decodeFromByteArray<List<Image>>(cborImagesResp.bodyAsBytes()))

                val cborWatchedResp = client.get("$baseUrl/test/watched") { header(HttpHeaders.Accept, preferCborHeader) }
                assertEquals(ContentType.Application.Cbor, cborWatchedResp.contentType()?.withoutParameters())
                assertEquals(sampleWatched, cbor.decodeFromByteArray<List<MediaWatched>>(cborWatchedResp.bodyAsBytes()))

                // 3. Verify default/JSON still works for backwards compatibility
                val jsonMediaResp = client.get("$baseUrl/test/media")
                assertEquals(HttpStatusCode.OK, jsonMediaResp.status)
                assertEquals(ContentType.Application.Json, jsonMediaResp.contentType()?.withoutParameters())
                assertEquals(sampleMedia, json.decodeFromString<List<Media>>(jsonMediaResp.bodyAsText()))

                val explicitJsonResp = client.get("$baseUrl/test/images") {
                    header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                }
                assertEquals(HttpStatusCode.OK, explicitJsonResp.status)
                assertEquals(ContentType.Application.Json, explicitJsonResp.contentType()?.withoutParameters())
                assertEquals(sampleImages, json.decodeFromString<List<Image>>(explicitJsonResp.bodyAsText()))
            }
        } finally {
            server.stop(500, 1000)
        }
    }
}
