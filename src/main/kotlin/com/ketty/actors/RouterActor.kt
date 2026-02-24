package com.ketty.actors

import com.actors.ActorRef
import com.actors.ActorSystem
import com.actors.Behavior
import com.actors.receive
import com.actors.setup
import com.ketty.HttpRequest
import com.ketty.HttpResponse
import com.ketty.HttpRouter
import com.ketty.Route
import org.slf4j.LoggerFactory

/**
 * ═══════════════════════════════════════════════════════════════════
 * ROUTER ACTOR — Ketty's Central Dispatcher
 * ═══════════════════════════════════════════════════════════════════
 *
 * The RouterActor is the single choke-point through which EVERY
 * inbound HTTP request must pass. This design gives Ketty two of its
 * three structural advantages over Netty:
 *
 * ┌──────────────────────────────────────────────────────────────┐
 * │  1. STRUCTURED BACKPRESSURE                                  │
 * │                                                              │
 * │  The RouterActor's mailbox is bounded ([mailboxCapacity]).   │
 * │  When it fills up, inbound `routerRef.ask()` calls suspend   │
 * │  in the connection coroutine → the OS TCP receive buffer     │
 * │  fills → the sender backs off. This is proper end-to-end    │
 * │  flow control, not just in-process queuing.                  │
 * │                                                              │
 * │  In Netty you'd have to manually tune writability watermarks │
 * │  (channel.isWritable, WATERMARK_LOW/HIGH) across the whole   │
 * │  pipeline — easy to get wrong, invisible when wrong.         │
 * │                                                              │
 * │  2. AUTOMATIC DISTRIBUTED TRACING                            │
 * │                                                              │
 * │  Every `tell()` to a HandlerActor automatically propagates   │
 * │  the actors flight-recorder trace context (traceId,          │
 * │  spanId, parentSpanId, Lamport timestamp). No manual         │
 * │  MDC.put() or baggage injection needed.                      │
 * │                                                              │
 * │  In Netty, distributed tracing requires explicit integration │
 * │  with OpenTelemetry/Brave and manual context propagation     │
 * │  through the ChannelHandlerContext.                          │
 * └──────────────────────────────────────────────────────────────┘
 *
 * Architecture:
 * ```
 *  [ConnectionHandler coroutine]
 *        │  ask (suspends if mailbox full → backpressure)
 *        ▼
 *  ┌─────────────────────────────────┐
 *  │  RouterActor  mailbox=[bounded] │ ← 429 if tryTell fails (non-blocking path)
 *  └─────────────────────────────────┘
 *        │ tell (trace context auto-propagated)
 *        ▼
 *  ┌─────────────────────────────────┐
 *  │  HandlerActor (per route)       │
 *  │  SupervisorStrategy: restart    │ ← fault isolation per handler
 *  └─────────────────────────────────┘
 *        │ replyTo.tell(response)
 *        ▼
 *  [ConnectionHandler coroutine receives response → writes to socket]
 * ```
 */
internal object RouterActor {

    private val log = LoggerFactory.getLogger(RouterActor::class.java)

    /**
     * Build the RouterActor behavior.
     *
     * On startup ([setup]), spawns one [HandlerActor] per registered route.
     * The HandlerActor name encodes the route for easy flight-recorder lookup.
     *
     * @param router   The route registry (immutable after construction)
     * @param system   The ActorSystem — passed to [ActorSystem.spawn] for handler actors
     */
    fun behavior(
        router: HttpRouter,
        handlerRefs: Map<Route, ActorRef<HandlerMsg>>
    ): Behavior<RouterMsg> = receive { ctx, msg ->
        when (msg) {
            is RouterMsg.Route -> {
                val request = msg.request
                val match = router.match(request.method, request.path)

                when {
                    match != null -> {
                        val (route, pathParams) = match
                        val handlerRef = handlerRefs[route]

                        if (handlerRef != null) {
                            // ◀─── KEY: actor-to-actor tell auto-propagates trace context
                            //          via ActorTraceElement in the coroutine context.
                            handlerRef.tell(
                                HandlerMsg.Handle(request, pathParams, msg.replyTo)
                            )
                            ctx.info(
                                "routed request",
                                "method" to request.method,
                                "path" to request.path,
                                "trace" to request.traceId,
                                "handler" to route.pattern
                            )
                        } else {
                            // Handler ref missing — should never happen if server is set up correctly
                            log.error("[trace={}] No handler ref for route {}", request.traceId, route)
                            msg.replyTo.tell(HttpResponse.internalError("Router misconfiguration"))
                        }
                    }

                    router.methodsForPath(request.path).isNotEmpty() -> {
                        // Path matched but not this method → 405
                        val allowed = router.methodsForPath(request.path)
                        ctx.info("method not allowed", "path" to request.path, "method" to request.method)
                        msg.replyTo.tell(HttpResponse.methodNotAllowed(allowed))
                    }

                    else -> {
                        // No route at all → 404
                        ctx.info("no route", "path" to request.path, "trace" to request.traceId)
                        msg.replyTo.tell(HttpResponse.notFound("No route for ${request.method} ${request.path}"))
                    }
                }
                Behavior.same()
            }
        }
    }
}
