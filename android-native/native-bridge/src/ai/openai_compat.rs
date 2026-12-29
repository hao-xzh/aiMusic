//! AI 请求传输。需要在推理模式下调用工具的 OpenAI 模型走 Responses。
//!
//! 这些 provider 都是 OpenAI-compatible（DeepSeek / OpenAI / 小米 MiMo / 自定义中转）：
//!   - POST `{base_url}/chat/completions`
//!   - `Authorization: Bearer <api_key>`
//!   - body: `{ model, messages, temperature, max_tokens, stream }`
//!
//! 所以这里只需要一份调用逻辑，按 caller 传进来的 base_url / api_key / model 路由即可。
//! 后续如果接 Anthropic / Gemini 这种不兼容协议的，再单独写一支。

use std::collections::BTreeMap;
use std::sync::OnceLock;
use std::time::{Duration, Instant};

use anyhow::{anyhow, bail, Context, Result};
use reqwest::{Client, Response, StatusCode};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

use super::config::{ReasoningEffort, ReasoningProtocol, ReasoningSettings};

#[path = "responses.rs"]
mod responses;

// Android Agent 一轮有明确 wall-clock deadline；请求必须比 Kotlin bridge timeout 更早
// 收口，否则 Kotlin 取消后 native 线程会继续挂着等待网络。
const CHAT_TIMEOUT_SECS: u64 = 120;
const WEB_SEARCH_TIMEOUT_SECS: u64 = 180;
const COMPACTION_TIMEOUT_SECS: u64 = 180;
const EMBEDDING_TIMEOUT_SECS: u64 = 60;
const TRANSPORT_STREAM_INTERRUPTED: &str = "transport_stream_interrupted";
const FINISH_REASON: &str = "_pipo_finish_reason";
const CONTEXT_COMPACTION: &str = "_pipo_context_compaction";

fn is_context_compaction(messages: &Value, tools: &Value) -> bool {
    messages[0]["role"] == "system"
        && messages[0][CONTEXT_COMPACTION] == true
        && tools.as_array().is_some_and(Vec::is_empty)
}

type CachedClient = std::result::Result<Client, String>;

static CHAT_HTTP_CLIENT: OnceLock<CachedClient> = OnceLock::new();
static EMBEDDING_HTTP_CLIENT: OnceLock<CachedClient> = OnceLock::new();

// Android can change its route while the agent is running in the background.
// Drop the chat pool after a transport failure; the existing bounded retry owns
// the next request, with a new client and resolver instead of the failed pool.
#[cfg(target_os = "android")]
static ANDROID_CHAT_HTTP_CLIENT: std::sync::Mutex<Option<Client>> = std::sync::Mutex::new(None);

#[derive(Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum StreamUpdate<'a> {
    Text { text: &'a str },
    WebSearch { id: &'a str, state: &'a str },
    #[cfg(target_os = "android")]
    AssistantMessage {
        #[serde(rename = "itemId")]
        item_id: &'a str,
        phase: &'a str,
        text: &'a str,
        state: &'a str,
    },
}

