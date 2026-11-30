use std::collections::HashSet;
use std::path::Path;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde::de::DeserializeOwned;

use crate::model::{
    Account, ApiResp, Music, MusicRank, Page, PlayInfo, PlayList,
};

pub const BASE_API: &str = "https://api.qyder.com";

/// 与 Android 客户端一致的接口签名
const SALT: &str = "QYMusicNativeSalt";
const CLIENT_VERSION: &str = "85";

#[derive(Clone)]
pub struct Api {
    http: reqwest::Client,
    catalog_source: String,
}

fn now_ms() -> u128 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0)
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
        }
    }

    pub fn catalog_source(&self) -> &str {
        &self.catalog_source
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
        let sign = format!("{:x}", md5::compute(format!("{SALT}{timestamp}{CLIENT_VERSION}")));
        rb.header("Sign", sign)
            .header("Timestamp", timestamp)
            .header("Version", CLIENT_VERSION)
    }

    async fn get<T: DeserializeOwned>(
        &self,
        path: &str,
        query: Vec<(String, String)>,
    ) -> Result<T, String> {
        let url = format!("{BASE_API}{path}");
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

    // ------------------------------------------------------------------ 曲库

    pub async fn recommend_playlists(&self) -> Result<Page<PlayList>, String> {
        self.get(&self.catalog("/playlist/recommend"), params(&[("id", "rcm")]))
            .await
    }

    pub async fn index_ranks(&self) -> Result<Vec<MusicRank>, String> {
        self.get(&self.catalog("/rank/index"), Vec::new()).await
    }

    pub async fn playlist_info(
        &self,
        id: i64,
        page_no: i64,
        page_size: i64,
    ) -> Result<PlayList, String> {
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
    ) -> Result<PlayInfo, String> {
        let id = music.id.to_string();
        let source = music.source_or_default().to_string();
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
        self.get("/play/info", query).await
    }

    pub async fn lyric(&self, music: &Music) -> Result<String, String> {
        let source = music.source_or_default();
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

    pub async fn download(&self, url: &str, dest: &Path) -> Result<(), String> {
        let resp = self
            .http
            .get(url)
            .send()
            .await
            .map_err(|e| format!("下载失败：{e}"))?;
        let status = resp.status();
        if !status.is_success() {
            return Err(format!("下载失败：HTTP {status}"));
        }
        let bytes = resp
            .bytes()
            .await
            .map_err(|e| format!("下载音频失败：{e}"))?;
        if bytes.len() < 1024 {
            return Err("音频地址无效".to_string());
        }
        if let Some(parent) = dest.parent() {
            tokio::fs::create_dir_all(parent)
                .await
                .map_err(|e| format!("创建缓存目录失败：{e}"))?;
        }
        tokio::fs::write(dest, &bytes)
            .await
            .map_err(|e| format!("写入缓存失败：{e}"))?;
        Ok(())
    }

    // ------------------------------------------------------------------ 云端账号

    pub async fn account(&self, platform: &str, cookie: &str) -> Result<Account, String> {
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
        let path = match platform {
            "qq" => "/qq/user/playlists",
            "kg" => "/kg/user/playlists",
            _ => "/netease/user/playlists",
        };
        let mut query = vec![("cookie".to_string(), cookie.to_string())];
        if platform == "wy" {
            query.push(("uid".to_string(), uid.to_string()));
        }
        self.get(path, query).await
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
        self.get(
            "/netease/user/recommend/playlists",
            params(&[("cookie", cookie)]),
        )
        .await
    }

    /// 收藏状态判断只用 (source, id)，这里提供集合方便列表渲染
    pub fn favorite_keys(songs: &[Music]) -> HashSet<(String, i64)> {
        songs
            .iter()
            .map(|m| (m.source.clone(), m.id))
            .collect()
    }
}
