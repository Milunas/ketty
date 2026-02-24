package com.ketty

/**
 * ═══════════════════════════════════════════════════════════════════
 * ROUTE DEFINITION
 * ═══════════════════════════════════════════════════════════════════
 *
 * A route is a (method, pattern) pair mapped to a suspend handler.
 *
 * Patterns support:
 *   - Exact match:     "/api/users"
 *   - Path parameters: "/api/users/{id}"
 *   - Wildcard suffix: "/static/&#42;"
 */
data class Route(
    val method: String,              // "GET", "POST", … or "*" for any
    val pattern: String,             // e.g. "/api/users/{id}"
    val handler: suspend (HttpRequest) -> HttpResponse
) {
    /** Extract path param names from the pattern, e.g. {id}, {name}. */
    val paramNames: List<String> =
        Regex("\\{([^}]+)}").findAll(pattern).map { it.groupValues[1] }.toList()

    /**
     * Try to match a request path against this route's pattern.
     * Returns extracted path parameters on success, null on mismatch.
     */
    fun matchPath(requestPath: String): Map<String, String>? {
        if (pattern.endsWith("/*")) {
            val prefix = pattern.dropLast(2)
            return if (requestPath.startsWith(prefix)) emptyMap() else null
        }

        val patternSegments = pattern.split("/")
        val pathSegments = requestPath.split("/")
        if (patternSegments.size != pathSegments.size) return null

        val params = mutableMapOf<String, String>()
        for ((p, r) in patternSegments.zip(pathSegments)) {
            when {
                p.startsWith("{") && p.endsWith("}") -> params[p.drop(1).dropLast(1)] = r
                p != r -> return null
            }
        }
        return params
    }

    override fun toString(): String = "Route($method $pattern)"
}

/**
 * ═══════════════════════════════════════════════════════════════════
 * HTTP ROUTER
 * ═══════════════════════════════════════════════════════════════════
 *
 * Immutable registry of [Route]s. Matching is first-match wins.
 *
 * Built via [KettyServer.Companion.httpServer] DSL or manually:
 * ```kotlin
 * val router = HttpRouter(listOf(
 *     Route("GET",  "/health") { HttpResponse.ok("OK") },
 *     Route("POST", "/orders") { req -> createOrder(req) },
 * ))
 * ```
 */
class HttpRouter(val routes: List<Route>) {

    /**
     * Find the first matching route for [method] and [path].
     * Returns the route + extracted path parameters, or null if no match.
     */
    fun match(method: String, path: String): Pair<Route, Map<String, String>>? {
        for (route in routes) {
            if (route.method != "*" && route.method != method) continue
            val params = route.matchPath(path) ?: continue
            return route to params
        }
        return null
    }

    /** All distinct HTTP methods registered (for 405 Allow header). */
    fun methodsForPath(path: String): List<String> =
        routes.filter { it.matchPath(path) != null }.map { it.method }

    override fun toString(): String = "HttpRouter(${routes.size} routes)"
}
