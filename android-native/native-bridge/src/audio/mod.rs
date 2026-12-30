use anyhow::{anyhow, Context, Result};
use serde::Serialize;
use serde_json::Value;
use std::future::Future;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::Duration;
use tokio::io::AsyncWriteExt;

mod analysis;
mod pitch;
mod render;
mod splice;
mod stem_edit;
mod stretch;
mod structure;
pub use analysis::AnalysisControl;
pub use stem_edit::edit_stem_json;

const FEATURE_CACHE_VERSION: &str = "v2";
const MAX_CACHED_RENDERS: usize = 8;

/// 音频字节只存一份：在 Kotlin 侧的 Media3 播放缓存里。这里不再常驻整曲音频，
/// 只保留特征/结构 JSON、近期渲染片段，以及分析期间用完即删的临时文件。
#[derive(Debug, Clone)]
pub struct NativeAudioStore {
    tmp_dir: PathBuf,
    render_dir: PathBuf,
    feature_dir: PathBuf,
    structure_dir: PathBuf,
    client: reqwest::Client,
}

/// 分析用音频从哪来：Kotlin 从 Media3 播放缓存读出的完整文件（`path`，由 Kotlin 负责删除），
/// 缺失时才按 `url` 下载到临时文件、用完即删。`cache_only` = 只查已缓存的分析结果，未命中返回 null。
#[derive(Debug, Clone)]
pub struct AudioSource {
    pub path: Option<PathBuf>,
    pub url: String,
    pub cache_only: bool,
}

/// 临时下载的文件在离开作用域时删除（含 `?` 提前返回与 panic 展开）；Kotlin 给的 path 不归这里删。
pub(crate) struct AudioFile {
    path: PathBuf,
    temporary: bool,
}

impl Drop for AudioFile {
    fn drop(&mut self) {
        if self.temporary {
            let _ = std::fs::remove_file(&self.path);
        }
    }
}

/// 设置页统计里属于 Rust 侧的残留：渲染片段 + 进行中的临时下载。
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AudioCacheStats {
    total_bytes: i64,
    count: i64,
}