pub type TextSink<'a> = &'a mut dyn FnMut(StreamUpdate<'_>) -> Result<()>;

fn cached_http_client(cache: &'static OnceLock<CachedClient>, timeout_secs: u64) -> Result<Client> {
    let build = || {
        let mut builder = Client::builder().timeout(Duration::from_secs(timeout_secs));
        if std::ptr::eq(cache, &CHAT_HTTP_CLIENT) {
            builder = builder
                .connect_timeout(Duration::from_secs(20))
                .tcp_keepalive(Duration::from_secs(30))
                .pool_idle_timeout(Duration::from_secs(60))
                .retry(reqwest::retry::never());
            #[cfg(target_os = "android")]
            {
                // Audio tools can leave the model socket idle for tens of seconds/minutes.
                // An upstream proxy may expire it before our 60s idle timer. Never reuse
                // an idle Android chat socket; retain the client/resolver and active stream.
                // Retry remains owned by Kotlin, so no tool execution is replayed here.
                builder = builder.pool_max_idle_per_host(0);
            }
        }
        builder
            .build()
            .map_err(|_| "构造 http client 失败".to_string())
    };
    #[cfg(target_os = "android")]
    if std::ptr::eq(cache, &CHAT_HTTP_CLIENT) {
        let mut cached = ANDROID_CHAT_HTTP_CLIENT
            .lock()
            .map_err(|_| anyhow!("http_client_lock_unavailable"))?;
        if let Some(client) = cached.as_ref() {
            return Ok(client.clone());
        }
        let client = build().map_err(|message| anyhow!(message))?;
        *cached = Some(client.clone());
        return Ok(client);
    }
    match cache.get_or_init(build) {
        Ok(client) => Ok(client.clone()),
        Err(message) => Err(anyhow!(message.clone())),
    }
}

fn transport_error(error: reqwest::Error, phase: &'static str) -> anyhow::Error {
    #[cfg(target_os = "android")]
    {
        // A pooled connection can fail during send/read without is_connect().
        // Let the existing Kotlin retry resume the checkpoint with a fresh pool;
        // do not replay a model request or any tool operation inside transport.
        let pool_reset = ANDROID_CHAT_HTTP_CLIENT
            .lock()
            .map(|mut cached| cached.take().is_some())
            .unwrap_or(false);
        // Inspect causes locally, but return only allowlisted codes. Error text can
        // contain the provider URL or credentials and must never cross the bridge.
        let mut causes = String::new();
        let mut has_io_cause = false;
        let mut source: Option<&(dyn std::error::Error + 'static)> = Some(&error);
        for _ in 0..8 {
            let Some(cause) = source else { break };
            has_io_cause |= cause.downcast_ref::<std::io::Error>().is_some();
            causes.push_str(&cause.to_string().to_lowercase());
            causes.push(' ');
            source = cause.source();
        }
        let closed_cause = if causes.contains("incomplete message") || causes.contains("connection closed before message completed") {
            "incomplete_headers"
        } else if causes.contains("broken pipe") {
            "broken_pipe"
        } else if causes.contains("channel closed") {
            "channel_closed"
        } else if causes.contains("unexpected eof") || causes.contains("end of file") {
            "unexpected_eof"
        } else if causes.contains("connection aborted") {
            "connection_aborted"
        } else if causes.contains("connection closed") {
            "connection_closed"
        } else {
            "none"
        };
        let detail = if error.is_timeout() {
            "timeout"
        } else if ["dns", "failed to lookup", "name or service not known", "nodename nor servname"].iter().any(|part| causes.contains(part)) {
            "dns"
        } else if causes.contains("proxy") {
            "proxy"
        } else if ["certificate", "tls", "ssl", "handshake"].iter().any(|part| causes.contains(part)) {
            "tls"
        } else if causes.contains("connection refused") {
            "refused"
        } else if ["network is unreachable", "no route to host"].iter().any(|part| causes.contains(part)) {
            "unreachable"
        } else if causes.contains("connection reset") {
            "reset"
        } else if closed_cause != "none" {
            "closed"
        } else if ["http2", "http/2", "protocol", "invalid http", "malformed"].iter().any(|part| causes.contains(part)) {
            "protocol"
        } else if has_io_cause {
            "io"
        } else {
            ""
        };
        let phase = if error.is_connect() { "transport_connect" } else { phase };
        let code = if detail.is_empty() { phase.to_owned() } else { format!("{phase}_{detail}") };
        let stage = if phase == "transport_send" { "awaiting_headers" } else { "connection_or_body" };
        let mut diagnostic = format!("{code} transport_stage={stage} transport_cause={closed_cause} chat_connection=fresh");
        if pool_reset { diagnostic.push_str(" chat_pool_reset"); }
        return anyhow!(diagnostic);
    }
    #[cfg(not(target_os = "android"))]
    {
        let code = if error.is_timeout() {
            "transport_timeout"
        } else if error.is_connect() {
            "transport_connect"
        } else {
            phase
        };
        anyhow!(code)
    }
}

fn http_failure(response: &Response) -> String {
    let status = response.status();
    let mut message = format!("HTTP {status}");
    if matches!(
        status,
        StatusCode::TOO_MANY_REQUESTS | StatusCode::SERVICE_UNAVAILABLE
    ) {
        if let Some(seconds) = response
            .headers()
            .get(reqwest::header::RETRY_AFTER)
            .and_then(|value| value.to_str().ok())
            .and_then(|value| value.trim().parse::<u64>().ok())
        {
            let milliseconds = seconds.min(60) * 1000;
            message.push_str(&format!(" retry_after_ms={milliseconds}"));
        }
    }
    message
}

#[derive(Debug, Clone, Serialize)]
pub struct ChatMessage {
    pub role: String,
    pub content: String,
}

#[derive(Debug, Serialize)]
struct ChatReq<'a> {
    model: &'a str,
    messages: &'a [ChatMessage],
    // OpenAI GPT-5 / o 系只认 max_completion_tokens 且拒绝自定义 temperature；
    // DeepSeek / MiMo / 老款 GPT 用 max_tokens + temperature。按模型族二选一，None 不发。
    #[serde(skip_serializing_if = "Option::is_none")]
    temperature: Option<f32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    max_tokens: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    max_completion_tokens: Option<u32>,
    stream: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    thinking: Option<ThinkingReq>,
    #[serde(skip_serializing_if = "Option::is_none")]
    reasoning_effort: Option<&'static str>,
}

#[derive(Debug, Serialize)]
struct ThinkingReq {
    #[serde(rename = "type")]
    kind: &'static str,
}

#[derive(Debug, Deserialize)]
struct ChatResp {
    #[serde(default)]
    choices: Vec<ChatChoice>,
}

#[derive(Debug, Deserialize)]
struct ChatChoice {
    message: ChatMessageResp,
}

#[derive(Debug, Deserialize)]
struct ChatMessageResp {
    #[serde(default)]
    content: String,
}

/// OpenAI 的 GPT-5 系与 o 系推理模型有两条与 DeepSeek 不同的硬约束：
///   - 不收 `max_tokens`，必须用 `max_completion_tokens`
///   - 不收自定义 `temperature`，只接受默认值（必须整个不发，发了 0.x 直接 400）
/// DeepSeek / MiMo / 老款 GPT 不受此限。靠模型名前缀判定即可——DeepSeek=deepseek-*、
/// MiMo=mimo-* 都不会误命中 gpt-5 / o1 / o3 / o4。
fn is_openai_restricted(model: &str) -> bool {
    let m = model.trim().to_ascii_lowercase();
    m.starts_with("gpt-5") || m.starts_with("o1") || m.starts_with("o3") || m.starts_with("o4")
}

fn reasoning_budget(max_tokens: u32, effort: ReasoningEffort) -> u32 {
    let reserve = match effort {
        ReasoningEffort::Default | ReasoningEffort::Off => 0,
        ReasoningEffort::Minimal => 256,
        ReasoningEffort::Low => 1024,
        ReasoningEffort::Medium => 4096,
        ReasoningEffort::High => 8192,
        ReasoningEffort::Xhigh | ReasoningEffort::Max => 16384,
    };
    max_tokens.saturating_add(reserve)
}

fn chat_reasoning(
    base_url: &str,
    reasoning: Option<ReasoningSettings>,
) -> (Option<ThinkingReq>, Option<&'static str>, ReasoningEffort) {
    match reasoning {
        #[cfg(feature = "android-model-capabilities")]
        Some(ReasoningSettings {
            protocol: ReasoningProtocol::DeepSeek,
            effort: ReasoningEffort::Default,
        }) => (None, None, ReasoningEffort::Default),
        Some(ReasoningSettings {
            protocol: ReasoningProtocol::DeepSeek,
            effort,
        }) => {
            let enabled = !matches!(effort, ReasoningEffort::Default | ReasoningEffort::Off);
            let thinking = ThinkingReq {
                kind: if enabled { "enabled" } else { "disabled" },
            };
            (Some(thinking), enabled.then(|| effort.as_str()), effort)
        }
        Some(ReasoningSettings {
            protocol: ReasoningProtocol::ChatCompletions,
            effort,
        }) if effort != ReasoningEffort::Default => (None, Some(effort.as_str()), effort),
        _ if base_url.trim_end_matches('/') == "https://api.deepseek.com" => (
            Some(ThinkingReq { kind: "disabled" }),
            None,
            ReasoningEffort::Off,
        ),
        _ => (None, None, ReasoningEffort::Default),
    }
}

async fn request_responses(
    key: &str,
    base_url: &str,
    model: &str,
    messages: &Value,
    tools: &Value,
    effort: ReasoningEffort,
    max_tokens: u32,
    on_text: Option<TextSink<'_>>,
) -> Result<Value> {
    #[cfg(feature = "android-model-capabilities")]
    let effort_parameter = (effort != ReasoningEffort::Default).then(|| effort.as_str());
    #[cfg(not(feature = "android-model-capabilities"))]
    let effort_parameter = Some(effort.as_str());
    let max_output_tokens = reasoning_budget(max_tokens, effort);
    #[cfg(feature = "android-model-capabilities")]
    let max_output_tokens = if effort == ReasoningEffort::Default {
        // Unknown server defaults may spend output tokens on reasoning even for a short ping.
        // Reserve room without claiming or sending a supported reasoning effort.
        max_tokens.saturating_add(16384)
    } else {
        max_output_tokens
    };
    let body = responses::request_body(
        model,
        messages,
        tools,
        effort_parameter,
        max_output_tokens,
        base_url.trim_end_matches('/') == "https://api.openai.com/v1",
    )?;
    let url = format!("{}/responses", base_url.trim_end_matches('/'));
    let (response, streamed) =
        post_tool_model(key, &url, body, on_text.is_some(), "OpenAI Responses",
            is_context_compaction(messages, tools)).await?;
    if let Some(on_text) = on_text.filter(|_| streamed) {
        return responses::stream_assistant_message(response, on_text).await;
    }
    let response = response_json(response).await?;
    responses::assistant_message(response)
}

pub async fn chat(
    api_key: &str,
    base_url: &str,
    model: &str,
    messages: &[ChatMessage],
    temperature: f32,
    max_tokens: u32,
    reasoning: Option<ReasoningSettings>,
) -> Result<String> {
    let key = api_key.trim();
    if key.is_empty() {
        return Err(anyhow!("还没填 API key，请在设置里填上"));
    }
    if let Some(ReasoningSettings {
        protocol: ReasoningProtocol::Responses,
        effort,
    }) = reasoning
    {
        let messages = serde_json::to_value(messages)?;
        let reply = request_responses(
            key,
            base_url,
            model,
            &messages,
            &Value::Null,
            effort,
            max_tokens,
            None,
        )
        .await?;
        return reply["content"]
            .as_str()
            .filter(|text| !text.is_empty())
            .map(str::to_owned)
            .ok_or_else(|| anyhow!("AI 返回了 0 条内容"));
    }

    let url = format!("{}/chat/completions", base_url.trim_end_matches('/'));

    let client = cached_http_client(&CHAT_HTTP_CLIENT, CHAT_TIMEOUT_SECS)?;

    let restricted = is_openai_restricted(model);
    let (thinking, reasoning_effort, effort) = chat_reasoning(base_url, reasoning);
    let token_budget = reasoning_budget(max_tokens, effort);
    let body = ChatReq {
        model,
        messages,
        temperature: (!restricted && token_budget == max_tokens).then_some(temperature),
        max_tokens: (!restricted).then_some(token_budget),
        max_completion_tokens: restricted.then_some(token_budget),
        stream: false,
        thinking,
        reasoning_effort,
    };

    let resp = client
        .post(&url)
        .bearer_auth(key)
        .json(&body)
        .send()
        .await
        .map_err(|error| transport_error(error, "transport_send"))?;

    let status = resp.status();
    if !status.is_success() {
        let failure = http_failure(&resp);
        if matches!(
            status,
            StatusCode::BAD_REQUEST
                | StatusCode::PAYLOAD_TOO_LARGE
                | StatusCode::UNPROCESSABLE_ENTITY
        ) {
            let error = response_json::<Value>(resp).await.unwrap_or(Value::Null);
            if let Some(reason) = context_overflow(&error) {
                bail!("{reason}");
            }
        }
        bail!("{failure}");
    }

    let parsed: ChatResp = response_json(resp).await?;

    parsed
        .choices
        .into_iter()
        .next()
        .map(|c| c.message.content)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| anyhow!("AI 返回了 0 条内容"))
}

