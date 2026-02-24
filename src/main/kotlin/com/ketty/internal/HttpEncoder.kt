package com.ketty.internal

import com.ketty.HttpResponse
import java.io.OutputStream

/**
 * ═══════════════════════════════════════════════════════════════════
 * HTTP/1.1 RESPONSE ENCODER
 * ═══════════════════════════════════════════════════════════════════
 *
 * Serialises a [HttpResponse] to an [OutputStream] following
 * RFC 9112 (HTTP/1.1) framing rules.
 *
 * Always adds:
 *   - Content-Length   (from body size)
 *   - X-Trace-Id       (propagated from the inbound request)
 *   - Connection       (keep-alive by default for HTTP/1.1)
 *   - Server           (Ketty identifying header)
 */
internal object HttpEncoder {

    /**
     * Write [response] to [output], including [traceId] as a
     * `X-Trace-Id` response header so clients and APM tools can
     * correlate the full request→response lifecycle without any extra
     * instrumentation.
     */
    fun write(output: OutputStream, response: HttpResponse, traceId: String, keepAlive: Boolean = true) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ${response.status} ${response.statusText}\r\n")
        sb.append("Server: Ketty/0.1\r\n")
        sb.append("X-Trace-Id: $traceId\r\n")
        sb.append("Content-Length: ${response.body.size}\r\n")
        sb.append("Connection: ${if (keepAlive) "keep-alive" else "close"}\r\n")

        for ((name, value) in response.headers) {
            // Skip Content-Length — we always set it from actual body size
            if (name.lowercase() == "content-length") continue
            sb.append("$name: $value\r\n")
        }
        sb.append("\r\n")

        output.write(sb.toString().encodeToByteArray())
        if (response.body.isNotEmpty()) {
            output.write(response.body)
        }
        output.flush()
    }
}
