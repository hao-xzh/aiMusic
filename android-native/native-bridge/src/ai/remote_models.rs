use super::config::{Provider, ReasoningEffort, ReasoningProtocol};
use anyhow::{Context, Result};
use serde_json::Value;
use std::time::Duration;

pub const OPENAI_CATALOG_URL: &str =
    "https://raw.githubusercontent.com/openai/codex/main/codex-rs/models-manager/models.json";
pub const DEEPSEEK_DOCUMENTATION_URL: &str =
    "https://api-docs.deepseek.com/guides/thinking_mode.md";
pub const DEEPSEEK_PRICING_URL: &str = "https://api-docs.deepseek.com/quick_start/pricing.md";

pub struct RemoteModel {
    pub id: String,
    pub reasoning: Option<RemoteReasoning>,
}

#[derive(Clone)]
pub struct RemoteReasoning {
    pub protocol: Option<ReasoningProtocol>,
    pub efforts_declared: bool,
    pub efforts: Vec<ReasoningEffort>,
    pub default_effort: Option<ReasoningEffort>,
}

async fn bounded_bytes(mut response: reqwest::Response, limit: usize) -> Result<Vec<u8>> {
    anyhow::ensure!(
        response.status().is_success(),
        "模型元数据接口返回 {}",
        response.status().as_u16()
    );
    anyhow::ensure!(
        response.content_length().unwrap_or(0) <= limit as u64,
        "模型元数据过大"
    );
    let mut bytes = Vec::new();
    while let Some(chunk) = response.chunk().await.context("读取模型元数据失败")? {
        anyhow::ensure!(
            bytes.len().saturating_add(chunk.len()) <= limit,
            "模型元数据过大"
        );
        bytes.extend_from_slice(&chunk);
    }
    Ok(bytes)
}

async fn bounded_json(response: reqwest::Response, limit: usize) -> Result<Value> {
    serde_json::from_slice(&bounded_bytes(response, limit).await?).context("模型元数据不是 JSON")
}

pub async fn fetch_provider_models(
    key: &str,
    base_url: &str,
    provider: Provider,
) -> Result<Vec<RemoteModel>> {
    let client = reqwest::Client::builder()
        .connect_timeout(Duration::from_secs(10))
        .timeout(Duration::from_secs(20))
        .redirect(reqwest::redirect::Policy::none())
        .build()?;
    let response = client
        .get(format!("{}/models", base_url.trim_end_matches('/')))
        .bearer_auth(key)
        .send()
        .await
        .context("请求模型列表失败")?;
    let body = bounded_json(response, 4 * 1024 * 1024).await?;
    let items = body
        .get("data")
        .and_then(Value::as_array)
        .or_else(|| body.get("models").and_then(Value::as_array))
        .or_else(|| body.as_array())
        .context("模型列表格式不认识")?;
    const NON_CHAT: &[&str] = &[
        "embed",
        "tts",
        "whisper",
        "dall-e",
        "moderation",
        "realtime",
        "transcri",
        "image",
        "audio",
        "rerank",
        "speech",
        "sora",
    ];
    let mut models: Vec<RemoteModel> = items
        .iter()
        .filter_map(|item| {
            if provider == Provider::Openai
                && item["shutdown_date"]
                    .as_str()
                    .is_some_and(|s| !s.trim().is_empty())
            {
                return None;
            }
            let id = item
                .get("id")
                .and_then(Value::as_str)
                .or_else(|| item.get("name").and_then(Value::as_str))
                .or_else(|| item.get("model").and_then(Value::as_str))
                .or_else(|| item.as_str())?
                .trim();
            if id.is_empty()
                || NON_CHAT
                    .iter()
                    .any(|marker| id.to_ascii_lowercase().contains(marker))
            {
                return None;
            }
            Some(RemoteModel {
                id: id.to_string(),
                reasoning: parse_reasoning(item),
            })
        })
        .collect();
    models.sort_by(|a, b| a.id.cmp(&b.id));
    models.dedup_by(|a, b| a.id == b.id);
    anyhow::ensure!(
        !models.is_empty() || provider == Provider::Openai,
        "服务商没有返回可用的对话模型"
    );
    Ok(models)
}

