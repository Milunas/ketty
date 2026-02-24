# Ketty — Actor-Based HTTP Framework

**Kotlin Coroutines + Actors · Zero-Config Tracing · Structural Backpressure · Built-in Fault Tolerance**

Ketty is a Netty-inspired HTTP framework built on top of the [actors](../actors) library (Kotlin Coroutines + Channels,
TLA+ verified). It does **three things structurally better than Netty** — not through plugins or configuration, but
through the actor model itself.

---

## How Ketty Beats Netty

### 1. Zero-Config Distributed Tracing

Every HTTP request gets a `traceId` the moment it arrives at the TCP layer — before any application code runs. If the
client provides an `X-Trace-Id` header, Ketty honours it. Otherwise it generates one. This ID flows automatically
through every actor hop (`RouterActor` → `HandlerActor`) via the actors flight-recorder machinery, without any
`MDC.put()` or OpenTelemetry instrumentation.

```
Client ──X-Trace-Id──▶ HttpParser (assigns/generates) ──▶ RouterMsg.Route(traceId)
                                                               │  actor tell() auto-propagates TraceContext
                                                               ▼
                                                        HandlerActor (logs traceId, recorded in flight recorder)
                                                               │
                                                               ▼
                                                        HttpResponse ──X-Trace-Id──▶ Client
```

In Netty, you need to explicitly integrate with OpenTelemetry or Brave, manually inject/extract headers via
`ChannelHandlerContext` propagation, configure baggage extractors, and instrument every pipeline stage.

In Ketty: **it just works**.

```kotlin
get("/order/{id}") { req ->
    println("trace=${req.traceId}")  // always set, even without a client header
    HttpResponse.ok("order-${req.header("path-param-id")}")
}
```

### 2. Structural Backpressure

Ketty's backpressure is not a configuration option — it is a structural property of the actor mailbox.

```
Client → TCP → Connection coroutine → routerRef.ask() ← SUSPENDS when RouterActor mailbox full
                                                          ↓
                                               OS TCP receive buffer fills
                                                          ↓
                                               Client TCP window closes
                                                          ↓
                                               Client backs off (flow control)
```

In Netty, you must manually tune `WriteBufferWaterMark` (low/high watermarks), monitor `channel.isWritable()` in
`channelWritabilityChanged()`, propagate the signal upstream through the pipeline, and decide what to do when
channels are not writable. Getting this wrong causes either OOM (writes buffer unboundedly) or stalls.

In Ketty: `routerMailboxCapacity` is the single knob. Observable via `/metrics`.

```kotlin
ketty(port = 8080, routerMailboxCapacity = 256) {
    get("/metrics") { HttpResponse.ok(server.metrics().toText()) }
}
```

Metrics output (Prometheus-compatible):
```
ketty_active_connections 42
ketty_requests_total 10520
ketty_responses_total 10515
ketty_pending_requests 5
ketty_backpressure_events_total 3
ketty_handler_errors_total 0
ketty_uptime_ms 12400
```

### 3. Built-in Fault Tolerance / Supervision

Each route's handler runs in its own `HandlerActor`, supervised by the actors framework's `SupervisorStrategy`. If
a handler crashes:

1. The crash is caught inside the actor (layer 1: try/catch) → client receives a `500` immediately
2. Truly unexpected panics trigger the supervisor → actor is restarted up to N times automatically
3. Other routes and connections are completely unaffected (actor isolation)

In Netty, an unhandled exception bubbles to `exceptionCaught()` — which you must implement on every
`ChannelHandler`, or it falls through to the tail handler which logs and closes the channel. There is no automatic
restart mechanism.

```kotlin
ketty(port = 8080, handlerMaxRestarts = 10) {
    get("/flaky") {
        if (Math.random() < 0.3) throw RuntimeException("transient failure")
        HttpResponse.ok("success")
    }
}
// 30% of requests → 500; other 70% → 200. Server never crashes.
```

---

## Architecture

