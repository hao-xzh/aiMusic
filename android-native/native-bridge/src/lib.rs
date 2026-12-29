use jni::objects::{JObject, JString, JValue};
use jni::sys::jstring;
use jni::JNIEnv;
use serde_json::{json, Value};
use std::collections::{HashMap, VecDeque};
use std::path::PathBuf;
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc, Mutex, OnceLock,
};
use std::time::Duration;
use tokio::runtime::Runtime;

mod ai;
mod audio;
mod netease;
mod studio_transform;
static APP_DATA_DIR: OnceLock<PathBuf> = OnceLock::new();

#[no_mangle]
pub extern "system" fn Java_app_pipo_nativeapp_data_studio_local_LocalStudioNative_transformNative(
    mut env: JNIEnv, _this: JObject, args_json: JString,
) -> jstring {
    let args: Value = match env.get_string(&args_json).ok().and_then(|s| serde_json::from_str(&s.to_string_lossy()).ok()) {
        Some(args) => args,
        None => return string_or_null(&mut env, &json!({"ok":false,"message":"Invalid mobile audio request"}).to_string()),
    };
    let id = args["request_id"].as_str().unwrap_or("").to_string();
    if id.is_empty() { return string_or_null(&mut env, &json!({"ok":false,"message":"Missing request identity"}).to_string()); }
    let cancelled = audio_feature_cancellation(&id);
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| studio_transform::transform(&args, &cancelled)));
    finish_audio_feature(&id);
    let out = match result {
        Ok(Ok(value)) => value,
        Ok(Err(error)) => json!({"ok":false,"message":error.to_string()}),
        Err(_) => json!({"ok":false,"message":"Native audio processing failed"}),
    };
    string_or_null(&mut env, &out.to_string())
}

#[no_mangle]
pub extern "system" fn Java_app_pipo_nativeapp_data_studio_local_LocalStudioNative_cancelNative(
    mut env: JNIEnv, _this: JObject, request_id: JString,
) {
    if let Ok(id) = env.get_string(&request_id) { cancel_audio_feature(&id.to_string_lossy()); }
}
const RECENT_AUDIO_FEATURE_REQUESTS: usize = 128;

#[derive(Default)]
struct AudioFeatureCancellationRegistry {
    active: HashMap<String, Arc<AtomicBool>>,
    cancelled_before_start: VecDeque<String>,
    finished: VecDeque<String>,
}

static AUDIO_FEATURE_CANCELLATIONS: OnceLock<Mutex<AudioFeatureCancellationRegistry>> =
    OnceLock::new();

fn audio_feature_cancellations() -> &'static Mutex<AudioFeatureCancellationRegistry> {
    AUDIO_FEATURE_CANCELLATIONS.get_or_init(|| Mutex::new(AudioFeatureCancellationRegistry::default()))
}

fn audio_feature_cancellation(request_id: &str) -> Arc<AtomicBool> {
    let mut requests = audio_feature_cancellations()
        .lock()
        .expect("lock audio feature cancellations");
    let pending = requests.cancelled_before_start.iter().position(|id| id == request_id);
    let cancelled = pending.and_then(|i| requests.cancelled_before_start.remove(i)).is_some();
    requests
        .active
        .entry(request_id.to_string())
        .or_insert_with(|| Arc::new(AtomicBool::new(cancelled)))
        .clone()
}

fn cancel_audio_feature(request_id: &str) {
    let mut requests = audio_feature_cancellations()
        .lock()
        .expect("lock audio feature cancellations");
    if let Some(active) = requests.active.get(request_id) {
        active.store(true, Ordering::Release);
        return;
    }
    if requests.finished.iter().any(|id| id == request_id)
        || requests.cancelled_before_start.iter().any(|id| id == request_id)
    {
        return;
    }
    // Cancellation can win the race with registration, or cover a stage never started.
    requests.cancelled_before_start.push_back(request_id.to_string());
    if requests.cancelled_before_start.len() > RECENT_AUDIO_FEATURE_REQUESTS {
        requests.cancelled_before_start.pop_front();
    }
}

fn finish_audio_feature(request_id: &str) {
    let mut requests = audio_feature_cancellations()
        .lock()
        .expect("lock audio feature cancellations");
    requests.active.remove(request_id);
    if request_id.is_empty() {
        return;
    }
    requests.finished.push_back(request_id.to_string());
    if requests.finished.len() > RECENT_AUDIO_FEATURE_REQUESTS {
        requests.finished.pop_front();
    }
}

fn runtime() -> &'static Runtime {
    static RUNTIME: OnceLock<Runtime> = OnceLock::new();
    RUNTIME.get_or_init(|| Runtime::new().expect("create pipo native tokio runtime"))
}

fn netease_client() -> &'static netease::NeteaseClient {
    static CLIENT: OnceLock<netease::NeteaseClient> = OnceLock::new();
    CLIENT.get_or_init(|| {
        let cookie_path = APP_DATA_DIR
            .get()
            .map(|dir| dir.join("netease_cookies.json"));
        netease::NeteaseClient::new_with_persist(cookie_path).expect("create netease client")
    })
}

