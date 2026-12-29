package app.pipo.nativeapp.data.agent.runtime

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.StringReader

/** Model-context projections only. The loop owns the complete receipt indexed by its original call ID. */
internal object AgentToolOutputBudget {
    const val MAX_RESULT_BYTES = 16_384
    private const val CUT_BYTES = 3_200
    private const val MAX_DEPTH = 8
    private const val MAX_NODES = 160
    private const val MAX_KEYS = 24
    private const val MAX_ARRAY_ITEMS = 6
    private const val MAX_STRING_CHARS = 512
    private val important = setOf(
        "ok", "status", "error", "error_code", "failure", "reason", "message", "code", "stage", "retryable",
        "applied", "accepted", "unknown", "state", "result", "outcome", "actuallyStarted", "acceptedByPlayer",
        "applied_count", "accepted_count", "total", "count", "revision", "source_revision", "project_revision",
        "id", "ids", "asset_id", "project_id", "track_id", "job_id", "takeId", "queueTotal", "trackTotal",
    )

    fun project(content: String, callId: String): String {
        val bytes = utf8(content)
        if (bytes <= MAX_RESULT_BYTES) return content
        val parsed = parse(content)
        val metadata = metadata(callId, bytes, parsed)
        val builder = Projection(metadata)
        val piece = builder.node(parsed.value, "", payloadBudget(metadata), 0)
        val output = if (piece.value is JSONObject && !piece.value.has("_context_projection")) {
            piece.value.put("_context_projection", builder.finish())
        } else JSONObject().put("value", piece.value).put("_context_projection", builder.finish())
        return bounded(output, callId)
    }

    fun read(content: String, callId: String, args: JSONObject): JSONObject {
        val pointerValue = args.opt("json_pointer")
        if (pointerValue != null && pointerValue != JSONObject.NULL && pointerValue !is String)
            return failure("invalid_json_pointer", "json_pointer 必须是字符串。")
        val pointer = pointerValue as? String ?: ""
        if (quotedBytes(pointer) > 4_096) return failure("json_pointer_too_long", "pointer 的 JSON 编码超过 4096 UTF-8 字节；请读取较短父路径后缩小范围。")
        val offset = integer(args, "offset", 0) ?: return failure("invalid_offset", "offset 必须是非负整数。")
        val requestedLimit = integer(args, "limit", 10)?.takeIf { it > 0 }
            ?: return failure("invalid_limit", "limit 必须是正整数，单页最多返回 20 项。")
        val limit = minOf(requestedLimit, 20)
        val maxChars = integer(args, "max_chars", 2_000)?.takeIf { it in 1..4_000 }
            ?: return failure("invalid_max_chars", "字符串单页 max_chars 必须在 1–4000 个 Unicode 字符内。")
        val tokens = pointerTokens(pointer) ?: return failure("invalid_json_pointer", "使用 RFC6901 pointer；以 / 开始，并仅使用 ~0 和 ~1 转义。")
        val parsed = parse(content)
        if (tokens.isNotEmpty() && parsed.issue != null)
            return failure("result_not_json", "原文无法作为结构化 JSON 读取；使用空 pointer 按字符分页读取原文。")
                .put("format", parsed.format).put("parse_issue", parsed.issue)
        var target: Any = parsed.value
        for (token in tokens) {
            target = when (val container = target) {
                is JSONObject -> if (container.has(token)) container.opt(token) ?: JSONObject.NULL
                    else return failure("pointer_not_found", "对象中没有指定键。")
                is JSONArray -> {
                    if (!ARRAY_INDEX.matches(token)) return failure("invalid_array_index", "数组索引必须是十进制非负整数，且不能有前导零或使用 -。")
                    val index = token.toIntOrNull()
                        ?: return failure("invalid_array_index", "数组索引过大。")
                    if (index >= container.length()) return failure("pointer_not_found", "数组索引超出范围。")
                    container.opt(index) ?: JSONObject.NULL
                }
                else -> return failure("pointer_not_container", "该 pointer 经过了标量值，无法继续读取子节点。")
            }
        }
        val selected = target
        val total: Int
        val page: Any
        val end: Int
        val units: String
        when (selected) {
            is JSONArray -> {
                total = selected.length()
                end = minOf(total.toLong(), offset.toLong() + limit).toInt()
                page = JSONArray().apply { for (index in offset until end) put(selected.opt(index) ?: JSONObject.NULL) }
                units = "array_items"
            }
            is JSONObject -> {
                val keys = selected.keys().asSequence().toList().sorted()
                total = keys.size
                end = minOf(total.toLong(), offset.toLong() + limit).toInt()
                page = JSONObject().apply { for (index in offset until end) put(keys[index], selected.opt(keys[index]) ?: JSONObject.NULL) }
                units = "sorted_object_keys"
            }
            is String -> {
                total = selected.codePointCount(0, selected.length)
                end = minOf(total.toLong(), offset.toLong() + maxChars).toInt()
                val beginChar = selected.offsetByCodePoints(0, minOf(offset, total))
                val endChar = selected.offsetByCodePoints(0, end)
                page = selected.substring(beginChar, endChar)
                units = "unicode_code_points"
            }
            else -> {
                total = 1
                end = minOf(1L, offset.toLong() + limit).toInt()
                page = if (offset == 0) target else JSONObject.NULL
                units = "scalar"
            }
        }
        val result = JSONObject().put("ok", true).put("tool_call_id", callId)
            .put("pointer", pointer).put("offset", offset).put("limit", if (selected is String) maxChars else limit)
            .put("total", total).put("next_offset", if (end < total) end else JSONObject.NULL)
            .put("format", parsed.format).put("units", units).put("value_type", type(target))
        parsed.issue?.let { result.put("parse_issue", it) }
        // A selected page that fits is exact data. Do not turn a useful 2000-character
        // page into another 512-character sample and force hundreds of follow-up calls.
        result.put("value", page)
        if (utf8(result.toString()) <= MAX_RESULT_BYTES) return result
        result.remove("value")
        val meta = metadata(callId, utf8(content), parsed)
            .put("message", "value 为原始 pointer 对应页；若节点被截断，请按 truncations 中的原始 pointer 继续读取，或减小 limit。")
        val builder = Projection(meta)
        val budget = payloadBudget(meta) - utf8(result.toString()) - 32
        val value = builder.node(page, pointer, maxOf(64, budget), 0, if (selected is JSONArray) offset else 0, arrayLimit = 20)
        result.put("value", value.value)
        if (builder.truncated) result.put("_context_projection", builder.finish())
        return JSONObject(bounded(result, callId))
    }

