use std::collections::{HashMap, HashSet};
use std::path::Path;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde::de::DeserializeOwned;

use crate::model::{
    Account, AccountAuth, ApiResp, CredentialDto, LxScript, LxStatus, Music, MusicRank, MvInfo,
    Page, PlayInfo, PlayList, QrCreate, QrPoll, SyncQueue, SyncSnapshot, UpdateInfo,
};
use crate::soda::Soda;
use crate::store::audio_cache_marker;

pub const DEFAULT_BASE_API: &str = "https://api.qyder.com";

/// 与 Android 客户端一致的接口签名
const SALT: &str = "QYMusicNativeSalt";
const CLIENT_VERSION: &str = "105";

/// 落雪测试用的样例关键字，三个平台共用。
const LX_TEST_KEYWORD: &str = "周杰伦";
/// 落雪测试每个平台取样的歌曲数。
pub const LX_TEST_SAMPLES: usize = 5;

/// 单个平台的落雪测试结果，供设置页在音源行右侧展示。
#[derive(Clone, Debug)]
pub struct LxTestItem {
    /// 平台标识：wy / qq / kg
    pub platform: String,
    /// 展示用平台名：网易云 / QQ / 酷狗
    pub label: String,
    /// 成功取到播放地址的歌曲数
    pub ok: usize,
    /// 实际参与测试的歌曲数（搜索无结果时为 0）
    pub total: usize,
    pub elapsed_ms: u64,
    /// 首个失败原因，全部成功时为空
    pub note: String,
    /// 本次测试中各脚本的命中次数：脚本 id → 成功解析的歌曲数
    pub hits: HashMap<String, usize>,
}

fn platform_label(source: &str) -> &'static str {
    match source {
        "qq" => "QQ",
        "kg" => "酷狗",
        _ => "网易云",
    }
}

pub struct Api {
    http: reqwest::Client,
    catalog_source: String,
    /// QY 账号登录凭证。同步请求带上它，服务端用来核对「这个同步会话属于当前登录的账号」
    account_token: std::sync::Arc<std::sync::Mutex<String>>,
    device_info: std::sync::Arc<std::sync::Mutex<(String, String)>>,
}

// 后台请求固定使用发起时的账号。切换账号不能改变正在发送的旧会话请求头。
impl Clone for Api {
    fn clone(&self) -> Self {
        Self {
            http: self.http.clone(),
            catalog_source: self.catalog_source.clone(),
            account_token: std::sync::Arc::new(std::sync::Mutex::new(self.account_token())),
            device_info: self.device_info.clone(),
        }
    }
}

impl Api {
    /// 登录成功 / 退出登录时更新
    pub fn set_account_token(&self, token: &str) {
        if let Ok(mut slot) = self.account_token.lock() {
            *slot = token.trim().to_string();
        }
    }

    pub fn account_token(&self) -> String {
        self.account_token
            .lock()
            .map(|slot| slot.clone())
            .unwrap_or_default()
    }

    pub fn set_device_info(&self, id: &str, name: &str) {
        if let Ok(mut info) = self.device_info.lock() {
            *info = (id.trim().to_string(), name.trim().to_string());
        }
    }

    fn apply_device_headers(&self, req: reqwest::RequestBuilder) -> reqwest::RequestBuilder {
        if let Ok(info) = self.device_info.lock() {
            req.header("X-Device-Id", &info.0)
                .header("X-Device-Name", &info.1)
                .header("X-Device-Platform", "windows")
        } else {
            req
        }
    }

    fn account_header(&self) -> Option<String> {
        let token = self.account_token();
        if token.is_empty() {
            None
        } else {
            Some(format!("Bearer {token}"))
        }
    }
}

fn now_ms() -> u128 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0)
}

fn base_api() -> String {
    std::env::var("QYMUSIC_API_BASE")
        .ok()
        .map(|value| value.trim().trim_end_matches('/').to_string())
        .filter(|value| !value.is_empty())
        .unwrap_or_else(|| DEFAULT_BASE_API.to_string())
}

fn params(pairs: &[(&str, &str)]) -> Vec<(String, String)> {
    pairs
        .iter()
        .map(|(k, v)| ((*k).to_string(), (*v).to_string()))
        .collect()
}