fn ai_store() -> &'static ai::config::AiConfigStore {
    static STORE: OnceLock<ai::config::AiConfigStore> = OnceLock::new();
    STORE.get_or_init(|| {
        let path = APP_DATA_DIR
            .get()
            .cloned()
            .unwrap_or_else(std::env::temp_dir)
            .join("ai_config.json");
        ai::config::AiConfigStore::load(path).expect("create ai config store")
    })
}

fn audio_store() -> &'static audio::NativeAudioStore {
    static STORE: OnceLock<audio::NativeAudioStore> = OnceLock::new();
    STORE.get_or_init(|| {
        let dir = APP_DATA_DIR
            .get()
            .cloned()
            .unwrap_or_else(std::env::temp_dir);
        audio::NativeAudioStore::new(dir).expect("create native audio store")
    })
}

#[no_mangle]
pub extern "system" fn Java_app_pipo_nativeapp_data_JsonRustPipoBridge_invokeNative(
    mut env: JNIEnv,
    _this: JObject,
    command: JString,
    args_json: JString,
) -> jstring {
    let command = match env.get_string(&command) {
        Ok(s) => s.to_string_lossy().to_string(),
        Err(e) => return string_or_null(&mut env, &error_json(format!("read command: {e}"))),
    };
    let args_json = match env.get_string(&args_json) {
        Ok(s) => s.to_string_lossy().to_string(),
        Err(e) => return string_or_null(&mut env, &error_json(format!("read args: {e}"))),
    };
    let args = serde_json::from_str::<Value>(&args_json).unwrap_or(Value::Null);
    let out =
        match std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| dispatch(&command, args))) {
            Ok(out) => out,
            Err(payload) => error_json(format!(
                "native panic in {command}: {}",
                panic_payload_message(payload)
            )),
        };
    string_or_null(&mut env, &out)
}

#[no_mangle]
pub extern "system" fn Java_app_pipo_nativeapp_data_JsonRustPipoBridge_invokeToolChatNative(
    mut env: JNIEnv,
    _this: JObject,
    args_json: JString,
    on_text: JObject,
) -> jstring {
    let args = match env.get_string(&args_json) {
        Ok(s) => serde_json::from_str::<Value>(&s.to_string_lossy()).unwrap_or(Value::Null),
        Err(e) => return string_or_null(&mut env, &error_json(format!("read args: {e}"))),
    };
    let out = match std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        dispatch_tool_chat(
            args,
            Some(&mut |update| {
                // Typed transport events keep native tool activity separate from model prose.
                let update = serde_json::to_string(&update)?;
                let active = env.with_local_frame(2, |env| -> jni::errors::Result<bool> {
                    let text = JObject::from(env.new_string(&update)?);
                    env.call_method(
                        &on_text,
                        "test",
                        "(Ljava/lang/Object;)Z",
                        &[JValue::Object(&text)],
                    )?
                    .z()
                })?;
                anyhow::ensure!(active, "工具模型请求已取消");
                Ok(())
            }),
        )
    })) {
        Ok(out) => out,
        Err(payload) => error_json(format!(
            "native panic in ai_chat_tools: {}",
            panic_payload_message(payload)
        )),
    };
    if env.exception_check().unwrap_or(false) {
        return std::ptr::null_mut();
    }
    string_or_null(&mut env, &out)
}

fn dispatch_tool_chat(mut args: Value, on_text: Option<ai::openai_compat::TextSink<'_>>) -> String {
    // Kotlin owns the schema and multi-turn loop. Native sends one model stage.
    let (key, base_url, model, reasoning, diagnostics) = active_chat_request("ai_chat_tools", &args);
    let messages = args.get_mut("messages").map(Value::take).unwrap_or_else(|| json!([]));
    let tools = args.get_mut("tools").map(Value::take).unwrap_or_else(|| json!([]));
    let temperature = args
        .get("temperature")
        .and_then(Value::as_f64)
        .unwrap_or(0.7) as f32;
    let max_tokens = args
        .get("maxTokens")
        .and_then(Value::as_u64)
        .unwrap_or(1024) as u32;
    run_ai_json(diagnostics, async move {
        let key = key.ok_or_else(|| anyhow::anyhow!("missing API key"))?;
        let base_url = base_url.ok_or_else(|| anyhow::anyhow!("missing API base URL"))?;
        ai::openai_compat::chat_tools(
            &key,
            &base_url,
            &model,
            messages,
            tools,
            temperature,
            max_tokens,
            reasoning,
            on_text,
        )
        .await
    })
}

fn dispatch_audio_features(args: &Value, cache_track_id: Option<i64>) -> String {
    let source = audio_source(args);
    let request_id = args.get("requestId").and_then(Value::as_str).unwrap_or_default();
    let max_work_ms = args
        .get("maxWorkMs")
        .and_then(Value::as_u64)
        .unwrap_or(30_000)
        .clamp(1, 30_000);
    let control = audio::AnalysisControl::new(
        audio_feature_cancellation(request_id),
        Duration::from_millis(max_work_ms),
    );
    let output = run_json(audio_store().features_json(cache_track_id, source, &control));
    finish_audio_feature(request_id);
    output
}