```
┌──────────────────────────────────────────────────────────────────────────┐
│  KettyServer                                                              │
│  ActorSystem "ketty-<name>"                                              │
│                                                                          │
│  ┌────────────────────────────────────────────────────────────────────┐  │
│  │  RouterActor          mailbox=[routerMailboxCapacity=512]          │  │
│  │                         ← BACKPRESSURE GATE                        │  │
│  │  HandlerActor("handler-GET-/health")     mailbox=[256] restart×5  │  │
│  │  HandlerActor("handler-POST-/orders")    mailbox=[256] restart×5  │  │
│  │  HandlerActor("handler-GET-/users_{id}") mailbox=[256] restart×5  │  │
│  └────────────────────────────────────────────────────────────────────┘  │
│                                                                          │
│  TcpAcceptor (Dispatchers.IO, ServerSocket)                             │
│    for each TCP connection:                                              │
│      launch { parse → ask(routerRef) → write }                          │
│      ↑ suspends here if RouterActor mailbox full (backpressure)         │
└──────────────────────────────────────────────────────────────────────────┘
```

### Request Lifecycle

```
[1] Client connects (TCP)
[2] TcpAcceptor.accept() → launch connection coroutine
[3] HttpParser.parse()  → HttpRequest (traceId assigned/generated)
[4] routerRef.ask()     → RouterMsg.Route(request, replyTo)
     ↓  [SUSPENDS if mailbox full — this is the backpressure point]
[5] RouterActor matches route → handlerRef.tell(HandlerMsg.Handle)
     ↓  [trace context auto-propagated by actors tell()]
[6] HandlerActor calls user suspend fun → HttpResponse
[7] replyTo.tell(response) → completes the ask deferred
[8] Connection coroutine receives response → HttpEncoder.write()
[9] X-Trace-Id added to response headers → client sees same ID
```

### Component Table

| Component | File | Role |
|-----------|------|------|
| `KettyServer` | `KettyServer.kt` | Bootstrap: spawns actors, starts TCP acceptor |
| `KettyDsl` | `KettyDsl.kt` | `ketty { get/post/put/delete/patch }` DSL |
| `HttpRouter` | `HttpRouter.kt` | Route registry + path/method matching |
| `Route` | `HttpRouter.kt` | `(method, pattern, handler)` triple |
| `HttpRequest` | `HttpRequest.kt` | Immutable parsed request model |
| `HttpResponse` | `HttpResponse.kt` | Immutable response model + factory methods |
| `RouterActor` | `actors/RouterActor.kt` | Dispatches requests to HandlerActors |
| `HandlerActor` | `actors/HandlerActor.kt` | Executes one route's handler in isolation |
| `RouterMsg` | `actors/Messages.kt` | Message type for RouterActor |
| `HandlerMsg` | `actors/Messages.kt` | Message type for HandlerActor |
| `BackpressureMonitor` | `BackpressureMonitor.kt` | Metrics: connections, requests, backpressure events |
| `TcpAcceptor` | `internal/TcpAcceptor.kt` | TCP accept loop + connection coroutine management |
| `HttpParser` | `internal/HttpParser.kt` | HTTP/1.1 request parser |
| `HttpEncoder` | `internal/HttpEncoder.kt` | HTTP/1.1 response serialiser |

---

## Quick Start

### 1. Build

```bash
cd ketty
../actors/gradlew build    # builds actors + ketty in one composite build
```

### 2. Run Tests

```bash
../actors/gradlew test
```

### 3. Hello World

```kotlin
fun main() {
    ketty(port = 8080) {
        get("/hello") {
            HttpResponse.ok("Hello from Ketty!")
        }
    }.start().awaitShutdown()
}
```

### 4. REST API Example

