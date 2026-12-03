package me.padej.control

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.mojang.logging.LogUtils
import java.io.ByteArrayOutputStream
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.URI
import java.net.ProxySelector
import java.net.UnknownHostException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.net.http.WebSocket
import java.net.http.WebSocketHandshakeException
import java.nio.ByteBuffer
import java.time.Duration
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CompletionStage
import java.util.concurrent.CompletionException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException

internal const val MAX_WIRE_SIZE = 2 * 1024 * 1024
internal const val WIRE_HEADER_SIZE = 25
internal const val RELAY_VERSION = 2
internal const val INVALID_PASSWORD_CLOSE = 4001
internal const val PLAY_FRAME: Byte = 0
internal const val CONFIGURATION_FRAME: Byte = 1
private const val MAX_CONTROL_SIZE = 4096
private const val HEARTBEAT_INTERVAL_SECONDS = 2L
private const val HEARTBEAT_TIMEOUT_NANOS = 30_000_000_000L
private const val SEND_TIMEOUT_SECONDS = 15L
private const val HEARTBEAT_PING = """{"type":"ping"}"""
private const val RECEIVE_HIGH_WATER_MESSAGES = 512
private const val RECEIVE_HIGH_WATER_BYTES = 8 * MAX_WIRE_SIZE
private const val MAX_PENDING_PINGS = 32

internal data class RelayInfo(val instant: Boolean, val passwordRequired: Boolean)

private class RelayDiscoveryException(message: String) : Exception(message)

internal fun relayNetworkFailure(error: Throwable): String {
    val cause = generateSequence(error) { (it as? CompletionException)?.cause }.last()
    return when (cause) {
        is RelayDiscoveryException -> cause.message.orEmpty()
        is WebSocketHandshakeException -> "WebSocket upgrade returned HTTP ${cause.response.statusCode()}"
        is SSLException -> "TLS handshake failed"
        is HttpTimeoutException -> "connection timed out"
        is UnknownHostException -> "unknown hostname"
        is NoRouteToHostException -> "no route to host"
        is ConnectException -> "TCP connection failed"
        is SocketException -> cause.message?.takeIf { it.isNotBlank() } ?: "SocketException"
        else -> cause.javaClass.simpleName
    }
}

internal fun controlMessage(type: String, vararg fields: Pair<String, Any>): JsonObject = JsonObject().apply {
    addProperty("type", type)
    fields.forEach { (key, value) ->
        when (value) {
            is Boolean -> addProperty(key, value)
            is Number -> addProperty(key, value)
            else -> addProperty(key, value.toString())
        }
    }
}

internal class RelaySocket : WebSocket.Listener {
    sealed interface Incoming {
        data class Control(val message: JsonObject) : Incoming
        data class Minecraft(val packet: ByteArray, val receivedAt: Long = System.nanoTime()) : Incoming
    }

    private val closed = AtomicBoolean()
    private val text = StringBuilder()
    private val binary = ByteArrayOutputStream()
    private val incoming = ArrayDeque<Incoming>()
    private var incomingSize = 0
    private val outgoing = ArrayDeque<Any>()
    private var outgoingSize = 0
    private var writing = false
    private var heartbeat: ScheduledFuture<*>? = null
    private var pingPending = false
    private val sentPings = ArrayDeque<Long>()
    private var untrackedPings = 0L
    private var readsPaused = false
    @Volatile private var lastReceivedAt = 0L
    @Volatile var pingNanos: Long? = null
        private set
    @Volatile private var socket: WebSocket? = null
    @Volatile var closeReason = "Relay disconnected"
        private set
    @Volatile var closeStatus: Int? = null
        private set
    @Volatile var closeFailure: Throwable? = null
        private set
    val isClosed get() = closed.get()