    private data class Parsed(val value: Any, val format: String, val issue: String? = null)
    private data class Piece(val value: Any, val bytes: Int)

    private fun parse(content: String): Parsed {
        // Android's JSON parser is recursive. Scan nesting before invoking it; the raw text remains pageable.
        var depth = 0
        var quoted = false
        var escaped = false
        for (character in content) {
            if (quoted) {
                if (escaped) escaped = false
                else if (character == '\\') escaped = true
                else if (character == '"') quoted = false
            } else when (character) {
                '"' -> quoted = true
                '[', '{' -> if (++depth > 64) return Parsed(content, "raw_text", "json_nesting_exceeds_64")
                ']', '}' -> depth--
            }
        }
        return try {
            if (!validJson(content)) return Parsed(content, "raw_text", "invalid_json")
            val tokenizer = JSONTokener(content)
            val value = tokenizer.nextValue() ?: JSONObject.NULL
            if (tokenizer.nextClean() != '\u0000' || value is String && !content.trimStart().startsWith('"'))
                Parsed(content, "raw_text", "invalid_json")
            else Parsed(value, "json")
        } catch (_: Exception) { Parsed(content, "raw_text", "invalid_json") }
    }

    private fun validJson(content: String): Boolean = JsonReader(StringReader("[$content]")).use { reader ->
        // The surrounding array permits scalar JSON roots while keeping Android's strict reader enabled.
        reader.isLenient = false
        reader.beginArray()
        if (!reader.hasNext()) return@use false
        var depth = 0
        do {
            when (reader.peek()) {
                JsonToken.BEGIN_ARRAY -> { reader.beginArray(); depth++ }
                JsonToken.BEGIN_OBJECT -> { reader.beginObject(); depth++ }
                JsonToken.END_ARRAY -> { reader.endArray(); depth-- }
                JsonToken.END_OBJECT -> { reader.endObject(); depth-- }
                JsonToken.NAME -> reader.nextName()
                JsonToken.STRING, JsonToken.NUMBER -> reader.nextString()
                JsonToken.BOOLEAN -> reader.nextBoolean()
                JsonToken.NULL -> reader.nextNull()
                else -> return@use false
            }
        } while (depth > 0)
        if (reader.hasNext()) return@use false
        reader.endArray()
        reader.peek() == JsonToken.END_DOCUMENT
    }

    private class Projection(private val metadata: JSONObject) {
        private val cuts = JSONArray()
        private var cutBytes = 2
        private var unlisted = 0
        private var nodes = 0
        var truncated = false
            private set

        fun finish(): JSONObject = metadata.put("truncations", cuts).put("unlisted_truncations", unlisted)

        private fun cut(path: String, value: Any, details: JSONObject = JSONObject()) {
            truncated = true
            val record = details.put("pointer", clip(path, 256)).put("type", type(value))
                .put("pointer_truncated", path.length > 256)
            val size = utf8(record.toString()) + 1
            if (cutBytes + size <= CUT_BYTES) { cuts.put(record); cutBytes += size } else unlisted++
        }

