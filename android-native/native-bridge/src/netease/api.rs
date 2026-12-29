//! 每个我们用到的 weapi 端点一个函数，返回强类型。
//!
//! 二维码登录的流程：
//!   1) qr_unikey()                -> 拿到 unikey
//!   2) 前端画二维码，内容是 `https://music.163.com/login?codekey=<unikey>`
//!   3) qr_check(unikey) 每 2 秒调一次：
//!        800 = key 过期，重新 unikey
//!        801 = 等待扫码
//!        802 = 已扫码，等手机上点"确认登录"
//!        803 = 确认完成，此时 reqwest 的 cookie jar 里已经自动装上 MUSIC_U + __csrf 等

use std::collections::{HashMap, HashSet};

use anyhow::{anyhow, Result};
use serde_json::json;

use super::client::NeteaseClient;
use super::models::*;

#[derive(Default)]
struct CloudHydrationResult {
    tracks: Vec<TrackInfo>,
    returned_count: usize,
    pages: usize,
    error: Option<String>,
}

impl NeteaseClient {
    pub async fn qr_unikey(&self) -> Result<String> {
        let resp: QrUnikeyResp = self
            .weapi("login/qrcode/unikey", json!({ "type": 1 }))
            .await?;
        if resp.code != 200 {
            return Err(anyhow!("qr_unikey code={}", resp.code));
        }
        resp.unikey
            .ok_or_else(|| anyhow!("qr_unikey missing unikey"))
    }

    pub async fn qr_check(&self, key: &str) -> Result<QrCheckResp> {
        let resp: QrCheckResp = self
            .weapi(
                "login/qrcode/client/login",
                json!({ "type": 1, "key": key }),
            )
            .await?;
        // 登录确认成功那一刻，MUSIC_U / __csrf 已经落到 cookie jar 里。
        // 立即 persist，否则用户重启 app 又得重扫一次。
        if resp.code == 803 {
            if let Err(e) = self.persist() {
                eprintln!("[netease] cookie persist failed: {e:#}");
            }
        }
        Ok(resp)
    }

    /// 给手机号发短信验证码。
    /// `ctcode` 是国家区号，默认 86（中国大陆）。
    /// 后端常见返回码：200 = 已发送 / 400 = 参数错误 / 503 = 频繁触发风控。
    pub async fn captcha_sent(&self, phone: &str, ctcode: i32) -> Result<CaptchaResp> {
        let resp: CaptchaResp = self
            .weapi_login(
                "sms/captcha/sent",
                json!({
                    "ctcode": ctcode.to_string(),
                    "cellphone": phone,
                    "secrete": "music_middleuser_pclogin",
                }),
            )
            .await?;
        Ok(resp)
    }

    /// 显式校验短信验证码；验证码登录由 login/cellphone 自行校验，不重复请求。
    pub async fn captcha_verify(
        &self,
        phone: &str,
        captcha: &str,
        ctcode: i32,
    ) -> Result<CaptchaResp> {
        let resp: CaptchaResp = self
            .weapi_login(
                "sms/captcha/verify",
                json!({ "ctcode": ctcode.to_string(), "cellphone": phone, "captcha": captcha }),
            )
            .await?;
        Ok(resp)
    }

    /// 验证码登录。成功后 cookie jar 里就有 MUSIC_U + __csrf，立即 persist 落盘
    /// —— 跟 qr_check 803 一个套路，下次启动直接已登录。
    pub async fn login_cellphone(
        &self,
        phone: &str,
        captcha: &str,
        ctcode: i32,
    ) -> Result<CellphoneLoginResp> {
        // music.163.com's captcha-login uses /api/login/cellphone; its password
        // login uses /api/w/login/cellphone. Keep the SMS flow and cookie jar intact.
        let resp: CellphoneLoginResp = self
            .weapi_login(
                "login/cellphone",
                json!({
                    "phone": phone,
                    "countrycode": ctcode.to_string(),
                    "captcha": captcha,
                    "rememberLogin": true,
                }),
            )
            .await?;
        if resp.code == 200 {
            if let Err(e) = self.persist() {
                eprintln!("[netease] cookie persist failed: {e:#}");
            }
        }
        Ok(resp)
    }

