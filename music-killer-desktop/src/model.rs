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

fn null_bool<'de, D: Deserializer<'de>>(d: D) -> Result<bool, D::Error> {
    Ok(Option::<bool>::deserialize(d)?.unwrap_or_default())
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