// ---------------- tool calling ----------------

/// 原生 function-calling 版的 chat。和 [`chat`] 共用 `/chat/completions` 端点，
/// 但 body 带 `tools` + `tool_choice:"auto"`，并把 `choices[0].message` **原样**回传
/// （含 `content` + `tool_calls`），让调用方在 Kotlin 侧驱动多轮工具循环。
///
/// `messages` / `tools` 由调用方以原始 JSON（数组）传入——schema 归调用方所有，
/// 这里只做透传，避免在 Rust 端重复建模每个工具字段。
///
/// 注意：assistant 决定调用工具时 `content` 可能为空但 `tool_calls` 非空，这是**合法**
/// 状态，所以这里不像 [`chat`] 那样过滤空 content；只要存在 `choices[0].message` 就返回。
///
/// 为什么和 [`chat`] 分开而不是加可选参数：`chat` 是 Android + 桌面 Tauri 共享调用，
/// 签名稳定优先；新增独立函数对老调用方零影响。
pub async fn chat_tools(
    api_key: &str,
    base_url: &str,
    model: &str,
    mut messages: Value,
    tools: Value,
    temperature: f32,
    max_tokens: u32,
    reasoning: Option<ReasoningSettings>,
    on_text: Option<TextSink<'_>>,
) -> Result<Value> {
    let key = api_key.trim();
    if key.is_empty() {
        return Err(anyhow!("还没填 API key，请在设置里填上"));
    }
    if let Some(ReasoningSettings {
        protocol: ReasoningProtocol::Responses,
        effort,
    }) = reasoning
    {
        return request_responses(
            key, base_url, model, &messages, &tools, effort, max_tokens, on_text,
        )
        .await;
    }
    if tools.as_array().is_some_and(|tools| tools.iter().any(|tool| tool["type"] == "web_search")) {
        // The caller can remove this optional hosted tool and retry with an explicit
        // capability notice. Never send a Responses-only tool to Chat Completions.
        bail!("native_web_search_unavailable");
    }
    let compaction = is_context_compaction(&messages, &tools);
    if let Some(history) = messages.as_array_mut() {
        for message in history.iter_mut().filter_map(Value::as_object_mut) {
            message.remove("_pipo_response_items");
            message.remove(FINISH_REASON);
            message.remove(CONTEXT_COMPACTION);
            message.remove(responses::CACHE_PREFIX_BYTES);
            message.remove(responses::WEB_SEARCH_META);
        }
    }

    let url = format!("{}/chat/completions", base_url.trim_end_matches('/'));

    let restricted = is_openai_restricted(model);
    let (thinking, reasoning_effort, effort) = chat_reasoning(base_url, reasoning);
    let token_budget = reasoning_budget(max_tokens, effort);
    let mut body = json!({
        "model": model,
        "messages": messages,
        "stream": false,
    });
    if let Some(obj) = body.as_object_mut() {
        // GPT-5 / o 系只认 max_completion_tokens 且拒绝 temperature；其余用 max_tokens + temperature。
        if restricted {
            obj.insert("max_completion_tokens".to_string(), json!(token_budget));
        } else {
            obj.insert("max_tokens".to_string(), json!(token_budget));
            if token_budget == max_tokens {
                obj.insert("temperature".to_string(), json!(temperature));
            }
        }
        // tools 为空数组 / null 时不带，等价于普通 chat（让最后一轮"纯文本收尾"也能走这条）
        let has_tools = tools.as_array().map(|a| !a.is_empty()).unwrap_or(false);
        if has_tools {
            obj.insert("tools".to_string(), tools);
            obj.insert("tool_choice".to_string(), json!("auto"));
        }
        if let Some(thinking) = thinking {
            obj.insert("thinking".to_string(), json!(thinking));
        }
        if let Some(effort) = reasoning_effort {
            obj.insert("reasoning_effort".to_string(), json!(effort));
        }
        if on_text.is_some() {
            obj.insert("stream_options".to_string(), json!({"include_usage": true}));
        }
    }

    let (response, streamed) =
        post_tool_model(key, &url, body, on_text.is_some(), "工具模型", compaction).await?;
    if let Some(on_text) = on_text.filter(|_| streamed) {
        return stream_chat_message(response, on_text).await;
    }
    let parsed: Value = response_json(response).await?;
    chat_assistant_message(parsed)
}