impl Api {
    pub fn new(catalog_source: &str) -> Self {
        let http = reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(15))
            .timeout(Duration::from_secs(180))
            .user_agent("QYMusicDesktop/0.1 (Windows)")
            .build()
            .unwrap_or_else(|_| reqwest::Client::new());
        Self {
            http,
            catalog_source: catalog_source.to_string(),
            account_token: std::sync::Arc::new(std::sync::Mutex::new(String::new())),
            device_info: std::sync::Arc::new(std::sync::Mutex::new((String::new(), String::new()))),
        }
    }

    /// 曲库相关接口跟随设置里的音源前缀：酷狗 /kg，QQ /qq
    fn catalog(&self, path: &str) -> String {
        match self.catalog_source.as_str() {
            "kg" => format!("/kg{path}"),
            "qq" => format!("/qq{path}"),
            _ => path.to_string(),
        }
    }

    fn sign(&self, rb: reqwest::RequestBuilder) -> reqwest::RequestBuilder {
        let timestamp = now_ms().to_string();
        let sign = format!(
            "{:x}",
            md5::compute(format!("{SALT}{timestamp}{CLIENT_VERSION}"))
        );
        self.apply_device_headers(
            rb.header("Sign", sign)
                .header("Timestamp", timestamp)
                .header("Version", CLIENT_VERSION),
        )
    }

    async fn get<T: DeserializeOwned>(
        &self,
        path: &str,
        query: Vec<(String, String)>,
    ) -> Result<T, String> {
        let url = format!("{}{path}", base_api());
        let mut req = self.http.get(&url);
        if !query.is_empty() {
            req = req.query(&query);
        }
        let resp = self
            .sign(req)
            .send()
            .await
            .map_err(|e| format!("网络错误：{e}"))?;
        let status = resp.status();
        let body = resp
            .text()
            .await
            .map_err(|e| format!("读取响应失败：{e}"))?;
        if !status.is_success() {
            return Err(format!(
                "服务器返回 {status}：{}",
                body.chars().take(120).collect::<String>()
            ));
        }
        let env: ApiResp<T> =
            serde_json::from_str(&body).map_err(|e| format!("数据解析失败：{e}"))?;
        if env.code != 200 {
            return Err(env
                .msg
                .filter(|m| !m.trim().is_empty())
                .unwrap_or_else(|| format!("接口错误（code={}）", env.code)));
        }
        env.data.ok_or_else(|| "接口返回为空".to_string())
    }

    async fn post_json<T: DeserializeOwned>(
        &self,
        path: &str,
        body: serde_json::Value,
    ) -> Result<T, String> {
        let url = format!("{}{path}", base_api());
        let resp = self
            .sign(self.http.post(&url).json(&body))
            .send()
            .await
            .map_err(|e| format!("网络错误：{e}"))?;
        let status = resp.status();
        let text = resp
            .text()
            .await
            .map_err(|e| format!("读取响应失败：{e}"))?;
        if !status.is_success() {
            return Err(format!(
                "服务器返回 {status}：{}",
                text.chars().take(120).collect::<String>()
            ));
        }
        let env: ApiResp<T> =
            serde_json::from_str(&text).map_err(|e| format!("数据解析失败：{e}"))?;
        if env.code != 200 {
            return Err(env
                .msg
                .filter(|m| !m.trim().is_empty())
                .unwrap_or_else(|| format!("接口错误（code={}）", env.code)));
        }
        env.data.ok_or_else(|| "接口返回为空".to_string())
    }

    async fn post_empty<T: DeserializeOwned>(&self, path: &str) -> Result<T, String> {
        let url = format!("{}{path}", base_api());
        let resp = self
            .sign(self.http.post(&url))
            .send()
            .await
            .map_err(|e| format!("网络错误：{e}"))?;
        let status = resp.status();
        let text = resp
            .text()
            .await
            .map_err(|e| format!("读取响应失败：{e}"))?;
        if !status.is_success() {
            return Err(format!(
                "服务器返回 {status}：{}",
                text.chars().take(120).collect::<String>()
            ));
        }
        let env: ApiResp<T> =
            serde_json::from_str(&text).map_err(|e| format!("数据解析失败：{e}"))?;
        if env.code != 200 {
            return Err(env
                .msg
                .filter(|m| !m.trim().is_empty())
                .unwrap_or_else(|| format!("接口错误（code={}）", env.code)));
        }
        env.data.ok_or_else(|| "接口返回为空".to_string())
    }

    // ------------------------------------------------------------------ 曲库

    pub async fn recommend_playlists(&self) -> Result<Page<PlayList>, String> {
        self.get(
            &self.catalog("/playlist/recommend"),
            params(&[("id", "rcm")]),
        )
        .await
    }

    pub async fn index_ranks(&self) -> Result<Vec<MusicRank>, String> {
        self.get(&self.catalog("/rank/index"), Vec::new()).await
    }

    pub async fn playlist_info(
        &self,
        source: &str,
        id: i64,
        page_no: i64,
        page_size: i64,
        soda_cookie: &str,
    ) -> Result<PlayList, String> {
        if source == "qs" {
            return Soda::new(soda_cookie)?
                .playlist_info(soda_cookie, id, page_no, page_size)
                .await;
        }
        let page_no = page_no.to_string();
        let page_size = page_size.to_string();
        let id = id.to_string();
        self.get(
            &self.catalog("/playlist/info"),
            params(&[
                ("pid", id.as_str()),
                ("pageNo", page_no.as_str()),
                ("pageSize", page_size.as_str()),
            ]),
        )
        .await
    }

    pub async fn rank_songs(
        &self,
        rank_id: i64,
        page_no: i64,
        page_size: i64,
    ) -> Result<MusicRank, String> {
        let rank_id = rank_id.to_string();
        let page_no = page_no.to_string();
        let page_size = page_size.to_string();
        self.get(
            &self.catalog("/rank/getMusicList"),
            params(&[
                ("rankId", rank_id.as_str()),
                ("pageNo", page_no.as_str()),
                ("pageSize", page_size.as_str()),
            ]),
        )
        .await
    }

    pub async fn search(
        &self,
        source: &str,
        keyword: &str,
        page_no: i64,
        page_size: i64,
    ) -> Result<Page<Music>, String> {
        let path = match source {
            "qq" => "/qq/search",
            "kg" => "/kg/search",
            "qs" => "/qs/search",
            _ => "/search/netease",
        };
        let page_no = page_no.to_string();
        let page_size = page_size.to_string();
        let mut page = self
            .get::<Page<Music>>(
                path,
                params(&[
                    ("keyword", keyword),
                    ("pageNo", page_no.as_str()),
                    ("pageSize", page_size.as_str()),
                ]),
            )
            .await?;
        for song in &mut page.data {
            if song.source.is_empty() {
                song.source = source.to_string();
            }
        }
        Ok(page)
    }

    /// 搜索结果的来源为 QQ/酷狗时，播放链接需要带上对应 Cookie
    pub async fn play_info(
        &self,
        music: &Music,
        bridge: &str,
        qq_cookie: &str,
        kugou_cookie: &str,
        soda_cookie: &str,
        native: bool,
        lx: bool,
    ) -> Result<PlayInfo, String> {
        let source = music.source_or_default().to_string();
        if source == "qs" {
            return Soda::new(soda_cookie)?.play_info(music, bridge).await;
        }
        let id = music.id.to_string();
        let duration = music.duration.max(0).to_string();
        let mut query = vec![
            ("id".to_string(), id),
            ("bridge".to_string(), bridge.to_string()),
            ("source".to_string(), source.clone()),
            ("sourceId".to_string(), music.source_id.clone()),
            ("name".to_string(), music.name.clone()),
            ("singer".to_string(), music.artist.clone()),
            ("album".to_string(), music.album.clone()),
            ("duration".to_string(), duration),
        ];
        if source == "qq" && !qq_cookie.is_empty() {
            query.push(("qqCookie".to_string(), qq_cookie.to_string()));
        }
        if source == "kg" && !kugou_cookie.is_empty() {
            query.push(("kgCookie".to_string(), kugou_cookie.to_string()));
        }
        // 播放音源顺序：官方 → 落雪 LX，关闭的来源让服务端跳过
        if !native {
            query.push(("native".to_string(), "0".to_string()));
        }
        if !lx {
            query.push(("lx".to_string(), "0".to_string()));
        }
        self.get("/play/info", query).await
    }

    pub async fn lyric(&self, music: &Music, soda_cookie: &str) -> Result<String, String> {
        let source = music.source_or_default();
        if source == "qs" {
            return Soda::new(soda_cookie)?.lyric(music).await;
        }
        let path = match source {
            "qq" => format!("/qq/lyric/{}", music.id),
            "kg" => format!("/kg/lyric/{}", music.id),
            _ => format!("/lyric/{}", music.id),
        };
        let mut query = Vec::new();
        if source == "qq" || source == "kg" {
            query.push(("sourceId".to_string(), music.source_id.clone()));
        }
        self.get(&path, query).await
    }

    pub async fn mv_info(
        &self,
        music: &Music,
        qq_cookie: &str,
        kg_cookie: &str,
    ) -> Result<MvInfo, String> {
        let source = music.source_or_default();
        let mut query = vec![
            ("source".to_string(), source.to_string()),
            ("musicId".to_string(), music.id.to_string()),
            ("sourceId".to_string(), music.source_id.clone()),
            ("mvId".to_string(), music.mv_id.clone()),
            ("name".to_string(), music.name.clone()),
            ("artist".to_string(), music.artist.clone()),
            ("cover".to_string(), music.cover().to_string()),
        ];
        if source == "qq" && !qq_cookie.is_empty() {
            query.push(("qqCookie".to_string(), qq_cookie.to_string()));
        }
        if source == "kg" && !kg_cookie.is_empty() {
            query.push(("kgCookie".to_string(), kg_cookie.to_string()));
        }
        self.get("/mv/info", query).await
    }

    /// 服务端更新清单同时包含 Android 与 Windows 信息；该接口不走签名。
    pub async fn latest_update(&self) -> Result<UpdateInfo, String> {
        let url = format!("{}/app/update.json", base_api());
        let resp = self
            .http
            .get(url)
            .send()
            .await
            .map_err(|e| format!("检查更新失败：{e}"))?;
        let status = resp.status();
        if !status.is_success() {
            return Err(format!("检查更新失败，HTTP {status}"));
        }
        resp.json::<UpdateInfo>()
            .await
            .map_err(|e| format!("更新信息格式错误：{e}"))
    }

    pub async fn download_update(
        &self,
        url: &str,
        dest: &Path,
        expected_md5: &str,
    ) -> Result<(), String> {
        use tokio::io::AsyncWriteExt;

        if let Some(parent) = dest.parent() {
            tokio::fs::create_dir_all(parent)
                .await
                .map_err(|e| format!("创建更新目录失败：{e}"))?;
        }
        let part = dest.with_extension("exe.part");
        let _ = tokio::fs::remove_file(&part).await;

        let result: Result<(), String> = async {
            let mut resp = self
                .http
                .get(url)
                .send()
                .await
                .map_err(|e| format!("下载更新失败：{e}"))?;
            let status = resp.status();
            if !status.is_success() {
                return Err(format!("下载更新失败，HTTP {status}"));
            }
            let mut file = tokio::fs::File::create(&part)
                .await
                .map_err(|e| format!("创建更新文件失败：{e}"))?;
            let mut written = 0u64;
            while let Some(chunk) = resp
                .chunk()
                .await
                .map_err(|e| format!("下载更新失败：{e}"))?
            {
                if chunk.is_empty() {
                    continue;
                }
                file.write_all(&chunk)
                    .await
                    .map_err(|e| format!("写入更新文件失败：{e}"))?;
                written += chunk.len() as u64;
            }
            file.flush()
                .await
                .map_err(|e| format!("写入更新文件失败：{e}"))?;
            if written < 1024 * 1024 {
                return Err("更新文件不完整".to_string());
            }
            if !expected_md5.trim().is_empty() {
                let bytes = tokio::fs::read(&part)
                    .await
                    .map_err(|e| format!("读取更新文件失败：{e}"))?;
                let actual = format!("{:x}", md5::compute(bytes));
                if !actual.eq_ignore_ascii_case(expected_md5.trim()) {
                    return Err("更新文件校验失败".to_string());
                }
            }
            tokio::fs::rename(&part, dest)
                .await
                .map_err(|e| format!("保存更新文件失败：{e}"))?;
            Ok(())
        }
        .await;

        if result.is_err() {
            let _ = tokio::fs::remove_file(&part).await;
        }
        result
    }

    /// 边下载边写盘：每收到一块就落盘并更新进度，播放器可以立刻从最终路径
    /// 读取已写入的部分。独立的 `.qypart` 标记用于下次启动时识别并清掉
    /// 进程中断后留下的未完成缓存。
    pub async fn download_streamed(
        &self,
        url: &str,
        dest: &Path,
        state: std::sync::Arc<crate::audio::DownloadState>,
    ) -> Result<(), String> {
        use std::sync::atomic::Ordering;
        if let Some(parent) = dest.parent() {
            tokio::fs::create_dir_all(parent)
                .await
                .map_err(|e| format!("创建目录失败：{e}"))?;
        }
        let marker = audio_cache_marker(dest);
        let _ = tokio::fs::remove_file(&marker).await;
        tokio::fs::write(&marker, b"incomplete")
            .await
            .map_err(|e| format!("创建下载标记失败：{e}"))?;
        let _ = tokio::fs::remove_file(dest).await;

        let result: Result<(), String> = async {
            let mut resp = self
                .http
                .get(url)
                .send()
                .await
                .map_err(|e| format!("请求失败：{e}"))?;
            let status = resp.status();
            if !status.is_success() {
                return Err(format!("下载失败，HTTP {status}"));
            }
            if let Some(len) = resp.content_length() {
                state.total.store(len, Ordering::SeqCst);
            }
            let mut file = tokio::fs::File::create(dest)
                .await
                .map_err(|e| format!("创建缓存文件失败：{e}"))?;
            let mut written = 0u64;
            loop {
                let chunk = resp
                    .chunk()
                    .await
                    .map_err(|e| format!("下载音频失败：{e}"))?;
                let Some(chunk) = chunk else {
                    break;
                };
                if chunk.is_empty() {
                    continue;
                }
                use tokio::io::AsyncWriteExt;
                file.write_all(&chunk)
                    .await
                    .map_err(|e| format!("写入缓存失败：{e}"))?;
                file.flush()
                    .await
                    .map_err(|e| format!("写入缓存失败：{e}"))?;
                written += chunk.len() as u64;
                state.len.store(written, Ordering::SeqCst);
                state.started.store(true, Ordering::SeqCst);
            }
            if written < 1024 {
                return Err("音频地址无效".to_string());
            }
            Ok(())
        }
        .await;

        if result.is_err() {
            let _ = tokio::fs::remove_file(dest).await;
            let _ = tokio::fs::remove_file(&marker).await;
            return result;
        }
        let _ = tokio::fs::remove_file(&marker).await;
        state.done.store(true, Ordering::SeqCst);
        Ok(())
    }

    // ------------------------------------------------------------------ 云端账号

    /// 创建扫码登录二维码。
    pub async fn qr_create(&self, platform: &str) -> Result<QrCreate, String> {
        if platform == "qs" {
            return Soda::new("")?.create_login_challenge().await;
        }
        let path = match platform {
            "qq" => "/login/qr/qq",
            "kg" => "/login/qr/kugou",
            _ => "/login/qr/netease",
        };
        self.get(path, Vec::new()).await
    }

    /// 轮询扫码状态；QQ 使用 qrsig，网易云 / 酷狗使用 key。
    pub async fn qr_poll(&self, platform: &str, session: &str) -> Result<QrPoll, String> {
        if platform == "qs" {
            return Soda::new("")?.poll_login(session).await;
        }
        match platform {
            "qq" => {
                self.get("/login/qr/qq/poll", params(&[("qrsig", session)]))
                    .await
            }
            "kg" => {
                self.get("/login/qr/kugou/poll", params(&[("key", session)]))
                    .await
            }
            _ => {
                self.get("/login/qr/netease/poll", params(&[("key", session)]))
                    .await
            }
        }
    }

    pub async fn soda_send_code(&self, mobile: &str) -> Result<String, String> {
        Soda::new("")?.send_login_code(mobile).await
    }

    pub async fn soda_sms_login(&self, mobile: &str, code: &str) -> Result<String, String> {
        Soda::new("")?.login_with_sms(mobile, code).await
    }

    // ------------------------------------------------------------------ 落雪音源脚本

    pub async fn lx_status(&self) -> Result<LxStatus, String> {
        self.get("/lx/status", Vec::new()).await
    }

    pub async fn lx_scripts(&self) -> Result<Vec<LxScript>, String> {
        self.get("/lx/scripts", Vec::new()).await
    }

    pub async fn lx_reload(&self) -> Result<String, String> {
        self.post_empty("/lx/reload").await
    }

    /// 导入脚本到服务端外部目录并热加载。
    pub async fn lx_import(&self, filename: &str, code: &str) -> Result<serde_json::Value, String> {
        self.post_json(
            "/lx/import",
            serde_json::json!({ "filename": filename, "code": code }),
        )
        .await
    }

    /// 端到端测试落雪引擎在单个平台上的可用性：搜索 [`LX_TEST_SAMPLES`] 首样例歌曲，
    /// 逐首强制只走 LX 解析（native=0），统计能拿到播放地址的数量。
    /// 单首失败只记录首个错误，不影响其余歌曲，方便展示「4/5」这样的结果。
    pub async fn lx_test_platform(
        &self,
        source: &str,
        quality: &str,
        qq_cookie: &str,
        kg_cookie: &str,
        soda_cookie: &str,
    ) -> LxTestItem {
        let started = std::time::Instant::now();
        let mut ok = 0usize;
        let mut total = 0usize;
        let mut note = String::new();
        let mut hits: HashMap<String, usize> = HashMap::new();
        match self
            .search(source, LX_TEST_KEYWORD, 1, LX_TEST_SAMPLES as i64)
            .await
        {
            Ok(page) => {
                if page.data.is_empty() {
                    note = "搜索无结果".to_string();
                }
                for song in page.data.iter().take(LX_TEST_SAMPLES) {
                    total += 1;
                    match self
                        .play_info(
                            song,
                            quality,
                            qq_cookie,
                            kg_cookie,
                            soda_cookie,
                            false,
                            true,
                        )
                        .await
                    {
                        Ok(info) if !info.url.trim().is_empty() => {
                            ok += 1;
                            // 服务端会返回 "lx:<脚本id>"，据此统计每个脚本的命中数
                            if let Some(id) = info.source.trim().strip_prefix("lx:") {
                                if !id.trim().is_empty() {
                                    *hits.entry(id.trim().to_string()).or_insert(0) += 1;
                                }
                            }
                        }
                        Ok(_) => {
                            if note.is_empty() {
                                note = "落雪没有返回播放地址".to_string();
                            }
                        }
                        Err(e) => {
                            if note.is_empty() {
                                note = e;
                            }
                        }
                    }
                }
            }
            Err(e) => note = format!("搜索失败：{e}"),
        }
        LxTestItem {
            platform: source.to_string(),
            label: platform_label(source).to_string(),
            ok,
            total,
            elapsed_ms: started.elapsed().as_millis() as u64,
            note,
            hits,
        }
    }

    pub async fn account(&self, platform: &str, cookie: &str) -> Result<Account, String> {
        if platform == "qs" {
            return Soda::new(cookie)?.account(cookie).await;
        }
        let path = match platform {
            "qq" => "/qq/user/account",
            "kg" => "/kg/user/account",
            _ => "/netease/user/account",
        };
        self.get(path, params(&[("cookie", cookie)])).await
    }

    pub async fn cloud_liked(
        &self,
        platform: &str,
        cookie: &str,
        uid: i64,
    ) -> Result<Vec<Music>, String> {
        if platform == "qs" {
            return Ok(Vec::new());
        }
        let path = match platform {
            "qq" => "/qq/user/liked",
            "kg" => "/kg/user/liked",
            _ => "/netease/user/liked",
        };
        let mut query = vec![("cookie".to_string(), cookie.to_string())];
        if platform == "wy" {
            query.push(("uid".to_string(), uid.to_string()));
            query.push(("pageNo".to_string(), "1".to_string()));
            query.push(("pageSize".to_string(), "300".to_string()));
        } else {
            query.push(("limit".to_string(), "300".to_string()));
        }
        let mut songs = self.get::<Vec<Music>>(path, query).await?;
        for song in &mut songs {
            song.source = platform.to_string();
        }
        Ok(songs)
    }

    pub async fn cloud_playlists(
        &self,
        platform: &str,
        cookie: &str,
        uid: i64,
    ) -> Result<Vec<PlayList>, String> {
        if platform == "qs" {
            return Soda::new(cookie)?.user_playlists(cookie, uid).await;
        }
        let path = match platform {
            "qq" => "/qq/user/playlists",
            "kg" => "/kg/user/playlists",
            _ => "/netease/user/playlists",
        };
        let mut query = vec![("cookie".to_string(), cookie.to_string())];
        if platform == "wy" {
            query.push(("uid".to_string(), uid.to_string()));
        }
        let mut playlists = self.get::<Vec<PlayList>>(path, query).await?;
        for playlist in &mut playlists {
            playlist.source = platform.to_string();
        }
        Ok(playlists)
    }

    /// 网易云账号每日推荐歌曲（新版服务端接口）
    pub async fn account_recommend_songs(&self, cookie: &str) -> Result<Vec<Music>, String> {
        let mut songs = self
            .get::<Vec<Music>>(
                "/netease/user/recommend/songs",
                params(&[("cookie", cookie)]),
            )
            .await?;
        for song in &mut songs {
            if song.source.is_empty() {
                song.source = "wy".to_string();
            }
        }
        Ok(songs)
    }

    /// 网易云账号每日推荐歌单
    pub async fn account_recommend_playlists(&self, cookie: &str) -> Result<Vec<PlayList>, String> {
        let mut playlists = self
            .get::<Vec<PlayList>>(
                "/netease/user/recommend/playlists",
                params(&[("cookie", cookie)]),
            )
            .await?;
        for playlist in &mut playlists {
            playlist.source = "wy".to_string();
        }
        Ok(playlists)
    }

    /// 收藏状态判断只用 (source, id)，这里提供集合方便列表渲染
    pub fn favorite_keys(songs: &[Music]) -> HashSet<(String, i64)> {
        songs.iter().map(|m| (m.source.clone(), m.id)).collect()
    }
}

