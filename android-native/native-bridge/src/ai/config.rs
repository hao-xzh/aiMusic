//! AI 配置持久化（多 provider 版）。
//!
//! 落盘位置：`<app_config_dir>/ai_config.json`，跟 netease cookie 同目录。
//! 写入策略：tmp + rename 原子换；unix 下把 tmp 文件 chmod 0600 再 rename。
//!
//! 多 provider 设计：
//!   - 每个 provider 有自己的一份 `ProviderSlot`（key + 选中的 model）
//!   - 顶层 `provider` 字段记录当前用谁；切 provider 不会清掉别家的 key，让用户能反复切回去
//!   - 官方 provider 的 base_url 走 `default_base_url()`；自定义 provider 允许用户填
//!     OpenAI-compatible 中转站地址
//!
//! 兼容老配置：
//!   早版本只存了 `deepseek_api_key + model + base_url` 三个 flat 字段。读到老 schema
//!   时把它当作 deepseek slot 的内容迁移进去，保留原 model 选择，避免用户掉 key。

use std::collections::BTreeMap;
use std::path::PathBuf;
use std::sync::RwLock;

use anyhow::{Context, Result};
use serde::{Deserialize, Serialize};

/// 当前支持的 provider。新增就加一项 + 在 default_base_url / default_model 各加一支。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "kebab-case")]
pub enum Provider {
    Deepseek,
    Openai,
    XiaomiMimo,
    Custom,
}