async fn post_tool_model(
    key: &str,
    url: &str,
    mut body: Value,
    stream: bool,
    label: &str,
    compaction: bool,
) -> Result<(Response, bool)> {
    let client = cached_http_client(&CHAT_HTTP_CLIENT, CHAT_TIMEOUT_SECS)?;
    let has_web_search = body["tools"].as_array()
        .is_some_and(|tools| tools.iter().any(|tool| tool["type"] == "web_search"));
    let timeout = if compaction {
        COMPACTION_TIMEOUT_SECS
    } else if has_web_search {
        WEB_SEARCH_TIMEOUT_SECS
    } else {
        CHAT_TIMEOUT_SECS
    };
    let deadline = Instant::now() + Duration::from_secs(timeout);
    let original_stream = body.get("stream").cloned();
    if stream {
        body["stream"] = json!(true);
    }
    let send = |body: &Value| {
        client
            .post(url)
            .bearer_auth(key)
            .timeout(deadline.saturating_duration_since(Instant::now()))
            .json(body)
            .send()
    };
    let mut response = send(&body)
        .await
        .map_err(|error| transport_error(error, "transport_send"))?;
    let mut streamed = stream;
    let status = response.status();
    if stream
        && matches!(
            status,
            StatusCode::BAD_REQUEST
                | StatusCode::UNPROCESSABLE_ENTITY
                | StatusCode::NOT_IMPLEMENTED
        )
    {
        // An explicit rejection is safe to retry before any assistant output is exposed.
        let error = response_json::<Value>(response).await.unwrap_or(Value::Null);
        if has_web_search && rejects_native_web_search(&error) {
            bail!("native_web_search_unavailable");
        }
        if let Some(reason) = context_overflow(&error) {
            bail!("{reason}");
        }
        if !rejects_streaming(&error) || Instant::now() >= deadline {
            bail!("{label}请求失败：HTTP {status}");
        }
        let object = body.as_object_mut().context("无效的工具模型请求")?;
        object.remove("stream_options");
        if let Some(original) = original_stream {
            object.insert("stream".to_string(), original);
        } else {
            object.remove("stream");
        }
        response = send(&body)
            .await
            .map_err(|error| transport_error(error, "transport_send"))?;
        streamed = false;
    }
    if !response.status().is_success() {
        // Provider error bodies can include request data.
        let status = response.status();
        let failure = http_failure(&response);
        if matches!(
            status,
            StatusCode::BAD_REQUEST
                | StatusCode::PAYLOAD_TOO_LARGE
                | StatusCode::UNPROCESSABLE_ENTITY
        ) || has_web_search
            && matches!(status, StatusCode::FORBIDDEN | StatusCode::NOT_IMPLEMENTED)
        {
            let error = response_json::<Value>(response).await.unwrap_or(Value::Null);
            if has_web_search && rejects_native_web_search(&error) {
                bail!("native_web_search_unavailable");
            }
            if let Some(reason) = context_overflow(&error) {
                bail!("{reason}");
            }
        }
        bail!("{label}请求失败：{failure}");
    }
    if let Some(content_type) = response
        .headers()
        .get(reqwest::header::CONTENT_TYPE)
        .and_then(|value| value.to_str().ok())
    {
        // Some compatible gateways accept the stream flag and return a complete JSON body.
        let mime = content_type
            .split(';')
            .next()
            .unwrap_or_default()
            .trim()
            .to_ascii_lowercase();
        streamed &= mime != "application/json" && !mime.ends_with("+json");
    }
    Ok((response, streamed))
}