// ---------------------------------------------------------------- 跨设备同步
//
// /sync 接口不做客户端签名校验，改用每台设备自己的 X-Sync-Token，
// 所以这里单独实现带 token 的 GET / POST。

impl Api {
    async fn get_auth<T: DeserializeOwned>(
        &self,
        path: &str,
        query: Vec<(String, String)>,
        token: &str,
    ) -> Result<T, String> {
        let url = format!("{}{path}", base_api());
        let mut req = self.http.get(&url).header("X-Sync-Token", token);
        if let Some(account) = self.account_header() {
            req = req.header("Authorization", account);
        }
        if !query.is_empty() {
            req = req.query(&query);
        }
        let resp = req.send().await.map_err(|e| format!("网络错误：{e}"))?;
        let status = resp.status();
        let body = resp
            .text()
            .await
            .map_err(|e| format!("读取响应失败：{e}"))?;
        if !status.is_success() {
            return Err(format!(
                "服务器返回 {status}：{}",
                body.chars().take(120).collect::<String>()
            ));
        }
        let env: ApiResp<T> =
            serde_json::from_str(&body).map_err(|e| format!("数据解析失败：{e}"))?;
        if env.code != 200 {
            return Err(env
                .msg
                .filter(|m| !m.trim().is_empty())
                .unwrap_or_else(|| format!("接口错误（code={}）", env.code)));
        }
        env.data.ok_or_else(|| "接口返回为空".to_string())
    }

