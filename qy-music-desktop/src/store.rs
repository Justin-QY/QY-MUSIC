use std::path::PathBuf;

use serde::{Deserialize, Serialize};

use crate::model::{Music, PlayList};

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
    /// 第三方 ChKSz 音源
    #[serde(default)]
    pub third_party_source: bool,
    /// 自定义 ChKSz 密钥；为空时使用编译期内置密钥
    #[serde(default)]
    pub third_party_key: String,
    #[serde(default)]
    pub netease: PlatformAccount,
    #[serde(default)]
    pub qq: PlatformAccount,
    #[serde(default)]
    pub kugou: PlatformAccount,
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
            third_party_source: false,
            third_party_key: String::new(),
            netease: PlatformAccount::default(),
            qq: PlatformAccount::default(),
            kugou: PlatformAccount::default(),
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
            if let Ok(store) = serde_json::from_str::<Store>(&text) {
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
            _ => &self.netease,
        }
    }

    pub fn platform_mut(&mut self, source: &str) -> &mut PlatformAccount {
        match source {
            "qq" => &mut self.qq,
            "kg" => &mut self.kugou,
            _ => &mut self.netease,
        }
    }

    /// 实际使用的 ChKSz 密钥：优先用户填写，其次构建时注入的内置密钥。
    pub fn third_party_key(&self) -> String {
        let custom = self.third_party_key.trim();
        if !custom.is_empty() {
            return custom.to_string();
        }
        let builtin = option_env!("CHKSZ_API_KEY").unwrap_or("").trim();
        builtin.to_string()
    }

    pub fn has_third_party_key(&self) -> bool {
        !self.third_party_key().is_empty()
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