fn context_overflow(body: &Value) -> Option<String> {
    let error = body.get("error").unwrap_or(body);
    let code = error["code"]
        .as_str()
        .unwrap_or_default()
        .to_ascii_lowercase();
    let message = error["message"]
        .as_str()
        .or_else(|| error.as_str())
        .unwrap_or_default()
        .to_ascii_lowercase();
    // Only forward our own marker and a numeric limit, never provider text.
    let reported_limit = [
        "maximum context length",
        "maximum context window",
        "maximum context size",
        "maximum allowed context length",
        "max allowed context length",
        "max context length",
        "max context window",
        "supported context length",
        "supported context window",
    ]
    .iter()
    .find_map(|prefix| {
        let (_, tail) = message.split_once(*prefix)?;
        let tail = tail.trim_start();
        let tail = tail
            .strip_prefix("for this model")
            .unwrap_or(tail)
            .trim_start();
        let tail = tail
            .strip_prefix("is ")
            .or_else(|| tail.strip_prefix("of "))
            .or_else(|| tail.strip_prefix(':'))
            .unwrap_or(tail)
            .trim_start();
        let digits: String = tail
            .chars()
            .take_while(|c| c.is_ascii_digit() || *c == ',')
            .filter(|c| *c != ',')
            .collect();
        digits.parse::<u32>().ok().filter(|limit| *limit > 0)
    });
    let overflow = matches!(
        code.as_str(),
        "context_length_exceeded" | "context_window_exceeded" | "max_context_length_exceeded"
    ) || reported_limit.is_some()
        || [
            "context length exceeded",
            "context window exceeded",
            "exceeds the context window",
            "too many input tokens",
            "prompt is too long",
            "input is too long",
        ]
        .iter()
        .any(|phrase| message.contains(phrase));
    let structured_limit = ["max_context_length", "context_window", "max_context_tokens"]
        .iter()
        .find_map(|field| {
            let value = error.get(*field)?;
            value
                .as_u64()
                .or_else(|| value.as_str()?.parse::<u64>().ok())
                .and_then(|limit| u32::try_from(limit).ok())
                .filter(|limit| *limit > 0)
        });
    overflow.then(|| match structured_limit.or(reported_limit) {
        Some(limit) => format!("context_length_exceeded: maximum context length is {limit} tokens"),
        None => "context_length_exceeded".to_string(),
    })
}