fn dispatch(command: &str, args: Value) -> String {
    match command {
        "bridge_init" => {
            if let Some(dir) = args.get("appDataDir").and_then(Value::as_str) {
                let _ = APP_DATA_DIR.set(PathBuf::from(dir));
            }
            "null".to_string()
        }
        "netease_account" => run_json(async {
            let mut account = netease_client().account().await?;
            if let Some(profile) = account.as_mut() {
                // Optional entitlement lookup must not make an otherwise valid login fail.
                profile.has_music_subscription = netease_client()
                    .music_subscription(profile.user_id)
                    .await;
            }
            Ok(serde_json::to_value(account)?)
        }),
        "netease_logout" => match netease_client().logout() {
            Ok(()) => "null".to_string(),
            Err(e) => error_json(e.to_string()),
        },
        "netease_user_playlists" => {
            let uid = args.get("uid").and_then(Value::as_i64).unwrap_or(0);
            let limit = args.get("limit").and_then(Value::as_i64).unwrap_or(1000);
            run_json(async move {
                let playlists = netease_client().user_playlists_complete(uid, limit).await?;
                Ok(serde_json::to_value(playlists)?)
            })
        }
        "netease_playlist_track_ids" => {
            let id = args.get("id").and_then(Value::as_i64).unwrap_or(0);
            run_json(async move {
                let ids = netease_client().playlist_track_ids(id).await?;
                Ok(serde_json::to_value(ids)?)
            })
        }
        "netease_playlist_detail" => {
            let id = args.get("id").and_then(Value::as_i64).unwrap_or(0);
            run_json(async move {
                let detail = netease_client().playlist_detail(id).await?;
                Ok(serde_json::to_value(detail)?)
            })
        }
        "netease_search" => {
            let query = args
                .get("query")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            let limit = args.get("limit").and_then(Value::as_i64).unwrap_or(30);
            let offset = args.get("offset").and_then(Value::as_i64).unwrap_or(0);
            run_json(async move {
                let tracks =
                    netease::search_tracks_page(netease_client(), &query, limit, offset).await?;
                Ok(serde_json::to_value(tracks)?)
            })
        }
        "netease_daily_recommended_tracks" => run_json(async {
            let tracks = netease::daily_recommended_tracks(netease_client()).await?;
            Ok(serde_json::to_value(tracks)?)
        }),
        "netease_personal_fm_tracks" => run_json(async {
            let tracks = netease::personal_fm_tracks(netease_client()).await?;
            Ok(serde_json::to_value(tracks)?)
        }),
        "netease_similar_tracks" => {
            let track_id = args.get("trackId").and_then(Value::as_i64).unwrap_or(0);
            run_json(async move {
                let tracks = netease::similar_tracks(netease_client(), track_id).await?;
                Ok(serde_json::to_value(tracks)?)
            })
        }
        "netease_user_cloud_tracks" => run_json(async {
            let tracks = netease_client().user_cloud_all_tracks().await?;
            Ok(serde_json::to_value(tracks)?)
        }),
        "netease_qr_start" => run_json(async {
            let key = netease_client().qr_unikey().await?;
            Ok(json!({
                "key": key,
                "qrContent": format!("https://music.163.com/login?codekey={key}")
            }))
        }),
        "netease_qr_check" => {
            let key = args
                .get("key")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            run_json(async move {
                let r = netease_client().qr_check(&key).await?;
                Ok(json!({
                    "code": r.code,
                    "message": r.message,
                    "nickname": r.nickname
                }))
            })
        }
        "netease_captcha_sent" => {
            let phone = args
                .get("phone")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            let ctcode = args.get("ctcode").and_then(Value::as_i64).unwrap_or(86) as i32;
            run_json(async move {
                let r = netease_client().captcha_sent(&phone, ctcode).await?;
                Ok(json!({
                    "code": r.code,
                    "message": r.message
                }))
            })
        }
        "netease_captcha_verify" => {
            let phone = args
                .get("phone")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            let captcha = args
                .get("captcha")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            let ctcode = args.get("ctcode").and_then(Value::as_i64).unwrap_or(86) as i32;
            run_json(async move {
                let r = netease_client()
                    .captcha_verify(&phone, &captcha, ctcode)
                    .await?;
                Ok(json!({
                    "code": r.code,
                    "message": r.message
                }))
            })
        }
        "netease_phone_login" => {
            let phone = args
                .get("phone")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            let captcha = args
                .get("captcha")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            let ctcode = args.get("ctcode").and_then(Value::as_i64).unwrap_or(86) as i32;
            run_json(async move {
                let r = netease_client()
                    .login_cellphone(&phone, &captcha, ctcode)
                    .await?;
                Ok(json!({
                    "code": r.code,
                    "message": r.message,
                    "nickname": r.profile.map(|p| p.nickname)
                }))
            })
        }
        "netease_song_urls" => {
            let ids = args
                .get("ids")
                .and_then(Value::as_array)
                .map(|arr| arr.iter().filter_map(Value::as_i64).collect::<Vec<_>>())
                .unwrap_or_default();
            let level = args
                .get("level")
                .and_then(Value::as_str)
                .unwrap_or("lossless")
                .to_string();
            run_json(async move {
                let urls = netease_client().song_urls(&ids, &level).await?;
                Ok(serde_json::to_value(urls)?)
            })
        }
        "netease_song_lyric" => {
            let id = args.get("id").and_then(Value::as_i64).unwrap_or(0);
            run_json(async move {
                let lyric = netease_client().song_lyric(id).await?;
                Ok(serde_json::to_value(lyric)?)
            })
        }
        "netease_cloud_lyric" => {
            let song_id = args
                .get("songId")
                .or_else(|| args.get("song_id"))
                .and_then(Value::as_i64)
                .unwrap_or(0);
            let user_id = args
                .get("userId")
                .or_else(|| args.get("user_id"))
                .and_then(Value::as_i64)
                .unwrap_or(0);
            run_json(async move {
                let lyric = netease_client().cloud_lyric(song_id, user_id).await?;
                Ok(serde_json::to_value(lyric)?)
            })
        }
        "netease_like_song" => {
            let id = args.get("id").and_then(Value::as_i64).unwrap_or(0);
            let like = args.get("like").and_then(Value::as_bool).unwrap_or(true);
            run_json(async move {
                let ok = netease_client().like_song(id, like).await?;
                Ok(json!({ "ok": ok }))
            })
        }
        "netease_playlist_create" => {
            let name = args
                .get("name")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            run_json(async move {
                let id = netease_client().playlist_create(&name).await?;
                Ok(json!({ "id": id }))
            })
        }
        "netease_playlist_modify_tracks" => {
            let playlist_id = args.get("playlistId").and_then(Value::as_i64).unwrap_or(0);
            let op = args
                .get("op")
                .and_then(Value::as_str)
                .unwrap_or("add")
                .to_string();
            let track_ids = args
                .get("trackIds")
                .and_then(Value::as_array)
                .map(|arr| arr.iter().filter_map(Value::as_i64).collect::<Vec<_>>())
                .unwrap_or_default();
            run_json(async move {
                let ok = netease_client()
                    .playlist_modify_tracks(playlist_id, &op, &track_ids)
                    .await?;
                Ok(json!({ "ok": ok }))
            })
        }
        "audio_cache_clear" => match audio_store().clear_cache() {
            Ok(()) => "null".to_string(),
            Err(e) => error_json(e.to_string()),
        },
        "audio_cache_stats" => match audio_store().stats() {
            Ok(stats) => {
                serde_json::to_string(&stats).unwrap_or_else(|e| error_json(e.to_string()))
            }
            Err(e) => error_json(e.to_string()),
        },
        "audio_get_features" => {
            let track_id = args.get("trackId").and_then(Value::as_i64).unwrap_or(0);
            dispatch_audio_features(&args, Some(track_id))
        }
        "audio_get_structure" => {
            let track_id = args.get("trackId").and_then(Value::as_i64).unwrap_or(0);
            let source = audio_source(&args);
            let request_id = args
                .get("requestId")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            let max_work_ms = args
                .get("maxWorkMs")
                .and_then(Value::as_u64)
                .unwrap_or(30_000)
                .clamp(1, 30_000);
            let control = audio::AnalysisControl::new(
                audio_feature_cancellation(&request_id),
                Duration::from_millis(max_work_ms),
            );
            let output = run_json(async move {
                audio_store()
                    .structure_json(track_id, source, &control)
                    .await
            });
            finish_audio_feature(&request_id);
            output
        }
        "audio_render_splice" => {
            let request_id = args
                .get("requestId")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            // 整首 B 的解码 + 写盘：给到 90s。
            let max_work_ms = args
                .get("maxWorkMs")
                .and_then(Value::as_u64)
                .unwrap_or(90_000)
                .clamp(1, 90_000);
            let control = audio::AnalysisControl::new(
                audio_feature_cancellation(&request_id),
                Duration::from_millis(max_work_ms),
            );
            let splice_args = args.clone();
            let output = run_json(async move {
                audio_store().render_splice_json(splice_args, &control).await
            });
            finish_audio_feature(&request_id);
            output
        }
        "audio_decode_window" => {
            // 人声分离用的窗口解码：{deck:{trackId,url,path?,startMs,gapless,gain}, endMs, outputPath}。
            let request_id = args
                .get("requestId")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            let control = audio::AnalysisControl::new(
                audio_feature_cancellation(&request_id),
                Duration::from_millis(60_000),
            );
            let window_args = args.clone();
            let output = run_json(async move {
                audio_store().decode_window_json(window_args, &control).await
            });
            finish_audio_feature(&request_id);
            output
        }
        "audio_edit_stem" => {
            let request_id = args
                .get("requestId")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            let max_work_ms = args
                .get("maxWorkMs")
                .and_then(Value::as_u64)
                .unwrap_or(30_000)
                .clamp(1, 30_000);
            let cancelled = if request_id.is_empty() {
                Arc::new(AtomicBool::new(false))
            } else {
                audio_feature_cancellation(&request_id)
            };
            let control = audio::AnalysisControl::new(cancelled, Duration::from_millis(max_work_ms));
            let output = run_json(async move { audio::edit_stem_json(args, &control) });
            if !request_id.is_empty() {
                finish_audio_feature(&request_id);
            }
            output
        }
        "audio_render_transition" => {
            let request_id = args
                .get("requestId")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            let max_work_ms = args
                .get("maxWorkMs")
                .and_then(Value::as_u64)
                .unwrap_or(30_000)
                .clamp(1, 30_000);
            let control = audio::AnalysisControl::new(
                audio_feature_cancellation(&request_id),
                Duration::from_millis(max_work_ms),
            );
            let render_args = args.clone();
            let output = run_json(async move {
                audio_store()
                    .render_transition_json(render_args, &control)
                    .await
            });
            finish_audio_feature(&request_id);
            output
        }
        "audio_cancel_features" => {
            let request_id = args
                .get("requestId")
                .and_then(Value::as_str)
                .unwrap_or_default();
            if !request_id.is_empty() {
                cancel_audio_feature(request_id);
            }
            "null".to_string()
        }
        "ai_set_provider" => {
            let provider = args
                .get("provider")
                .and_then(Value::as_str)
                .unwrap_or_default();
            match parse_provider(provider).and_then(|p| {
                ai_store()
                    .update(|c| c.provider = p)
                    .map_err(|e| e.to_string())
            }) {
                Ok(()) => "null".to_string(),
                Err(e) => error_json(e),
            }
        }
        "ai_get_config" => {
            let mut cfg = ai_store().snapshot();
            let provider = cfg.provider;
            let slot = slot_mut(&mut cfg, provider);
            let chat_protocol = match slot.android_model_capability(provider, &slot.model).protocol {
                ai::config::ReasoningProtocol::Responses => "responses",
                _ => "chat_completions",
            };
            let providers = vec![
                provider_view(ai::config::Provider::Deepseek, &cfg.deepseek),
                provider_view(ai::config::Provider::Openai, &cfg.openai),
                provider_view(ai::config::Provider::Custom, &cfg.custom),
            ];
            json!({
                "activeProvider": provider_key(cfg.provider),
                "activeChatProtocol": chat_protocol,
                "providers": providers
            })
            .to_string()
        }
        "ai_live_credentials" => {
            let cfg = ai_store().snapshot();
            if cfg.provider != ai::config::Provider::Openai {
                error_json("当前服务商不支持实时通话".to_string())
            } else if cfg.openai.model.trim().is_empty() {
                error_json("请先配置 OpenAI 模型".to_string())
            } else {
                match cfg
                    .openai
                    .api_key
                    .as_deref()
                    .map(str::trim)
                    .filter(|key| !key.is_empty())
                {
                    Some(api_key) => json!({ "apiKey": api_key }).to_string(),
                    None => error_json("请先在 AI 设置中填写 OpenAI API Key".to_string()),
                }
            }
        }
        "ai_set_api_key" => {
            let provider = args
                .get("provider")
                .and_then(Value::as_str)
                .unwrap_or_default();
            let key = args
                .get("key")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            match parse_provider(provider).and_then(|p| {
                ai_store()
                    .update(|c| {
                        slot_mut(c, p).api_key = if key.trim().is_empty() {
                            None
                        } else {
                            Some(key.trim().to_string())
                        }
                    })
                    .map_err(|e| e.to_string())
            }) {
                Ok(()) => "null".to_string(),
                Err(e) => error_json(e),
            }
        }
        "ai_clear_api_key" => {
            let provider = args
                .get("provider")
                .and_then(Value::as_str)
                .unwrap_or_default();
            match parse_provider(provider).and_then(|p| {
                ai_store()
                    .update(|c| slot_mut(c, p).api_key = None)
                    .map_err(|e| e.to_string())
            }) {
                Ok(()) => "null".to_string(),
                Err(e) => error_json(e),
            }
        }
        "ai_set_model" => {
            let provider = args
                .get("provider")
                .and_then(Value::as_str)
                .unwrap_or_default();
            let model = args
                .get("model")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            match parse_provider(provider).and_then(|p| {
                ai_store()
                    .update(|c| slot_mut(c, p).model = model)
                    .map_err(|e| e.to_string())
            }) {
                Ok(()) => "null".to_string(),
                Err(e) => error_json(e),
            }
        }
        "ai_set_base_url" => {
            let provider = args["provider"].as_str().unwrap_or_default();
            let base_url = args["baseUrl"].as_str().unwrap_or_default();
            let result = parse_provider(provider).and_then(|provider| {
                if provider != ai::config::Provider::Custom {
                    return Err("只能修改自定义服务商的接口地址".into());
                }
                let base_url = ai::config::normalize_base_url(base_url)?;
                ai_store()
                    .update(|cfg| cfg.custom.base_url = Some(base_url))
                    .map_err(|error| error.to_string())
            });
            match result {
                Ok(()) => "null".to_string(),
                Err(error) => error_json(error),
            }
        }
        "ai_set_reasoning_effort" => {
            let provider = args["provider"].as_str().unwrap_or_default();
            let result = parse_provider(provider).and_then(|provider| {
                let effort = serde_json::from_value(args["effort"].clone())
                    .map_err(|_| "无效的思考强度".to_string())?;
                ai_store()
                    .try_update(|cfg| slot_mut(cfg, provider).set_reasoning_effort(provider, effort))
                    .map_err(|error| error.to_string())
            });
            match result {
                Ok(()) => "null".to_string(),
                Err(error) => error_json(error),
            }
        }
        "ai_list_models" => {
            let provider = args
                .get("provider")
                .and_then(Value::as_str)
                .unwrap_or_default();
            match parse_provider(provider) {
                Ok(p) => json!(ai::config::known_models(p)
                    .iter()
                    .map(|(id, label)| json!({ "id": id, "label": label }))
                    .collect::<Vec<_>>())
                .to_string(),
                Err(e) => error_json(e),
            }
        }
        "ai_fetch_models" => {
            // 向服务商拉最新模型列表（OpenAI 兼容 GET /models）；写死的 known_models 只是兜底，
            // 不拉的话模型退役/上新都看不到（2026-10-28 用户反馈）。
            let provider = args
                .get("provider")
                .and_then(Value::as_str)
                .unwrap_or_default();
            match parse_provider(provider) {
                Err(e) => error_json(e),
                Ok(provider) => run_json(async move {
                    let mut cfg = ai_store().snapshot();
                    let slot = slot_mut(&mut cfg, provider).clone();
                    let key = slot
                        .api_key
                        .clone()
                        .filter(|s| !s.trim().is_empty())
                        .ok_or_else(|| anyhow::anyhow!("还没填 API Key"))?;
                    let base_url = ai::config::effective_base_url(provider, &slot)
                        .ok_or_else(|| anyhow::anyhow!("还没填接口地址"))?;
                    let catalog_requested = provider == ai::config::Provider::Openai
                        && base_url == ai::config::default_base_url(provider);
                    let documentation_requested = provider == ai::config::Provider::Deepseek
                        && base_url == ai::config::default_base_url(provider);
                    let (remote, catalog, documentation) = tokio::join!(
                        ai::remote_models::fetch_provider_models(&key, &base_url, provider),
                        async {
                            if catalog_requested {
                                ai::remote_models::fetch_openai_catalog().await.ok()
                            } else {
                                None
                            }
                        },
                        async {
                            if documentation_requested {
                                ai::remote_models::fetch_deepseek_documentation().await.ok()
                            } else {
                                None
                            }
                        },
                    );
                    let remote = remote?;
                    let capability_refresh_incomplete = remote.iter().any(|model| {
                        model.reasoning.as_ref().map_or(true, |reasoning| !reasoning.efforts_declared)
                            && (catalog_requested && catalog.is_none()
                                || documentation_requested && documentation.as_ref()
                                    .map_or(true, |documentation| documentation.refresh_incomplete_for(&model.id)))
                    });
                    let ids: Vec<String> = remote.iter().map(|model| model.id.clone()).collect();
                    let fetched_at = std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .map(|d| d.as_millis() as u64)
                        .unwrap_or(0);
                    ai_store().try_update(|cfg| {
                        let current = slot_mut(cfg, provider);
                        anyhow::ensure!(
                            current.api_key == slot.api_key
                                && ai::config::effective_base_url(provider, current).as_deref() == Some(base_url.as_str()),
                            "账号或接口地址已变化，请重新刷新模型"
                        );
                        let capabilities = remote.iter().filter_map(|model| {
                            online_model_capability(provider, current, model, catalog.as_ref(), documentation.as_ref(), &base_url, fetched_at)
                        }).collect();
                        current.import_android_model_capabilities(provider, &base_url, capabilities)
                    })?;
                    let known = ai::config::known_models(provider);
                    // 已知模型按原顺序排前面（带中文说明），其余按字母序。
                    let mut ordered: Vec<String> = known
                        .iter()
                        .map(|(id, _)| id.to_string())
                        .filter(|id| ids.contains(id))
                        .collect();
                    let mut rest: Vec<String> = ids
                        .iter()
                        .filter(|id| !ordered.contains(id))
                        .cloned()
                        .collect();
                    rest.sort();
                    ordered.extend(rest);
                    let models: Vec<Value> = ordered
                        .iter()
                        .map(|id| {
                            let label = known
                                .iter()
                                .find(|(k, _)| k == id)
                                .map(|(_, l)| l.to_string())
                                .unwrap_or_else(|| id.clone());
                            json!({ "id": id, "label": label })
                        })
                        .collect();
                    Ok(json!({
                        "models": models, "fetchedAtMs": fetched_at, "baseUrl": base_url,
                        "capabilityRefreshIncomplete": capability_refresh_incomplete,
                    }))
                }),
            }
        }
        "ai_ping" => {
            let (key, base_url, model, reasoning, diagnostics) = active_chat_request(command, &args);
            run_ai_json(diagnostics, async move {
                let key = key.ok_or_else(|| anyhow::anyhow!("missing API key"))?;
                let base_url = base_url.ok_or_else(|| anyhow::anyhow!("missing API base URL"))?;
                let reply = ai::openai_compat::chat(
                    &key,
                    &base_url,
                    &model,
                    &[ai::openai_compat::ChatMessage {
                        role: "user".to_string(),
                        content: "Say a very short hello as a music DJ.".to_string(),
                    }],
                    0.8,
                    80,
                    reasoning,
                )
                .await?;
                Ok(json!(reply))
            })
        }
        "ai_chat" => {
            let (key, base_url, model, reasoning, diagnostics) = active_chat_request(command, &args);
            let system = args
                .get("system")
                .and_then(Value::as_str)
                .map(str::to_string);
            let user = args
                .get("user")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_string();
            let temperature = args
                .get("temperature")
                .and_then(Value::as_f64)
                .unwrap_or(0.8) as f32;
            let max_tokens = args.get("maxTokens").and_then(Value::as_u64).unwrap_or(400) as u32;
            run_ai_json(diagnostics, async move {
                let key = key.ok_or_else(|| anyhow::anyhow!("missing API key"))?;
                let base_url = base_url.ok_or_else(|| anyhow::anyhow!("missing API base URL"))?;
                let mut messages = Vec::new();
                if let Some(system) = system {
                    messages.push(ai::openai_compat::ChatMessage {
                        role: "system".to_string(),
                        content: system,
                    });
                }
                messages.push(ai::openai_compat::ChatMessage {
                    role: "user".to_string(),
                    content: user,
                });
                let reply = ai::openai_compat::chat(
                    &key,
                    &base_url,
                    &model,
                    &messages,
                    temperature,
                    max_tokens,
                    reasoning,
                )
                .await?;
                Ok(json!(reply))
            })
        }
        "ai_chat_tools" => dispatch_tool_chat(args, None),
        "ai_embed" => {
            // 输入：{ "inputs": [..字符串..] }
            // 输出：[[f32..], [f32..], ...]，按输入顺序对齐
            let inputs: Vec<String> = args
                .get("inputs")
                .and_then(Value::as_array)
                .map(|arr| {
                    arr.iter()
                        .filter_map(|v| v.as_str().map(|s| s.to_string()))
                        .collect()
                })
                .unwrap_or_default();
            run_json(async move {
                let cfg = ai_store().snapshot();
                let provider = cfg.provider;
                let embed_model =
                    ai::config::default_embedding_model(provider).ok_or_else(|| {
                        anyhow::anyhow!("当前 provider 不支持 embedding，请切到 OpenAI 后再试")
                    })?;
                let (key, base_url, _chat_model) = ai_store().active();
                let key = key.ok_or_else(|| anyhow::anyhow!("missing API key"))?;
                let base_url = base_url.ok_or_else(|| anyhow::anyhow!("missing API base URL"))?;
                if inputs.is_empty() {
                    return Ok(json!([]));
                }
                let vectors =
                    ai::openai_compat::embeddings(&key, &base_url, embed_model, &inputs).await?;
                Ok(serde_json::to_value(vectors)?)
            })
        }
        other => error_json(format!("unknown command: {other}")),
    }
}