    pub async fn account(&self) -> Result<Option<UserProfile>> {
        let resp: AccountGetResp = self.weapi("w/nuser/account/get", json!({})).await?;
        if resp.code != 200 {
            return Err(anyhow!("account code={}", resp.code));
        }
        Ok(resp.profile)
    }

    pub async fn music_subscription(&self, user_id: i64) -> Option<bool> {
        // Contract: Music163Api-Go api/vipInfo.go and types/vipInfo.go.
        let response: serde_json::Value = tokio::time::timeout(
            std::time::Duration::from_secs(3),
            self.eapi("music-vip-membership/client/vip/info", json!({})),
        )
        .await
        .ok()?
        .ok()?;
        if response.get("code")?.as_i64()? != 200 {
            return None;
        }
        let data = response.get("data")?;
        if data.get("userId")?.as_i64()? != user_id {
            return None;
        }
        let now = data.get("now")?.as_i64()?;
        if now <= 0 {
            return None;
        }
        let expirations = ["associator", "musicPackage"].map(|key| {
            data.get(key)?
                .get("expireTime")?
                .as_i64()
                .filter(|value| *value >= 0)
        });
        if expirations.iter().flatten().any(|expiry| *expiry > now) {
            Some(true)
        } else if expirations.iter().all(Option::is_some) {
            Some(false)
        } else {
            None
        }
    }

    pub async fn user_playlists(&self, uid: i64, limit: i64) -> Result<Vec<PlaylistInfo>> {
        let resp: UserPlaylistsResp = self
            .weapi(
                "user/playlist",
                json!({ "uid": uid, "limit": limit, "offset": 0 }),
            )
            .await?;
        if resp.code != 200 {
            return Err(anyhow!("user_playlists code={}", resp.code));
        }
        Ok(resp.playlist)
    }

    /// Android library consumers need the entire directory, not the first request-sized page.
    pub async fn user_playlists_complete(&self, uid: i64, page_size: i64) -> Result<Vec<PlaylistInfo>> {
        let page_size = page_size.clamp(1, 1000);
        let mut offset = 0;
        let mut playlists = Vec::new();
        let mut seen = HashSet::new();
        loop {
            let resp: UserPlaylistsResp = self
                .weapi("user/playlist", json!({ "uid": uid, "limit": page_size, "offset": offset }))
                .await?;
            if resp.code != 200 {
                return Err(anyhow!("user_playlists code={}", resp.code));
            }
            let count = resp.playlist.len();
            let more = resp.more.unwrap_or(count >= page_size as usize);
            let before = playlists.len();
            playlists.extend(resp.playlist.into_iter().filter(|playlist| seen.insert(playlist.id)));
            if (count > 0 && playlists.len() == before) || (more && count == 0) {
                return Err(anyhow!("user_playlists pagination made no progress"));
            }
            if !more {
                return Ok(playlists);
            }
            offset += count as i64;
        }
    }

    pub async fn playlist_detail(&self, id: i64) -> Result<PlaylistDetail> {
        let (playlist, source, fallback_error) = self.playlist_detail_payload(id).await?;
        self.hydrate_playlist_tracks(playlist, source, fallback_error)
            .await
    }

    /// Heart membership only needs the complete ID list, not hydrated song metadata.
    pub async fn playlist_track_ids(&self, id: i64) -> Result<Vec<i64>> {
        let (playlist, _, _) = self.playlist_detail_payload(id).await?;
        let expected = playlist.track_count.max(0) as usize;
        if !playlist.track_ids.is_empty() && playlist.track_ids.len() >= expected {
            return Ok(playlist.track_ids);
        }
        if playlist.tracks.len() >= expected {
            return Ok(playlist.tracks.into_iter().map(|track| track.id).collect());
        }
        Err(anyhow!(
            "playlist_track_ids incomplete: expected={expected} actual={}",
            playlist.track_ids.len()
        ))
    }