    async fn post_auth<T: DeserializeOwned>(
        &self,
        path: &str,
        body: serde_json::Value,
        token: &str,
    ) -> Result<T, String> {
        let url = format!("{}{path}", base_api());
        let mut builder = self
            .http
            .post(&url)
            .header("X-Sync-Token", token)
            .json(&body);
        if let Some(account) = self.account_header() {
            builder = builder.header("Authorization", account);
        }
        let resp = builder.send().await.map_err(|e| format!("网络错误：{e}"))?;
        let status = resp.status();
        let text = resp
            .text()
            .await
            .map_err(|e| format!("读取响应失败：{e}"))?;
        if !status.is_success() {
            return Err(format!(
                "服务器返回 {status}：{}",
                text.chars().take(120).collect::<String>()
            ));
        }
        let env: ApiResp<T> =
            serde_json::from_str(&text).map_err(|e| format!("数据解析失败：{e}"))?;
        if env.code != 200 {
            return Err(env
                .msg
                .filter(|m| !m.trim().is_empty())
                .unwrap_or_else(|| format!("接口错误（code={}）", env.code)));
        }
        env.data.ok_or_else(|| "接口返回为空".to_string())
    }

    pub async fn sync_state(
        &self,
        session_id: &str,
        device_id: &str,
        token: &str,
    ) -> Result<SyncSnapshot, String> {
        self.get_auth(
            "/sync/state",
            params(&[("sessionId", session_id), ("deviceId", device_id)]),
            token,
        )
        .await
    }