impl Provider {
    #[allow(dead_code)]
    pub fn as_key(self) -> &'static str {
        match self {
            Provider::Deepseek => "deepseek",
            Provider::Openai => "openai",
            Provider::XiaomiMimo => "xiaomi-mimo",
            Provider::Custom => "custom",
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ProviderSlot {
    #[serde(default)]
    pub api_key: Option<String>,
    pub model: String,
    #[serde(default)]
    pub base_url: Option<String>,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    reasoning_efforts: BTreeMap<String, ReasoningEffort>,
    #[cfg(feature = "android-model-capabilities")]
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    android_model_capabilities: BTreeMap<String, BTreeMap<String, AndroidModelCapability>>,
}

impl ProviderSlot {
    pub fn new(default_model: &str) -> Self {
        Self {
            api_key: None,
            model: default_model.to_string(),
            base_url: None,
            reasoning_efforts: BTreeMap::new(),
            #[cfg(feature = "android-model-capabilities")]
            android_model_capabilities: BTreeMap::new(),
        }
    }

    #[cfg(not(feature = "android-model-capabilities"))]
    pub fn reasoning_options(&self, provider: Provider) -> &'static [ReasoningEffort] {
        reasoning_policy(provider, &self.model).map_or(&[], |(_, options, _)| options)
    }

    #[cfg(feature = "android-model-capabilities")]
    pub fn reasoning_options(&self, provider: Provider) -> &[ReasoningEffort] {
        self.android_reasoning_policy(provider, &self.model).1
    }

    pub fn reasoning(&self, provider: Provider) -> Option<ReasoningSettings> {
        #[cfg(not(feature = "android-model-capabilities"))]
        let (protocol, options, default) = reasoning_policy(provider, &self.model)?;
        #[cfg(not(feature = "android-model-capabilities"))]
        let default = Some(default);
        #[cfg(feature = "android-model-capabilities")]
        let (protocol, options, default) = self.android_reasoning_policy(provider, &self.model);
        let effort = self
            .reasoning_efforts
            .get(&self.model)
            .copied()
            .filter(|effort| options.contains(effort))
            .or(default.filter(|effort| options.contains(effort)))
            .unwrap_or(ReasoningEffort::Default);
        Some(ReasoningSettings { protocol, effort })
    }

    pub fn set_reasoning_effort(
        &mut self,
        provider: Provider,
        effort: ReasoningEffort,
    ) -> Result<()> {
        anyhow::ensure!(
            self.reasoning_options(provider).contains(&effort),
            "当前模型不支持所选思考强度"
        );
        self.reasoning_efforts.insert(self.model.clone(), effort);
        Ok(())
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum ReasoningEffort {
    Default,
    #[serde(rename = "none")]
    Off,
    Minimal,
    Low,
    Medium,
    High,
    Xhigh,
    Max,
}

impl ReasoningEffort {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Default => "default",
            Self::Off => "none",
            Self::Minimal => "minimal",
            Self::Low => "low",
            Self::Medium => "medium",
            Self::High => "high",
            Self::Xhigh => "xhigh",
            Self::Max => "max",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ReasoningProtocol {
    Responses,
    DeepSeek,
    ChatCompletions,
}

#[cfg(feature = "android-model-capabilities")]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AndroidCapabilitySource {
    ProviderMetadata,
    OfficialCatalog,
    OfficialDocumentation,
    OfflineFallback,
    Unconfirmed,
}

/// Capability evidence belongs to one endpoint and exact model ID, never its name family.
#[cfg(feature = "android-model-capabilities")]
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AndroidModelCapability {
    pub model: String,
    pub protocol: ReasoningProtocol,
    #[serde(default)]
    pub efforts: Vec<ReasoningEffort>,
    #[serde(default)]
    pub default_effort: Option<ReasoningEffort>,
    pub source: AndroidCapabilitySource,
    #[serde(default)]
    pub source_url: Option<String>,
    #[serde(default)]
    pub fetched_at_ms: Option<u64>,
}

#[cfg(feature = "android-model-capabilities")]
impl ProviderSlot {
    /// Merge observed capabilities without discarding other models or user effort choices.
    pub fn import_android_model_capabilities(
        &mut self,
        provider: Provider,
        base_url: &str,
        capabilities: Vec<AndroidModelCapability>,
    ) -> Result<()> {
        let base_url = normalize_base_url(base_url).map_err(anyhow::Error::msg)?;
        let cache = self.android_model_capabilities.entry(base_url).or_default();
        for mut capability in capabilities {
            capability.model = capability.model.trim().to_string();
            anyhow::ensure!(!capability.model.is_empty(), "模型名称不能为空");
            capability
                .efforts
                .retain(|effort| *effort != ReasoningEffort::Default);
            let mut efforts = Vec::new();
            for effort in capability.efforts {
                if !efforts.contains(&effort) {
                    efforts.push(effort);
                }
            }
            capability.efforts = efforts;
            capability.default_effort = capability
                .default_effort
                .filter(|effort| capability.efforts.contains(effort));
            if provider == Provider::Deepseek {
                capability.protocol = ReasoningProtocol::DeepSeek;
            }
            cache.insert(capability.model.clone(), capability);
        }
        Ok(())
    }

    fn android_cached_model_capability(
        &self,
        provider: Provider,
        model: &str,
    ) -> Option<&AndroidModelCapability> {
        let base_url = effective_base_url(provider, self)?;
        self.android_model_capabilities
            .get(&base_url)?
            .get(model.trim())
    }

    fn android_reasoning_policy(
        &self,
        provider: Provider,
        model: &str,
    ) -> (ReasoningProtocol, &[ReasoningEffort], Option<ReasoningEffort>) {
        if let Some(capability) = self.android_cached_model_capability(provider, model) {
            return (
                capability.protocol,
                &capability.efforts,
                capability.default_effort,
            );
        }
        android_offline_policy(provider, model)
    }

    pub fn android_model_capability(&self, provider: Provider, model: &str) -> AndroidModelCapability {
        if let Some(capability) = self.android_cached_model_capability(provider, model) {
            return capability.clone();
        }
        let (protocol, efforts, default_effort) = android_offline_policy(provider, model);
        AndroidModelCapability {
            model: model.trim().to_string(),
            protocol,
            efforts: efforts.to_vec(),
            default_effort,
            source: if provider == Provider::Openai && protocol == ReasoningProtocol::Responses {
                AndroidCapabilitySource::Unconfirmed
            } else {
                AndroidCapabilitySource::OfflineFallback
            },
            source_url: None,
            fetched_at_ms: None,
        }
    }
}

#[cfg(feature = "android-model-capabilities")]
fn android_offline_policy(
    provider: Provider,
    model: &str,
) -> (ReasoningProtocol, &'static [ReasoningEffort], Option<ReasoningEffort>) {
    use ReasoningProtocol::{ChatCompletions, DeepSeek, Responses};
    match provider {
        Provider::Deepseek => (DeepSeek, &[], None),
        Provider::Openai => {
            let model = model.trim().to_ascii_lowercase();
            let legacy_chat = model.starts_with("gpt-4")
                || model.starts_with("gpt-3.5")
                || model.starts_with("chatgpt-4o");
            (
                if legacy_chat { ChatCompletions } else { Responses },
                &[],
                None,
            )
        }
        _ => (ChatCompletions, &[], None),
    }
}

#[derive(Clone, Copy)]
pub struct ReasoningSettings {
    pub protocol: ReasoningProtocol,
    pub effort: ReasoningEffort,
}

#[cfg(not(feature = "android-model-capabilities"))]
fn reasoning_policy(
    provider: Provider,
    model: &str,
) -> Option<(
    ReasoningProtocol,
    &'static [ReasoningEffort],
    ReasoningEffort,
)> {
    use ReasoningEffort::{Default, High, Low, Max, Medium, Off, Xhigh};
    use ReasoningProtocol::{ChatCompletions, DeepSeek, Responses};

    let model = model.trim().to_ascii_lowercase();
    let family = model
        .split_once("-20")
        .map_or(model.as_str(), |(name, _)| name);
    match provider {
        Provider::Openai => match family {
            "gpt-6-astra" | "gpt-6.1-sol" => {
                Some((Responses, &[Low, Medium, High, Xhigh, Max], Medium))
            }
            "gpt-6.1-terra" | "gpt-6-luna" | "gpt-6-sol" | "gpt-5.6" | "gpt-5.6-sol"
            | "gpt-5.6-terra" | "gpt-5.6-luna" => {
                Some((Responses, &[Off, Low, Medium, High, Xhigh, Max], Medium))
            }
            "gpt-5.5" => Some((Responses, &[Off, Low, Medium, High, Xhigh], Medium)),
            _ => None,
        },
        Provider::Deepseek if model.starts_with("deepseek") => {
            Some((DeepSeek, &[Off, Low, High, Max], Off))
        }
        Provider::Custom => Some((ChatCompletions, &[Default, Off, Low, Medium, High], Default)),
        _ => None,
    }
}

/// 用户可配置的 AI 参数。
///
/// 注意：官方 provider 的 base_url 不暴露给用户改；自定义 provider 会使用 slot.base_url。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AiConfig {
    #[serde(default = "default_provider")]
    pub provider: Provider,
    pub deepseek: ProviderSlot,
    pub openai: ProviderSlot,
    #[serde(rename = "xiaomi_mimo")]
    pub xiaomi_mimo: ProviderSlot,
    #[serde(default = "default_custom_slot")]
    pub custom: ProviderSlot,
}

fn default_provider() -> Provider {
    Provider::Deepseek
}

fn default_custom_slot() -> ProviderSlot {
    ProviderSlot::new(default_model(Provider::Custom))
}

impl Default for AiConfig {
    fn default() -> Self {
        Self {
            provider: default_provider(),
            deepseek: ProviderSlot::new(default_model(Provider::Deepseek)),
            openai: ProviderSlot::new(default_model(Provider::Openai)),
            xiaomi_mimo: ProviderSlot::new(default_model(Provider::XiaomiMimo)),
            custom: default_custom_slot(),
        }
    }
}

/// 各家 provider 的官方 OpenAI 兼容入口。
///
/// 注意路径细节：
///   - DeepSeek 官方 base 是 `https://api.deepseek.com`（**不带 /v1**），
///     openai_compat::chat 会拼出 `/chat/completions`。早版本配的 /v1 在 V4 端点上
///     直接被拒，是 ai_ping 失败的根因。
///   - OpenAI 标准就是 `/v1`。
///   - 小米 MiMo 用 `/v1`（官网文档示例就是 `https://api.xiaomimimo.com/v1`）。
pub fn default_base_url(provider: Provider) -> &'static str {
    match provider {
        Provider::Deepseek => "https://api.deepseek.com",
        Provider::Openai => "https://api.openai.com/v1",
        Provider::XiaomiMimo => "https://api.xiaomimimo.com/v1",
        Provider::Custom => "",
    }
}

/// 自定义 provider 的地址规整：允许用户粘 base_url，也允许粘完整 chat endpoint。
pub fn normalize_base_url(input: &str) -> Result<String, String> {
    let mut s = input.trim().trim_end_matches('/').to_string();
    if s.is_empty() {
        return Err("请求地址不能为空".into());
    }
    if !(s.starts_with("https://") || s.starts_with("http://")) {
        return Err("请求地址必须以 http:// 或 https:// 开头".into());
    }
    let suffix = "/chat/completions";
    if s.to_ascii_lowercase().ends_with(suffix) {
        let new_len = s.len() - suffix.len();
        s.truncate(new_len);
        s = s.trim_end_matches('/').to_string();
    }
    if s.is_empty() || s == "http:/" || s == "https:/" {
        return Err("请求地址不完整".into());
    }
    Ok(s)
}

pub fn effective_base_url(provider: Provider, slot: &ProviderSlot) -> Option<String> {
    if provider == Provider::Custom {
        slot.base_url
            .as_deref()
            .and_then(|s| normalize_base_url(s).ok())
    } else {
        Some(default_base_url(provider).to_string())
    }
}

/// 各家 provider 的「兜底默认模型」—— 当用户没选时用这个。
pub fn default_model(provider: Provider) -> &'static str {
    match provider {
        Provider::Deepseek => "deepseek-v4-flash",
        Provider::Openai => "gpt-5.5",
        Provider::XiaomiMimo => "mimo-v2-flash",
        Provider::Custom => "gpt-4o-mini",
    }
}

