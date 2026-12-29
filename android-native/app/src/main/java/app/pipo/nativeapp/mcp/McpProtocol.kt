package app.pipo.nativeapp.mcp

import android.content.Context
import app.pipo.nativeapp.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** Transport sessions are optional. The local connector owns one isolated music workspace. */
internal class McpProtocol(private val app: Context, scope: CoroutineScope, private val report: (String) -> Unit) {
    data class Reply(val json: String, val status: String = "200 OK")

    private val legacy = listOf("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")
    private val modern = "2026-07-28"
    private val supported = listOf(modern) + legacy
    private val serverInfo = JSONObject().put("name", "Pipo").put("version", BuildConfig.VERSION_NAME)
    private val capabilities = JSONObject().put("tools", JSONObject())
    private val mutation = Mutex()
    private val agent = McpAgentBridge(app, scope, mutation)
    private val actions = linkedMapOf(
        "pipo_now_playing" to "查询当前歌曲",
        "pipo_next" to "切换下一首",
        "pipo_search_and_play" to "搜索并播放",
    )

    suspend fun handle(body: String, headers: Map<String, String>): Reply? {
        val request = try {
            if (McpAgentCatalog.validateJsonObject(body, "request") != null) return error(null, -32700, "Parse error")
            val parser = JSONTokener(body)
            val value = parser.nextValue()
            if (value !is JSONObject || parser.nextClean() != '\u0000') return error(null, -32600, "Invalid Request")
            value
        } catch (_: JSONException) {
            return error(null, -32700, "Parse error")
        }
        val id = request.opt("id")
        val method = request.opt("method") as? String
        if (request.opt("jsonrpc") != "2.0" || method.isNullOrBlank()) return error(null, -32600, "Invalid Request")
        if (id == null && method.startsWith("notifications/")) return null
        if (id !is Number && id !is String) return error(null, -32600, "Invalid Request")
        val params = request.optJSONObject("params") ?: if (request.isNull("params")) JSONObject()
            else return error(id, -32602, "Invalid params")
        val version = headers["mcp-protocol-version"]
        val metaVersion = params.optJSONObject("_meta")?.opt("io.modelcontextprotocol/protocolVersion")
        val isModern = version == modern || metaVersion == modern
        if (version != null && version !in supported && method != "initialize") {
            return error(id, -32022, "Unsupported protocol version", "400 Bad Request",
                JSONObject().put("supported", JSONArray(supported)))
        }
        if (isModern && (version != metaVersion || headers["mcp-method"] != method ||
                (method == "tools/call" && headers["mcp-name"] != params.opt("name")))) {
            return error(id, -32020, "Header mismatch", "400 Bad Request")
        }

        val result = when (method) {
            "initialize" -> {
                val requested = params.optString("protocolVersion")
                report("运行中，已收到初始化请求")
                JSONObject().put("protocolVersion", requested.takeIf { it in legacy } ?: legacy.first())
                    .put("serverInfo", serverInfo).put("capabilities", capabilities)
            }
            "server/discover" -> {
                report("运行中，已收到服务查询")
                JSONObject().put("supportedVersions", JSONArray(supported)).put("capabilities", capabilities)
            }
            "ping" -> JSONObject()
            "tools/list" -> {
                val tools = actions.keys.map(::schema) + McpAgentCatalog.definitions
                report("已请求工具列表，共 ${tools.size} 个工具")
                JSONObject().put("tools", JSONArray(tools))
            }
            "tools/call" -> {
                val name = params.opt("name") as? String ?: return error(id, -32602, "Unknown tool")
                val args = params.optJSONObject("arguments") ?: if (params.isNull("arguments")) JSONObject()
                    else return error(id, -32602, "Invalid arguments")
                if (name in actions) {
                    if (!valid(name, args)) return error(id, -32602, "Invalid arguments")
                    callTool(name, args)
                } else {
                    val function = McpAgentCatalog.resolve(name) ?: return error(id, -32602, "Unknown tool")
                    McpAgentCatalog.validationError(function, args)?.let { return error(id, -32602, it) }
                    val receipt = agent.call(function, args)
                    val failed = !receipt.optBoolean("ok")
                    report(when {
                        failed -> "未完成 · $name"
                        receipt.optString("status") in setOf("running", "accepted") -> "处理中 · $name"
                        else -> "已响应 · $name"
                    })
                    JSONObject().put("isError", failed).put("content", JSONArray().put(
                        JSONObject().put("type", "text").put("text", receipt.toString())))
                }
            }
            else -> return error(id, -32601, "Method not found", if (isModern) "404 Not Found" else "200 OK")
        }
        if (isModern) {
            result.put("resultType", "complete")
                .put("_meta", JSONObject().put("io.modelcontextprotocol/serverInfo", serverInfo))
        }
        return Reply(envelope(id).put("result", result).toString())
    }

    private fun valid(name: String, args: JSONObject): Boolean {
        if (name != "pipo_search_and_play") return args.length() == 0
        if (!args.has("query")) return false
        return args.keys().asSequence().all { key ->
            val value = args.opt(key)
            (key == "query" || key == "artist") && value is String && value.isNotBlank() &&
                value.length <= 160 && value.none { it.isISOControl() }
        }
    }

    private fun schema(name: String): JSONObject {
        val properties = JSONObject()
        val input = JSONObject().put("type", "object").put("properties", properties).put("additionalProperties", false)
        fun text(description: String) = JSONObject().put("type", "string").put("description", description)
            .put("minLength", 1).put("maxLength", 160)
        val description = when (name) {
            "pipo_now_playing" -> "查询本机 Pipo 当前歌曲的歌名、歌手和播放状态。"
            "pipo_next" -> "切换到本机 Pipo 播放队列的下一首。重复调用会连续切歌。"
            else -> {
                properties.put("query", text("歌曲名称，不含播放指令，已知歌手时单独传 artist"))
                    .put("artist", text("歌手名，未知时省略"))
                input.put("required", JSONArray().put("query"))
                "在 Pipo 里按歌名和可选歌手搜索，立即插播一首匹配歌曲，保留原队列。"
            }
        }
        return JSONObject().put("name", name).put("description", description).put("inputSchema", input)
            .put("annotations", JSONObject().put("readOnlyHint", name == "pipo_now_playing"))
    }

    private suspend fun callTool(name: String, args: JSONObject): JSONObject {
        fun result(text: String, failed: Boolean): JSONObject {
            report(actions.getValue(name) + if (failed) "未完成" else "已响应")
            return JSONObject().put("isError", failed)
                .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
        }
        val writing = name != "pipo_now_playing"
        if (writing && !mutation.tryLock()) return result("正在处理另一条播放指令，请稍后再试。", true)
        try {
            val text = withTimeoutOrNull(30_000L) { McpPlayback.call(app, name, args) }
            return if (text == null) result("操作超时，请先查看当前播放状态。", true) else result(text, false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: McpPlaybackFailure) {
            return result(e.message ?: "播放操作失败。", true)
        } catch (_: Exception) {
            return result("无法完成操作，请检查 Pipo 的播放状态和音乐账号。", true)
        } finally {
            if (writing) mutation.unlock()
        }
    }

    private fun envelope(id: Any?) = JSONObject().put("jsonrpc", "2.0").put("id", id ?: JSONObject.NULL)

    private fun error(id: Any?, code: Int, message: String, status: String = "200 OK", data: JSONObject? = null): Reply {
        val detail = JSONObject().put("code", code).put("message", message).put("data", data)
        return Reply(envelope(id).put("error", detail).toString(), status)
    }
}
