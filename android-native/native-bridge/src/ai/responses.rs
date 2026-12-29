use anyhow::{bail, Context, Result};
use reqwest::Response;
use serde_json::{json, Value};
#[cfg(target_os = "android")]
use std::collections::BTreeMap;

use super::{read_sse, StreamUpdate, TextSink, TRANSPORT_STREAM_INTERRUPTED};

const RESPONSE_ITEMS: &str = "_pipo_response_items";
pub(super) const CACHE_PREFIX_BYTES: &str = "_pipo_cache_prefix_bytes";
pub(super) const WEB_SEARCH_META: &str = "_pipo_web_search";

#[cfg(target_os = "android")]
fn visible_phase(item: &Value) -> &'static str {
    match item["phase"].as_str() {
        Some("commentary") => "commentary",
        Some("final_answer") => "final_answer",
        _ => "unknown",
    }
}

#[cfg(target_os = "android")]
fn visible_parts(item: &Value) -> BTreeMap<u64, String> {
    item["content"].as_array().into_iter().flatten().enumerate()
        .filter_map(|(index, part)| {
            let text = match part["type"].as_str() {
                Some("output_text") => part["text"].as_str(),
                Some("refusal") => part["refusal"].as_str(),
                _ => None,
            }?;
            Some((index as u64, text.to_owned()))
        })
        .collect()
}

#[cfg(target_os = "android")]
fn visible_messages(output: &[Value]) -> Vec<Value> {
    output.iter().enumerate().filter_map(|(index, item)| {
        if item["type"] != "message" || item["role"] != "assistant" {
            return None;
        }
        let text: String = visible_parts(item).into_values().collect();
        if text.is_empty() { return None; }
        Some(json!({
            "itemId": item["id"].as_str().filter(|id| !id.is_empty())
                .map(str::to_owned).unwrap_or_else(|| format!("output_{index}")),
            "phase": visible_phase(item),
            "text": text,
        }))
    }).collect()
}

#[cfg(target_os = "android")]
struct VisibleMessage {
    output_index: Option<u64>,
    source_id: Option<String>,
    item_id: String,
    phase: &'static str,
    parts: BTreeMap<u64, String>,
    completed: bool,
    last_sent: Option<(&'static str, String, bool)>,
}

#[cfg(target_os = "android")]
#[derive(Default)]
struct VisibleMessageStream {
    messages: Vec<VisibleMessage>,
}

#[cfg(target_os = "android")]
impl VisibleMessageStream {
    fn message(&mut self, index: Option<u64>, id: Option<&str>) -> Option<&mut VisibleMessage> {
        let id = id.filter(|id| !id.is_empty());
        if index.is_none() && id.is_none() { return None; }
        let position = self.messages.iter().position(|message| {
            index.is_some() && message.output_index == index ||
                id.is_some() && message.source_id.as_deref() == id
        }).unwrap_or_else(|| {
            self.messages.push(VisibleMessage {
                output_index: index,
                source_id: id.map(str::to_owned),
                item_id: id.map(str::to_owned).unwrap_or_else(|| format!("output_{}", index.unwrap())),
                phase: "unknown",
                parts: BTreeMap::new(),
                completed: false,
                last_sent: None,
            });
            self.messages.len() - 1
        });
        let message = &mut self.messages[position];
        if index.is_some() { message.output_index = index; }
        if id.is_some() { message.source_id = id.map(str::to_owned); }
        Some(message)
    }

    fn emit(message: &mut VisibleMessage, on_text: TextSink<'_>) -> Result<()> {
        let text: String = message.parts.values().map(String::as_str).collect();
        let update = (message.phase, text, message.completed);
        if update.1.is_empty() || message.last_sent.as_ref() == Some(&update) { return Ok(()); }
        on_text(StreamUpdate::AssistantMessage {
            item_id: &message.item_id,
            phase: update.0,
            text: &update.1,
            state: if update.2 { "completed" } else { "streaming" },
        })?;
        message.last_sent = Some(update);
        Ok(())
    }

    fn item(&mut self, item: &Value, index: Option<u64>, completed: bool, on_text: TextSink<'_>) -> Result<()> {
        if item["type"] != "message" || item["role"] != "assistant" { return Ok(()); }
        let Some(message) = self.message(index, item["id"].as_str()) else { return Ok(()) };
        let phase = visible_phase(item);
        if phase != "unknown" { message.phase = phase; }
        let parts = visible_parts(item);
        if item["content"].is_array() && (completed || !parts.is_empty()) { message.parts = parts; }
        message.completed |= completed;
        Self::emit(message, on_text)
    }

