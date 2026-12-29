package app.pipo.nativeapp.data

import java.util.concurrent.RejectedExecutionException

/** One initial model request plus five retries. Never retries a local tool execution. */
internal object AiRequestPolicy {
    const val MAX_RETRIES = 5
    // Keep bridge and caller timeouts above the native 120/180-second request deadlines.
    const val CHAT_BRIDGE_TIMEOUT_MS = 130_000L
    const val LONG_BRIDGE_TIMEOUT_MS = 190_000L
    const val CHAT_ATTEMPT_TIMEOUT_MS = 135_000L
    const val LONG_ATTEMPT_TIMEOUT_MS = 195_000L

    private val httpStatus = Regex("(?i)\\bHTTP\\s+([45]\\d\\d)\\b")
    private val diagnosticCode = Regex("\\b(response_json_(?:eof|syntax|shape|io)|transport_timeout|transport_decode|transport_(?:connect|send|body|stream_interrupted)(?:_(?:timeout|dns|tls|proxy|refused|unreachable|reset|closed|protocol|io))?)\\b")
    private val retryAfter = Regex("\\bretry_after_ms=(\\d{1,8})\\b")
    private val transportDetail = Regex("\\b(?:transport_stage=(?:awaiting_headers|connection_or_body)|transport_cause=(?:incomplete_headers|broken_pipe|channel_closed|unexpected_eof|connection_aborted|connection_closed|none)|chat_connection=fresh)\\b")

    fun category(message: String, error: Throwable?): String {
        val lower = message.lowercase()
        val status = httpStatus.find(message)?.groupValues?.get(1)
        return when {
            "native_web_search_unavailable" in lower -> "native_web_search_unavailable"
            status == "401" || "unauthorized" in lower || "invalid_api_key" in lower || "api key" in lower -> "auth"
            status in setOf("400", "403", "404", "405", "409", "422") -> "client_http"
            status in setOf("408", "425", "429") || status?.startsWith("5") == true -> "transient_http"
            "timeout" in lower || "timed out" in lower -> "timeout"
            error is RejectedExecutionException -> "busy"
            "transport_connect" in lower -> "connection"
            "response_json_eof" in lower -> "response_incomplete"
            "response_json_syntax" in lower || "response_json_shape" in lower -> "response_format"
            "transport_stream_interrupted" in lower || "流式响应在完成前中断" in message -> "stream_interrupted"
            "transport_send_closed" in lower || "transport_send_reset" in lower -> "connection_closed"
            // Older native versions used decode for both failed body reads and JSON parsing.
            "transport_decode" in lower || "response_json_io" in lower ||
                "响应解析失败" in message || "sse事件格式错误" in lower -> "response_unreadable"
            diagnosticCode.containsMatchIn(lower) -> "network"
            "请求失败" in message || "读取响应体失败" in message ||
                "network" in lower || "connect" in lower -> "network"
            else -> "provider_error"
        }
    }

    fun retryable(category: String): Boolean = category in setOf(
        "timeout", "connection", "network", "response_format", "response_incomplete", "response_unreadable",
        "stream_interrupted", "connection_closed", "transient_http", "busy",
    )

    fun connectionTestMessage(error: Throwable): String {
        val message = error.message.orEmpty()
        return when (httpStatus.find(message)?.groupValues?.get(1)) {
            "401" -> "服务商未接受当前 API Key，请检查密钥。"
            "403" -> "服务商拒绝了请求，请检查账号的模型访问权限。"
            "404" -> "服务商未找到所选模型或接口，请刷新模型列表并检查接口地址。"
            "429" -> "服务商限制了请求，请检查额度或稍后重试。"
            "400", "422" -> "服务商未接受当前模型的请求参数，请刷新模型与能力后重试。"
            else -> when (category(message, error)) {
                "auth" -> "请检查此服务商的 API Key。"
                "timeout" -> "连接服务商超时，请检查网络后重试。"
                "connection", "network", "connection_closed" -> "无法连接服务商，请检查网络或接口地址。"
                else -> "模型连接测试失败，详情可在诊断日志中查看。"
            }
        }
    }

    /** Only allowlisted codes reach logs. Provider bodies, URLs and credentials never do. */
    fun diagnostic(message: String, error: Throwable?): String = listOfNotNull(
        error?.javaClass?.simpleName,
        httpStatus.find(message)?.groupValues?.get(1),
        diagnosticCode.find(message.lowercase())?.value,
        "chat_pool_reset".takeIf { it in message },
        category(message, error),
    ).plus(transportDetail.findAll(message).map { it.value }.toList()).joinToString(":")

    fun retryDelayMs(retryNumber: Int, message: String = ""): Long {
        // A closed socket can reconnect promptly; rate limits/overload need a slower cadence.
        val delays = when (category(message, null)) {
            "connection_closed", "connection", "network", "stream_interrupted" -> listOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L)
            "transient_http" -> listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L)
            else -> listOf(2_000L, 4_000L, 8_000L, 15_000L, 30_000L)
        }
        val backoff = delays[(retryNumber - 1).coerceIn(0, 4)]
        val provider = retryAfter.find(message)?.groupValues?.get(1)?.toLongOrNull()?.coerceIn(0, 60_000L) ?: 0L
        return maxOf(backoff, provider)
    }
}
