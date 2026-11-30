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
}

impl Default for Store {
    fn default() -> Self {
        Self {
            volume: default_volume(),
            catalog_source: default_source(),
            quality: default_quality(),
            theme: default_theme(),
            netease: PlatformAccount::default(),
            qq: PlatformAccount::default(),
            kugou: PlatformAccount::default(),
            favorite_songs: Vec::new(),
            favorite_playlists: Vec::new(),
        }
    }
}

impl Store {
    fn config_path() -> PathBuf {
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

    pub fn is_favorite(&self, music: &Music) -> bool {
        self.favorite_songs
            .iter()
            .any(|m| m.id == music.id && m.source == music.source)
    }

    pub fn is_favorite_playlist(&self, id: i64) -> bool {
        self.favorite_playlists.iter().any(|p| p.id == id)
    }
}

/// 音频缓存目录（下载后的临时音频文件）
pub fn audio_cache_dir() -> PathBuf {
    dirs::cache_dir()
        .unwrap_or_else(|| PathBuf::from("."))
        .join("qymusic-desktop")
        .join("audio")
}