/// 各家 provider 的 embedding 模型。
///   - DeepSeek 不提供 embedding endpoint —— 返回 None，调用方需要让用户切到 OpenAI
///   - OpenAI 用 `text-embedding-3-small`（1536 维，$0.02 / 1M token，性价比首选）
///   - 小米 MiMo 暂没公开 embedding API —— None
pub fn default_embedding_model(provider: Provider) -> Option<&'static str> {
    match provider {
        Provider::Deepseek => None,
        Provider::Openai => Some("text-embedding-3-small"),
        Provider::XiaomiMimo => None,
        Provider::Custom => Some("text-embedding-3-small"),
    }
}

/// 已知的可选模型列表（高 → 低）。前端 dropdown 用。
///
/// 来源：各家 2026-04 官网 / 文档（详见 issue 里的搜索记录）。
/// 顺序刻意从「旗舰最贵」排到「速度便宜」，让用户一眼看出梯队。
pub fn known_models(provider: Provider) -> &'static [(&'static str, &'static str)] {
    match provider {
        Provider::Deepseek => &[
            ("deepseek-v4-pro", "V4 Pro · 旗舰"),
            ("deepseek-v4-flash", "V4 Flash · 性价比"),
        ],
        Provider::Openai => &[
            #[cfg(feature = "android-model-capabilities")]
            ("gpt-6.2-astra", "GPT-6.2 Astra"),
            #[cfg(feature = "android-model-capabilities")]
            ("gpt-6.2-sol", "GPT-6.2 Sol"),
            ("gpt-5.5", "GPT-5.5"),
            ("gpt-5.5-mini", "GPT-5.5 Mini"),
            ("gpt-5.5-nano", "GPT-5.5 Nano"),
        ],
        Provider::XiaomiMimo => &[
            ("mimo-v2-pro", "MiMo V2 Pro · 旗舰 · 1M 上下文"),
            ("mimo-v2-omni", "MiMo V2 Omni · 多模态"),
            ("mimo-v2-flash", "MiMo V2 Flash · 性价比"),
        ],
        Provider::Custom => &[
            ("gpt-4o-mini", "GPT-4o Mini · 中转常见"),
            ("gpt-4o", "GPT-4o · 中转常见"),
            ("gpt-5.5", "GPT-5.5"),
            ("gpt-5.5-mini", "GPT-5.5 Mini"),
            ("deepseek-chat", "DeepSeek Chat · 中转常见"),
            ("deepseek-reasoner", "DeepSeek Reasoner · 中转常见"),
        ],
    }
}

