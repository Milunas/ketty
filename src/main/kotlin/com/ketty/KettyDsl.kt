package com.ketty

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * ═══════════════════════════════════════════════════════════════════
 * KETTY DSL — Ergonomic Route Builder
 * ═══════════════════════════════════════════════════════════════════
 *
 * ```kotlin
 * // Inline (routes configured in the DSL block):
 * val server = ketty(port = 8080) {
 *     get("/health") { HttpResponse.ok("OK") }
 *     post("/api/orders") { req ->
 *         // Backpressure: if the "handler-POST-/api/orders" actor
 *         // mailbox is full, this lambda isn't even called yet.
 *         HttpResponse.created("""{"id":"${newOrderId()}"}""")
 *     }
 *     put("/api/users/{id}") { req ->
 *         val userId = req.header("path-param-id")
 *         HttpResponse.ok("Updated user $userId")
 *     }
 * }
 * server.start().awaitShutdown()
 *
 * // Metrics endpoint (shows backpressure stats):
 * val server = ketty(port = 8080) {
 *     get("/metrics") { HttpResponse.ok(server.metrics().toText()) }
 * }
 *
 * // Advanced: customise actor parameters per handler —
 * // e.g. increase restarts for a fragile external API call:
 * val server = ketty(port = 8080) {
 *     get("/health") { HttpResponse.ok("UP") }
 *     route(
 *         method  = "POST",
 *         pattern = "/webhook",
 *     ) { req ->
 *         callExternalWebhook(req.bodyText)
 *         HttpResponse.ok("accepted")
 *     }
 * }
 * ```
 */
@DslMarker
annotation class KettyDslMarker

@KettyDslMarker
class KettyDsl {
    private val routes = mutableListOf<Route>()

    /** Register a GET handler. */
    fun get(pattern: String, handler: suspend (HttpRequest) -> HttpResponse) {
        routes += Route("GET", pattern, handler)
    }

    /** Register a POST handler. */
    fun post(pattern: String, handler: suspend (HttpRequest) -> HttpResponse) {
        routes += Route("POST", pattern, handler)
    }

    /** Register a PUT handler. */
    fun put(pattern: String, handler: suspend (HttpRequest) -> HttpResponse) {
        routes += Route("PUT", pattern, handler)
    }

    /** Register a DELETE handler. */
    fun delete(pattern: String, handler: suspend (HttpRequest) -> HttpResponse) {
        routes += Route("DELETE", pattern, handler)
    }

    /** Register a PATCH handler. */
    fun patch(pattern: String, handler: suspend (HttpRequest) -> HttpResponse) {
        routes += Route("PATCH", pattern, handler)
    }

    /** Register a handler for any HTTP method. */
    fun any(pattern: String, handler: suspend (HttpRequest) -> HttpResponse) {
        routes += Route("*", pattern, handler)
    }

    /** Register a handler for an explicit method string. */
    fun route(method: String, pattern: String, handler: suspend (HttpRequest) -> HttpResponse) {
        routes += Route(method.uppercase(), pattern, handler)
    }

    /** Build the immutable [HttpRouter]. */
    fun build(): HttpRouter = HttpRouter(routes.toList())
}

// ─── Top-level factory functions ─────────────────────────────────────────────

/**
 * Create and configure a [KettyServer] using the route DSL.
 *
 * The server is NOT started — call `.start()` to bind the port:
 * ```kotlin
 * ketty(port = 8080) { get("/ping") { HttpResponse.ok("pong") } }
 *     .start()
 *     .awaitShutdown()
 * ```
 */
fun ketty(
    name: String = "ketty",
    host: String = "0.0.0.0",
    port: Int = 8080,
    routerMailboxCapacity: Int = 512,
    handlerMailboxCapacity: Int = 256,
    handlerMaxRestarts: Int = 5,
    requestTimeout: Duration = 30.seconds,
    block: KettyDsl.() -> Unit
): KettyServer {
    val dsl = KettyDsl()
    dsl.block()
    return KettyServer(
        name = name,
        host = host,
        port = port,
        router = dsl.build(),
        routerMailboxCapacity = routerMailboxCapacity,
        handlerMailboxCapacity = handlerMailboxCapacity,
        handlerMaxRestarts = handlerMaxRestarts,
        requestTimeout = requestTimeout
    )
}
