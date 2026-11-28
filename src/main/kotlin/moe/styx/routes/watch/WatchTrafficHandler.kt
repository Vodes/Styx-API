package moe.styx.routes.watch

import io.netty.channel.ChannelDuplexHandler
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelPromise
import io.netty.handler.codec.http.HttpContent
import io.netty.handler.codec.http.HttpResponse
import io.netty.handler.codec.http.LastHttpContent
import moe.styx.common.util.Log

const val TRAFFIC_DEVICE_HEADER = "X-Styx-Traffic-Device"

class WatchTrafficHandler(
    private val recordTraffic: Boolean = true,
    private val onTraffic: (deviceId: String, bytes: Long) -> Unit = ::addTraffic
) : ChannelDuplexHandler() {

    private class ActiveResponse(val deviceId: String) {
        var confirmedBytes: Long = 0L
        var logged: Boolean = false
    }

    private var activeResponse: ActiveResponse? = null

    override fun write(ctx: ChannelHandlerContext, msg: Any, promise: ChannelPromise) {
        var writePromise = promise

        if (msg is HttpResponse) {
            val deviceId = msg.headers().get(TRAFFIC_DEVICE_HEADER)
            if (deviceId != null) {
                msg.headers().remove(TRAFFIC_DEVICE_HEADER)
            }
            activeResponse = if (!deviceId.isNullOrBlank() && msg.status().code() in 200..299) {
                ActiveResponse(deviceId)
            } else {
                null
            }
        }

        if (msg is HttpContent) {
            val response = activeResponse
            if (response != null) {
                val chunkBytes = msg.content().readableBytes().toLong()
                val isLast = msg is LastHttpContent
                if (chunkBytes > 0L || isLast) {
                    if (writePromise.isVoid) {
                        writePromise = ctx.newPromise()
                    }
                    writePromise.addListener { future ->
                        if (future.isSuccess && chunkBytes > 0L) {
                            response.confirmedBytes += chunkBytes
                            if (recordTraffic) {
                                onTraffic(response.deviceId, chunkBytes)
                            }
                        }
                        if (isLast) {
                            logResponseTotal(response, aborted = !future.isSuccess)
                        }
                    }
                }
            }
        }

        if (msg is LastHttpContent) {
            activeResponse = null
        }

        ctx.write(msg, writePromise)
    }

    override fun close(ctx: ChannelHandlerContext, promise: ChannelPromise) {
        activeResponse?.let { logResponseTotal(it, aborted = true) }
        activeResponse = null
        super.close(ctx, promise)
    }

    override fun channelInactive(ctx: ChannelHandlerContext) {
        activeResponse?.let { logResponseTotal(it, aborted = true) }
        activeResponse = null
        super.channelInactive(ctx)
    }

    private fun logResponseTotal(response: ActiveResponse, aborted: Boolean) {
        if (response.logged || response.confirmedBytes <= 0L) return
        response.logged = true
        Log.d {
            val suffix = if (aborted) " (aborted)" else ""
            "Watch traffic for device ${response.deviceId}: ${response.confirmedBytes} bytes$suffix"
        }
    }
}
