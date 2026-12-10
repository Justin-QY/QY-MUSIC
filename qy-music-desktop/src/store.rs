use std::fs;
use std::path::{Path, PathBuf};
use std::time::SystemTime;

use serde::{Deserialize, Serialize};

use crate::model::{Music, PlayList};

const AUDIO_CACHE_LIMIT_BYTES: u64 = 512 * 1024 * 1024;
const AUDIO_CACHE_MARKER_SUFFIX: &str = ".qypart";

/// 单个云端平台的登录信息（Cookie 只保存在本机）
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct PlatformAccount {
    #[serde(default)]
    pub cookie: String,
    #[serde(default)]
    pub uid: i64,
    #[serde(default)]
    pub nickname: String,
    #[serde(default)]
    pub avatar: String,
}

impl PlatformAccount {
    pub fn logged_in(&self) -> bool {
        !self.cookie.trim().is_empty()
    }
}

fn default_volume() -> f32 {
    0.8
}

fn default_source() -> String {
    "wy".to_string()
}

fn default_quality() -> String {
    "320kmp3".to_string()
}

fn default_theme() -> String {
    "dark".to_string()
}

fn default_true() -> bool {
    true
}

/// 本地配置：收藏、云端 Cookie、播放设置
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Store {
    #[serde(default = "default_volume")]
    pub volume: f32,
    #[serde(default = "default_source")]
    pub catalog_source: String,
    #[serde(default = "default_quality")]
    pub quality: String,
    #[serde(default = "default_theme")]
    pub theme: String,
    /// 官方音源（服务端原生解析）
    #[serde(default = "default_true")]
    pub official_source: bool,
    /// 落雪 LX 脚本音源
    #[serde(default = "default_true")]
    pub lx_source: bool,
    #[serde(default)]
    pub netease: PlatformAccount,
    #[serde(default)]
    pub qq: PlatformAccount,
    #[serde(default)]
    pub kugou: PlatformAccount,
    #[serde(default)]
    pub soda: PlatformAccount,
    #[serde(default)]
    pub favorite_songs: Vec<Music>,
    #[serde(default)]
    pub favorite_playlists: Vec<PlayList>,
    /// 搜索历史（最近在前，最多 10 条）
    #[serde(default)]
    pub search_history: Vec<String>,
    /// 跨设备同步：设备 ID / 名称 / 会话 ID 与令牌
    #[serde(default)]
    pub device_id: String,
    #[serde(default)]
    pub device_name: String,
    #[serde(default)]
    pub sync_session_id: String,
    #[serde(default)]
    pub sync_token: String,
    /// QY 账号（邮箱登录）
    #[serde(default)]
    pub account_token: String,
    #[serde(default)]
    pub account_email: String,
    #[serde(default)]
    pub account_expires_at: i64,
    /// 平台登录态云同步时间戳：platform → updatedAt
    #[serde(default)]
    pub credential_updated_at: std::collections::HashMap<String, i64>,
}

impl Default for Store {
    fn default() -> Self {
        Self {
            volume: default_volume(),
            catalog_source: default_source(),
            quality: default_quality(),
            theme: default_theme(),
            official_source: true,
            lx_source: true,
            netease: PlatformAccount::default(),
            qq: PlatformAccount::default(),
            kugou: PlatformAccount::default(),
            soda: PlatformAccount::default(),
            favorite_songs: Vec::new(),
            favorite_playlists: Vec::new(),
            search_history: Vec::new(),
            device_id: String::new(),
            device_name: String::new(),
            sync_session_id: String::new(),
            sync_token: String::new(),
            account_token: String::new(),
            account_email: String::new(),
            account_expires_at: 0,
            credential_updated_at: std::collections::HashMap::new(),
        }
    }
}

impl Store {
    fn config_path() -> PathBuf {
        // 测试或便携运行可指定独立目录，避免覆盖日常使用的账号和收藏。
        if let Some(dir) = std::env::var_os("QYMUSIC_DATA_DIR") {
            return PathBuf::from(dir).join("config.json");
        }
        let base = dirs::config_dir().unwrap_or_else(|| PathBuf::from("."));
        base.join("qymusic-desktop").join("config.json")
    }

    pub fn load() -> Self {
        let path = Self::config_path();
        if let Ok(text) = std::fs::read_to_string(&path) {
            if let Ok(mut store) = serde_json::from_str::<Store>(&text) {
                let invalid_catalog = !matches!(store.catalog_source.as_str(), "wy" | "qq" | "kg");
                if invalid_catalog {
                    store.catalog_source = default_source();
                }
                // 旧版本可能把已移除的 ChKSz 配置留在磁盘；解析成功后立即写回干净配置。
                if invalid_catalog
                    || text.contains("\"third_party_source\"")
                    || text.contains("\"third_party_key\"")
                {
                    store.save();
                }
                return store;
            }
        }
        Store::default()
    }