impl NativeAudioStore {
    pub fn new(root: PathBuf) -> Result<Self> {
        let root = root.join("native-audio");
        let tmp_dir = root.join("audio-tmp");
        let render_dir = root.join("transition-render");
        let feature_dir = root.join("audio-features");
        let structure_dir = root.join("audio-structure");
        for dir in [&structure_dir, &feature_dir, &render_dir, &tmp_dir] {
            std::fs::create_dir_all(dir)
                .with_context(|| format!("create audio dir {}", dir.display()))?;
        }
        // 旧版把整曲音频再存一份在 audio-cache（与 Media3 播放缓存重复、占掉一半容量），
        // 文件按分析 id 命名、拿不到播放缓存 key，无法迁入 Media3，直接删除。
        let _ = std::fs::remove_dir_all(root.join("audio-cache"));
        let _ = std::fs::remove_file(root.join("audio-config.json"));
        // 临时文件只在单次分析内有效，进程被杀时可能残留。
        let _ = clear_files(&tmp_dir);
        let client = reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(10))
            .timeout(Duration::from_secs(45))
            .build()
            .context("build audio http client")?;
        Ok(Self {
            tmp_dir,
            render_dir,
            feature_dir,
            structure_dir,
            client,
        })
    }

    pub fn stats(&self) -> Result<AudioCacheStats> {
        let mut total_bytes = 0_i64;
        let mut count = 0_i64;
        for dir in [&self.render_dir, &self.tmp_dir] {
            let Ok(entries) = std::fs::read_dir(dir) else { continue };
            for entry in entries.flatten() {
                let meta = match entry.metadata() {
                    Ok(meta) if meta.is_file() => meta,
                    _ => continue,
                };
                total_bytes += meta.len() as i64;
                count += 1;
            }
        }
        Ok(AudioCacheStats { total_bytes, count })
    }

    /// 清除渲染片段与临时文件；特征/结构 JSON 是分析结果不是音频，保留。
    pub fn clear_cache(&self) -> Result<()> {
        let renders = clear_files(&self.render_dir).context("clear rendered audio cache");
        let temporary = clear_files(&self.tmp_dir).context("clear temporary audio cache");
        renders.and(temporary)
    }

    pub async fn features_json(
        &self,
        cache_track_id: Option<i64>,
        source: AudioSource,
        control: &analysis::AnalysisControl,
    ) -> Result<Value> {
        control.check("feature cache")?;
        if let Some(track_id) = cache_track_id {
            if let Some(features) = self.read_features(track_id)? {
                return Ok(serde_json::to_value(features)?);
            }
        }
        if source.cache_only {
            return Ok(Value::Null);
        }

        let track_id = cache_track_id.unwrap_or_default();
        let audio_file = self.ensure_audio_file(track_id, &source, control).await?;
        let features_result = analysis::analyze_file_controlled(track_id, &audio_file.path, control)
            .with_context(|| format!("analyze audio features for track {track_id}"));
        drop(audio_file);
        let features = features_result?;
        control.check("feature cache write")?;
        if let Some(track_id) = cache_track_id {
            self.write_features(track_id, &features)?;
        }
        Ok(serde_json::to_value(features)?)
    }

    /// 智能切歌渲染桥接片段：两首歌的出段/入段离线混成 WAV（变速对拍 + 效果），由辅播放器播放。
    /// 同一组参数的结果按哈希复用。
    pub async fn render_transition_json(
        &self,
        raw_args: Value,
        control: &analysis::AnalysisControl,
    ) -> Result<Value> {
        control.check("render cache")?;
        let cache_only = raw_args
            .get("cacheOnly")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        // 哈希只认渲染参数本身：请求控制字段与 Kotlin 每次新建的临时音频路径不参与。
        let mut keyed = raw_args.clone();
        if let Some(obj) = keyed.as_object_mut() {
            obj.remove("requestId");
            obj.remove("maxWorkMs");
            obj.remove("cacheOnly");
            for deck in ["outgoing", "incoming"] {
                if let Some(deck) = obj.get_mut(deck).and_then(Value::as_object_mut) {
                    deck.remove("path");
                    deck.remove("cacheKey");
                }
            }
        }
        let key = format!("{:x}", md5::compute(serde_json::to_vec(&keyed)?));
        std::fs::create_dir_all(&self.render_dir)
            .with_context(|| format!("create render dir {}", self.render_dir.display()))?;
        let wav_path = self.render_dir.join(format!("{key}.wav"));
        let meta_path = self.render_dir.join(format!("{key}.json"));
        if wav_path.exists() && meta_path.exists() {
            let raw = std::fs::read_to_string(&meta_path)?;
            return Ok(serde_json::from_str(&raw)?);
        }
        if cache_only {
            return Ok(Value::Null);
        }
        let args: render::RenderArgs =
            serde_json::from_value(raw_args).context("parse render args")?;
        let outgoing = self
            .ensure_audio_file(args.outgoing.track_id, &args.outgoing.source(), control)
            .await?;
        let incoming = self
            .ensure_audio_file(args.incoming.track_id, &args.incoming.source(), control)
            .await?;
        let outgoing_beats = self.cached_structure_beats(args.outgoing.track_id);
        let incoming_beats = self.cached_structure_beats(args.incoming.track_id);
        let result = render::render(
            &outgoing.path,
            &incoming.path,
            &args,
            render::LocalBeats {
                outgoing: outgoing_beats.as_deref(),
                incoming: incoming_beats.as_deref(),
            },
            &wav_path,
            control,
        )
        // 带上完整错误链（如采样率不一致），诊断里才看得到根因。
        .map_err(|e| {
            anyhow!(
                "render transition {} -> {}: {e:#}",
                args.outgoing.track_id,
                args.incoming.track_id
            )
        });
        drop((outgoing, incoming));
        let output = result?;
        let value = serde_json::to_value(&output)?;
        std::fs::write(&meta_path, serde_json::to_vec(&value)?)?;
        prune_renders(&self.render_dir, MAX_CACHED_RENDERS);
        Ok(value)
    }

    /// 单播放器拼接渲染：输出文件由 Kotlin 指定并按租约清理，这里不缓存、不淘汰。
    pub async fn render_splice_json(
        &self,
        raw_args: Value,
        control: &analysis::AnalysisControl,
    ) -> Result<Value> {
        let args: splice::SpliceArgs = serde_json::from_value(raw_args).context("parse splice args")?;
        let outgoing = self
            .ensure_audio_file(args.outgoing.track_id, &args.outgoing.source(), control)
            .await?;
        let incoming = self
            .ensure_audio_file(args.incoming.track_id, &args.incoming.source(), control)
            .await?;
        let (outgoing_beats, incoming_beats) = if args.tempo_ratio.is_some() {
            (
                self.cached_structure_beats(args.outgoing.track_id),
                self.cached_structure_beats(args.incoming.track_id),
            )
        } else {
            (None, None)
        };
        let result = splice::render_splice(
            &outgoing.path,
            &incoming.path,
            &args,
            render::LocalBeats {
                outgoing: outgoing_beats.as_deref(),
                incoming: incoming_beats.as_deref(),
            },
            control,
        )
        .map_err(|e| {
            anyhow!(
                "render splice {} -> {}: {e:#}",
                args.outgoing.track_id,
                args.incoming.track_id
            )
        });
        drop((outgoing, incoming));
        Ok(serde_json::to_value(&result?)?)
    }

    /// 解码 f32 LE 交错立体声。分轨和 Studio 导出按实帧返回，其余保持定长窗口。
    pub async fn decode_window_json(
        &self,
        raw_args: Value,
        control: &analysis::AnalysisControl,
    ) -> Result<Value> {
        #[derive(serde::Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct WindowArgs {
            deck: render::DeckArgs,
            end_ms: f64,
            output_path: String,
            target_sample_rate: Option<u32>,
            #[serde(default)]
            actual_frames_only: bool,
        }
        let args: WindowArgs = serde_json::from_value(raw_args).context("parse window args")?;
        let file = self
            .ensure_audio_file(args.deck.track_id, &args.deck.source(), control)
            .await?;
        let sample_rate = render::probe_sample_rate(&file.path)?;
        let start_s = (args.deck.start_ms / 1000.0).max(0.0);
        let dur_s = (args.end_ms / 1000.0 - start_s).max(0.0);
        if dur_s <= 0.0 {
            return Err(anyhow!("empty window"));
        }
        let (samples, sample_rate) = match args.target_sample_rate {
            Some(target) => (
                Some(splice::decode_stem_window(
                    &file.path, start_s, args.end_ms / 1000.0, args.deck.gapless, sample_rate, target, control,
                )?),
                target,
            ),
            None if args.actual_frames_only => (None, sample_rate),
            None => (
                Some(render::decode_segment(&file.path, start_s, dur_s, args.deck.gapless, control)?),
                sample_rate,
            ),
        };
        let output = Path::new(&args.output_path);
        ensure_distinct_window_output(&file.path, output)?;
        if let Some(parent) = output.parent() {
            std::fs::create_dir_all(parent).with_context(|| format!("create {}", parent.display()))?;
        }
        use std::io::Write;
        control.check("window write")?;
        let path = output.with_extension(format!("{:016x}.tmp", rand::random::<u64>()));
        let handle = std::fs::File::options()
            .write(true)
            .create_new(true)
            .open(&path)
            .context("create temporary window PCM")?;
        let mut pending = AudioFile { path, temporary: true };
        // Close the handle before replacing a previous window or dropping the cleanup guard.
        let mut pcm = handle;
        let frames = if let Some(samples) = samples {
            let mut bytes = Vec::with_capacity(64 * 1024);
            for block in samples.chunks(16 * 1024) {
                control.check("window write")?;
                bytes.clear();
                for sample in block {
                    bytes.extend_from_slice(&sample.to_le_bytes());
                }
                pcm.write_all(&bytes).context("write window PCM")?;
            }
            samples.len() / 2
        } else {
            render::decode_pcm_window(&file.path, start_s, dur_s, args.deck.gapless, control, &mut pcm)?
        };
        pcm.flush().context("flush window PCM")?;
        drop(pcm);
        ensure_distinct_window_output(&file.path, output)?;
        control.check("window publish")?;
        std::fs::rename(&pending.path, output).context("publish window PCM")?;
        pending.temporary = false;
        Ok(serde_json::json!({
            "path": args.output_path,
            "sampleRate": sample_rate,
            "channels": 2,
            "frames": frames,
            "startMs": start_s * 1000.0,
        }))
    }

    fn cached_structure_beats(&self, track_id: i64) -> Option<Vec<f32>> {
        let path = self.structure_dir.join(format!(
            "{track_id}.s{}.json",
            structure::STRUCTURE_VERSION
        ));
        let raw = std::fs::read_to_string(path).ok()?;
        let value: Value = serde_json::from_str(&raw).ok()?;
        Some(
            value
                .get("beats")?
                .as_array()?
                .iter()
                .filter_map(Value::as_f64)
                .map(|v| v as f32)
                .collect(),
        )
    }

    /// 智能切歌用的结构分析（节拍/小节/乐句/调性…），音频来源同特征分析。
    pub async fn structure_json(
        &self,
        track_id: i64,
        source: AudioSource,
        control: &analysis::AnalysisControl,
    ) -> Result<Value> {
        control.check("structure cache")?;
        let cache_path = self.structure_dir.join(format!(
            "{track_id}.s{}.json",
            structure::STRUCTURE_VERSION
        ));
        if cache_path.exists() {
            let raw = std::fs::read_to_string(&cache_path)?;
            return Ok(serde_json::from_str(&raw)?);
        }
        if source.cache_only {
            return Ok(Value::Null);
        }
        let audio_file = self.ensure_audio_file(track_id, &source, control).await?;
        let result = structure::analyze_structure(track_id, &audio_file.path, control)
            .with_context(|| format!("analyze audio structure for track {track_id}"));
        drop(audio_file);
        let structure = result?;
        control.check("structure cache write")?;
        let value = serde_json::to_value(&structure)?;
        std::fs::write(&cache_path, serde_json::to_vec(&value)?)?;
        // 旧版本结构缓存不再被读取，写入新版本后顺手删掉，避免占空间。
        for version in 1..structure::STRUCTURE_VERSION {
            let _ = std::fs::remove_file(
                self.structure_dir.join(format!("{track_id}.s{version}.json")),
            );
        }
        Ok(value)
    }

    async fn ensure_audio_file(
        &self,
        track_id: i64,
        source: &AudioSource,
        control: &analysis::AnalysisControl,
    ) -> Result<AudioFile> {
        if let Some(path) = source.path.as_ref().filter(|path| path.is_file()) {
            return Ok(AudioFile {
                path: path.clone(),
                temporary: false,
            });
        }
        self.download_audio_file(track_id, &source.url, None, control).await
    }

    pub(crate) async fn download_audio_file(
        &self,
        track_id: i64,
        url: &str,
        output: Option<PathBuf>,
        control: &analysis::AnalysisControl,
    ) -> Result<AudioFile> {
        if url.trim().is_empty() {
            return Err(anyhow!("missing audio source for track {track_id}"));
        }

        control.check("download start")?;
        let response = await_cancellable(
            control,
            "download request",
            self.client.get(url).send(),
        )
        .await
            .with_context(|| format!("download audio {url}"))?
            .error_for_status()
            .with_context(|| format!("download audio status {url}"))?;
        let temporary = output.is_none();
        let path = output.unwrap_or_else(|| {
            let content_type = response
                .headers()
                .get(reqwest::header::CONTENT_TYPE)
                .and_then(|v| v.to_str().ok());
            let ext = infer_ext_from_url(url)
                .or_else(|| content_type.and_then(ext_from_content_type))
                .unwrap_or_else(|| "bin".to_string());
            static NEXT_TMP: AtomicU64 = AtomicU64::new(0);
            self.tmp_dir.join(format!(
                "{track_id}-{}.{ext}",
                NEXT_TMP.fetch_add(1, Ordering::Relaxed)
            ))
        });
        let mut file = tokio::fs::OpenOptions::new()
            .write(true)
            .create(temporary)
            .truncate(temporary)
            .create_new(!temporary)
            .open(&path)
            .await
            .with_context(|| format!("create audio file {}", path.display()))?;
        // Never remove an existing destination if the exclusive open failed.
        let mut audio = AudioFile { path, temporary: true };
        write_response_to_file(response, &mut file, &audio.path, control).await?;
        audio.temporary = temporary;
        Ok(audio)
    }

    fn read_features(&self, track_id: i64) -> Result<Option<analysis::Acoustics>> {
        let path = self
            .feature_dir
            .join(format!("{track_id}.{FEATURE_CACHE_VERSION}.json"));
        if !path.exists() {
            return Ok(None);
        }
        let raw = std::fs::read_to_string(path)?;
        Ok(Some(serde_json::from_str(&raw)?))
    }

    fn write_features(&self, track_id: i64, features: &analysis::Acoustics) -> Result<()> {
        let path = self
            .feature_dir
            .join(format!("{track_id}.{FEATURE_CACHE_VERSION}.json"));
        std::fs::write(path, serde_json::to_vec_pretty(features)?)?;
        Ok(())
    }
}