        fun node(value: Any, path: String, budget: Int, depth: Int, arrayOffset: Int = 0, arrayLimit: Int = MAX_ARRAY_ITEMS): Piece {
            if (nodes == 0) {
                val summary = JSONObject().put("pointer", clip(path, 256)).put("type", type(value))
                    .put("pointer_truncated", path.length > 256)
                when (value) {
                    is JSONArray -> summary.put("total_items", value.length()).put("page_offset", arrayOffset)
                    is JSONObject -> summary.put("total_keys", value.length())
                    is String -> summary.put("total_utf16_chars", value.length)
                }
                metadata.put("value_summary", summary)
            }
            if (++nodes > MAX_NODES || depth > MAX_DEPTH || budget < 16) {
                cut(path, value, JSONObject().put("reason", "projection_depth_or_budget"))
                return empty(value)
            }
            return when (value) {
                is JSONObject -> {
                    val keys = value.keys().asSequence().toList().sorted()
                    val ordered = keys.sortedWith(compareBy<String> { priority(it) }.thenBy { it })
                    val kept = mutableMapOf<String, Piece>()
                    var used = 2
                    for (key in ordered.take(MAX_KEYS)) {
                        val overhead = quotedBytes(key) + 1 + if (kept.isEmpty()) 0 else 1
                        val remaining = budget - used - overhead
                        if (remaining < 16) continue
                        val childBudget = minOf(remaining, if (isImportant(key)) 2_400 else 1_600)
                        val child = node(value.opt(key) ?: JSONObject.NULL, childPath(path, key), childBudget, depth + 1)
                        kept[key] = child
                        used += overhead + child.bytes
                    }
                    if (kept.size != keys.size) cut(path, value, JSONObject().put("total_keys", keys.size)
                        .put("returned_keys", kept.size).put("omitted_keys_sample", JSONArray(keys.filter { it !in kept }.take(6).map { clip(it, 96) })))
                    val result = JSONObject()
                    kept.keys.sorted().forEach { result.put(it, kept.getValue(it).value) }
                    Piece(result, used)
                }
                is JSONArray -> {
                    val total = value.length()
                    val indices = if (total <= arrayLimit) (0 until total).toList()
                        else listOf(0, 1, 2, total - 3, total - 2, total - 1)
                    val result = JSONArray()
                    var used = 2
                    val kept = mutableListOf<Int>()
                    for ((position, index) in indices.withIndex()) {
                        val available = budget - used - if (kept.isEmpty()) 0 else 1
                        val share = available / (indices.size - position)
                        if (share < 16) continue
                        val child = node(value.opt(index) ?: JSONObject.NULL, childPath(path, (index.toLong() + arrayOffset).toString()), share, depth + 1)
                        if (kept.isNotEmpty()) used++
                        result.put(child.value); used += child.bytes; kept.add(index + arrayOffset)
                    }
                    if (kept.size != total) cut(path, value, JSONObject().put("total_items", total)
                        .put("sample_indices", JSONArray(kept)).put("page_offset", arrayOffset)
                        .put("reason", "head_and_tail_samples_are_not_the_complete_array"))
                    Piece(result, used)
                }
                is String -> {
                    if (value.length <= MAX_STRING_CHARS && quotedBytes(value) <= budget) Piece(value, quotedBytes(value))
                    else {
                        val count = minOf(MAX_STRING_CHARS, maxOf(0, (budget - 96) / 6))
                        val head = prefix(value, count / 2)
                        val tail = suffix(value, count / 2)
                        val text = if (budget < 96) "" else head + "…[内容已截断]…" + tail
                        cut(path, value, JSONObject().put("total_utf16_chars", value.length)
                            .put("head_utf16_chars", head.length).put("tail_utf16_chars", tail.length))
                        Piece(text, quotedBytes(text))
                    }
                }
                else -> {
                    val text = value.toString()
                    if (utf8(text) <= budget) Piece(value, utf8(text))
                    else { cut(path, value); Piece(JSONObject.NULL, 4) }
                }
            }
        }
    }

    private fun metadata(callId: String, bytes: Int, parsed: Parsed) = JSONObject()
        .put("truncated", true).put("original_utf8_bytes", bytes).put("tool_call_id", callId)
        .put("read_tool", "get_tool_result").put("original_type", type(parsed.value)).put("format", parsed.format)
        .put("message", "这是上下文预算投影，数组仅含明确标注的样本；完整原始回执由工具循环按原 tool_call_id 保留，可用 get_tool_result 和原始 json_pointer 分页读取。")
        .apply { parsed.issue?.let { put("parse_issue", it) } }

