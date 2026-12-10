use serde::{Deserialize, Deserializer, Serialize};

/// 服务端统一返回结构
#[derive(Debug, Deserialize)]
pub struct ApiResp<T> {
    #[serde(default)]
    pub code: i64,
    #[serde(default)]
    pub msg: Option<String>,
    pub data: Option<T>,
}

fn null_string<'de, D: Deserializer<'de>>(d: D) -> Result<String, D::Error> {
    Ok(Option::<String>::deserialize(d)?.unwrap_or_default())
}

fn null_i64<'de, D: Deserializer<'de>>(d: D) -> Result<i64, D::Error> {
    Ok(Option::<i64>::deserialize(d)?.unwrap_or_default())
}

fn null_u64<'de, D: Deserializer<'de>>(d: D) -> Result<u64, D::Error> {
    Ok(Option::<u64>::deserialize(d)?.unwrap_or_default())
}

fn null_bool<'de, D: Deserializer<'de>>(d: D) -> Result<bool, D::Error> {
    #[derive(Deserialize)]
    #[serde(untagged)]
    enum Boolish {
        Bool(bool),
        Number(i64),
        Text(String),
    }

    Ok(match Option::<Boolish>::deserialize(d)? {
        Some(Boolish::Bool(value)) => value,
        Some(Boolish::Number(value)) => value != 0,
        Some(Boolish::Text(value)) => {
            matches!(value.trim().to_ascii_lowercase().as_str(), "1" | "true")
        }
        None => false,
    })
}