fn ensure_distinct_window_output(input: &Path, output: &Path) -> Result<()> {
    if !output.try_exists()? {
        return Ok(());
    }
    if !output.is_file() || input.canonicalize()? == output.canonicalize()? {
        return Err(anyhow!("window output must be a separate file"));
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        let source = input.metadata()?;
        let target = output.metadata()?;
        if source.dev() == target.dev() && source.ino() == target.ino() {
            return Err(anyhow!("window output cannot replace input"));
        }
    }
    Ok(())
}

fn clear_files(dir: &std::path::Path) -> std::io::Result<()> {
    use std::io::ErrorKind;

    let entries = match std::fs::read_dir(dir) {
        Ok(entries) => entries,
        Err(error) if error.kind() == ErrorKind::NotFound => return Ok(()),
        Err(error) => return Err(error),
    };
    let mut first_error = None;
    for entry in entries {
        let result = entry.and_then(|entry| {
            let path = entry.path();
            if path.metadata()?.is_file() {
                std::fs::remove_file(path)?;
            }
            Ok(())
        });
        if let Err(error) = result {
            if error.kind() != ErrorKind::NotFound && first_error.is_none() {
                first_error = Some(error);
            }
        }
    }
    first_error.map_or(Ok(()), Err)
}

/// 渲染片段只服务近期几次切歌，按修改时间保留最新的若干个（wav + json 成对删除）。
fn prune_renders(dir: &PathBuf, keep: usize) {
    let Ok(entries) = std::fs::read_dir(dir) else { return };
    let mut wavs: Vec<(PathBuf, std::time::SystemTime)> = entries
        .flatten()
        .filter_map(|e| {
            let path = e.path();
            (path.extension().and_then(|x| x.to_str()) == Some("wav"))
                .then(|| e.metadata().ok()?.modified().ok().map(|m| (path, m)))
                .flatten()
        })
        .collect();
    wavs.sort_by(|a, b| b.1.cmp(&a.1));
    for (path, _) in wavs.into_iter().skip(keep) {
        let _ = std::fs::remove_file(&path);
        let _ = std::fs::remove_file(path.with_extension("json"));
    }
}

