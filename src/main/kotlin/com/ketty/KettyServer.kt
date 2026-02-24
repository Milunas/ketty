package com.ketty

import com.actors.ActorRef
import com.actors.ActorSystem
import com.actors.SupervisorStrategy
import com.ketty.actors.HandlerActor
import com.ketty.actors.HandlerMsg
import com.ketty.actors.RouterActor
import com.ketty.actors.RouterMsg
import com.ketty.internal.TcpAcceptor
import kotlinx.coroutines.*
import org.slf4j.LoggerFactory
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * ═══════════════════════════════════════════════════════════════════
 * KETTY SERVER — Bootstrap & Lifecycle
 * ═══════════════════════════════════════════════════════════════════
 *
 * The single entry point for creating and running a Ketty HTTP server.
 * Manages the full actor tree and TCP accept loop.
 *
 * ```
 * ┌────────────────────────────────────────────────────────────────┐
 * │  KettyServer                                                    │
 * │  ActorSystem "ketty-<name>"                                    │
 * │                                                                │
 * │  ┌─────────────────────────────────────────────────────────┐  │
 * │  │  RouterActor  mailbox=[routerMailboxCapacity]            │  │
 * │  │    ← BACKPRESSURE GATE: bounded mailbox suspends         │  │
 * │  │      connection coroutines → end-to-end flow control     │  │
 * │  │                                                          │  │
 * │  │  HandlerActor("handler-GET-/api/users")                 │  │
 * │  │    ← FAULT ISOLATION: supervisor restarts on crash       │  │
 * │  │    ← TRACING: tell() auto-propagates trace context       │  │
 * │  │                                                          │  │
 * │  │  HandlerActor("handler-POST-/api/orders")               │  │
 * │  │  HandlerActor(...)                                       │  │
 * │  └─────────────────────────────────────────────────────────┘  │
 * │                                                                │
 * │  TcpAcceptor (Dispatchers.IO)                                 │
 * │    ┌──────────────────────────────────────────────────────┐   │
 * │    │ accept loop → per-connection coroutines              │   │
 * │    │   parse HTTP → ask(routerRef) → write response       │   │
 * │    └──────────────────────────────────────────────────────┘   │
 * └────────────────────────────────────────────────────────────────┘
 * ```
 *
 * @param name              Server name (used in actor path and logs)
 * @param host              Bind address (default: all interfaces)
 * @param port              TCP port (default: 8080)
 * @param router            Route registry built via the DSL
 * @param routerMailboxCapacity  Router actor mailbox size (controls backpressure threshold)
 * @param handlerMailboxCapacity Per-handler actor mailbox size
 * @param handlerMaxRestarts     Max supervisor restarts per handler before giving up
 * @param requestTimeout         Max time waiting for a handler to respond
 * @param maxConnections         Max simultaneous TCP connections
 */