    pub fn save(&self) {
        let path = Self::config_path();
        if let Some(parent) = path.parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        if let Ok(text) = serde_json::to_string_pretty(self) {
            let _ = std::fs::write(path, text);
        }
    }

    pub fn platform(&self, source: &str) -> &PlatformAccount {
        match source {
            "qq" => &self.qq,
            "kg" => &self.kugou,
            "qs" => &self.soda,
            _ => &self.netease,
        }
    }

    pub fn platform_mut(&mut self, source: &str) -> &mut PlatformAccount {
        match source {
            "qq" => &mut self.qq,
            "kg" => &mut self.kugou,
            "qs" => &mut self.soda,
            _ => &mut self.netease,
        }
    }

    pub fn is_favorite(&self, music: &Music) -> bool {
        self.favorite_songs
            .iter()
            .any(|m| m.id == music.id && m.source == music.source)
    }

    pub fn is_favorite_playlist(&self, id: i64) -> bool {
        self.favorite_playlists.iter().any(|p| p.id == id)
    }

    /// 记录一次搜索：去重后放到最前，最多保留 10 条。
    pub fn push_search_history(&mut self, keyword: &str) {
        let keyword = keyword.trim();
        if keyword.is_empty() {
            return;
        }
        self.search_history.retain(|k| k != keyword);
        self.search_history.insert(0, keyword.to_string());
        self.search_history.truncate(10);
    }

    pub fn remove_search_history(&mut self, keyword: &str) {
        self.search_history.retain(|k| k != keyword);
    }

    pub fn clear_search_history(&mut self) {
        self.search_history.clear();
    }
}

/// 音频缓存目录（下载后的临时音频文件）
pub fn audio_cache_dir() -> PathBuf {
    if let Some(dir) = std::env::var_os("QYMUSIC_DATA_DIR") {
        return PathBuf::from(dir).join("audio-cache");
    }
    dirs::cache_dir()
        .unwrap_or_else(|| PathBuf::from("."))
        .join("qymusic-desktop")
        .join("audio")
}

/// 标记一个音频缓存还没有完整下载。媒体文件本身使用最终路径，
/// 这样边下边播时解码器可以直接从正在增长的最终文件读取。
pub fn audio_cache_marker(path: &Path) -> PathBuf {
    let name = path
        .file_name()
        .map(|name| name.to_string_lossy())
        .unwrap_or_default();
    path.with_file_name(format!("{name}{AUDIO_CACHE_MARKER_SUFFIX}"))
}

/// 将音频缓存限制在 512 MB。按最后修改时间删除最旧的文件，
/// `keep` 指向的当前歌曲永远不会被删除。
pub fn trim_audio_cache(keep: Option<&Path>) -> Result<u64, String> {
    let dir = audio_cache_dir();
    let entries = match fs::read_dir(&dir) {
        Ok(entries) => entries,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(0),
        Err(error) => return Err(format!("读取音频缓存目录失败：{error}")),
    };

    let keep = keep.and_then(|path| path.canonicalize().ok());
    let mut files = Vec::new();
    let mut total = 0_u64;
    for entry in entries.flatten() {
        let path = entry.path();
        let Ok(metadata) = entry.metadata() else {
            continue;
        };
        if !metadata.is_file() || path.to_string_lossy().ends_with(AUDIO_CACHE_MARKER_SUFFIX) {
            continue;
        }
        total = total.saturating_add(metadata.len());
        let modified = metadata.modified().unwrap_or(SystemTime::UNIX_EPOCH);
        let canonical = path.canonicalize().ok();
        files.push((path, canonical, modified, metadata.len()));
    }
    files.sort_by_key(|(_, _, modified, _)| *modified);

    let mut removed = 0_u64;
    for (path, canonical, _, size) in files {
        if total <= AUDIO_CACHE_LIMIT_BYTES {
            break;
        }
        if keep.is_some() && canonical.as_ref() == keep.as_ref() {
            continue;
        }
        let marker = audio_cache_marker(&path);
        match fs::remove_file(&path) {
            Ok(()) => {
                let _ = fs::remove_file(marker);
                total = total.saturating_sub(size);
                removed = removed.saturating_add(size);
            }
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
            Err(_) => {}
        }
    }
    Ok(removed)
}