// This client never receives user credentials and cannot redirect to a different source.
pub async fn fetch_openai_catalog() -> Result<Value> {
    let client = reqwest::Client::builder()
        .connect_timeout(Duration::from_secs(4))
        .timeout(Duration::from_secs(8))
        .redirect(reqwest::redirect::Policy::none())
        .build()?;
    let response = client.get(OPENAI_CATALOG_URL).send().await?;
    let body = bounded_json(response, 2 * 1024 * 1024).await?;
    anyhow::ensure!(
        body.get("models")
            .and_then(Value::as_array)
            .is_some_and(|models| {
                models.iter().any(|model| {
                    model
                        .get("slug")
                        .and_then(Value::as_str)
                        .is_some_and(|id| catalog_reasoning(&body, id).is_some())
                })
            }),
        "官方模型能力目录格式不认识"
    );
    Ok(body)
}

pub struct DeepseekDocumentation {
    models: Vec<String>,
    aliases: Vec<String>,
    aliases_incomplete: bool,
    reasoning: RemoteReasoning,
}

impl DeepseekDocumentation {
    pub fn for_model(&self, model: &str) -> Option<RemoteReasoning> {
        self.models
            .iter()
            .chain(self.aliases.iter())
            .any(|id| id == model)
            .then(|| self.reasoning.clone())
    }

    pub fn refresh_incomplete_for(&self, model: &str) -> bool {
        self.aliases_incomplete && !self.models.iter().any(|id| id == model)
    }

    pub fn source_url_for_model(&self, model: &str) -> &'static str {
        if self.aliases.iter().any(|id| id == model) {
            DEEPSEEK_PRICING_URL
        } else {
            DEEPSEEK_DOCUMENTATION_URL
        }
    }
}

pub async fn fetch_deepseek_documentation() -> Result<DeepseekDocumentation> {
    let client = reqwest::Client::builder()
        .connect_timeout(Duration::from_secs(4))
        .timeout(Duration::from_secs(8))
        .redirect(reqwest::redirect::Policy::none())
        .build()?;
    let (document, pricing) = tokio::join!(
        fetch_document(&client, DEEPSEEK_DOCUMENTATION_URL),
        fetch_document(&client, DEEPSEEK_PRICING_URL),
    );
    let mut documentation = parse_deepseek_documentation(&document?)?;
    match pricing.and_then(|pricing| parse_deepseek_aliases(&pricing, &documentation.models)) {
        Ok(aliases) => documentation.aliases = aliases,
        Err(_) => documentation.aliases_incomplete = true,
    }
    Ok(documentation)
}

async fn fetch_document(client: &reqwest::Client, url: &str) -> Result<String> {
    let response = client.get(url).send().await?;
    Ok(String::from_utf8(
        bounded_bytes(response, 64 * 1024).await?,
    )?)
}