fn null_vec<'de, D, T>(d: D) -> Result<Vec<T>, D::Error>
where
    D: Deserializer<'de>,
    T: Deserialize<'de>,
{
    Ok(Option::<Vec<T>>::deserialize(d)?.unwrap_or_default())
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct Music {
    #[serde(default, deserialize_with = "null_i64")]
    pub id: i64,
    #[serde(default, deserialize_with = "null_string")]
    pub name: String,
    #[serde(default, rename = "fullName", deserialize_with = "null_string")]
    pub full_name: String,
    #[serde(default, deserialize_with = "null_string")]
    pub artist: String,
    #[serde(default, deserialize_with = "null_string")]
    pub album: String,
    #[serde(default, deserialize_with = "null_string")]
    pub pic: String,
    #[serde(default, deserialize_with = "null_string")]
    pub pic120: String,
    #[serde(default, rename = "albumPic", deserialize_with = "null_string")]
    pub album_pic: String,
    #[serde(default, deserialize_with = "null_string")]
    pub source: String,
    #[serde(default, rename = "sourceId", deserialize_with = "null_string")]
    pub source_id: String,
    #[serde(default, deserialize_with = "null_i64")]
    pub duration: i64,
    #[serde(default, rename = "hasLossless", deserialize_with = "null_bool")]
    pub has_lossless: bool,
    #[serde(default, rename = "hasMv", deserialize_with = "null_bool")]
    pub has_mv: bool,
    #[serde(default, rename = "mvId", deserialize_with = "null_string")]
    pub mv_id: String,
    #[serde(default, rename = "albumId", deserialize_with = "null_i64")]
    pub album_id: i64,
    #[serde(default, rename = "artistId", deserialize_with = "null_i64")]
    pub artist_id: i64,
}

impl Music {
    pub fn title(&self) -> &str {
        if self.full_name.trim().is_empty() {
            &self.name
        } else {
            &self.full_name
        }
    }

    pub fn cover(&self) -> &str {
        if !self.pic120.is_empty() {
            &self.pic120
        } else {
            &self.pic
        }
    }

    /// 拼接播放请求需要的参数，统一处理空 sourceId
    pub fn source_or_default(&self) -> &str {
        if self.source.is_empty() {
            "wy"
        } else {
            &self.source
        }
    }
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct PlayList {
    #[serde(default, deserialize_with = "null_i64")]
    pub id: i64,
    #[serde(default, deserialize_with = "null_string")]
    pub name: String,
    #[serde(default, deserialize_with = "null_string")]
    pub img: String,
    #[serde(default, deserialize_with = "null_string")]
    pub img700: String,
    #[serde(default, deserialize_with = "null_string")]
    pub desc: String,
    #[serde(default, deserialize_with = "null_i64")]
    pub total: i64,
    #[serde(default, deserialize_with = "null_i64")]
    pub listencnt: i64,
    #[serde(default, deserialize_with = "null_string")]
    pub uname: String,
    #[serde(default, deserialize_with = "null_string")]
    pub tag: String,
    #[serde(default, deserialize_with = "null_string")]
    pub source: String,
    #[serde(default, rename = "musicList", deserialize_with = "null_vec")]
    pub music_list: Vec<Music>,
}

impl PlayList {
    pub fn cover(&self) -> &str {
        if !self.img.is_empty() {
            &self.img
        } else {
            &self.img700
        }
    }
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct MusicRank {
    #[serde(default, deserialize_with = "null_string")]
    pub leader: String,
    #[serde(default, deserialize_with = "null_i64")]
    pub num: i64,
    #[serde(default, deserialize_with = "null_string")]
    pub name: String,
    #[serde(default, deserialize_with = "null_string")]
    pub pic: String,
    #[serde(default, deserialize_with = "null_i64")]
    pub id: i64,
    #[serde(default, rename = "pub", deserialize_with = "null_string")]
    pub publish: String,
    #[serde(default, rename = "musicList", deserialize_with = "null_vec")]
    pub music_list: Vec<Music>,
}

impl MusicRank {
    pub fn cover(&self) -> &str {
        &self.pic
    }

    pub fn publish(&self) -> &str {
        &self.publish
    }
}

#[derive(Debug, Clone, Deserialize)]
#[allow(dead_code)]
pub struct Page<T> {
    #[serde(default, deserialize_with = "null_i64")]
    pub total: i64,
    #[serde(default)]
    pub data: Vec<T>,
    #[serde(default, deserialize_with = "null_i64")]
    pub pn: i64,
}

impl<T> Default for Page<T> {
    fn default() -> Self {
        Self {
            total: 0,
            data: Vec::new(),
            pn: 0,
        }
    }
}

#[derive(Debug, Clone, Default, Deserialize)]
#[allow(dead_code)]
pub struct PlayInfo {
    #[serde(default, deserialize_with = "null_i64")]
    pub bitrate: i64,
    #[serde(default, deserialize_with = "null_i64")]
    pub duration: i64,
    #[serde(default, deserialize_with = "null_string")]
    pub format: String,
    #[serde(default, rename = "musicId", deserialize_with = "null_i64")]
    pub music_id: i64,
    #[serde(default, deserialize_with = "null_string")]
    pub url: String,
    #[serde(default, deserialize_with = "null_string")]
    pub source: String,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct UpdateInfo {
    #[serde(default, rename = "versionCode", deserialize_with = "null_u64")]
    pub version_code: u64,
    #[serde(default, rename = "versionName", deserialize_with = "null_string")]
    pub version_name: String,
    #[serde(default, rename = "desktopUrl", deserialize_with = "null_string")]
    pub desktop_url: String,
    #[serde(default, rename = "desktopSize", deserialize_with = "null_u64")]
    pub desktop_size: u64,
    #[serde(default, rename = "desktopMd5", deserialize_with = "null_string")]
    pub desktop_md5: String,
    #[serde(default, deserialize_with = "null_string")]
    pub changelog: String,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct MvVariant {
    #[serde(default, deserialize_with = "null_string")]
    pub label: String,
    #[serde(default, deserialize_with = "null_string")]
    pub url: String,
    #[serde(default, deserialize_with = "null_string")]
    pub format: String,
    #[serde(default, deserialize_with = "null_i64")]
    pub size: i64,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct MvInfo {
    #[serde(default, deserialize_with = "null_string")]
    pub source: String,
    #[serde(default, deserialize_with = "null_string")]
    pub title: String,
    #[serde(default, deserialize_with = "null_string")]
    pub artist: String,
    #[serde(default, deserialize_with = "null_string")]
    pub cover: String,
    #[serde(default, deserialize_with = "null_i64")]
    pub duration: i64,
    #[serde(default, rename = "mvId", deserialize_with = "null_string")]
    pub mv_id: String,
    #[serde(default, deserialize_with = "null_vec")]
    pub variants: Vec<MvVariant>,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct Account {
    #[serde(default, rename = "userId", deserialize_with = "null_i64")]
    pub user_id: i64,
    #[serde(default, deserialize_with = "null_string")]
    pub nickname: String,
    #[serde(default, rename = "avatarUrl", deserialize_with = "null_string")]
    pub avatar_url: String,
}

/// 扫码登录创建结果：网易云返回 key，QQ 返回 qrsig；image 为 PNG Base64。
#[derive(Debug, Clone, Default, Deserialize)]
#[allow(dead_code)]
pub struct QrCreate {
    #[serde(default, deserialize_with = "null_string")]
    pub key: String,
    #[serde(default, deserialize_with = "null_string")]
    pub qrsig: String,
    #[serde(default, deserialize_with = "null_string")]
    pub image: String,
    #[serde(default, deserialize_with = "null_string")]
    pub url: String,
}

impl QrCreate {
    /// 轮询时使用的会话标识。
    pub fn session_id(&self, platform: &str) -> &str {
        if platform == "qq" {
            &self.qrsig
        } else {
            &self.key
        }
    }
}

/// 扫码登录轮询结果。
#[derive(Debug, Clone, Default, Deserialize)]
#[allow(dead_code)]
pub struct QrPoll {
    #[serde(default, deserialize_with = "null_string")]
    pub status: String,
    #[serde(default, deserialize_with = "null_string")]
    pub cookie: String,
    #[serde(default, deserialize_with = "null_string")]
    pub message: String,
}

impl QrPoll {
    pub fn status_or_waiting(&self) -> &str {
        if self.status.trim().is_empty() {
            "waiting"
        } else {
            self.status.as_str()
        }
    }
}

/// 落雪 LX 脚本引擎状态。
#[derive(Debug, Clone, Default, Deserialize)]
#[allow(dead_code)]
pub struct LxStatus {
    #[serde(default)]
    pub enabled: bool,
    #[serde(default, deserialize_with = "null_i64")]
    pub scripts: i64,
    #[serde(default, rename = "timeoutMs", deserialize_with = "null_i64")]
    pub timeout_ms: i64,
    #[serde(default, rename = "totalTimeoutMs", deserialize_with = "null_i64")]
    pub total_timeout_ms: i64,
}

/// 服务端已加载的落雪（LX Music）音源脚本。
#[derive(Debug, Clone, Default, Deserialize)]
pub struct LxScript {
    #[serde(default, deserialize_with = "null_string")]
    pub id: String,
    #[serde(default, deserialize_with = "null_string")]
    pub name: String,
    #[serde(default, deserialize_with = "null_string")]
    pub version: String,
    #[serde(default, deserialize_with = "null_string")]
    pub author: String,
    /// builtin：服务端内置；external：用户导入。
    #[serde(default, deserialize_with = "null_string")]
    pub origin: String,
    #[serde(default, deserialize_with = "null_vec")]
    pub sources: Vec<LxSource>,
}

impl LxScript {
    pub fn is_external(&self) -> bool {
        self.origin == "external"
    }

    pub fn show_name(&self) -> &str {
        if self.name.trim().is_empty() {
            &self.id
        } else {
            &self.name
        }
    }

    pub fn platforms(&self) -> String {
        let mut names: Vec<String> = Vec::new();
        for source in &self.sources {
            let name = source.platform_name().to_string();
            if !names.contains(&name) {
                names.push(name);
            }
        }
        names.join(" / ")
    }
}

#[derive(Debug, Clone, Default, Deserialize)]
#[allow(dead_code)]
pub struct LxSource {
    #[serde(default, deserialize_with = "null_string")]
    pub source: String,
    #[serde(default, deserialize_with = "null_vec")]
    pub qualitys: Vec<String>,
}

impl LxSource {
    pub fn platform_name(&self) -> &str {
        match self.source.as_str() {
            "wy" => "网易云",
            "tx" => "QQ音乐",
            "kg" => "酷狗",
            "kw" => "酷我",
            "mg" => "咪咕",
            "qs" => "汽水",
            "bili" => "B站",
            "ytb" => "YouTube",
            "xm" => "虾米",
            other => other,
        }
    }
}

// ---------------------------------------------------------------- 跨设备同步

/// 同步用的歌曲信息：只带 ID 和元信息，播放地址由各设备自己解析
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct SyncTrack {
    #[serde(default, deserialize_with = "null_i64")]
    pub id: i64,
    #[serde(default, deserialize_with = "null_string")]
    pub source: String,
    #[serde(default, rename = "sourceId", deserialize_with = "null_string")]
    pub source_id: String,
    #[serde(default, deserialize_with = "null_string")]
    pub name: String,
    #[serde(default, deserialize_with = "null_string")]
    pub artist: String,
    #[serde(default, deserialize_with = "null_string")]
    pub album: String,
    #[serde(default, deserialize_with = "null_i64")]
    pub duration: i64,
    #[serde(default, deserialize_with = "null_string")]
    pub pic: String,
    #[serde(default, rename = "albumId", deserialize_with = "null_i64")]
    pub album_id: i64,
    #[serde(default, rename = "artistId", deserialize_with = "null_i64")]
    pub artist_id: i64,
    #[serde(default, rename = "hasMv", deserialize_with = "null_bool")]
    pub has_mv: bool,
    #[serde(default, rename = "mvId", deserialize_with = "null_string")]
    pub mv_id: String,
}

impl SyncTrack {
    pub fn to_music(&self) -> Music {
        Music {
            id: self.id,
            name: self.name.clone(),
            full_name: self.name.clone(),
            artist: self.artist.clone(),
            album: self.album.clone(),
            pic: self.pic.clone(),
            pic120: self.pic.clone(),
            album_pic: self.pic.clone(),
            source: if self.source.is_empty() {
                "wy".to_string()
            } else {
                self.source.clone()
            },
            source_id: self.source_id.clone(),
            duration: self.duration,
            has_lossless: false,
            album_id: self.album_id,
            artist_id: self.artist_id,
            has_mv: self.has_mv,
            mv_id: self.mv_id.clone(),
        }
    }

    pub fn from_music(m: &Music) -> Self {
        Self {
            id: m.id,
            source: m.source.clone(),
            source_id: m.source_id.clone(),
            name: m.name.clone(),
            artist: m.artist.clone(),
            album: m.album.clone(),
            duration: m.duration,
            pic: m.pic.clone(),
            album_id: m.album_id,
            artist_id: m.artist_id,
            has_mv: m.has_mv,
            mv_id: m.mv_id.clone(),
        }
    }
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct SyncState {
    #[serde(default, rename = "sessionId", deserialize_with = "null_string")]
    pub session_id: String,
    #[serde(default, rename = "activeDeviceId", deserialize_with = "null_string")]
    pub active_device_id: String,
    #[serde(default, deserialize_with = "null_i64")]
    pub version: i64,
    #[serde(default, rename = "commandVersion", deserialize_with = "null_i64")]
    pub command_version: i64,
    #[serde(default, rename = "queueVersion", deserialize_with = "null_i64")]
    pub queue_version: i64,
    #[serde(default, rename = "queueSize", deserialize_with = "null_i64")]
    pub queue_size: i64,
    #[serde(default, deserialize_with = "null_bool")]
    pub playing: bool,
    #[serde(default, rename = "positionMs", deserialize_with = "null_i64")]
    pub position_ms: i64,
    #[serde(default, rename = "updatedAt", deserialize_with = "null_i64")]
    pub updated_at: i64,
    #[serde(default, deserialize_with = "null_i64")]
    pub index: i64,
    #[serde(default)]
    pub track: Option<SyncTrack>,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct SyncDevice {
    #[serde(default, deserialize_with = "null_string")]
    pub id: String,
    #[serde(default, deserialize_with = "null_string")]
    pub name: String,
    #[serde(default, deserialize_with = "null_string")]
    pub platform: String,
    #[serde(default, deserialize_with = "null_bool")]
    pub active: bool,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct SyncSnapshot {
    #[serde(default)]
    pub state: SyncState,
    #[serde(default, deserialize_with = "null_vec")]
    pub devices: Vec<SyncDevice>,
    #[serde(default, rename = "serverTime", deserialize_with = "null_i64")]
    pub server_time: i64,
    #[serde(default, rename = "deviceId")]
    pub device_id: Option<String>,
    #[serde(default)]
    pub token: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct SyncQueue {
    #[serde(default, deserialize_with = "null_i64")]
    pub version: i64,
    #[serde(default, deserialize_with = "null_i64")]
    pub index: i64,
    #[serde(default, deserialize_with = "null_vec")]
    pub queue: Vec<SyncTrack>,
}

// ---------------------------------------------------------------- QY 账号

#[derive(Debug, Clone, Default, Deserialize)]
pub struct AccountAuth {
    #[serde(default, deserialize_with = "null_string")]
    pub token: String,
    #[serde(default, rename = "expiresAt", deserialize_with = "null_i64")]
    pub expires_at: i64,
    #[serde(default, deserialize_with = "null_string")]
    pub email: String,
}

#[derive(Debug, Clone, Default, Deserialize)]
pub struct CredentialDto {
    #[serde(default, deserialize_with = "null_string")]
    pub platform: String,
    #[serde(default, deserialize_with = "null_string")]
    pub cookie: String,
    #[serde(default, deserialize_with = "null_string")]
    pub uid: String,
    #[serde(default, deserialize_with = "null_string")]
    pub nickname: String,
    #[serde(default, deserialize_with = "null_string")]
    pub avatar: String,
    #[serde(default, rename = "updatedAt", deserialize_with = "null_i64")]
    pub updated_at: i64,
}

#[cfg(test)]
mod tests {
    use super::{Music, UpdateInfo};

    #[test]
    fn has_mv_accepts_boolean_and_numeric_json() {
        let numeric: Music = serde_json::from_str(r#"{"hasMv":1}"#).unwrap();
        let disabled: Music = serde_json::from_str(r#"{"hasMv":0}"#).unwrap();
        let boolean: Music = serde_json::from_str(r#"{"hasMv":true}"#).unwrap();

        assert!(numeric.has_mv);
        assert!(!disabled.has_mv);
        assert!(boolean.has_mv);
    }

    #[test]
    fn desktop_update_reads_shared_manifest() {
        let update: UpdateInfo = serde_json::from_str(
            r#"{
                "versionCode": 104,
                "versionName": "1.0.58",
                "desktopUrl": "https://example.com/QY-MUSIC-Desktop-1.0.58.zip",
                "desktopSize": 12610048,
                "desktopMd5": "abc"
            }"#,
        )
        .unwrap();

        assert_eq!(update.version_code, 104);
        assert_eq!(update.version_name, "1.0.58");
        assert!(update.desktop_url.ends_with(".zip"));
        assert_eq!(update.desktop_size, 12_610_048);
    }
}
