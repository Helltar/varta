package com.helltar.varta.telegram

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

private val log = KotlinLogging.logger {}

internal sealed interface Delivery {

    data object Delivered : Delivery

    /** Telegram will never take this message, however often it is sent, so it must not hold up the ones behind it. */
    data object Refused : Delivery

    /** Worth another attempt, no sooner than [retryAfter] when Telegram named a time. */
    data class Failed(val retryAfter: Duration? = null) : Delivery
}

@Serializable
private data class ErrorResponse(
    @SerialName("description") val description: String = "",
    @SerialName("parameters") val parameters: ErrorParameters = ErrorParameters()
)

@Serializable
private data class ErrorParameters(@SerialName("retry_after") val retryAfter: Long? = null)

/**
 * Sends the reports.
 *
 * Deliberately its own bot token: a watchdog that reported through one of the bots it watches would
 * go quiet in exactly the case worth hearing about.
 */
internal class Telegram(
    private val botToken: String,
    private val chatId: String,
    private val api: String = "https://api.telegram.org",
    private val timeout: Duration = 30.seconds
) {

    private companion object {
        val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

        // the 400s that are about the text. the rest are about the chat ("chat not found", a bot nobody
        // has sent /start to), which the user can put right while the report waits
        val MESSAGE_FAULTS = listOf("can't parse entities", "message is too long", "text is empty", "must be encoded in utf-8")
    }

    private val http = HttpClient.newBuilder().connectTimeout(timeout.toJavaDuration()).build()

    fun send(text: String): Delivery {
        val body =
            form(
                "chat_id" to chatId,
                "text" to text,
                "parse_mode" to "HTML",
                "disable_web_page_preview" to "true"
            )

        val request =
            HttpRequest.newBuilder(URI("$api/bot$botToken/sendMessage"))
                .header("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build()

        return runCatching { exchange(request) }
            .onFailure { log.error(it) { "Could not reach the Telegram API" } }
            .map { response ->
                if (response.statusCode() == 200) Delivery.Delivered
                else {
                    log.error { "Telegram rejected the report: ${response.statusCode()} ${response.body()}" }
                    rejection(response.statusCode(), response.body())
                }
            }
            .getOrDefault(Delivery.Failed())
    }

    // the timeout of the request itself stops counting once the headers are in, so a body that never
    // ends would hold the only thread varta has, and the watching with it
    private fun exchange(request: HttpRequest): HttpResponse<String> {
        val response = http.sendAsync(request, HttpResponse.BodyHandlers.ofString())

        return try {
            response.get(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
        } catch (exception: ExecutionException) {
            throw exception.cause ?: exception
        } finally {
            response.cancel(true)
        }
    }

    private fun rejection(status: Int, body: String): Delivery {
        // a proxy or an outage page in front of the api answers with something other than json
        val error = runCatching { json.decodeFromString<ErrorResponse>(body) }.getOrDefault(ErrorResponse())

        return if (status == 400 && MESSAGE_FAULTS.any { it in error.description.lowercase() }) Delivery.Refused
        else Delivery.Failed(error.parameters.retryAfter?.seconds)
    }

    private fun form(vararg fields: Pair<String, String>) =
        fields.joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, StandardCharsets.UTF_8)}" }
}
