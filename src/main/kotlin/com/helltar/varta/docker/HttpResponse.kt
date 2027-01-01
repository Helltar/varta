package com.helltar.varta.docker

import java.io.ByteArrayOutputStream

private const val CR: Byte = 13
private const val LF: Byte = 10

private val HEADER_END = byteArrayOf(CR, LF, CR, LF)

/** An answer other than 200, kept apart from a broken one: a 404 on one container says nothing about the rest. */
internal class DockerStatusException(val code: Int?, status: String) :
    IllegalStateException("unexpected status line: $status")

/**
 * Splits a raw HTTP/1.1 response into its status line, headers and body, and returns the decoded
 * body.
 *
 * Kept byte-oriented on purpose: chunk sizes are counts of bytes, so decoding a chunked body from
 * a string would cut it in the wrong place the moment a response carries anything outside ASCII.
 */
internal fun decodeHttpResponse(response: ByteArray): String {
    val headerEnd = response.indexOf(HEADER_END)

    require(headerEnd >= 0) { "no header/body separator in the response" }

    val head = response.decodeToString(0, headerEnd)
    val body = response.copyOfRange(headerEnd + HEADER_END.size, response.size)
    val status = head.substringBefore('\r')
    val code = status.split(' ').getOrNull(1)?.toIntOrNull()

    if (code != 200) throw DockerStatusException(code, status)

    if (head.header("Transfer-Encoding")?.contains("chunked", ignoreCase = true) == true) {
        return dechunk(body).decodeToString()
    }

    // a daemon that goes away mid-answer ends the stream just like one that has finished
    val length = head.header("Content-Length")?.toIntOrNull()
    require(length == null || length == body.size) { "expected $length bytes of body, got ${body.size}" }

    return body.decodeToString()
}

private fun String.header(name: String) =
    lineSequence()
        .firstOrNull { it.substringBefore(':').trim().equals(name, ignoreCase = true) }
        ?.substringAfter(':')
        ?.trim()

private fun dechunk(body: ByteArray): ByteArray {
    val decoded = ByteArrayOutputStream(body.size)
    var offset = 0

    while (offset < body.size) {
        val lineEnd = body.indexOf(byteArrayOf(CR, LF), from = offset)
        require(lineEnd >= 0) { "unterminated chunk size in the response" }

        // a chunk header may carry extensions after a semicolon, which are not part of the size
        val size = body.decodeToString(offset, lineEnd).substringBefore(';').trim().toIntOrNull(radix = 16)

        require(size != null && size >= 0) { "malformed chunk size in the response" }

        if (size == 0) {
            var trailerOffset = lineEnd + 2

            while (true) {
                val trailerLineEnd = body.indexOf(byteArrayOf(CR, LF), from = trailerOffset)
                require(trailerLineEnd >= 0) { "unterminated chunk trailer in the response" }

                if (trailerLineEnd == trailerOffset) return decoded.toByteArray()

                trailerOffset = trailerLineEnd + 2
            }
        }

        val start = lineEnd + 2
        require(size <= body.size - start) { "truncated chunk data in the response" }

        val end = start + size
        require(end + 1 < body.size && body[end] == CR && body[end + 1] == LF) {
            "missing chunk terminator in the response"
        }

        decoded.write(body, start, size)

        // step over the CRLF that terminates the chunk data
        offset = end + 2
    }

    throw IllegalArgumentException("chunked response has no terminating chunk")
}

private fun ByteArray.indexOf(pattern: ByteArray, from: Int = 0): Int {
    if (pattern.isEmpty() || pattern.size > size) return -1

    outer@ for (start in from..size - pattern.size) {
        for (offset in pattern.indices) {
            if (this[start + offset] != pattern[offset]) continue@outer
        }

        return start
    }

    return -1
}