fn rejects_native_web_search(body: &Value) -> bool {
    let error = body.get("error").unwrap_or(body);
    let code = error["code"].as_str().unwrap_or_default().to_ascii_lowercase();
    if matches!(code.as_str(), "web_search_not_supported" | "unsupported_web_search") {
        return true;
    }
    let message = error["message"].as_str().or_else(|| error.as_str())
        .unwrap_or_default().to_ascii_lowercase();
    let param = error["param"].as_str().unwrap_or_default();
    let names_search = message.contains("web_search") || message.contains("web search")
        || param.contains("web_search");
    names_search && (matches!(code.as_str(), "unsupported_parameter" | "unsupported_value" | "permission_denied")
        || ["not supported", "unsupported", "not available", "not allowed", "not enabled",
            "not implemented", "does not support", "unknown tool", "invalid tool type", "不支持", "未开通"]
            .iter().any(|reason| message.contains(reason)))
}

fn rejects_streaming(body: &Value) -> bool {
    let error = body.get("error").unwrap_or(body);
    let code = error["code"].as_str().unwrap_or_default();
    if matches!(code, "unsupported_streaming" | "streaming_not_supported") {
        return true;
    }
    let param = error["param"].as_str().unwrap_or_default();
    let message = error["message"]
        .as_str()
        .or_else(|| error.as_str())
        .unwrap_or_default()
        .to_ascii_lowercase();
    let names_stream = matches!(param, "stream" | "stream_options")
        || param.is_empty()
            && ["stream", "streaming", "stream_options"]
                .iter()
                .any(|name| {
                    message
                        .split(|c: char| !c.is_ascii_alphanumeric() && c != '_')
                        .any(|word| word == *name)
                });
    names_stream
        && (matches!(
            code,
            "unsupported_parameter" | "unknown_parameter" | "unsupported_value"
        ) || [
            "not supported",
            "unsupported",
            "unknown parameter",
            "unrecognized",
            "not implemented",
        ]
        .iter()
        .any(|reason| message.contains(reason)))
}

fn chat_assistant_message(parsed: Value) -> Result<Value> {
    let choice = parsed
        .get("choices")
        .and_then(|c| c.get(0))
        .context("AI 返回里没有 choices[0]")?;
    let mut message = choice
        .get("message")
        .cloned()
        .ok_or_else(|| anyhow!("AI 返回里没有 choices[0].message"))?;
    // Internal telemetry only. Android removes this field before forwarding the
    // assistant message to the provider, so it never alters the chat protocol.
    if let (Some(target), Some(usage)) = (message.as_object_mut(), parsed.get("usage")) {
        target.insert("_pipo_usage".to_string(), normalized_usage(usage));
    }
    if let (Some(target), Some(reason)) =
        (message.as_object_mut(), choice["finish_reason"].as_str())
    {
        target.insert(FINISH_REASON.to_string(), json!(reason));
    }
    Ok(message)
}

// Preserve absent usage as unknown. Only derive uncached tokens when both reported
// input and cached counts exist; a missing cache field is never a zero-hit claim.
fn normalized_usage(usage: &Value) -> Value {
    let mut normalized = usage.clone();
    if !normalized.is_object() {
        return normalized;
    }
    let input = usage["input_tokens"].as_u64().or_else(|| usage["prompt_tokens"].as_u64());
    let output = usage["output_tokens"].as_u64().or_else(|| usage["completion_tokens"].as_u64());
    let cached = usage["input_tokens_details"]["cached_tokens"].as_u64()
        .or_else(|| usage["prompt_tokens_details"]["cached_tokens"].as_u64())
        .or_else(|| usage["prompt_cache_hit_tokens"].as_u64())
        .or_else(|| usage["cache_hit_tokens"].as_u64());
    if let Some(input) = input {
        normalized["prompt_tokens"] = json!(input);
    }
    if let Some(output) = output {
        normalized["completion_tokens"] = json!(output);
    }
    if let Some(cached) = cached {
        normalized["prompt_cache_hit_tokens"] = json!(cached);
        if let Some(uncached) = input.and_then(|input| input.checked_sub(cached)) {
            normalized["prompt_cache_miss_tokens"] = json!(uncached);
        }
    }
    normalized
}