async fn write_response_to_file(
    mut response: reqwest::Response,
    file: &mut tokio::fs::File,
    path: &PathBuf,
    control: &analysis::AnalysisControl,
) -> Result<()> {
    loop {
        let Some(chunk) = await_cancellable(control, "download body", response.chunk())
            .await
            .context("read audio response chunk")?
        else {
            break;
        };
        await_cancellable(control, "download write", file.write_all(&chunk))
            .await
            .with_context(|| format!("write audio file {}", path.display()))?;
    }
    await_cancellable(control, "download flush", file.flush())
        .await
        .with_context(|| format!("flush audio file {}", path.display()))?;
    Ok(())
}

async fn await_cancellable<T, E: Into<anyhow::Error>>(
    control: &analysis::AnalysisControl,
    stage: &str,
    future: impl Future<Output = std::result::Result<T, E>>,
) -> Result<T> {
    tokio::select! {
        value = future => {
            control.check(stage)?;
            value.map_err(Into::into)
        }
        _ = wait_for_stop(control) => Err(anyhow!("audio feature analysis cancelled during {stage}")),
    }
}

async fn wait_for_stop(control: &analysis::AnalysisControl) {
    while !control.is_cancelled() {
        tokio::time::sleep(Duration::from_millis(25)).await;
    }
}

fn infer_ext_from_url(url: &str) -> Option<String> {
    let path_part = url.split(['?', '#']).next().unwrap_or(url);
    let last = path_part.rsplit('/').next().unwrap_or("");
    let dot = last.rfind('.')?;
    let ext = last[dot + 1..].to_ascii_lowercase();
    matches!(ext.as_str(), "mp3" | "flac" | "m4a" | "aac" | "ogg" | "wav").then_some(ext)
}

fn ext_from_content_type(ct: &str) -> Option<String> {
    let main = ct
        .split(';')
        .next()
        .unwrap_or(ct)
        .trim()
        .to_ascii_lowercase();
    match main.as_str() {
        "audio/mpeg" => Some("mp3".into()),
        "audio/flac" | "audio/x-flac" => Some("flac".into()),
        "audio/mp4" | "audio/m4a" | "audio/x-m4a" => Some("m4a".into()),
        "audio/aac" => Some("aac".into()),
        "audio/ogg" => Some("ogg".into()),
        "audio/wav" | "audio/x-wav" => Some("wav".into()),
        _ => None,
    }
}