    async fn playlist_detail_payload(
        &self,
        id: i64,
    ) -> Result<(PlaylistDetail, &'static str, Option<String>)> {
        let mut fallback_error = None;
        let (resp, source): (PlaylistDetailResp, &'static str) = match self
            .linuxapi::<PlaylistDetailResp>(
                "v3/playlist/detail",
                json!({ "id": id, "n": 100000, "s": 8 }),
            )
            .await
        {
            Ok(resp) if resp.code == 200 => (resp, "linuxapi_v3"),
            Ok(resp) => {
                fallback_error = Some(compact_error(format!("linuxapi_v3 code={}", resp.code)));
                let fallback: PlaylistDetailResp = self
                    .weapi("v6/playlist/detail", json!({ "id": id, "n": 100000 }))
                    .await?;
                if fallback.code != 200 {
                    return Err(anyhow!("playlist_detail fallback code={}", fallback.code));
                }
                (fallback, "weapi_v6")
            }
            Err(e) => {
                fallback_error = Some(compact_error(format!("{e:#}")));
                let fallback: PlaylistDetailResp = self
                    .weapi("v6/playlist/detail", json!({ "id": id, "n": 100000 }))
                    .await?;
                if fallback.code != 200 {
                    return Err(anyhow!("playlist_detail fallback code={}", fallback.code));
                }
                (fallback, "weapi_v6")
            }
        };
        Ok((resp.playlist, source, fallback_error))
    }

    async fn hydrate_playlist_tracks(
        &self,
        mut playlist: PlaylistDetail,
        source: &'static str,
        fallback_error: Option<String>,
    ) -> Result<PlaylistDetail> {
        let mut diagnostics = PlaylistHydrationDiagnostics {
            playlist_detail_source: source.to_string(),
            playlist_detail_fallback_error: fallback_error.unwrap_or_default(),
            original_tracks_count: playlist.tracks.len(),
            track_ids_count: playlist.track_ids.len(),
            ..Default::default()
        };
        if playlist.track_ids.is_empty() || playlist.tracks.len() >= playlist.track_ids.len() {
            diagnostics.final_tracks_count = playlist.tracks.len();
            playlist.hydration_diagnostics = diagnostics;
            return Ok(playlist);
        }

        let mut by_id = TrackInfo::by_id(&playlist.tracks);
        let missing_ids = playlist
            .track_ids
            .iter()
            .copied()
            .filter(|id| !by_id.contains_key(id))
            .collect::<Vec<_>>();
        diagnostics.song_detail_requested = missing_ids.len();

        let song_detail_tracks = self.song_detail_best_effort(&missing_ids).await;
        diagnostics.song_detail_resolved = song_detail_tracks.len();
        for track in song_detail_tracks {
            by_id.insert(track.id, track);
        }

        let still_missing = playlist
            .track_ids
            .iter()
            .copied()
            .filter(|id| !by_id.contains_key(id))
            .collect::<Vec<_>>();
        if !still_missing.is_empty() {
            diagnostics.cloud_by_ids_requested = still_missing.len();
            let cloud_result = self.cloud_tracks_by_ids_best_effort(&still_missing).await;
            diagnostics.cloud_by_ids_returned = cloud_result.returned_count;
            diagnostics.cloud_by_ids_resolved = cloud_result.tracks.len();
            diagnostics.cloud_by_ids_error = cloud_result.error.unwrap_or_default();
            for track in cloud_result.tracks {
                by_id.insert(track.id, track);
            }
        }

        let still_missing = playlist
            .track_ids
            .iter()
            .copied()
            .filter(|id| !by_id.contains_key(id))
            .collect::<Vec<_>>();
        if !still_missing.is_empty() {
            diagnostics.cloud_scan_requested = still_missing.len();
            let cloud_result = self.cloud_tracks_best_effort(&still_missing).await;
            diagnostics.cloud_scan_pages = cloud_result.pages;
            diagnostics.cloud_scan_returned = cloud_result.returned_count;
            diagnostics.cloud_scan_resolved = cloud_result.tracks.len();
            diagnostics.cloud_scan_error = cloud_result.error.unwrap_or_default();
            for track in cloud_result.tracks {
                by_id.insert(track.id, track);
            }
        }

        let ordered = playlist
            .track_ids
            .iter()
            .filter_map(|id| by_id.get(id).cloned())
            .collect::<Vec<_>>();
        let final_missing = playlist
            .track_ids
            .iter()
            .copied()
            .filter(|id| !by_id.contains_key(id))
            .collect::<Vec<_>>();
        diagnostics.final_tracks_count = ordered.len();
        diagnostics.missing_after_hydration = final_missing.len();
        diagnostics.missing_id_sample = final_missing.into_iter().take(16).collect();
        if !ordered.is_empty() {
            playlist.tracks = ordered;
        }
        playlist.hydration_diagnostics = diagnostics;
        Ok(playlist)
    }

    async fn song_detail_best_effort(&self, ids: &[i64]) -> Vec<TrackInfo> {
        let mut out = Vec::new();
        let mut pending = ids.to_vec();
        for chunk_size in [200usize, 50, 10, 1] {
            if pending.is_empty() {
                break;
            }
            let mut still_missing = Vec::new();
            let mut chunks = pending.chunks(chunk_size);
            while let Some(first) = chunks.next() {
                let second = if cfg!(target_os = "android") { chunks.next() } else { None };
                let third = if cfg!(target_os = "android") { chunks.next() } else { None };
                let fourth = if cfg!(target_os = "android") { chunks.next() } else { None };
                // Chunks within one retry stage are independent. Keep result handling in input
                // order so retries and the final playlist order retain their existing semantics.
                let (first_result, second_result, third_result, fourth_result) = tokio::join!(
                    self.song_detail(first),
                    async {
                        match second {
                            Some(chunk) => Some(self.song_detail(chunk).await),
                            None => None,
                        }
                    },
                    async {
                        match third {
                            Some(chunk) => Some(self.song_detail(chunk).await),
                            None => None,
                        }
                    },
                    async {
                        match fourth {
                            Some(chunk) => Some(self.song_detail(chunk).await),
                            None => None,
                        }
                    },
                );
                for (chunk, result) in [
                    (Some(first), Some(first_result)),
                    (second, second_result),
                    (third, third_result),
                    (fourth, fourth_result),
                ] {
                    let (Some(chunk), Some(result)) = (chunk, result) else { continue };
                    match result {
                        Ok(tracks) => {
                            let returned_ids =
                                tracks.iter().map(|track| track.id).collect::<HashSet<_>>();
                            out.extend(tracks);
                            for id in chunk {
                                if !returned_ids.contains(id) {
                                    still_missing.push(*id);
                                }
                            }
                        }
                        Err(e) => {
                            eprintln!(
                                "[netease] song_detail chunk failed: size={} first_id={:?}: {e:#}",
                                chunk.len(),
                                chunk.first(),
                            );
                            still_missing.extend_from_slice(chunk);
                        }
                    }
                }
            }
            pending = still_missing;
        }
        out
    }

    async fn cloud_tracks_by_ids_best_effort(&self, ids: &[i64]) -> CloudHydrationResult {
        let needed = ids.iter().copied().collect::<HashSet<_>>();
        let mut found = HashSet::new();
        let mut result = CloudHydrationResult::default();

        for chunk in ids.chunks(100) {
            let page = match self.user_cloud_tracks_by_ids(chunk).await {
                Ok(page) => page,
                Err(e) => {
                    result.error = Some(compact_error(format!("{e:#}")));
                    eprintln!(
                        "[netease] user_cloud_byids failed: size={} first_id={:?}: {e:#}",
                        chunk.len(),
                        chunk.first(),
                    );
                    continue;
                }
            };
            result.pages += 1;
            result.returned_count += page.data.len();
            for item in page.data {
                for (candidate_id, track) in item.into_track_candidates() {
                    if needed.contains(&candidate_id) && found.insert(candidate_id) {
                        result.tracks.push(track);
                    }
                }
            }
            if found.len() >= needed.len() {
                break;
            }
        }

        result
    }

    async fn cloud_tracks_best_effort(&self, ids: &[i64]) -> CloudHydrationResult {
        let needed = ids.iter().copied().collect::<HashSet<_>>();
        let mut found = HashSet::new();
        let mut result = CloudHydrationResult::default();
        let limit = 200i64;
        let mut offset = 0i64;

        // The cloud library is private-user scoped and can be large. Page gently and stop
        // once all missing playlist ids are found.
        for _ in 0..25 {
            let page = match self.user_cloud_tracks_page(limit, offset).await {
                Ok(page) => page,
                Err(e) => {
                    result.error = Some(compact_error(format!("{e:#}")));
                    eprintln!("[netease] user_cloud page failed offset={offset}: {e:#}");
                    break;
                }
            };
            let has_more = page.has_more
                || page
                    .count
                    .map(|count| offset + (page.data.len() as i64) < count)
                    .unwrap_or(false);
            let page_len = page.data.len();
            result.pages += 1;
            result.returned_count += page_len;
            for item in page.data {
                for (candidate_id, track) in item.into_track_candidates() {
                    if needed.contains(&candidate_id) && found.insert(candidate_id) {
                        result.tracks.push(track);
                    }
                }
            }
            if found.len() >= needed.len() || !has_more || page_len == 0 {
                break;
            }
            offset += limit;
        }

        result
    }

    /// 拉用户云盘里全部歌曲，去重 + 保留 NetEase 返回顺序（一般是 上传时间倒序）。
    /// 给"我的网盘"歌单页用：和正常歌单一样喂给 PipoRepository.tracksForPlaylist。
    pub async fn user_cloud_all_tracks(&self) -> Result<Vec<TrackInfo>> {
        let limit = 200i64;
        let mut offset = 0i64;
        let mut out = Vec::<TrackInfo>::new();
        let mut seen = HashSet::<i64>::new();
        for _ in 0..50 {
            let page = self.user_cloud_tracks_page(limit, offset).await?;
            let has_more = page.has_more
                || page
                    .count
                    .map(|count| offset + (page.data.len() as i64) < count)
                    .unwrap_or(false);
            let page_len = page.data.len();
            for item in page.data {
                if let Some((id, track)) = item.into_primary_track() {
                    if seen.insert(id) {
                        out.push(track);
                    }
                }
            }
            if !has_more || page_len == 0 {
                break;
            }
            offset += limit;
        }
        self.hydrate_cloud_artwork(&mut out).await;
        Ok(out)
    }

    /// `v1/cloud/get` 的 `simpleSong` 不带 `al.picUrl`，纯用户上传更是连 `al` 都没有，
    /// 所以云盘列表里 tracks 的封面恒为空（cover-flow 那张磁贴拿不到图）。这里对匹配到
    /// 官方库的曲目用 `song/detail` 批量补 album（含 picUrl）——和歌单 hydration 复用同一
    /// 条 best-effort 路径。补不到的（真·纯上传，库里无匹配）维持无封面，播放时仍可由
    /// 文件内嵌封面兜底，不受影响。
    async fn hydrate_cloud_artwork(&self, tracks: &mut [TrackInfo]) {
        let missing_ids = tracks
            .iter()
            .filter(|t| {
                t.album
                    .as_ref()
                    .and_then(|a| a.pic_url.as_deref())
                    .map_or(true, str::is_empty)
            })
            .map(|t| t.id)
            .filter(|id| *id != 0)
            .collect::<Vec<_>>();
        if missing_ids.is_empty() {
            return;
        }
        let detail_albums = self
            .song_detail_best_effort(&missing_ids)
            .await
            .into_iter()
            .filter_map(|t| {
                let id = t.id;
                t.album
                    .filter(|a| a.pic_url.as_deref().map_or(false, |u| !u.is_empty()))
                    .map(|a| (id, a))
            })
            .collect::<HashMap<i64, AlbumShort>>();
        if detail_albums.is_empty() {
            return;
        }
        let mut hydrated = 0usize;
        for track in tracks.iter_mut() {
            let has_art = track
                .album
                .as_ref()
                .and_then(|a| a.pic_url.as_deref())
                .map_or(false, |u| !u.is_empty());
            if has_art {
                continue;
            }
            if let Some(album) = detail_albums.get(&track.id) {
                track.album = Some(album.clone());
                hydrated += 1;
            }
        }
        eprintln!(
            "[netease] cloud artwork hydrated {hydrated}/{} via song_detail",
            missing_ids.len()
        );
    }

    async fn user_cloud_tracks_page(&self, limit: i64, offset: i64) -> Result<UserCloudResp> {
        let resp: UserCloudResp = self
            .weapi(
                "v1/cloud/get",
                json!({
                    "limit": limit,
                    "offset": offset,
                }),
            )
            .await?;
        let code = resp.code_or_ok();
        if code != 200 {
            return Err(anyhow!("user_cloud code={}", code));
        }
        Ok(resp)
    }

    async fn user_cloud_tracks_by_ids(&self, ids: &[i64]) -> Result<UserCloudResp> {
        let song_ids = ids.iter().map(ToString::to_string).collect::<Vec<_>>();
        let resp: UserCloudResp = self
            .weapi(
                "v1/cloud/get/byids",
                json!({
                    "songIds": song_ids,
                }),
            )
            .await?;
        let code = resp.code_or_ok();
        if code != 200 {
            return Err(anyhow!("user_cloud_byids code={}", code));
        }
        Ok(resp)
    }

    pub async fn song_detail(&self, ids: &[i64]) -> Result<Vec<TrackInfo>> {
        if ids.is_empty() {
            return Ok(Vec::new());
        }
        let c = ids.iter().map(|id| json!({ "id": id })).collect::<Vec<_>>();
        let resp: SongDetailResp = self
            .weapi(
                "v3/song/detail",
                json!({
                    "c": serde_json::to_string(&c)?,
                    "ids": serde_json::to_string(ids)?,
                }),
            )
            .await?;
        if resp.code != 200 {
            return Err(anyhow!("song_detail code={}", resp.code));
        }
        Ok(resp.songs)
    }

    /// 拿歌曲直链。`level` 可取 "standard" / "higher" / "exhigh" / "lossless" / "hires" /
    /// "jyeffect"（高清环绕声）/ "sky"（沉浸环绕声）/ "jymaster"（超清母带）/ "dolby"（杜比全景声）。
    /// VIP 级别由当前 cookie 决定；超出权限或歌曲没有该版本时服务端自动降档，
    /// 实际档位看返回的 `level`。
    pub async fn song_urls(&self, ids: &[i64], level: &str) -> Result<Vec<SongUrl>> {
        // 无损及以上档位按官方客户端惯例声明 flac 容器；mp3 档位维持原值不动。
        let encode_type = match level {
            "lossless" | "hires" | "jyeffect" | "sky" | "jymaster" | "dolby" => "flac",
            _ => "mp3",
        };
        let mut body = json!({
            "ids": ids,
            "level": level,
            "encodeType": encode_type,
        });
        if level == "sky" {
            // 沉浸环绕声需要声明 5.1 重混类型，否则服务端按普通档位处理。
            body["immerseType"] = json!("c51");
        }
        let resp: SongUrlResp = self
            .weapi("song/enhance/player/url/v1", body)
            .await?;
        if resp.code != 200 {
            return Err(anyhow!("song_urls code={}", resp.code));
        }
        Ok(resp.data)
    }

    /// 拿一首歌的歌词。
    ///
    /// weapi `song/lyric` 的惯用参数：`lv=-1 kv=-1 tv=-1` 告诉后端"我全要，不分页"。
    /// 返回的 `lrc.lyric` / `tlyric.lyric` 是原生 LRC 文本（含 `[mm:ss.xx]` 时间戳），
    /// 前端自己解析、按 positionSec 高亮对应行，不在 Rust 侧搞时轴对齐 ——
    /// 一是省带宽，二是 TS 侧和 audio.currentTime 同帧做对齐更稳。
    /// 关键词搜索单曲。Phase B 库外推荐用 ——
    /// AI 出关键词 / 艺人 → 这里搜回真实可播的 TrackInfo 候选池，
    /// 再让 AI re-rank 选最贴口味的，避免幻觉推荐拉空。
    ///
    /// type=1（单曲），返回 result.songs。
    pub async fn search_tracks(&self, query: &str, limit: i64) -> Result<Vec<TrackInfo>> {
        let resp: CloudSearchResp = self
            .weapi(
                "cloudsearch/get/web",
                json!({
                    "s": query,
                    "type": 1,
                    "limit": limit,
                    "offset": 0,
                }),
            )
            .await?;
        if resp.code != 200 {
            return Err(anyhow!("search_tracks code={}", resp.code));
        }
        Ok(resp.result.map(|r| r.songs).unwrap_or_default())
    }

    pub async fn song_lyric(&self, id: i64) -> Result<LyricData> {
        // yv: -1 → 拉逐字（karaoke）。网易云对收录较好的歌会返回 yrc 字段；
        // 没有就照常返回（lrc 兜底，前端用插值假逐字）。
        let resp: LyricResp = self
            .weapi(
                "song/lyric",
                json!({
                    "id": id,
                    "lv": -1,
                    "kv": -1,
                    "tv": -1,
                    "yv": -1,
                }),
            )
            .await?;
        if resp.code != 200 {
            return Err(anyhow!("song_lyric code={}", resp.code));
        }
        Ok(LyricData {
            lyric: resp.lrc.and_then(|l| l.lyric).filter(|s| !s.is_empty()),
            translation: resp.tlyric.and_then(|l| l.lyric).filter(|s| !s.is_empty()),
            yrc: resp.yrc.and_then(|l| l.lyric).filter(|s| !s.is_empty()),
            instrumental: resp.nolyric,
            uncollected: resp.uncollected,
        })
    }

    /// 拿云盘歌曲歌词。
    ///
    /// 云盘里随歌曲上传的同名 LRC 不走普通 `song/lyric`，只能用登录用户 + 云盘 songId
    /// 调 eapi `/api/cloud/lyric/get`。这个接口反过来也拿不到普通收录歌曲歌词。
    pub async fn cloud_lyric(&self, song_id: i64, user_id: i64) -> Result<LyricData> {
        let resp: LyricResp = self
            .eapi(
                "cloud/lyric/get",
                json!({
                    "songId": song_id,
                    "userId": user_id,
                    "lv": 0,
                    "kv": 0,
                    "tv": 0,
                }),
            )
            .await?;
        if resp.code != 200 {
            return Err(anyhow!("cloud_lyric code={}", resp.code));
        }
        Ok(LyricData {
            lyric: resp.lrc.and_then(|l| l.lyric).filter(|s| !s.is_empty()),
            translation: resp.tlyric.and_then(|l| l.lyric).filter(|s| !s.is_empty()),
            yrc: resp.yrc.and_then(|l| l.lyric).filter(|s| !s.is_empty()),
            instrumental: resp.nolyric,
            uncollected: resp.uncollected,
        })
    }

    /// 收藏 / 取消收藏单曲 —— 写到用户的"我喜欢的音乐"红心歌单。
    /// weapi: radio/like，参数 trackId + like(bool) + time(秒，一般 25)。
    pub async fn like_song(&self, id: i64, like: bool) -> Result<bool> {
        let resp: SimpleCodeResp = self
            .weapi(
                "radio/like",
                json!({
                    "alg": "itembased",
                    "trackId": id,
                    "like": like,
                    "time": 25,
                }),
            )
            .await?;
        if resp.code != 200 {
            return Err(anyhow!(
                "like_song code={} msg={:?}",
                resp.code,
                resp.message
            ));
        }
        Ok(true)
    }

    /// 创建普通歌单，返回服务端生成的歌单 id。
    pub async fn playlist_create(&self, name: &str) -> Result<i64> {
        let clean_name = name.trim();
        if clean_name.is_empty() {
            return Err(anyhow!("playlist_create: name must not be empty"));
        }
        let resp: PlaylistCreateResp = self
            .weapi(
                "playlist/create",
                json!({
                    "name": clean_name,
                    "privacy": "0",
                    "type": "NORMAL",
                }),
            )
            .await?;
        if resp.code != 200 {
            return Err(anyhow!(
                "playlist_create code={} msg={:?}",
                resp.code,
                resp.message
            ));
        }
        resp.playlist
            .map(|playlist| playlist.id)
            .or(resp.id)
            .filter(|id| *id > 0)
            .ok_or_else(|| anyhow!("playlist_create missing playlist id"))
    }

    /// 歌单加 / 删歌 —— op = "add" | "del"。
    /// weapi: playlist/manipulate/tracks，trackIds 必须是 JSON 字符串形式（网易服务端要求）。
    /// code 200 = 成功；code 502 = "已存在 / 不存在" 算无需操作也当 ok 不抛错。
    pub async fn playlist_modify_tracks(
        &self,
        playlist_id: i64,
        op: &str,
        track_ids: &[i64],
    ) -> Result<bool> {
        if op != "add" && op != "del" {
            return Err(anyhow!(
                "playlist_modify_tracks: op must be add/del, got {op}"
            ));
        }
        let ids_json = serde_json::to_string(track_ids)?;
        let resp: SimpleCodeResp = self
            .weapi(
                "playlist/manipulate/tracks",
                json!({
                    "op": op,
                    "pid": playlist_id,
                    "trackIds": ids_json,
                }),
            )
            .await?;
        if resp.code != 200 && resp.code != 502 {
            return Err(anyhow!(
                "playlist_modify_tracks op={op} pid={playlist_id} code={} msg={:?}",
                resp.code,
                resp.message
            ));
        }
        Ok(true)
    }
}

fn compact_error(message: String) -> String {
    const MAX_CHARS: usize = 240;
    let mut out = message.chars().take(MAX_CHARS).collect::<String>();
    if message.chars().count() > MAX_CHARS {
        out.push_str("...");
    }
    out
}