/// 全进程共享的 AI 配置。外部拿 Arc 克隆引用，内部 RwLock 保护。
pub struct AiConfigStore {
    inner: RwLock<AiConfig>,
    path: PathBuf,
}

impl AiConfigStore {
    pub fn load(path: PathBuf) -> Result<Self> {
        let mut cfg = if path.exists() {
            match std::fs::read_to_string(&path) {
                Ok(txt) => parse_with_legacy_fallback(&txt).unwrap_or_else(|e| {
                    eprintln!("[ai] {} 解析失败，回落到 default：{e}", path.display());
                    AiConfig::default()
                }),
                Err(e) => {
                    eprintln!("[ai] {} 读取失败：{e}", path.display());
                    AiConfig::default()
                }
            }
        } else {
            AiConfig::default()
        };
        migrate_legacy_models(&mut cfg);
        #[cfg(feature = "android-model-capabilities")]
        if cfg.provider == Provider::XiaomiMimo {
            cfg.provider = [
                (Provider::Openai, &cfg.openai),
                (Provider::Deepseek, &cfg.deepseek),
                (Provider::Custom, &cfg.custom),
            ]
            .into_iter()
            .find(|(provider, slot)| {
                slot.api_key
                    .as_deref()
                    .is_some_and(|key| !key.trim().is_empty())
                    && effective_base_url(*provider, slot).is_some()
            })
            .map_or_else(default_provider, |(provider, _)| provider);
        }
        let store = Self {
            inner: RwLock::new(cfg),
            path,
        };
        // 迁移完落盘一次，下次启动直接干净状态
        let _ = store.persist(&store.snapshot());
        Ok(store)
    }