class KettyServer(
    val name: String = "ketty",
    val host: String = "0.0.0.0",
    val port: Int = 8080,
    val router: HttpRouter,
    val routerMailboxCapacity: Int = 512,
    val handlerMailboxCapacity: Int = 256,
    val handlerMaxRestarts: Int = 5,
    val requestTimeout: Duration = 30.seconds,
    val maxConnections: Int = 10_000
) {
    companion object {
        private val log = LoggerFactory.getLogger(KettyServer::class.java)

        /** Convenience builder using the DSL. */
        fun create(name: String = "ketty", port: Int = 8080, block: KettyDsl.() -> Unit): KettyServer {
            val dsl = KettyDsl()
            dsl.block()
            return KettyServer(name = name, port = port, router = dsl.build())
        }
    }

    // Actors framework system — owns all actor coroutines
    val actorSystem: ActorSystem = ActorSystem.create("ketty-$name")

    // Observable backpressure metrics
    val backpressureMonitor = BackpressureMonitor()

    private lateinit var routerRef: ActorRef<RouterMsg>
    private lateinit var acceptorJob: Job
    private val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("ketty-$name"))

    /**
     * Start the server. Blocks until [stopAndWait] is called or the JVM shuts down.
     *
     * Spawn order:
     *   1. HandlerActors  (one per route, before the router so refs are available)
     *   2. RouterActor    (receives handler refs at construction)
     *   3. TcpAcceptor    (starts accepting after actors are ready)
     */
    fun start(): KettyServer {
        log.info("Starting Ketty server '{}' on {}:{}", name, host, port)

        // ── 1. Spawn a HandlerActor for each route ────────────────────────
        val handlerRefs: Map<Route, ActorRef<HandlerMsg>> = router.routes.associateWith { route ->
            val actorName = "handler-${route.method}-${route.pattern.replace('/', '_')}"
            actorSystem.spawn(
                name = actorName,
                behavior = HandlerActor.behavior(route),
                mailboxCapacity = handlerMailboxCapacity,
                supervisorStrategy = SupervisorStrategy.restart(maxRestarts = handlerMaxRestarts)
            )
        }

        log.info("Spawned {} handler actor(s)", handlerRefs.size)

        // ── 2. Spawn RouterActor ──────────────────────────────────────────
        routerRef = actorSystem.spawn(
            name = "router",
            behavior = RouterActor.behavior(router, handlerRefs),
            mailboxCapacity = routerMailboxCapacity,
            supervisorStrategy = SupervisorStrategy.restart(maxRestarts = 3)
        )

        log.info("RouterActor spawned with mailbox capacity={}", routerMailboxCapacity)

        // ── 3. Start TCP acceptor ─────────────────────────────────────────
        val acceptor = TcpAcceptor(
            host = host,
            port = port,
            routerRef = routerRef,
            monitor = backpressureMonitor,
            requestTimeout = requestTimeout,
            maxConnections = maxConnections
        )
        acceptorJob = acceptor.start(serverScope)

        // ── 4. JVM shutdown hook ──────────────────────────────────────────
        Runtime.getRuntime().addShutdownHook(Thread {
            log.info("JVM shutdown hook triggered — stopping Ketty")
            runBlocking { stopAndWait() }
        })

        log.info("Ketty '{}' started — listening on {}:{}", name, host, port)
        return this
    }

    /**
     * Gracefully stop: cancel TCP acceptor, wait for in-flight requests, terminate actors.
     */
    suspend fun stopAndWait(gracePeriod: Duration = 5.seconds) {
        log.info("Stopping Ketty server '{}' (grace={})", name, gracePeriod)

        // Cancel acceptor. With soTimeout=500ms the blocking accept() will unblock
        // within 500 ms, allowing the acceptor coroutine to finish cleanly.
        acceptorJob.cancel()

        // Wait for in-flight connections (bounded by grace period)
        withTimeoutOrNull(gracePeriod) {
            while (backpressureMonitor.activeConnections.get() > 0) {
                delay(100)
            }
        } ?: log.warn("Grace period expired — {} connections still active",
            backpressureMonitor.activeConnections.get())

        // Wait for the accept loop coroutine to actually finish (≤ 1 s extra)
        withTimeoutOrNull(1.seconds) { acceptorJob.join() }

        // Terminate actor system (bounded to avoid hanging on stuck actors)
        withTimeoutOrNull(3.seconds) {
            actorSystem.terminate()
        } ?: log.warn("Actor system termination timed out — forcing scope cancel")

        serverScope.cancel()
        log.info("Ketty '{}' stopped. Served {} requests.", name,
            backpressureMonitor.totalRequestsReceived.get())
    }

    /** Block the calling thread until the server stops (for use in `main`). */
    fun awaitShutdown() = runBlocking { acceptorJob.join() }

    // ─── Observability ────────────────────────────────────────────────────

    /** ASCII art supervision tree (wraps actors' built-in dumper). */
    fun dumpTree(): String = actorSystem.dumpTree()

    /** JSON supervision tree. */
    fun dumpTreeJson(): String = actorSystem.dumpTreeJson()

    /** Full flight-recorder dump for all actors. */
    fun dumpAllTraces(): String = actorSystem.dumpAllTraces()

    /** Flight recorder for a specific actor by name. */
    fun dumpTrace(actorName: String): String =
        actorSystem.dumpActorTrace(actorName) ?: "No trace found for actor '$actorName'"

    /** Export all traces as NDJSON for offline analysis with [com.actors.TraceReplay]. */
    fun exportTracesNdjson(): String = actorSystem.exportAllTracesNdjson()

    /** Current backpressure snapshot. */
    fun metrics(): BackpressureMonitor.Snapshot = backpressureMonitor.snapshot()

    override fun toString(): String = "KettyServer($name, $host:$port, routes=${router.routes.size})"
}