fn parse_deepseek_aliases(pricing: &str, confirmed_models: &[String]) -> Result<Vec<String>> {
    let note = pricing
        .lines()
        .find(|line| {
            line.contains(" as the model name. The legacy names ")
                && line.contains(" are still accepted,")
        })
        .context("DeepSeek 官方别名声明已变化")?;
    let canonical = note
        .split('`')
        .nth(1)
        .context("DeepSeek 官方别名目标缺失")?;
    anyhow::ensure!(
        confirmed_models.iter().any(|model| model == canonical),
        "DeepSeek 别名目标未声明推理档位"
    );
    let rows: Vec<Vec<&str>> = pricing
        .lines()
        .filter(|line| line.starts_with('|'))
        .map(|line| line.split('|').skip(1).map(str::trim).collect())
        .collect();
    let model_column = rows
        .iter()
        .find(|row| row.first() == Some(&"MODEL"))
        .and_then(|row| {
            row.iter()
                .position(|cell| cell.split('(').next() == Some(canonical))
        })
        .context("DeepSeek 官方别名目标型号表已变化")?;
    let version = rows
        .iter()
        .find(|row| row.first() == Some(&"MODEL VERSION"))
        .and_then(|row| row.get(model_column))
        .context("DeepSeek 官方别名目标版本缺失")?;
    let thinking = rows
        .iter()
        .find(|row| row.first() == Some(&"THINKING MODE"))
        .and_then(|row| row.get(model_column))
        .context("DeepSeek 官方别名推理声明缺失")?;
    anyhow::ensure!(
        !version.is_empty()
            && note.contains(&format!("requests are served by the {version} model"))
            && thinking.contains("Supports both non-thinking and thinking")
            && thinking.contains(DEEPSEEK_DOCUMENTATION_URL),
        "DeepSeek 官方别名与推理能力的关联已变化"
    );
    let names = note
        .split_once("The legacy names ")
        .context("DeepSeek 官方别名列表缺失")?
        .1
        .split_once(" are still accepted,")
        .context("DeepSeek 官方别名列表已变化")?
        .0;
    let aliases: Vec<String> = names
        .split('`')
        .skip(1)
        .step_by(2)
        .filter(|code| is_deepseek_model_id(code))
        .map(str::to_string)
        .collect();
    anyhow::ensure!(!aliases.is_empty(), "DeepSeek 官方别名列表为空");
    Ok(aliases)
}

fn is_deepseek_model_id(value: &str) -> bool {
    value.starts_with("deepseek-")
        && value.len() <= 128
        && value
            .bytes()
            .all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || c == b'-')
}

fn parse_deepseek_documentation(document: &str) -> Result<DeepseekDocumentation> {
    let controls = document
        .split_once("## Thinking Mode Toggle and Effort Control")
        .context("DeepSeek 官方推理能力章节已变化")?
        .1
        .split("\n## ")
        .next()
        .unwrap_or_default();
    let mut efforts = None;
    let mut thinking_toggle = false;
    let mut default_effort = None;
    for line in controls.lines() {
        for code in line.split('`').skip(1).step_by(2) {
            if line.contains("default effort") {
                default_effort = parse_effort(code);
            }
            if let Ok(example) = serde_json::from_str::<Value>(code) {
                if let Some(values) = example.get("reasoning_effort").and_then(Value::as_str) {
                    efforts = values
                        .split('/')
                        .map(parse_effort)
                        .collect::<Option<Vec<_>>>();
                }
                if let Some(values) = example["thinking"]["type"].as_str() {
                    let values: Vec<_> = values.split('/').collect();
                    thinking_toggle = values.len() == 2
                        && values.contains(&"enabled")
                        && values.contains(&"disabled");
                }
            }
        }
    }
    let mut efforts = efforts
        .filter(|efforts| !efforts.is_empty())
        .context("DeepSeek 官方推理档位格式已变化")?;
    anyhow::ensure!(thinking_toggle, "DeepSeek 官方推理开关格式已变化");
    let default_effort = default_effort
        .filter(|effort| efforts.contains(effort))
        .context("DeepSeek 官方默认推理档位格式已变化")?;
    if !efforts.contains(&ReasoningEffort::Off) {
        efforts.insert(0, ReasoningEffort::Off);
    }
    let models: Vec<String> = document
        .lines()
        .flat_map(|line| line.split('`').skip(1).step_by(2))
        .filter(|code| is_deepseek_model_id(code))
        .map(str::to_string)
        .collect();
    anyhow::ensure!(!models.is_empty(), "DeepSeek 官方文档未声明精确模型名称");
    Ok(DeepseekDocumentation {
        models,
        aliases: Vec::new(),
        aliases_incomplete: false,
        reasoning: RemoteReasoning {
            protocol: Some(ReasoningProtocol::DeepSeek),
            efforts_declared: true,
            efforts,
            default_effort: Some(default_effort),
        },
    })
}

pub fn catalog_reasoning(catalog: &Value, model: &str) -> Option<RemoteReasoning> {
    // A catalogue entry supplements a model already returned by the authenticated endpoint.
    // Do not infer dated snapshots, vendor prefixes or model families from similar names.
    let item = catalog.get("models")?.as_array()?.iter().find(|entry| {
        entry.get("slug").and_then(Value::as_str) == Some(model)
            && entry.get("supported_in_api").and_then(Value::as_bool) == Some(true)
    })?;
    let reasoning = parse_reasoning(item)?;
    reasoning.efforts_declared.then_some(reasoning)
}