async fn response_json<T: serde::de::DeserializeOwned>(response: Response) -> Result<T> {
    #[cfg(target_os = "android")]
    {
        // reqwest labels both body-read failures and JSON failures as decode errors.
        let bytes = response.bytes().await
            .map_err(|error| transport_error(error, "transport_body"))?;
        parse_response_json(&bytes)
    }
    #[cfg(not(target_os = "android"))]
    {
        response.json().await.map_err(|error| transport_error(error, "transport_body"))
    }
}

#[cfg(target_os = "android")]
fn parse_response_json<T: serde::de::DeserializeOwned>(bytes: &[u8]) -> Result<T> {
    serde_json::from_slice(bytes).map_err(|error| anyhow!(match error.classify() {
        serde_json::error::Category::Eof => "response_json_eof",
        serde_json::error::Category::Syntax => "response_json_syntax",
        serde_json::error::Category::Data => "response_json_shape",
        serde_json::error::Category::Io => "response_json_io",
    }))
}

fn parse_sse_json(data: &str) -> Result<Value> {
    #[cfg(target_os = "android")]
    {
        parse_response_json(data.as_bytes())
    }
    #[cfg(not(target_os = "android"))]
    {
        serde_json::from_str(data).map_err(|_| anyhow!(TRANSPORT_STREAM_INTERRUPTED))
    }
}

// Decode whole SSE events from bytes, so chunk boundaries can fall inside UTF-8 or JSON escapes.
async fn read_sse(
    mut response: Response,
    mut event: impl FnMut(&str) -> Result<bool>,
) -> Result<()> {
    let mut line = Vec::new();
    let mut data = Vec::new();
    #[cfg(target_os = "android")]
    let body_error_phase = "transport_body";
    #[cfg(not(target_os = "android"))]
    let body_error_phase = TRANSPORT_STREAM_INTERRUPTED;
    while let Some(chunk) = response
        .chunk()
        .await
        .map_err(|error| transport_error(error, body_error_phase))?
    {
        for part in chunk.split_inclusive(|byte| *byte == b'\n') {
            line.extend_from_slice(part);
            if !line.ends_with(b"\n") {
                continue;
            }
            let field = line.strip_suffix(b"\n").unwrap_or(&line);
            let field = field.strip_suffix(b"\r").unwrap_or(field);
            if field.is_empty() && !data.is_empty() {
                data.pop();
                if !data.is_empty() {
                    let text = std::str::from_utf8(&data)
                        .map_err(|_| anyhow!(TRANSPORT_STREAM_INTERRUPTED))?;
                    if event(text)? {
                        return Ok(());
                    }
                }
                data.clear();
            } else if let Some(value) = field.strip_prefix(b"data:") {
                data.extend_from_slice(value.strip_prefix(b" ").unwrap_or(value));
                data.push(b'\n');
            }
            line.clear();
        }
    }
    anyhow::ensure!(
        line.is_empty() && data.is_empty(),
        TRANSPORT_STREAM_INTERRUPTED
    );
    Ok(())
}