    fn event(&mut self, event: &Value, on_text: TextSink<'_>) -> Result<()> {
        match event["type"].as_str() {
            Some("response.output_item.added" | "response.output_item.done") => {
                self.item(&event["item"], event["output_index"].as_u64(),
                    event["type"] == "response.output_item.done", on_text)?;
            }
            Some("response.output_text.delta" | "response.refusal.delta") => {
                let Some(delta) = event["delta"].as_str() else { return Ok(()) };
                let Some(message) = self.message(event["output_index"].as_u64(), event["item_id"].as_str())
                    else { return Ok(()) };
                let phase = visible_phase(event);
                if phase != "unknown" { message.phase = phase; }
                message.parts.entry(event["content_index"].as_u64().unwrap_or(0)).or_default().push_str(delta);
                Self::emit(message, on_text)?;
            }
            Some("response.completed") if event["response"]["status"] == "completed" => {
                if let Some(items) = event["response"]["output"].as_array() {
                    for (index, item) in items.iter().enumerate() {
                        self.item(item, Some(index as u64), true, on_text)?;
                    }
                }
            }
            _ => {}
        }
        Ok(())
    }
}

pub(super) fn request_body(
    model: &str,
    messages: &Value,
    tools: &Value,
    effort: Option<&str>,
    max_output_tokens: u32,
    allow_explicit_cache: bool,
) -> Result<Value> {
    let supports_explicit_cache =
        allow_explicit_cache && (model.starts_with("gpt-6") || model.starts_with("gpt-5.6"));
    let (input, has_cache_breakpoint) = input_items(messages, supports_explicit_cache)?;
    let tools = response_tools(tools)?;
    let has_web_search = tools.iter().any(|tool| tool["type"] == "web_search");
    let continues_tool_call = input
        .iter()
        .any(|item| item["type"] == "function_call_output");
    let mut body = json!({
        "model": model,
        "input": input,
        "max_output_tokens": max_output_tokens,
        "store": false,
    });
    if let Some(effort) = effort {
        body["reasoning"] = json!({"effort": effort});
    }
    if !tools.is_empty() || continues_tool_call {
        body["include"] = json!(["reasoning.encrypted_content"]);
    }
    if has_web_search {
        body["include"] = json!([
            "reasoning.encrypted_content",
            "web_search_call.action.sources"
        ]);
        // One hosted action per model stage; the Android turn also has a shared budget.
        body["max_tool_calls"] = json!(1);
        body["tool_choice"] = json!("auto");
    }
    if !tools.is_empty() {
        body["tools"] = json!(tools);
    }
    if has_cache_breakpoint {
        body["prompt_cache_options"] = json!({"mode": "explicit", "ttl": "30m"});
    }
    Ok(body)
}

fn input_items(messages: &Value, supports_explicit_cache: bool) -> Result<(Vec<Value>, bool)> {
    let messages = messages.as_array().context("对话历史必须是数组")?;
    let mut input = Vec::new();
    let mut has_cache_breakpoint = false;
    for message in messages {
        match message["role"].as_str() {
            Some("tool") => {
                input.push(json!({
                    "type": "function_call_output",
                    "call_id": message["tool_call_id"].as_str().context("工具结果缺少调用 ID")?,
                    "output": message["content"].as_str().context("工具结果缺少内容")?,
                }));
            }
            Some("assistant") => {
                // Kotlin 保留上一轮助手对象，优先回传完整的加密推理和工具调用项。
                if let Some(items) = message[RESPONSE_ITEMS].as_array() {
                    input.extend(items.iter().cloned());
                    continue;
                }
                if let Some(content) = message.get("content").filter(|content| !content.is_null()) {
                    input.push(json!({"role": "assistant", "content": content}));
                }
                if let Some(calls) = message["tool_calls"].as_array() {
                    for call in calls {
                        let function = &call["function"];
                        let arguments = match &function["arguments"] {
                            Value::String(arguments) => arguments.clone(),
                            arguments @ Value::Object(_) => arguments.to_string(),
                            _ => bail!("历史工具调用缺少参数"),
                        };
                        input.push(json!({
                            "type": "function_call",
                            "call_id": call["id"].as_str().context("历史工具调用缺少 ID")?,
                            "name": function["name"].as_str().context("历史工具调用缺少名称")?,
                            "arguments": arguments,
                        }));
                    }
                }
            }
            Some(role @ ("system" | "developer" | "user")) => {
                let content = &message["content"];
                let parts = if supports_explicit_cache && role == "user" {
                    content
                        .as_str()
                        .zip(message[CACHE_PREFIX_BYTES].as_u64())
                        .and_then(|(text, bytes)| {
                            let split = usize::try_from(bytes).ok()?;
                            let prefix = text.get(..split)?;
                            let suffix = text.get(split..)?;
                            (!prefix.is_empty() && !suffix.is_empty()).then_some((prefix, suffix))
                        })
                } else {
                    None
                };
                if let Some((prefix, suffix)) = parts {
                    input.push(json!({"role": role, "content": [
                        {"type": "input_text", "text": prefix, "prompt_cache_breakpoint": {"mode": "explicit"}},
                        {"type": "input_text", "text": suffix},
                    ]}));
                    has_cache_breakpoint = true;
                } else {
                    input.push(json!({"role": role, "content": content}));
                }
            }
            _ => bail!("对话历史包含无效的角色"),
        }
    }
    Ok((input, has_cache_breakpoint))
}

fn response_tools(tools: &Value) -> Result<Vec<Value>> {
    if tools.is_null() {
        return Ok(Vec::new());
    }
    tools
        .as_array()
        .context("工具定义必须是数组")?
        .iter()
        .map(|tool| {
            if tool["type"] == "web_search" {
                return Ok(tool.clone());
            }
            let mut function = tool["function"]
                .as_object()
                .context("无效的工具定义")?
                .clone();
            function.insert("type".to_string(), json!("function"));
            // 保留原工具参数 schema 的可选字段。
            function.insert("strict".to_string(), json!(false));
            Ok(Value::Object(function))
        })
        .collect()
}

pub(super) async fn stream_assistant_message(
    response: Response,
    on_text: TextSink<'_>,
) -> Result<Value> {
    let mut text = String::new();
    let mut terminal = None;
    #[cfg(target_os = "android")]
    let mut visible = VisibleMessageStream::default();
    read_sse(response, |data| {
        if data == "[DONE]" {
            return Ok(true);
        }
        let mut event = super::parse_sse_json(data)?;
        #[cfg(target_os = "android")]
        visible.event(&event, on_text)?;
        match event["type"].as_str() {
            Some("response.output_text.delta" | "response.refusal.delta") => {
                if let Some(delta) = event["delta"].as_str().filter(|delta| !delta.is_empty()) {
                    text.push_str(delta);
                    on_text(StreamUpdate::Text { text: &text })?;
                }
            }
            Some("response.web_search_call.in_progress" | "response.web_search_call.searching") => {
                on_text(StreamUpdate::WebSearch {
                    id: event["item_id"].as_str().unwrap_or_default(), state: "running",
                })?;
            }
            Some("response.web_search_call.completed") => {
                on_text(StreamUpdate::WebSearch {
                    id: event["item_id"].as_str().unwrap_or_default(), state: "completed",
                })?;
            }
            Some("response.output_item.done") if event["item"]["type"] == "web_search_call"
                && matches!(event["item"]["status"].as_str(), Some("failed" | "incomplete")) => {
                on_text(StreamUpdate::WebSearch {
                    id: event["item"]["id"].as_str().unwrap_or_default(), state: "failed",
                })?;
            }
            Some("response.completed" | "response.incomplete" | "response.failed") => {
                let status = event["type"]
                    .as_str()
                    .and_then(|kind| kind.strip_prefix("response."));
                if event["response"]["status"].as_str() != status {
                    bail!(TRANSPORT_STREAM_INTERRUPTED);
                }
                terminal = Some(event["response"].take());
                return Ok(true);
            }
            Some("error") => {
                if super::rejects_native_web_search(&event) {
                    bail!("native_web_search_unavailable");
                }
                if let Some(reason) = super::context_overflow(&event) {
                    bail!("{reason}");
                }
                bail!(TRANSPORT_STREAM_INTERRUPTED);
            }
            _ => {}
        }
        Ok(false)
    })
    .await?;
    // The final object owns ordered tool calls, encrypted reasoning and usage.
    let response = terminal.context(TRANSPORT_STREAM_INTERRUPTED)?;
    if response["status"] == "completed"
        && response["output"].as_array().is_some_and(|items| {
            items.iter().any(|item| {
                item["type"] == "function_call"
                    && !super::complete_tool_arguments(&item["arguments"])
            })
        })
    {
        bail!(TRANSPORT_STREAM_INTERRUPTED);
    }
    assistant_message(response)
}

pub(super) fn assistant_message(mut response: Value) -> Result<Value> {
    if response["status"] == "failed" {
        if super::rejects_native_web_search(&response) {
            bail!("native_web_search_unavailable");
        }
        if let Some(reason) = super::context_overflow(&response) {
            bail!("{reason}");
        }
    }
    match response["status"].as_str() {
        Some("incomplete") if response["incomplete_details"]["reason"] == "max_output_tokens" => {
            bail!("AI 响应达到输出上限")
        }
        Some("completed") | None => {}
        _ => bail!("AI 未完成响应"),
    }
    let output = response["output"].as_array().context("AI 响应缺少输出项")?;
    let mut text = String::new();
    let mut tool_calls = Vec::new();
    let mut search_calls = 0;
    let mut failed_search_calls = 0;
    let mut search_queries = 0;
    let mut opened_pages = 0;
    let mut page_finds = 0;
    let mut sources = Vec::new();
    for item in output {
        match item["type"].as_str() {
            Some("message") => {
                if let Some(content) = item["content"].as_array() {
                    for part in content {
                        let visible = match part["type"].as_str() {
                            Some("output_text") => part["text"].as_str(),
                            Some("refusal") => part["refusal"].as_str(),
                            _ => None,
                        };
                        if let Some(visible) = visible {
                            text.push_str(&text_with_citations(visible, &part["annotations"]));
                        }
                        if let Some(annotations) = part["annotations"].as_array() {
                            for citation in annotations.iter().filter(|a| a["type"] == "url_citation") {
                                add_web_source(&mut sources, citation);
                            }
                        }
                    }
                }
            }
            Some("function_call") => {
                if item["status"]
                    .as_str()
                    .is_some_and(|status| status != "completed")
                {
                    bail!("AI 返回了未完成的工具调用");
                }
                tool_calls.push(json!({
                    "id": item["call_id"].as_str().context("AI 工具调用缺少 ID")?,
                    "type": "function",
                    "function": {
                        "name": item["name"].as_str().context("AI 工具调用缺少名称")?,
                        "arguments": item["arguments"].as_str().context("AI 工具调用缺少参数")?,
                    },
                }));
            }
            Some("web_search_call") => {
                if item["status"] == "completed" {
                    search_calls += 1;
                    match item["action"]["type"].as_str() {
                        Some("search") => search_queries += 1,
                        Some("open_page") => opened_pages += 1,
                        Some("find_in_page") => page_finds += 1,
                        _ => {}
                    }
                    if let Some(found) = item["action"]["sources"].as_array() {
                        for source in found {
                            add_web_source(&mut sources, source);
                        }
                    }
                } else if matches!(item["status"].as_str(), Some("failed" | "incomplete")) {
                    failed_search_calls += 1;
                }
            }
            _ => {}
        }
    }
    let content = (!text.is_empty()).then_some(text);
    let mut message = json!({"role": "assistant", "content": content});
    #[cfg(target_os = "android")]
    {
        message["_pipo_visible_messages"] = json!(visible_messages(output));
    }
    if !tool_calls.is_empty() {
        message["tool_calls"] = json!(tool_calls);
    }
    if search_calls > 0 || failed_search_calls > 0 || !sources.is_empty() {
        message[WEB_SEARCH_META] = json!({
            "calls": search_calls, "failedCalls": failed_search_calls,
            "searches": search_queries, "openedPages": opened_pages, "pageFinds": page_finds,
            "sources": sources,
        });
    }
    if let Some(usage) = response.get("usage").filter(|usage| usage.is_object()) {
        let mut converted = super::normalized_usage(usage);
        if let Some(written) = usage["input_tokens_details"]["cache_write_tokens"].as_u64() {
            converted["prompt_cache_write_tokens"] = json!(written);
        }
        message["_pipo_usage"] = converted;
    }
    message[RESPONSE_ITEMS] = response["output"].take();
    Ok(message)
}

fn web_source(source: &Value) -> Option<(String, String)> {
    let url = url::Url::parse(source["url"].as_str()?).ok()?;
    if !matches!(url.scheme(), "http" | "https")
        || url.host_str().is_none()
        || !url.username().is_empty()
        || url.password().is_some()
    {
        return None;
    }
    let title = source["title"]
        .as_str()
        .filter(|title| !title.trim().is_empty())
        .unwrap_or_else(|| url.host_str().unwrap_or("来源"))
        .chars()
        .take(120)
        .collect();
    Some((url.to_string(), title))
}

fn add_web_source(sources: &mut Vec<Value>, source: &Value) {
    let Some((url, title)) = web_source(source) else { return };
    if sources.len() < 12 && !sources.iter().any(|source| source["url"] == url) {
        sources.push(json!({"url": url, "title": title}));
    }
}

fn text_with_citations(text: &str, annotations: &Value) -> String {
    let Some(annotations) = annotations.as_array() else { return text.to_owned() };
    // Responses citation offsets are character offsets, not UTF-8 byte offsets.
    let chars: Vec<char> = text.chars().collect();
    let links = markdown_link_ranges(&chars);
    let mut citations: Vec<_> = annotations.iter()
        .filter(|a| a["type"] == "url_citation")
        .filter_map(|citation| Some((
            usize::try_from(citation["start_index"].as_u64()?).ok()?,
            usize::try_from(citation["end_index"].as_u64()?).ok()?,
            web_source(citation)?,
        )))
        .collect();
    citations.sort_by_key(|(start, _, _)| *start);
    let mut out = String::new();
    let mut cursor = 0;
    for (start, end, (url, title)) in citations {
        if start < cursor || end < start || end > chars.len() { continue; }
        // An annotation can cover a link, its label, or its destination.
        // Leave the original Markdown intact in all three cases.
        if links.iter().any(|&(link_start, link_end)| {
            start < link_end && (end > link_start || start >= link_start)
        }) { continue; }
        out.extend(chars[cursor..start].iter());
        let cited_text: String = chars[start..end].iter().collect();
        if cited_text.contains('\u{e200}') {
            // Keep prose outside citation markers even when the annotation
            // covers more than the marker itself.
            let mut remaining = cited_text.as_str();
            while let Some(marker_start) = remaining.find('\u{e200}') {
                out.push_str(&remaining[..marker_start]);
                let marker = &remaining[marker_start..];
                let Some(marker_end) = marker.find('\u{e201}') else {
                    out.push_str(marker);
                    remaining = "";
                    break;
                };
                out.push_str(&markdown_citation_link(&title, &url));
                remaining = &marker[marker_end + '\u{e201}'.len_utf8()..];
            }
            out.push_str(remaining);
        } else {
            let label = if cited_text.is_empty() { &title } else { &cited_text };
            out.push_str(&markdown_citation_link(label, &url));
        }
        cursor = end;
    }
    out.extend(chars[cursor..].iter());
    out
}

fn markdown_citation_link(label: &str, url: &str) -> String {
    let mut escaped = String::new();
    for ch in label.chars() {
        if ch.is_ascii_punctuation() { escaped.push('\\'); }
        escaped.push(if matches!(ch, '\n' | '\r') { ' ' } else { ch });
    }
    let url = url.replace('(', "%28").replace(')', "%29")
        .replace('<', "%3C").replace('>', "%3E");
    format!("[{escaped}]({url})")
}

fn markdown_link_ranges(chars: &[char]) -> Vec<(usize, usize)> {
    let mut ranges = Vec::new();
    let mut brackets = Vec::new();
    let mut index = 0;
    while index < chars.len() {
        match chars[index] {
            '\\' => { index += 2; continue; }
            '[' => brackets.push(index),
            ']' => {
                if let Some(start) = brackets.pop() {
                    if chars.get(index + 1) == Some(&'(') {
                        let mut end = index + 2;
                        let mut depth = 1;
                        while end < chars.len() {
                            match chars[end] {
                                '\\' => { end += 2; continue; }
                                '(' => depth += 1,
                                ')' => {
                                    depth -= 1;
                                    if depth == 0 { break; }
                                }
                                _ => {}
                            }
                            end += 1;
                        }
                        if depth == 0 {
                            ranges.push((start, end + 1));
                            index = end + 1;
                            continue;
                        }
                    }
                }
            }
            _ => {}
        }
        index += 1;
    }
    ranges
}