    pub async fn sync_queue(
        &self,
        session_id: &str,
        device_id: &str,
        token: &str,
    ) -> Result<SyncQueue, String> {
        self.get_auth(
            "/sync/queue",
            params(&[("sessionId", session_id), ("deviceId", device_id)]),
            token,
        )
        .await
    }

    pub async fn sync_command(
        &self,
        session_id: &str,
        device_id: &str,
        token: &str,
        body: serde_json::Value,
    ) -> Result<SyncSnapshot, String> {
        let mut payload = body;
        if let Some(map) = payload.as_object_mut() {
            map.insert("sessionId".into(), session_id.into());
            map.insert("deviceId".into(), device_id.into());
        }
        self.post_auth("/sync/command", payload, token).await
    }

    pub async fn sync_report(
        &self,
        session_id: &str,
        device_id: &str,
        token: &str,
        body: serde_json::Value,
    ) -> Result<SyncSnapshot, String> {
        let mut payload = body;
        if let Some(map) = payload.as_object_mut() {
            map.insert("sessionId".into(), session_id.into());
            map.insert("deviceId".into(), device_id.into());
        }
        self.post_auth("/sync/report", payload, token).await
    }

    pub async fn sync_select(
        &self,
        session_id: &str,
        device_id: &str,
        token: &str,
        target_device_id: &str,
    ) -> Result<SyncSnapshot, String> {
        self.post_auth(
            "/sync/select",
            serde_json::json!({
                "sessionId": session_id,
                "deviceId": device_id,
                "type": "select",
                "targetDeviceId": target_device_id,
            }),
            token,
        )
        .await
    }