fn parse_reasoning(item: &Value) -> Option<RemoteReasoning> {
    let scopes = [
        item,
        &item["capabilities"],
        &item["reasoning"],
        &item["capabilities"]["reasoning"],
    ];
    let levels = scopes.iter().find_map(|scope| {
        [
            "supported_reasoning_levels",
            "supported_reasoning_efforts",
            "reasoning_efforts",
            "supported_efforts",
        ]
        .iter()
        .find_map(|key| scope.get(key).and_then(Value::as_array))
    });
    let mut efforts = Vec::new();
    for level in levels.into_iter().flatten() {
        if let Some(effort) = level
            .as_str()
            .or_else(|| level.get("effort").and_then(Value::as_str))
            .and_then(parse_effort)
        {
            if !efforts.contains(&effort) {
                efforts.push(effort);
            }
        }
    }
    let reasoning_disabled = scopes.iter().any(|scope| {
        scope.get("reasoning").and_then(Value::as_bool) == Some(false)
            || scope.get("supported").and_then(Value::as_bool) == Some(false)
    });
    // An empty array or explicit false is authoritative. Unrecognised nonempty
    // arrays remain unknown so a changed schema cannot erase useful cached data.
    let efforts_declared =
        reasoning_disabled || levels.is_some_and(|levels| levels.is_empty() || !efforts.is_empty());
    if reasoning_disabled {
        efforts.clear();
    }
    let default_effort = scopes
        .iter()
        .find_map(|scope| {
            [
                "default_reasoning_level",
                "default_reasoning_effort",
                "default_effort",
            ]
            .iter()
            .find_map(|key| {
                scope
                    .get(key)
                    .and_then(Value::as_str)
                    .and_then(parse_effort)
            })
        })
        .filter(|effort| efforts.contains(effort));
    let protocol = scopes
        .iter()
        .find_map(|scope| {
            ["wire_api", "protocol", "preferred_protocol"]
                .iter()
                .find_map(|key| {
                    scope
                        .get(key)
                        .and_then(Value::as_str)
                        .and_then(parse_protocol)
                })
        })
        .or_else(|| {
            scopes.iter().find_map(|scope| {
                ["supported_endpoints", "supported_protocols"]
                    .iter()
                    .find_map(|key| {
                        let protocols: Vec<_> = scope
                            .get(key)?
                            .as_array()?
                            .iter()
                            .filter_map(|v| v.as_str().and_then(parse_protocol))
                            .collect();
                        protocols
                            .into_iter()
                            .find(|p| matches!(p, ReasoningProtocol::Responses))
                            .or_else(|| {
                                scope
                                    .get(key)?
                                    .as_array()?
                                    .iter()
                                    .find_map(|v| v.as_str().and_then(parse_protocol))
                            })
                    })
            })
        });
    if !efforts_declared && protocol.is_none() {
        return None;
    }
    Some(RemoteReasoning {
        protocol,
        efforts_declared,
        efforts,
        default_effort,
    })
}

fn parse_effort(value: &str) -> Option<ReasoningEffort> {
    // Ignore Codex-only levels such as ultra instead of forwarding unsupported API values.
    serde_json::from_value(Value::String(value.to_ascii_lowercase()))
        .ok()
        .filter(|effort| *effort != ReasoningEffort::Default)
}

fn parse_protocol(value: &str) -> Option<ReasoningProtocol> {
    match value.trim_start_matches('/').to_ascii_lowercase().as_str() {
        "responses" | "v1/responses" => Some(ReasoningProtocol::Responses),
        "chat_completions" | "chat/completions" | "v1/chat/completions" => {
            Some(ReasoningProtocol::ChatCompletions)
        }
        "deep_seek" | "deepseek" => Some(ReasoningProtocol::DeepSeek),
        _ => None,
    }
}