async fn stream_chat_message(response: Response, on_text: TextSink<'_>) -> Result<Value> {
    let mut content = String::new();
    let mut reasoning = String::new();
    let mut refusal = String::new();
    let mut calls = BTreeMap::<u64, Value>::new();
    let mut usage = None;
    let mut finish_reason = None;
    read_sse(response, |data| {
        if data == "[DONE]" {
            return Ok(true);
        }
        let event = parse_sse_json(data)?;
        if event.get("error").is_some_and(|error| !error.is_null()) {
            if let Some(reason) = context_overflow(&event) {
                bail!("{reason}");
            }
            bail!(TRANSPORT_STREAM_INTERRUPTED);
        }
        if let Some(value) = event.get("usage").filter(|value| value.is_object()) {
            usage = Some(value.clone());
        }
        if let Some(choice) = event["choices"].as_array().and_then(|choices| {
            choices
                .iter()
                .find(|choice| choice["index"].as_u64().unwrap_or(0) == 0)
        }) {
            if let Some(reason) = choice["finish_reason"].as_str() {
                finish_reason = Some(reason.to_owned());
            }
            let delta = &choice["delta"];
            if let Some(text) = delta["content"].as_str().filter(|text| !text.is_empty()) {
                content.push_str(text);
                on_text(StreamUpdate::Text { text: &content })?;
            }
            if let Some(text) = delta["reasoning_content"].as_str() {
                reasoning.push_str(text);
            }
            if let Some(text) = delta["refusal"].as_str() {
                refusal.push_str(text);
            }
            if let Some(deltas) = delta["tool_calls"].as_array() {
                for call in deltas {
                    let index = call["index"]
                        .as_u64()
                        .context(TRANSPORT_STREAM_INTERRUPTED)?;
                    let target = calls.entry(index).or_insert_with(|| {
                        json!({
                            "id": "", "type": "function", "function": {"name": "", "arguments": ""}
                        })
                    });
                    append_delta(&mut target["id"], &call["id"]);
                    append_delta(&mut target["function"]["name"], &call["function"]["name"]);
                    append_delta(
                        &mut target["function"]["arguments"],
                        &call["function"]["arguments"],
                    );
                }
            }
        }
        Ok(false)
    })
    .await?;
    let reason = finish_reason.context(TRANSPORT_STREAM_INTERRUPTED)?;
    if (reason == "tool_calls" && calls.is_empty())
        || (!calls.is_empty() && !matches!(reason.as_str(), "tool_calls" | "stop"))
    {
        if reason == "length" {
            bail!("AI 响应达到输出上限");
        }
        bail!(TRANSPORT_STREAM_INTERRUPTED);
    }
    if calls
        .values()
        .any(|call| {
            call["id"] == ""
                || call["function"]["name"] == ""
                || !complete_tool_arguments(&call["function"]["arguments"])
        })
    {
        bail!(TRANSPORT_STREAM_INTERRUPTED);
    }
    let mut message =
        json!({"role": "assistant", "content": (!content.is_empty()).then_some(content)});
    message[FINISH_REASON] = json!(reason);
    if !calls.is_empty() {
        message["tool_calls"] = json!(calls.into_values().collect::<Vec<_>>());
    }
    if !reasoning.is_empty() {
        message["reasoning_content"] = json!(reasoning);
    }
    if !refusal.is_empty() {
        message["refusal"] = json!(refusal);
    }
    if let Some(usage) = usage {
        message["_pipo_usage"] = normalized_usage(&usage);
    }
    Ok(message)
}

fn append_delta(target: &mut Value, delta: &Value) {
    if let (Value::String(current), Some(fragment)) = (target, delta.as_str()) {
        current.push_str(fragment);
    }
}

fn complete_tool_arguments(arguments: &Value) -> bool {
    arguments
        .as_str()
        .and_then(|arguments| serde_json::from_str::<Value>(arguments).ok())
        .is_some_and(|arguments| arguments.is_object())
}

// ---------------- embeddings ----------------

#[derive(Debug, Serialize)]
struct EmbedReq<'a> {
    model: &'a str,
    input: &'a [String],
}

#[derive(Debug, Deserialize)]
struct EmbedResp {
    #[serde(default)]
    data: Vec<EmbedData>,
}

#[derive(Debug, Deserialize)]
struct EmbedData {
    #[serde(default)]
    embedding: Vec<f32>,
    #[serde(default)]
    index: usize,
}

/// 调用 `{base_url}/embeddings` 拿向量。
///
/// 协议是 OpenAI 标准（`{model, input: [strings]}` → `{data: [{embedding, index}]}`），
/// OpenAI / 兼容方都按这个出。DeepSeek 目前不提供 embedding 端点 —— 调用方应该用
/// OpenAI / Xiaomi MiMo provider 才能拿到结果。
///
/// 上限 1024 条 input：批量调用时切片由调用方负责，本函数只发一次。
pub async fn embeddings(
    api_key: &str,
    base_url: &str,
    model: &str,
    inputs: &[String],
) -> Result<Vec<Vec<f32>>> {
    let key = api_key.trim();
    if key.is_empty() {
        return Err(anyhow!("还没填 API key，请在设置里填上"));
    }
    if inputs.is_empty() {
        return Ok(Vec::new());
    }

    let url = format!("{}/embeddings", base_url.trim_end_matches('/'));
    let client = cached_http_client(&EMBEDDING_HTTP_CLIENT, EMBEDDING_TIMEOUT_SECS)?;

    let body = EmbedReq {
        model,
        input: inputs,
    };
    let resp = client
        .post(&url)
        .bearer_auth(key)
        .json(&body)
        .send()
        .await
        .map_err(|e| anyhow!("请求失败：{e}"))?;

    let status = resp.status();
    let text = resp
        .text()
        .await
        .map_err(|e| anyhow!("读取响应体失败：{e}"))?;
    if !status.is_success() {
        return Err(anyhow!("{status}：{text}"));
    }

    let parsed: EmbedResp =
        serde_json::from_str(&text).map_err(|e| anyhow!("响应解析失败：{e} / body={text}"))?;

    // 按 index 排回原顺序——OpenAI 实际返回是按 input 顺序，但保险起见显式排
    let mut indexed: Vec<(usize, Vec<f32>)> = parsed
        .data
        .into_iter()
        .map(|d| (d.index, d.embedding))
        .collect();
    indexed.sort_by_key(|(i, _)| *i);
    Ok(indexed.into_iter().map(|(_, v)| v).collect())
}