// Keep each field's last useful evidence when an endpoint only declares part of a capability.
fn online_model_capability(
    provider: ai::config::Provider,
    slot: &ai::config::ProviderSlot,
    model: &ai::remote_models::RemoteModel,
    catalog: Option<&Value>,
    documentation: Option<&ai::remote_models::DeepseekDocumentation>,
    base_url: &str,
    fetched_at_ms: u64,
) -> Option<ai::config::AndroidModelCapability> {
    use ai::config::AndroidCapabilitySource::{OfficialCatalog, OfficialDocumentation, ProviderMetadata};
    let previous = slot.android_model_capability(provider, &model.id);
    let metadata = model.reasoning.as_ref();
    let supplement = catalog.and_then(|catalog| ai::remote_models::catalog_reasoning(catalog, &model.id))
        .or_else(|| documentation.and_then(|documentation| documentation.for_model(&model.id)));
    let declared_efforts = metadata.filter(|reasoning| reasoning.efforts_declared);
    let retain_provider = previous.source == ProviderMetadata;
    let fresh_efforts = declared_efforts.or_else(|| {
        if retain_provider { None } else { supplement.as_ref() }
    });
    let declared_protocol = metadata.and_then(|reasoning| reasoning.protocol);
    if fresh_efforts.is_none() && declared_protocol.is_none() { return None; }
    let mut capability = previous;
    if let Some(reasoning) = fresh_efforts {
        capability.efforts = reasoning.efforts.clone();
        capability.default_effort = reasoning.default_effort;
        capability.source = if declared_efforts.is_some() { ProviderMetadata }
            else if provider == ai::config::Provider::Deepseek { OfficialDocumentation }
            else { OfficialCatalog };
        capability.source_url = Some(if declared_efforts.is_some() {
            format!("{}/models", base_url.trim_end_matches('/'))
        } else if provider == ai::config::Provider::Deepseek {
            documentation.map(|documentation| documentation.source_url_for_model(&model.id))
                .unwrap_or(ai::remote_models::DEEPSEEK_DOCUMENTATION_URL).to_string()
        } else {
            ai::remote_models::OPENAI_CATALOG_URL.to_string()
        });
        capability.fetched_at_ms = Some(fetched_at_ms);
        if let Some(protocol) = reasoning.protocol { capability.protocol = protocol; }
    }
    if let Some(protocol) = declared_protocol { capability.protocol = protocol; }
    Some(capability)
}

