package com.ketty.actors

import com.actors.Behavior
import com.actors.Signal
import com.actors.SupervisorStrategy
import com.actors.onSignal
import com.actors.receive
import com.ketty.HttpRequest
import com.ketty.HttpResponse
import com.ketty.Route
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.seconds

/**
 * ═══════════════════════════════════════════════════════════════════
 * HANDLER ACTOR — Fault-Isolated Route Executor
 * ═══════════════════════════════════════════════════════════════════
 *
 * One HandlerActor is spawned per registered route. Each is an
 * independent actor with its own mailbox, coroutine, and supervisor.
 *
 * ┌──────────────────────────────────────────────────────────────┐
 * │  3. BUILT-IN FAULT TOLERANCE / SUPERVISION                   │
 * │                                                              │
 * │  If handler logic throws an unexpected exception, the        │
 * │  HandlerActor's supervisor can restart it up to N times      │
 * │  without affecting other routes or connections.              │
 * │                                                              │
 * │  In Netty, an unhandled exception in a ChannelHandler        │
 * │  propagates to exceptionCaught(), which you must implement   │
 * │  manually on every handler — easy to forget, and easy to     │
 * │  accidentally close the channel or swallow errors.           │
 * │                                                              │
 * │  Ketty's handlers are always wrapped: expected errors        │
 * │  (handler returns 4xx/5xx) are handled gracefully inside the │
 * │  actor. Unexpected panics trigger the supervisor strategy.  │
 * └──────────────────────────────────────────────────────────────┘
 *
 * Error handling layers:
 *
 *  Layer 1 — Expected errors (try/catch inside the actor):
 *    Handler throws → actor catches → sends 500 → client gets a response
 *    No restart, no supervisor intervention.
 *
 *  Layer 2 — Unexpected panics (supervisor strategy):
 *    Something truly broken (OOM, StackOverflow, coroutine cancellation).
 *    Supervisor restarts the actor up to [maxRestarts] times.
 *    In-flight requests that were waiting on this actor get a 503 via
 *    timeout on the ask() in the connection coroutine.
 *
 * Tracing (Layer 0 — always on):
 *    The actor's flight recorder captures every Handle message, its
 *    trace context, processing duration, and outcome. Accessible via
 *    system.dumpActorTrace("handler-GET-/api/users").
 */
internal object HandlerActor {

    private val log = LoggerFactory.getLogger(HandlerActor::class.java)

    /** Default supervisor strategy: restart up to 5 times on unexpected crashes. */
    val defaultSupervisorStrategy: SupervisorStrategy =
        SupervisorStrategy.restart(maxRestarts = 5)

    /**
     * Build the HandlerActor behavior for a single [route].
     *
     * [route.handler] is the user-provided suspend function. It is invoked
     * inside a try/catch so that application-level exceptions become 500
     * responses rather than actor crashes.
     */
    fun behavior(route: Route): Behavior<HandlerMsg> =
        receive<HandlerMsg> { ctx, msg ->
            when (msg) {
                is HandlerMsg.Handle -> {
                    val request   = msg.request
                    val pathParams = msg.pathParams
                    val replyTo   = msg.replyTo

                    // Enrich request with path params extracted by the router
                    val enriched = if (pathParams.isEmpty()) request
                    else request.copy(
                        headers = request.headers + pathParams.mapKeys { "path-param-${it.key}" }
                    )

                    // Layer 1: catch handler-level exceptions, send 500 not crash
                    val response = try {
                        val start = System.nanoTime()
                        val r = route.handler(enriched)
                        val elapsed = (System.nanoTime() - start) / 1_000_000
                        ctx.info(
                            "handler completed",
                            "trace" to request.traceId,
                            "route" to route.pattern,
                            "status" to r.status.toString(),
                            "ms" to elapsed.toString()
                        )
                        r
                    } catch (e: Exception) {
                        ctx.warn(
                            "handler threw exception — sending 500",
                            "trace" to request.traceId,
                            "route" to route.pattern,
                            "error" to (e.message ?: e.javaClass.simpleName)
                        )
                        HttpResponse.internalError("Handler error: ${e.message}")
                    }

                    // Reply via the actor ref supplied by the ask() in the connection coroutine
                    replyTo.tell(response)
                    Behavior.same<HandlerMsg>()
                }
            }
        }.onSignal { _, signal ->
            when (signal) {
                is Signal.PreStart ->
                    log.info("[handler] starting for route ${route.method} ${route.pattern}")
                is Signal.PostStop ->
                    log.info("[handler] stopped for route ${route.method} ${route.pattern}")
                is Signal.ChildFailed ->
                    log.error("[handler] child failed: ${signal.ref}", signal.cause)
                else -> Unit
            }
            Behavior.same<HandlerMsg>()
        }
}
