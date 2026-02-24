package com.ketty.internal

import com.actors.ActorRef
import com.ketty.BackpressureMonitor
import com.ketty.HttpResponse
import com.ketty.actors.RouterMsg
import kotlinx.coroutines.*
import org.slf4j.LoggerFactory
import java.io.BufferedInputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * ═══════════════════════════════════════════════════════════════════
 * TCP ACCEPTOR — Network Layer
 * ═══════════════════════════════════════════════════════════════════
 *
 * A thin coroutine-based TCP accept loop. Runs on [Dispatchers.IO]
 * so blocking socket operations don't starve the coroutine threadpool.
 *
 * For each accepted socket, a new connection-handler coroutine is
 * launched. The handler:
 *   1. Parses one HTTP/1.1 request from the socket.
 *   2. Calls routerRef.ask() — SUSPENDS if RouterActor mailbox is full.
 *      This is where end-to-end backpressure kicks in:
 *        ask() suspends → coroutine stops reading → OS buffer fills →
 *        TCP window closes → client backs off.
 *   3. Writes the response.
 *   4. Repeats for keep-alive connections.
 *
 * Connection isolation: each connection is an independent coroutine
 * in a SupervisorScope. One crashing connection does not kill others.
 */
internal class TcpAcceptor(
    private val host: String,
    private val port: Int,
    private val routerRef: ActorRef<RouterMsg>,
    private val monitor: BackpressureMonitor,
    private val requestTimeout: Duration = 30.seconds,
    private val maxConnections: Int = 10_000
) {
    private val log = LoggerFactory.getLogger(TcpAcceptor::class.java)

    /**
     * Start the accept loop. Returns a [Job] that can be cancelled to shut down.
     */
    fun start(scope: CoroutineScope): Job {
        val serverSocket = ServerSocket(port, /* backlog= */ 128).also { ss ->
            ss.reuseAddress = true
            ss.soTimeout = 500   // accept() unblocks every 500 ms so cancellation can propagate
            log.info("Ketty listening on {}:{}", host, port)
        }

        return scope.launch(Dispatchers.IO) {
            val connectionScope = CoroutineScope(coroutineContext + SupervisorJob())
            try {
                while (isActive) {
                    val clientSocket: Socket = try {
                        serverSocket.accept()
                    } catch (e: SocketTimeoutException) {
                        continue   // soTimeout elapsed — re-check isActive
                    } catch (e: SocketException) {
                        if (!isActive) break   // normal shutdown
                        log.warn("Accept failed: {}", e.message)
                        continue
                    }

                    val connCount = monitor.activeConnections.get()
                    if (connCount >= maxConnections) {
                        log.warn("Max connections reached ({}), rejecting", connCount)
                        sendQuickReject(clientSocket)
                        continue
                    }

                    connectionScope.launch { handleConnection(clientSocket) }
                }
            } finally {
                connectionScope.cancel()
                serverSocket.close()
                log.info("TCP acceptor stopped")
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // Connection Handler
    // ─────────────────────────────────────────────────────────────────

    private suspend fun handleConnection(socket: Socket) {
        socket.soTimeout = requestTimeout.inWholeMilliseconds.toInt()
        monitor.connectionOpened()

        try {
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            while (!socket.isClosed) {
                // Parse
                val request = withContext(Dispatchers.IO) {
                    try { HttpParser.parse(input) }
                    catch (e: HttpParseException) {
                        log.debug("Bad request: {}", e.message)
                        null
                    }
                } ?: break

                monitor.requestReceived()

                val keepAlive = request.header("connection")?.lowercase() != "close"
                    && request.headers["http-version"] != "HTTP/1.0"

                // Route via ask — this is where backpressure lives.
                // If the RouterActor mailbox is full, ask() suspends here,
                // which stops us from reading the next request, which fills
                // the OS TCP buffer, which closes the TCP window.
                val response: HttpResponse = try {
                    withTimeout(requestTimeout) {
                        routerRef.ask { replyTo ->
                            RouterMsg.Route(request, replyTo)
                        }
                    }
                } catch (e: TimeoutCancellationException) {
                    monitor.backpressureEvent()
                    log.warn("[trace={}] Request timed out waiting for router", request.traceId)
                    HttpResponse.serviceUnavailable("Request timed out")
                } catch (e: Exception) {
                    monitor.handlerError()
                    log.error("[trace={}] Unexpected routing error", request.traceId, e)
                    HttpResponse.internalError("Internal routing error")
                }

                if (response.status >= 500) monitor.handlerError()

                // Write response
                withContext(Dispatchers.IO) {
                    HttpEncoder.write(output, response, request.traceId, keepAlive)
                }
                monitor.responseSent()

                if (!keepAlive || response.status == 503) break
            }
        } catch (e: SocketException) {
            // Connection reset / closed by peer — normal
            log.trace("Connection closed: {}", e.message)
        } catch (e: IOException) {
            log.debug("Connection IO error: {}", e.message)
        } finally {
            try { socket.close() } catch (_: IOException) {}
            monitor.connectionClosed()
        }
    }

    /** Send a minimal 503 and close, without involving the actor system. */
    private fun sendQuickReject(socket: Socket) {
        try {
            socket.getOutputStream().write(
                ("HTTP/1.1 503 Service Unavailable\r\n" +
                 "Content-Length: 13\r\n" +
                 "Connection: close\r\n\r\n" +
                 "Max connections").toByteArray()
            )
        } catch (_: IOException) {}
        finally { try { socket.close() } catch (_: IOException) {} }
    }
}