fn parse_provider(id: &str) -> Result<ai::config::Provider, String> {
    match id {
        "deepseek" => Ok(ai::config::Provider::Deepseek),
        "openai" => Ok(ai::config::Provider::Openai),
        "custom" => Ok(ai::config::Provider::Custom),
        other => Err(format!("unknown provider: {other}")),
    }
}

fn slot_mut(
    c: &mut ai::config::AiConfig,
    p: ai::config::Provider,
) -> &mut ai::config::ProviderSlot {
    match p {
        ai::config::Provider::Deepseek => &mut c.deepseek,
        ai::config::Provider::Openai => &mut c.openai,
        ai::config::Provider::XiaomiMimo => &mut c.xiaomi_mimo,
        ai::config::Provider::Custom => &mut c.custom,
    }
}

fn provider_view(provider: ai::config::Provider, slot: &ai::config::ProviderSlot) -> Value {
    let capability = slot.android_model_capability(provider, &slot.model);
    json!({
        "id": provider_key(provider),
        "label": provider_label(provider),
        "hasKey": slot.api_key.as_ref().map(|s| !s.trim().is_empty()).unwrap_or(false),
        "keyPreview": slot.api_key.as_deref().filter(|s| !s.trim().is_empty()).map(key_preview),
        "model": slot.model,
        "baseUrl": ai::config::effective_base_url(provider, slot)
            .unwrap_or_else(|| slot.base_url.clone().unwrap_or_default()),
        "reasoningEffort": slot.reasoning(provider).map(|settings| settings.effort)
            .filter(|_| !slot.reasoning_options(provider).is_empty()),
        "reasoningOptions": slot.reasoning_options(provider),
        "reasoningSource": capability.source,
        "reasoningFetchedAtMs": capability.fetched_at_ms,
    })
}

