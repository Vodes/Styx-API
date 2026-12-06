package moe.styx

import io.ktor.http.*
import io.ktor.serialization.kotlinx.cbor.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.autohead.*
import io.ktor.server.plugins.compression.*
import io.ktor.server.plugins.compression.zstd.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.defaultheaders.*
import io.ktor.server.plugins.partialcontent.*
import io.ktor.server.routing.*
import io.ktor.server.sessions.*
import io.ktor.server.websocket.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.ExperimentalSerializationApi
import moe.styx.common.cbor
import moe.styx.common.config.UnifiedConfig
import moe.styx.common.json
import moe.styx.common.util.Log
import moe.styx.db.DBClient
import moe.styx.gateway.GatewayRegistry
import moe.styx.misc.startParsing
import moe.styx.routes.*
import moe.styx.routes.watch.WatchTrafficHandler
import moe.styx.routes.watch.checkTrafficBuffers
import moe.styx.tasks.startTasks
import java.io.File
import kotlin.time.Duration.Companion.seconds

const val USE_NGINX_TRAFFIC_ENV = "STYX_USE_NGINX_TRAFFIC"

var secretsFile: File = File("SECRETS")

val dbClient by lazy {
    DBClient(
        "jdbc:postgresql://${UnifiedConfig.current.dbConfig.host()}/Styx",
        "org.postgresql.Driver",
        UnifiedConfig.current.dbConfig.user(),
        UnifiedConfig.current.dbConfig.pass(),
        20
    )
}

fun loadDBConfig() {
    secretsFile = File(UnifiedConfig.configFile.parentFile, "SECRETS")
    if (!secretsFile.exists() || secretsFile.readText().isBlank()) {
        println(
            "Make sure you have a secrets file in your API directory.\nThis should contain all valid app-secrets for auth. Separated by a newline."
        )
    }

    dbClient.transaction { dbClient.createTables() }
    Log.debugEnabled = UnifiedConfig.current.debug()
}

fun <T> transaction(block: () -> T): T = dbClient.transaction { block() }

fun main() {
    loadDBConfig()
    startTasks()

    val useNginxTraffic = System.getenv(USE_NGINX_TRAFFIC_ENV).equals("true", ignoreCase = true)
    if (useNginxTraffic) {
        Log.i { "Using legacy Nginx log parsing for watch traffic ($USE_NGINX_TRAFFIC_ENV=true)." }
        startParsing()
    } else {
        Log.i { "Using native Netty watch traffic tracking." }
    }

    embeddedServer(
        Netty,
        environment = applicationEnvironment {},
        configure = {
            connector {
                host = UnifiedConfig.current.apiConfig.serveHost()
                port = UnifiedConfig.current.apiConfig.servePort
            }
            // WatchRoute sets X-Accel-Buffering: no, so downstream backpressure stalls reach Netty directly;
            // Ktor's default 10s WriteTimeoutHandler drops active streams during low-bitrate cache pauses.
            responseWriteTimeoutSeconds = 120
            tcpKeepAlive = true
            channelPipelineConfig = {
                if (get("http1") != null) {
                    addBefore("http1", "watchTrafficTracker", WatchTrafficHandler(recordTraffic = !useNginxTraffic))
                }
            }
        },
        module = Application::module
    ).start(wait = true)
}

@OptIn(ExperimentalSerializationApi::class)
fun Application.module() {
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
    install(DefaultHeaders) {
        header("X-Engine", "Ktor")
    }
    install(PartialContent) {
        maxRangeCount = 5
    }
    install(ContentNegotiation) {
        json(json)
        cbor(cbor)
    }
    install(AutoHeadResponse)
    install(Sessions)
    install(WebSockets) {
        pingPeriod = 20.seconds
        timeout = 15.seconds
        maxFrameSize = 64 * 1024L
        masking = false
    }

    monitor.subscribe(ApplicationStopped) {
        runBlocking { GatewayRegistry.shared.shutdown() }
        checkTrafficBuffers()
    }

    routing {
        deviceLogin()
        deviceCreate()
        deviceFirstAuth()
        userMALRoutes()

        media()
        userMediaPrefs()
        favourites()
        watched()
        watch()
        imageFile()

        gateway()
        heartbeat()

        changes()
        mpvRoute()
        downloadVersions()
        download()
        proxyServers()
    }
}
