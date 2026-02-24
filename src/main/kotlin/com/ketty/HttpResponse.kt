package com.ketty

/**
 * ═══════════════════════════════════════════════════════════════════
 * HTTP RESPONSE MODEL
 * ═══════════════════════════════════════════════════════════════════
 *
 * Immutable HTTP/1.1 response produced by a Ketty route handler.
 */
data class HttpResponse(
    val status: Int,
    val statusText: String = statusTextFor(status),
    val headers: Map<String, String> = mapOf("Content-Type" to "text/plain; charset=utf-8"),
    val body: ByteArray = ByteArray(0)
) {
    companion object {
        fun statusTextFor(status: Int): String = when (status) {
            200 -> "OK"
            201 -> "Created"
            204 -> "No Content"
            301 -> "Moved Permanently"
            302 -> "Found"
            304 -> "Not Modified"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            408 -> "Request Timeout"
            429 -> "Too Many Requests"
            500 -> "Internal Server Error"
            502 -> "Bad Gateway"
            503 -> "Service Unavailable"
            504 -> "Gateway Timeout"
            else -> "Unknown"
        }

        /** 200 OK with a plain text body. */
        fun ok(body: String, contentType: String = "text/plain; charset=utf-8"): HttpResponse =
            HttpResponse(
                status = 200,
                headers = mapOf("Content-Type" to contentType),
                body = body.encodeToByteArray()
            )

        /** 200 OK with a JSON body. */
        fun json(body: String): HttpResponse =
            ok(body, "application/json; charset=utf-8")

        /** 201 Created. */
        fun created(body: String = ""): HttpResponse =
            HttpResponse(201, body = body.encodeToByteArray())

        /** 204 No Content. */
        fun noContent(): HttpResponse = HttpResponse(204)

        /** 400 Bad Request. */
        fun badRequest(message: String = "Bad Request"): HttpResponse =
            HttpResponse(400, body = message.encodeToByteArray())

        /** 404 Not Found. */
        fun notFound(message: String = "Not Found"): HttpResponse =
            HttpResponse(404, body = message.encodeToByteArray())

        /** 405 Method Not Allowed. */
        fun methodNotAllowed(allowed: List<String>): HttpResponse =
            HttpResponse(
                status = 405,
                headers = mapOf(
                    "Allow" to allowed.joinToString(", "),
                    "Content-Type" to "text/plain"
                ),
                body = "Method Not Allowed".encodeToByteArray()
            )

        /** 429 Too Many Requests — emitted when the router mailbox is full (backpressure). */
        fun tooManyRequests(retryAfterSeconds: Int = 1): HttpResponse =
            HttpResponse(
                status = 429,
                headers = mapOf(
                    "Content-Type" to "text/plain",
                    "Retry-After" to retryAfterSeconds.toString()
                ),
                body = "Server is overloaded. Please retry shortly.".encodeToByteArray()
            )

        /** 500 Internal Server Error. */
        fun internalError(message: String = "Internal Server Error"): HttpResponse =
            HttpResponse(500, body = message.encodeToByteArray())

        /** 503 Service Unavailable — emitted when a handler actor is restarting. */
        fun serviceUnavailable(message: String = "Service temporarily unavailable"): HttpResponse =
            HttpResponse(503, body = message.encodeToByteArray())
    }

    /** Shortcut: body as UTF-8 string. */
    val bodyText: String get() = body.decodeToString()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HttpResponse) return false
        return status == other.status && headers == other.headers && body.contentEquals(other.body)
    }

    override fun hashCode(): Int {
        var result = status
        result = 31 * result + body.contentHashCode()
        return result
    }

    override fun toString(): String =
        "HttpResponse($status ${statusText}, body=${body.size}B)"
}