fn provider_key(provider: ai::config::Provider) -> &'static str {
    match provider {
        ai::config::Provider::Deepseek => "deepseek",
        ai::config::Provider::Openai => "openai",
        ai::config::Provider::XiaomiMimo => "xiaomi-mimo",
        ai::config::Provider::Custom => "custom",
    }
}

fn provider_label(provider: ai::config::Provider) -> &'static str {
    match provider {
        ai::config::Provider::Deepseek => "DeepSeek",
        ai::config::Provider::Openai => "OpenAI",
        ai::config::Provider::XiaomiMimo => "MiMo",
        ai::config::Provider::Custom => "Custom",
    }
}

fn key_preview(key: &str) -> String {
    let len = key.len();
    if len <= 8 {
        "*".repeat(len)
    } else {
        format!("{}...{}", &key[..4], &key[len - 4..])
    }
}

fn audio_source(args: &Value) -> audio::AudioSource {
    audio::AudioSource {
        path: args
            .get("path")
            .and_then(Value::as_str)
            .filter(|p| !p.is_empty())
            .map(Into::into),
        url: args
            .get("url")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_string(),
        cache_only: args
            .get("cacheOnly")
            .and_then(Value::as_bool)
            .unwrap_or(false),
    }
}

fn run_json<F>(future: F) -> String
where
    F: std::future::Future<Output = anyhow::Result<Value>>,
{
    match runtime().block_on(future) {
        Ok(v) => v.to_string(),
        Err(e) => error_json(e.to_string()),
    }
}