    pub fn snapshot(&self) -> AiConfig {
        self.inner.read().expect("ai config poisoned").clone()
    }

    /// 当前激活 provider 的运行时三元组：(api_key, base_url, model)
    /// chat 调用都走这个，统一一处。
    pub fn active(&self) -> (Option<String>, Option<String>, String) {
        let (key, base_url, model, _) = self.active_chat();
        (key, base_url, model)
    }

    pub fn active_chat(
        &self,
    ) -> (
        Option<String>,
        Option<String>,
        String,
        Option<ReasoningSettings>,
    ) {
        let cfg = self.snapshot();
        let slot = match cfg.provider {
            Provider::Deepseek => cfg.deepseek,
            Provider::Openai => cfg.openai,
            Provider::XiaomiMimo => cfg.xiaomi_mimo,
            Provider::Custom => cfg.custom,
        };
        let base_url = effective_base_url(cfg.provider, &slot);
        let reasoning = slot.reasoning(cfg.provider);
        let api_key = slot.api_key.filter(|s| !s.trim().is_empty());
        (api_key, base_url, slot.model, reasoning)
    }

    pub fn update<F: FnOnce(&mut AiConfig)>(&self, f: F) -> Result<()> {
        self.try_update(|cfg| {
            f(cfg);
            Ok(())
        })
    }

    pub fn try_update<F: FnOnce(&mut AiConfig) -> Result<()>>(&self, f: F) -> Result<()> {
        let mut current = self.inner.write().expect("ai config poisoned");
        let mut next = current.clone();
        f(&mut next)?;
        self.persist(&next)?;
        *current = next;
        Ok(())
    }

    fn persist(&self, cfg: &AiConfig) -> Result<()> {
        let tmp = self.path.with_extension("json.tmp");
        if let Some(parent) = self.path.parent() {
            std::fs::create_dir_all(parent).ok();
        }
        let txt = serde_json::to_string_pretty(cfg).context("serialize ai config")?;
        std::fs::write(&tmp, &txt).with_context(|| format!("write tmp {}", tmp.display()))?;

        // unix：把文件权限收到 0600，避免别的进程读到 key
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let perms = std::fs::Permissions::from_mode(0o600);
            if let Err(e) = std::fs::set_permissions(&tmp, perms) {
                eprintln!("[ai] chmod 0600 失败（不致命）：{e}");
            }
        }

        std::fs::rename(&tmp, &self.path)
            .with_context(|| format!("rename {} -> {}", tmp.display(), self.path.display()))?;
        Ok(())
    }
}

/// 老 schema：`{ "deepseek_api_key": "...", "model": "...", "base_url": "..." }`
/// 读出来当作 deepseek slot 用，不丢用户原来的 key。
#[derive(Deserialize)]
struct LegacyConfig {
    #[serde(default)]
    deepseek_api_key: Option<String>,
    #[serde(default)]
    model: Option<String>,
}

/// deepseek-chat / deepseek-reasoner 已于 2026-07-24 从官方 API 退役。
/// 旧配置加载时统一迁移到稳定调用名 deepseek-v4-flash，该调用名会自动跟随
/// DeepSeek 官方发布的最新 Flash 版本。
fn migrate_legacy_models(cfg: &mut AiConfig) {
    if matches!(
        cfg.deepseek.model.as_str(),
        "deepseek-chat" | "deepseek-reasoner"
    ) {
        cfg.deepseek.model = default_model(Provider::Deepseek).to_string();
    }
}

fn parse_with_legacy_fallback(txt: &str) -> Result<AiConfig> {
    // 先按新 schema 试
    if let Ok(c) = serde_json::from_str::<AiConfig>(txt) {
        return Ok(c);
    }
    // 回落老 schema 迁移
    let legacy: LegacyConfig =
        serde_json::from_str(txt).context("ai_config.json 既不是新 schema 也不是老 schema")?;
    let mut cfg = AiConfig::default();
    if let Some(k) = legacy.deepseek_api_key.filter(|s| !s.trim().is_empty()) {
        cfg.deepseek.api_key = Some(k);
    }
    if let Some(m) = legacy.model.filter(|s| !s.trim().is_empty()) {
        cfg.deepseek.model = m;
    }
    eprintln!("[ai] 检测到老版本 ai_config.json，迁移到 multi-provider schema");
    Ok(cfg)
}