    pub async fn sync_leave(
        &self,
        session_id: &str,
        device_id: &str,
        token: &str,
    ) -> Result<String, String> {
        self.post_auth(
            "/sync/leave",
            serde_json::json!({
                "sessionId": session_id,
                "deviceId": device_id,
            }),
            token,
        )
        .await
    }
}

// ---------------------------------------------------------------- QY 账号
//
// /account 与 /sync/attach 用 Authorization: Bearer <JWT>。

impl Api {
    async fn get_jwt<T: DeserializeOwned>(&self, path: &str, token: &str) -> Result<T, String> {
        let url = format!("{}{path}", base_api());
        let req = self
            .http
            .get(&url)
            .header("Authorization", format!("Bearer {token}"));
        let resp = self
            .apply_device_headers(req)
            .send()
            .await
            .map_err(|e| format!("网络错误：{e}"))?;
        let status = resp.status();
        let body = resp
            .text()
            .await
            .map_err(|e| format!("读取响应失败：{e}"))?;
        if status == reqwest::StatusCode::UNAUTHORIZED {
            return Err("QY账号会话已失效，请重新登录".to_string());
        }
        if !status.is_success() {
            return Err(format!(
                "服务器返回 {status}：{}",
                body.chars().take(120).collect::<String>()
            ));
        }
        let env: ApiResp<T> =
            serde_json::from_str(&body).map_err(|e| format!("数据解析失败：{e}"))?;
        if env.code != 200 {
            return Err(env
                .msg
                .filter(|m| !m.trim().is_empty())
                .unwrap_or_else(|| format!("接口错误（code={}）", env.code)));
        }
        env.data.ok_or_else(|| "接口返回为空".to_string())
    }