    private fun payloadBudget(metadata: JSONObject) = MAX_RESULT_BYTES - utf8(metadata.toString()) - CUT_BYTES - 2_048

    private fun bounded(value: JSONObject, callId: String): String {
        val text = value.toString()
        if (utf8(text) <= MAX_RESULT_BYTES) return text
        // This is a final constant-size guard for oversized pointer/key metadata, never a serialized-string slice.
        val fallback = JSONObject()
        for (key in listOf("ok", "status", "error", "error_code", "offset", "total", "next_offset")) {
            val field = value.opt(key)
            if (field is Boolean || field is Number || field == JSONObject.NULL) fallback.put(key, field)
            else if (field is String && field.length <= 128) fallback.put(key, field)
        }
        value.optJSONObject("failure")?.let { if (utf8(it.toString()) <= 2_400) fallback.put("failure", it) }
        val previous = value.optJSONObject("_context_projection")
        val marker = JSONObject().put("truncated", true).put("tool_call_id", callId)
            .put("read_tool", "get_tool_result").put("original_utf8_bytes", previous?.opt("original_utf8_bytes") ?: JSONObject.NULL)
            .put("original_type", previous?.opt("original_type") ?: "object")
            .put("message", "节点或 pointer 超出上下文预算；请使用更短的原始 pointer 或减小 limit 继续读取。")
        return fallback.put("_context_projection", marker).toString()
    }

    private fun pointerTokens(pointer: String): List<String>? {
        if (pointer.isEmpty()) return emptyList()
        if (!pointer.startsWith('/')) return null
        val result = mutableListOf<String>()
        for (token in pointer.substring(1).split('/')) {
            val decoded = StringBuilder()
            var index = 0
            while (index < token.length) {
                if (token[index] != '~') decoded.append(token[index++])
                else {
                    if (index + 1 >= token.length || token[index + 1] !in "01") return null
                    decoded.append(if (token[index + 1] == '0') '~' else '/')
                    index += 2
                }
            }
            result.add(decoded.toString())
        }
        return result
    }

    private fun integer(args: JSONObject, key: String, default: Int): Int? {
        if (!args.has(key) || args.isNull(key)) return default
        val number = args.opt(key) as? Number ?: return null
        val value = number.toDouble()
        return if (value.isFinite() && value >= 0 && value <= Int.MAX_VALUE && value == value.toInt().toDouble()) value.toInt() else null
    }

    private fun failure(code: String, reason: String) = JSONObject().put("ok", false).put("status", "no_result")
        .put("error", code).put("error_code", code).put("message", reason)
        .put("failure", JSONObject().put("code", code).put("stage", "tool_result_read").put("reason", reason)
            .put("retryable", false).put("repair_actions", JSONArray(listOf("核对原 tool_call_id、json_pointer、offset 与 limit 后重试。"))))

    private fun empty(value: Any) = when (value) {
        is JSONObject -> Piece(JSONObject(), 2)
        is JSONArray -> Piece(JSONArray(), 2)
        is String -> Piece("", 2)
        else -> Piece(JSONObject.NULL, 4)
    }
    private fun type(value: Any): String = when (value) {
        is JSONObject -> if (value === JSONObject.NULL) "null" else "object"
        is JSONArray -> "array"
        is String -> "string"
        is Boolean -> "boolean"
        is Number -> "number"
        else -> "null"
    }
    private fun priority(key: String): Int = when {
        key in setOf("ok", "status", "error", "error_code", "failure", "state", "outcome", "applied", "accepted", "unknown", "acceptedByPlayer", "actuallyStarted") -> 0
        isImportant(key) -> 1
        else -> 2
    }
    private fun isImportant(key: String) = key in important || key.endsWith("_id") || key.endsWith("_ids") ||
        key.endsWith("_revision") || key.endsWith("_status") || key.endsWith("_count")
    private fun childPath(parent: String, key: String) = parent + "/" + key.replace("~", "~0").replace("/", "~1")
    private fun utf8(value: String) = value.toByteArray(Charsets.UTF_8).size
    private fun quotedBytes(value: String) = utf8(JSONObject.quote(value))
    private fun clip(value: String, count: Int) = if (value.length <= count) value else prefix(value, count) + "…"
    private fun prefix(value: String, count: Int): String {
        var end = minOf(value.length, count)
        if (end > 0 && end < value.length && Character.isHighSurrogate(value[end - 1]) && Character.isLowSurrogate(value[end])) end--
        return value.substring(0, end)
    }
    private fun suffix(value: String, count: Int): String {
        var start = maxOf(0, value.length - count)
        if (start > 0 && start < value.length && Character.isLowSurrogate(value[start]) && Character.isHighSurrogate(value[start - 1])) start++
        return value.substring(start)
    }
    private val ARRAY_INDEX = Regex("0|[1-9][0-9]*")
}
