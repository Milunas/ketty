package com.ketty.internal

import com.ketty.HttpRequest
import org.slf4j.LoggerFactory
import java.io.BufferedInputStream
import java.io.InputStream
import java.util.UUID

/**
 * ═══════════════════════════════════════════════════════════════════
 * HTTP/1.1 PARSER
 * ═══════════════════════════════════════════════════════════════════
 *
 * Minimal, allocation-aware HTTP/1.1 request parser.
 * Reads directly from an [InputStream] (blocking I/O, run in a
 * coroutine on Dispatchers.IO or a virtual-thread dispatcher).
 *
 * Supports:
 *   - Request line:  METHOD URI HTTP/1.x
 *   - Headers:       Key: Value (case-preserved, but looked up case-insensitively)
 *   - Body:          Content-Length only (chunked transfer not yet implemented)
 *   - Connection:    keep-alive (persistent connections for HTTP/1.1)
 *
 * Auto-generates an [HttpRequest.traceId] when the client does not
 * supply `X-Trace-Id`. This is the first step of Ketty's zero-config
 * distributed tracing: every request gets a unique ID the moment it
 * enters the server, before touching any actor.
 */
internal object HttpParser {

    private val log = LoggerFactory.getLogger(HttpParser::class.java)
    private const val MAX_HEADER_SIZE = 16_384     // 16 KB
    private const val MAX_BODY_SIZE   = 10_485_760 // 10 MB

    /**
     * Read and parse one HTTP/1.1 request from [input].
     * Returns null on EOF / connection closed.
     * Throws [HttpParseException] on malformed input.
     */
    fun parse(input: InputStream): HttpRequest? {
        val bis = if (input is BufferedInputStream) input else BufferedInputStream(input, 8192)

        // ── Request line ────────────────────────────────────────────────
        val requestLine = readLine(bis) ?: return null  // EOF → connection closed
        if (requestLine.isBlank()) return null

        val parts = requestLine.split(" ")
        if (parts.size < 3) throw HttpParseException("Malformed request line: '$requestLine'")

        val method = parts[0].uppercase()
        val rawUri  = parts[1]
        val (path, queryParams) = parseUri(rawUri)

        // ── Headers ─────────────────────────────────────────────────────
        val headers = mutableMapOf<String, String>()
        var totalHeaderBytes = 0
        while (true) {
            val line = readLine(bis) ?: break
            if (line.isEmpty()) break  // blank line = end of headers
            totalHeaderBytes += line.length
            if (totalHeaderBytes > MAX_HEADER_SIZE)
                throw HttpParseException("Header block exceeds $MAX_HEADER_SIZE bytes")

            val colonIdx = line.indexOf(':')
            if (colonIdx < 1) continue  // skip malformed headers
            val name  = line.substring(0, colonIdx).trim()
            val value = line.substring(colonIdx + 1).trim()
            headers[name.lowercase()] = value
        }

        // ── Assign / propagate trace ID ──────────────────────────────────
        // If the upstream client or load-balancer sends X-Trace-Id we honour it.
        // Otherwise we mint a new UUID. This guarantees every request has a
        // trace ID before it ever reaches an actor — zero-config tracing.
        val traceId = headers["x-trace-id"]
            ?: UUID.randomUUID().toString().replace("-", "").take(16)
        headers["x-trace-id"] = traceId

        // ── Body ─────────────────────────────────────────────────────────
        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        val body = if (contentLength > 0) {
            if (contentLength > MAX_BODY_SIZE)
                throw HttpParseException("Body exceeds $MAX_BODY_SIZE bytes")
            val buf = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = bis.read(buf, read, contentLength - read)
                if (n < 0) throw HttpParseException("Unexpected EOF reading body")
                read += n
            }
            buf
        } else ByteArray(0)

        log.debug("[trace={}] parsed {} {}", traceId, method, rawUri)

        return HttpRequest(
            method      = method,
            uri         = rawUri,
            path        = path,
            queryParams = queryParams,
            headers     = headers,
            body        = body
        )
    }

    // ──────────────────────────────────────────────────────────────────────
    // Helpers
    // ──────────────────────────────────────────────────────────────────────

    /** Read one CRLF-terminated line from [input] (CR stripped). Null on EOF. */
    private fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\r'.code) {
                // peek for LF
                input.mark(1)
                val next = input.read()
                if (next != '\n'.code) input.reset()
                return sb.toString()
            }
            if (b == '\n'.code) return sb.toString()
            sb.append(b.toChar())
        }
    }

    /** Split "path?key=val&key2=val2" into (path, queryParams). */
    private fun parseUri(rawUri: String): Pair<String, Map<String, String>> {
        val qIdx = rawUri.indexOf('?')
        if (qIdx < 0) return rawUri to emptyMap()

        val path = rawUri.substring(0, qIdx)
        val queryString = rawUri.substring(qIdx + 1)
        val params = queryString.split("&")
            .mapNotNull { pair ->
                val eqIdx = pair.indexOf('=')
                if (eqIdx < 1) null
                else pair.substring(0, eqIdx) to pair.substring(eqIdx + 1)
            }
            .toMap()
        return path to params
    }
}

class HttpParseException(message: String) : Exception(message)