    async fn post_jwt<T: DeserializeOwned>(
        &self,
        path: &str,
        body: serde_json::Value,
        token: &str,
    ) -> Result<T, String> {
        let url = format!("{}{path}", base_api());
        let req = self
            .http
            .post(&url)
            .header("Authorization", format!("Bearer {token}"));
        let resp = self
            .apply_device_headers(req)
            .json(&body)
            .send()
            .await
            .map_err(|e| format!("网络错误：{e}"))?;
        let status = resp.status();
        let text = resp
            .text()
            .await
            .map_err(|e| format!("读取响应失败：{e}"))?;
        if status == reqwest::StatusCode::UNAUTHORIZED {
            return Err("QY账号会话已失效，请重新登录".to_string());
        }
        if !status.is_success() {
            return Err(format!(
                "服务器返回 {status}：{}",
                text.chars().take(120).collect::<String>()
            ));
        }
        let env: ApiResp<T> =
            serde_json::from_str(&text).map_err(|e| format!("数据解析失败：{e}"))?;
        if env.code != 200 {
            return Err(env
                .msg
                .filter(|m| !m.trim().is_empty())
                .unwrap_or_else(|| format!("接口错误（code={}）", env.code)));
        }
        env.data.ok_or_else(|| "接口返回为空".to_string())
    }