```kotlin
// In-memory store (for demo)
val users = ConcurrentHashMap<String, String>()

fun main() {
    val server = ketty(name = "user-api", port = 9090) {

        // Health
        get("/health") { HttpResponse.ok("UP") }

        // Metrics (Prometheus-compatible)
        get("/metrics") { HttpResponse.ok(server.metrics().toText(), "text/plain") }

        // List users
        get("/users") {
            val body = users.entries.joinToString(",", "[", "]") { (id, name) ->
                """{"id":"$id","name":"$name"}"""
            }
            HttpResponse.json(body)
        }

        // Create user
        post("/users") { req ->
            val id = UUID.randomUUID().toString().take(8)
            users[id] = req.bodyText
            HttpResponse.created("""{"id":"$id"}""")
        }

        // Get user by ID
        get("/users/{id}") { req ->
            val id = req.header("path-param-id")!!
            val name = users[id]
                ?: return@get HttpResponse.notFound("User $id not found")
            HttpResponse.json("""{"id":"$id","name":"$name"}""")
        }

        // Delete user
        delete("/users/{id}") { req ->
            val id = req.header("path-param-id")!!
            users.remove(id)
            HttpResponse.noContent()
        }
    }

    server.start().awaitShutdown()
}
```

### 5. Observability

```kotlin
// Dump supervision tree (ASCII art)
println(server.dumpTree())
// ActorSystem: ketty-user-api
// ├── [RUNNING] ketty-user-api/handler-GET-/health  msgs=1 restarts=0
// ├── [RUNNING] ketty-user-api/handler-GET-/users   msgs=5 restarts=0
// └── [RUNNING] ketty-user-api/router               msgs=6 restarts=0

// Per-actor flight recorder (Lamport-clocked event log)
println(server.dumpTrace("router"))

// NDJSON export for TraceReplay offline analysis
File("trace.ndjson").writeText(server.exportTracesNdjson())
// val events = TraceReplay.loadNdjson(File("trace.ndjson").readText())
// TraceReplay.printMessageFlow(events)
```

---

## Configuration Reference

```kotlin
ketty(
    name = "my-app",              // Actor system name (used in trace IDs)
    host = "0.0.0.0",             // Bind address
    port = 8080,                  // TCP port
    routerMailboxCapacity = 512,  // Router backpressure threshold
    handlerMailboxCapacity = 256, // Per-handler queue depth
    handlerMaxRestarts = 5,       // Supervisor restart budget
) {
    // routes
}
```

| Parameter | Default | Effect |
|-----------|---------|--------|
| `routerMailboxCapacity` | 512 | Backpressure threshold; all connection coroutines suspend when this fills |
| `handlerMailboxCapacity` | 256 | Per-route queue depth; slow handlers queue here before backpressure hits the router |
| `handlerMaxRestarts` | 5 | Supervisor budget per handler; exhausted → handler stops, subsequent requests get 503 |
| `requestTimeout` | 30s | Ask timeout; exceeded → 503 Unavailable |
| `maxConnections` | 10,000 | Hard cap on simultaneous TCP connections |

---

## Comparison: Ketty vs Netty

| Feature | Netty | Ketty |
|---------|-------|-------|
| **Concurrency model** | NIO event loops + thread pools | Kotlin Coroutines (one coroutine per connection + actors) |
| **Distributed tracing** | Manual: OpenTelemetry integration, MDC, propagation per handler | **Automatic**: every request gets a `traceId`, propagated through every actor hop |
| **Backpressure** | Manual: writability watermarks per channel, `channelWritabilityChanged()` | **Structural**: bounded actor mailbox suspends connection coroutine → OS TCP backpressure |
| **Fault tolerance** | Manual: `exceptionCaught()` on every handler | **Built-in**: actor supervision; handler crashes → 500, not server crash; auto-restart |
| **Pipeline** | `ChannelPipeline` of `ChannelHandler`s | Actor message chain: connection → router actor → handler actor |
| **Observability** | JMX, manual metrics | Built-in flight recorder (Lamport-clocked), ASCII tree dump, NDJSON export |
| **Formal verification** | None | Actors layer: TLA+ verified (linearizability + invariants) |
| **Lines of config for tracing** | ~50–200 (OTel SDK + exporter + propagator) | **0** |
| **Lines of config for backpressure** | ~30 (watermarks + writability handler) | **0** (one constructor param) |

---

## Tech Stack

- **Kotlin 2.0.21** / JVM 21
- **Kotlin Coroutines 1.9.0**
- **actors library** (this repo) — TLA+ verified actor model
- **JUnit 5** + **AssertJ**
- Java `ServerSocket` + `Dispatchers.IO` for TCP (virtual-thread friendly)
