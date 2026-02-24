package com.ketty

import java.util.concurrent.atomic.AtomicLong

/**
 * ═══════════════════════════════════════════════════════════════════
 * BACKPRESSURE MONITOR
 * ═══════════════════════════════════════════════════════════════════
 *
 * Unlike Netty — where you have to wire up ChannelInboundHandler,
 * monitor channel.isWritable(), and manually set low/high watermarks
 * to achieve backpressure — Ketty's backpressure is STRUCTURAL.
 *
 * HOW IT WORKS
 * ────────────
 * The RouterActor has a bounded mailbox (default 512 slots).
 * The connection handler calls `routerRef.ask()`, which SUSPENDS
 * if the mailbox is full. A suspended coroutine stops reading from
 * the socket. The OS TCP receive buffer fills. The sender's TCP
 * window closes. The client backs off.
 *
 * This is end-to-end backpressure without any explicit watermark
 * configuration: it emerges naturally from the actor model.
 *
 * OBSERVABILITY
 * ─────────────
 * [BackpressureMonitor] surfaces the current load as a snapshot
 * you can expose on a `/metrics` or `/health` endpoint:
 *
 * ```kotlin
 * get("/metrics") {
 *     HttpResponse.ok(server.backpressureMonitor.snapshot().toText())
 * }
 * ```
 *
 *  Metric                   | Meaning
 * ─────────────────────────────────────────────────────────────────
 *  activeConnections        | TCP sockets currently open
 *  totalRequestsReceived    | Requests parsed (since start)
 *  totalResponsesSent       | Responses written back
 *  totalBackpressureEvents  | Times ask() had to wait ≥ threshold
 *  uptimeMs                 | Server uptime in milliseconds
 */
class BackpressureMonitor {

    private val startTime = System.currentTimeMillis()

    internal val activeConnections = AtomicLong(0)
    internal val totalRequestsReceived = AtomicLong(0)
    internal val totalResponsesSent = AtomicLong(0)
    internal val totalBackpressureEvents = AtomicLong(0)
    internal val totalHandlerErrors = AtomicLong(0)

    /** Increment active connection count. */
    internal fun connectionOpened() { activeConnections.incrementAndGet() }

    /** Decrement active connection count. */
    internal fun connectionClosed() { activeConnections.decrementAndGet() }

    /** Record a parsed request. */
    internal fun requestReceived() { totalRequestsReceived.incrementAndGet() }

    /** Record a written response. */
    internal fun responseSent() { totalResponsesSent.incrementAndGet() }

    /** Record a backpressure stall (ask blocked for ≥ threshold). */
    internal fun backpressureEvent() { totalBackpressureEvents.incrementAndGet() }

    /** Record a handler-level error (5xx sent). */
    internal fun handlerError() { totalHandlerErrors.incrementAndGet() }

    /** Returns an immutable snapshot of current metrics. */
    fun snapshot(): Snapshot = Snapshot(
        activeConnections    = activeConnections.get(),
        requestsReceived     = totalRequestsReceived.get(),
        responsesSent        = totalResponsesSent.get(),
        backpressureEvents   = totalBackpressureEvents.get(),
        handlerErrors        = totalHandlerErrors.get(),
        uptimeMs             = System.currentTimeMillis() - startTime
    )

    data class Snapshot(
        val activeConnections: Long,
        val requestsReceived: Long,
        val responsesSent: Long,
        val backpressureEvents: Long,
        val handlerErrors: Long,
        val uptimeMs: Long
    ) {
        val pendingRequests: Long get() = requestsReceived - responsesSent

        fun toText(): String = buildString {
            appendLine("# Ketty Backpressure Metrics")
            appendLine("ketty_active_connections $activeConnections")
            appendLine("ketty_requests_total $requestsReceived")
            appendLine("ketty_responses_total $responsesSent")
            appendLine("ketty_pending_requests $pendingRequests")
            appendLine("ketty_backpressure_events_total $backpressureEvents")
            appendLine("ketty_handler_errors_total $handlerErrors")
            appendLine("ketty_uptime_ms $uptimeMs")
        }

        /** True when more than a handful of backpressure stalls have occurred. */
        val isUnderBackpressure: Boolean get() = pendingRequests > 10 || backpressureEvents > 0

        override fun toString(): String = toText()
    }
}