    pub async fn account_register(
        &self,
        email: &str,
        password: &str,
        code: &str,
    ) -> Result<AccountAuth, String> {
        self.post_json(
            "/account/register",
            serde_json::json!({ "email": email, "password": password, "code": code }),
        )
        .await
    }

    pub async fn account_login(&self, email: &str, password: &str) -> Result<AccountAuth, String> {
        self.post_json(
            "/account/login",
            serde_json::json!({ "email": email, "password": password }),
        )
        .await
    }

    /// 发送邮箱验证码：purpose = register / reset
    pub async fn account_send_code(&self, email: &str, purpose: &str) -> Result<String, String> {
        self.post_json(
            "/account/send-code",
            serde_json::json!({ "email": email, "purpose": purpose }),
        )
        .await
    }

    /// 找回密码：邮箱 + 验证码 + 新密码
    pub async fn account_reset_password(
        &self,
        email: &str,
        code: &str,
        new_password: &str,
    ) -> Result<String, String> {
        self.post_json(
            "/account/reset-password",
            serde_json::json!({ "email": email, "code": code, "newPassword": new_password }),
        )
        .await
    }

    pub async fn account_logout(&self, token: &str) -> Result<String, String> {
        self.post_jwt("/account/logout", serde_json::json!({}), token)
            .await
    }

    pub async fn account_credentials(&self, token: &str) -> Result<Vec<CredentialDto>, String> {
        self.get_jwt("/account/credentials", token).await
    }

    pub async fn account_put_credential(
        &self,
        token: &str,
        platform: &str,
        cookie: &str,
        uid: &str,
        nickname: &str,
        avatar: &str,
    ) -> Result<CredentialDto, String> {
        self.post_jwt(
            &format!("/account/credentials/{platform}"),
            serde_json::json!({
                "cookie": cookie,
                "uid": uid,
                "nickname": nickname,
                "avatar": avatar,
            }),
            token,
        )
        .await
    }

    pub async fn account_delete_credential(
        &self,
        token: &str,
        platform: &str,
    ) -> Result<String, String> {
        self.post_jwt(
            &format!("/account/credentials/{platform}/delete"),
            serde_json::json!({ "platform": platform }),
            token,
        )
        .await
    }

    pub async fn sync_attach(
        &self,
        token: &str,
        device_id: &str,
        device_name: &str,
    ) -> Result<SyncSnapshot, String> {
        self.post_jwt(
            "/sync/attach",
            serde_json::json!({
                "deviceId": device_id,
                "deviceName": device_name,
                "platform": "windows",
            }),
            token,
        )
        .await
    }
}