// Transport arguments and diagnostic labels come from one immutable config snapshot.
// Never include endpoint, credentials, provider response text or conversation content.
fn active_chat_request(
    command: &str,
    args: &Value,
) -> (
    Option<String>,
    Option<String>,
    String,
    Option<ai::config::ReasoningSettings>,
    Value,
) {
    let mut cfg = ai_store().snapshot();
    let provider = cfg.provider;
    let slot = slot_mut(&mut cfg, provider);
    let reasoning = slot.reasoning(provider);
    let protocol = match slot.android_model_capability(provider, &slot.model).protocol {
        ai::config::ReasoningProtocol::Responses => "responses",
        _ => "chat_completions",
    };
    // Model IDs may be user-entered. Reject strings that could contain a URL,
    // key or free text rather than letting them bypass log redaction.
    let safe_model = !slot.model.is_empty()
        && slot.model.len() <= 128
        && !slot.model.to_ascii_lowercase().starts_with("sk-")
        && slot.model.bytes().all(|c| c.is_ascii_alphanumeric() || b"-_./".contains(&c))
        && !slot.api_key.as_ref().is_some_and(|key| {
            !key.is_empty() && slot.model.contains(key.as_str())
        });
    let diagnostics = json!({
        "requestId": args.get("_pipoRequestId").and_then(Value::as_u64),
        "stage": command,
        "provider": provider_key(provider),
        "model": if safe_model { slot.model.as_str() } else { "[redacted]" },
        "protocol": protocol,
        "reasoningEffort": reasoning.map(|settings| {
            if settings.effort == ai::config::ReasoningEffort::Default { "provider_default" }
            else { settings.effort.as_str() }
        }).unwrap_or("not_applicable"),
    });
    (
        slot.api_key.clone().filter(|key| !key.trim().is_empty()),
        ai::config::effective_base_url(provider, slot),
        slot.model.clone(),
        reasoning,
        diagnostics,
    )
}

fn run_ai_json<F>(mut diagnostics: Value, future: F) -> String
where
    F: std::future::Future<Output = anyhow::Result<Value>>,
{
    let started = std::time::Instant::now();
    let result = runtime().block_on(future);
    diagnostics["nativeElapsedMs"] = json!(started.elapsed().as_millis() as u64);
    let envelope = match result {
        Ok(value) => json!({"_pipoAiRequest": diagnostics, "result": value}),
        Err(error) => json!({"_pipoAiRequest": diagnostics, "error": error.to_string()}),
    };
    envelope.to_string()
}

fn error_json(message: String) -> String {
    json!({ "error": message }).to_string()
}

fn panic_payload_message(payload: Box<dyn std::any::Any + Send>) -> String {
    if let Some(message) = payload.downcast_ref::<&str>() {
        (*message).to_string()
    } else if let Some(message) = payload.downcast_ref::<String>() {
        message.clone()
    } else {
        "unknown panic".to_string()
    }
}

fn string_or_null(env: &mut JNIEnv, value: &str) -> jstring {
    match env.new_string(value) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}