    fun open(uri: URI, hello: JsonObject) {
        send(hello)
        http(uri).newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5)).buildAsync(uri, this)
            .whenComplete { _, error ->
                if (error != null) close("Relay connection failed: ${relayNetworkFailure(error)}", failure = error)
            }
    }

    override fun onOpen(webSocket: WebSocket) {
        synchronized(this) {
            if (closed.get()) {
                webSocket.abort()
                return
            }
            socket = webSocket
            lastReceivedAt = System.nanoTime()
            writeNext()
            pingPending = true
            heartbeat = HEARTBEATS.scheduleAtFixedRate(::tickHeartbeat,
                HEARTBEAT_INTERVAL_SECONDS, HEARTBEAT_INTERVAL_SECONDS, TimeUnit.SECONDS)
        }
        webSocket.request(1)
    }

    fun send(message: JsonObject) = enqueue(message.toString())

    fun send(id: UUID, sequence: Long, kind: Byte, packet: ByteArray) {
        val frame = ByteBuffer.allocate(WIRE_HEADER_SIZE + packet.size)
            .putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).putLong(sequence).put(kind).put(packet)
        enqueue(frame.array())
    }

    @Synchronized
    private fun enqueue(message: Any) {
        if (closed.get()) return
        val size = sizeOf(message)
        if (size > MAX_WIRE_SIZE || outgoing.size >= 1024 || outgoingSize + size > 16 * MAX_WIRE_SIZE) {
            close("Relay send queue exceeded its limit")
            return
        }
        outgoing.addLast(message)
        outgoingSize += size
        writeNext()
    }

    private fun sizeOf(message: Any): Int = if (message is ByteArray) message.size else (message as String).length

    @Synchronized
    private fun receive(message: Incoming) {
        if (closed.get()) return
        val size = incomingSizeOf(message)
        if (incoming.size >= 1024 || incomingSize + size > 16 * MAX_WIRE_SIZE) {
            close("Relay receive queue exceeded its limit")
            return
        }
        incoming.addLast(message)
        incomingSize += size
    }

    @Synchronized
    fun next(allowMinecraft: Boolean): Incoming? {
        if (!allowMinecraft && incoming.peekFirst() is Incoming.Minecraft) return null
        val message = incoming.pollFirst() ?: return null
        incomingSize -= incomingSizeOf(message)
        if (readsPaused && incoming.size <= RECEIVE_HIGH_WATER_MESSAGES / 2 &&
            incomingSize <= RECEIVE_HIGH_WATER_BYTES / 2) {
            readsPaused = false
            lastReceivedAt = System.nanoTime()
            if (!closed.get()) socket?.request(1)
        }
        return message
    }

    @Synchronized
    private fun requestNext(webSocket: WebSocket) {
        if (closed.get()) return
        readsPaused = incoming.size >= RECEIVE_HIGH_WATER_MESSAGES || incomingSize >= RECEIVE_HIGH_WATER_BYTES
        if (!readsPaused) webSocket.request(1)
    }

    @Synchronized
    fun canQueueSnapshotChunk(): Boolean =
        !closed.get() && outgoing.size < 64 && outgoingSize < 2 * MAX_WIRE_SIZE

    private fun incomingSizeOf(message: Incoming): Int = when (message) {
        is Incoming.Control -> MAX_CONTROL_SIZE
        is Incoming.Minecraft -> message.packet.size
    }

    private fun writeNext() {
        val current = socket ?: return
        if (writing || closed.get()) return
        val next = if (pingPending) {
            pingPending = false
            if (untrackedPings == 0L && sentPings.size < MAX_PENDING_PINGS) {
                sentPings.addLast(System.nanoTime())
            } else {
                untrackedPings++
            }
            HEARTBEAT_PING
        } else {
            outgoing.pollFirst()?.also { outgoingSize -= sizeOf(it) } ?: return
        }
        writing = true
        val sent = if (next is ByteArray) current.sendBinary(ByteBuffer.wrap(next), true)
            else current.sendText(next as String, true)
        sent.orTimeout(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS).whenCompleteAsync { _, error ->
            synchronized(this) {
                writing = false
                if (error != null) close("Relay send failed: ${relayNetworkFailure(error)}", failure = error) else writeNext()
            }
        }
    }

    @Synchronized
    private fun tickHeartbeat() {
        if (closed.get()) return
        if (!readsPaused && System.nanoTime() - lastReceivedAt > HEARTBEAT_TIMEOUT_NANOS) {
            close("Relay heartbeat timed out")
        } else {
            // Heartbeats can pass queued gameplay packets without changing their order.
            pingPending = true
            writeNext()
        }
    }

    @Synchronized
    private fun recordPong() {
        val now = System.nanoTime()
        val sent = sentPings.pollFirst()
        if (sent != null) {
            val elapsed = now - sent
            if (elapsed < HEARTBEAT_TIMEOUT_NANOS) pingNanos = elapsed
        } else if (untrackedPings > 0) {
            untrackedPings--
        }
    }

    override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
        lastReceivedAt = System.nanoTime()
        if (text.length + data.length > MAX_CONTROL_SIZE) {
            close("Relay text message exceeded its limit")
            return null
        }
        text.append(data)
        if (last) {
            try {
                val message = JsonParser.parseString(text.toString()).asJsonObject
                if (message.get("type")?.asString == "pong") recordPong() else receive(Incoming.Control(message))
            } catch (error: RuntimeException) {
                close("Invalid relay text message", failure = error)
            }
            text.setLength(0)
        }
        requestNext(webSocket)
        return null
    }

    override fun onBinary(webSocket: WebSocket, data: ByteBuffer, last: Boolean): CompletionStage<*>? {
        lastReceivedAt = System.nanoTime()
        if (binary.size() + data.remaining() > MAX_WIRE_SIZE) {
            close("Relay binary message exceeded its limit")
            return null
        }
        val bytes = ByteArray(data.remaining())
        data.get(bytes)
        binary.writeBytes(bytes)
        if (last) {
            receive(Incoming.Minecraft(binary.toByteArray()))
            binary.reset()
        }
        requestNext(webSocket)
        return null
    }

    override fun onError(webSocket: WebSocket, error: Throwable) {
        if (isClosed) return
        LogUtils.getLogger().debug("Relay WebSocket failed while receiving", error)
        close("Relay receive failed: ${relayNetworkFailure(error)}", failure = error)
    }

    override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
        close(if (reason.isBlank()) "Relay closed (status $statusCode)" else reason, status = statusCode)
        return null
    }

    @Synchronized
    fun close(reason: String = "Relay disconnected", status: Int? = null, failure: Throwable? = null) {
        if (closed.get()) return
        closeReason = reason
        closeStatus = status
        closeFailure = failure
        closed.set(true)
        heartbeat?.cancel(false)
        heartbeat = null
        sentPings.clear()
        pingNanos = null
        outgoing.clear()
        outgoingSize = 0
        incoming.clear()
        incomingSize = 0
        socket?.abort()
    }

    companion object {
        private val HEARTBEATS = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "Control relay heartbeat").apply { isDaemon = true }
        }
        private val HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
        private val DIRECT_HTTP = HttpClient.newBuilder().proxy(ProxySelector.of(null))
            .connectTimeout(Duration.ofSeconds(5)).build()

        private fun http(uri: URI) = if (uri.scheme == "ws") DIRECT_HTTP else HTTP

        fun discover(uri: URI): java.util.concurrent.CompletableFuture<RelayInfo> {
            val scheme = if (uri.scheme == "wss") "https" else "http"
            val request = HttpRequest.newBuilder(URI("$scheme:${uri.rawSchemeSpecificPart}"))
                .timeout(Duration.ofSeconds(5)).method("HEAD", HttpRequest.BodyPublishers.noBody()).build()
            return http(uri).sendAsync(request, HttpResponse.BodyHandlers.discarding()).thenApply { response ->
                val headers = response.headers()
                if (response.statusCode() != 200) {
                    throw RelayDiscoveryException("HEAD returned HTTP ${response.statusCode()}")
                }
                if (headers.firstValue("x-control-protocol").orElse(null)?.toIntOrNull() != RELAY_VERSION) {
                    throw RelayDiscoveryException("missing or incompatible relay protocol header")
                }
                RelayInfo(
                    headers.firstValue("x-control-instant").orElseThrow().toBooleanStrict(),
                    headers.firstValue("x-control-password").orElseThrow().toBooleanStrict(),
                )
            }
        }
    }
}
