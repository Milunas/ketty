package com.ketty.actors

import com.actors.ActorRef
import com.ketty.HttpRequest
import com.ketty.HttpResponse

/**
 * ═══════════════════════════════════════════════════════════════════
 * ACTOR MESSAGE TYPES
 * ═══════════════════════════════════════════════════════════════════
 *
 * Two sealed hierarchies — one per actor type:
 *
 *  [RouterMsg]  — messages sent TO the [RouterActor]
 *  [HandlerMsg] — messages sent TO a [HandlerActor]
 *
 * The ask-pattern reply type is always [HttpResponse], which flows
 * back through the actors' CompletableDeferred machinery, carrying
 * the trace context across every hop automatically.
 */

/** Messages accepted by [RouterActor]. */
sealed class RouterMsg {

    /**
     * Route an HTTP request to the appropriate [HandlerActor].
     * [replyTo] receives the [HttpResponse] once the handler finishes.
     *
     * This is the only hot-path message — it flows in on every request.
     */
    data class Route(
        val request: HttpRequest,
        val replyTo: ActorRef<HttpResponse>
    ) : RouterMsg()
}

/** Messages accepted by a [HandlerActor]. */
sealed class HandlerMsg {

    /**
     * Execute the route handler for this request.
     * [pathParams] contains values extracted from path templates (e.g. {id}).
     * [replyTo] receives the result.
     */
    data class Handle(
        val request: HttpRequest,
        val pathParams: Map<String, String>,
        val replyTo: ActorRef<HttpResponse>
    ) : HandlerMsg()
}
