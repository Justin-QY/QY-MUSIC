use std::sync::{Mutex, OnceLock};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use reqwest::header::SET_COOKIE;
use serde::Deserialize;
use serde_json::Value;

use crate::model::{Account, Music, PlayInfo, PlayList, QrCreate, QrPoll};

const WEB_UA: &str =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36";
const PASSPORT_UA: &str =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) SodaMusic/3.1.0 Chrome/136.0.7103.59 Safari/537.36";
const PC_UA: &str = "LunaPC/3.3.0(359450208)";
const SEO_TRACK_URL: &str = "https://beta-luna.douyin.com/luna/h5/seo_track";
const PASSPORT_BASE: &str = "https://api.qishui.com/passport/web";
const PC_BASE: &str = "https://api.qishui.com/luna/pc";
const APP_ID: &str = "386088";

static LOGIN_SESSION: OnceLock<Mutex<Option<LoginSession>>> = OnceLock::new();
static SMS_LOGIN_SESSION: OnceLock<Mutex<Option<SmsLoginSession>>> = OnceLock::new();

pub struct Soda {
    http: reqwest::Client,
    cookie: String,
}

#[derive(Debug, Clone)]
struct LoginSession {
    token: String,
    cookies: String,
    expires_at: u128,
}

#[derive(Debug, Clone)]
struct SmsLoginSession {
    mobile: String,
    cookies: String,
    sent_at: u128,
}

#[derive(Debug, Default, Deserialize)]
struct SodaTrack {
    #[serde(default)]
    id: String,
    #[serde(default)]
    duration: i64,
}

#[derive(Debug, Default, Deserialize)]
struct TrackDetailResponse {
    #[serde(default)]
    track_player: TrackPlayer,
    #[serde(default)]
    seo_track: SeoTrack,
    #[serde(default)]
    lyric: LyricContent,
    #[serde(default)]
    track: SodaTrack,
}

#[derive(Debug, Default, Deserialize)]
struct TrackPlayer {
    #[serde(default)]
    url_player_info: String,
    #[serde(default)]
    video_model: Option<Value>,
}

#[derive(Debug, Default, Deserialize)]
struct SeoTrack {
    #[serde(default)]
    track: SodaTrack,
    #[serde(default)]
    lyric: LyricContent,
}

#[derive(Debug, Default, Deserialize)]
struct LyricContent {
    #[serde(default)]
    content: String,
}

#[derive(Debug, Clone)]
struct StreamCandidate {
    url: String,
    duration: f64,
    format: String,
    bitrate: i64,
    encrypted: bool,
}

impl Soda {
    pub fn new(cookie: &str) -> Result<Self, String> {
        let http = reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(12))
            .timeout(Duration::from_secs(45))
            .build()
            .map_err(|e| format!("汽水网络客户端初始化失败：{e}"))?;
        Ok(Self {
            http,
            cookie: cookie.trim().to_string(),
        })
    }

    pub async fn create_login_challenge(&self) -> Result<QrCreate, String> {
        let url = format!(
            "{PASSPORT_BASE}/get_qrcode/?{}&next={}&need_logo=false&need_short_url=false&is_frontier=true",
            passport_query(),
            url_encode("https://api.qishui.com"),
        );
        let response = self
            .http
            .get(url)
            .header("User-Agent", PASSPORT_UA)
            .header("Accept", "application/json")
            .send()
            .await
            .map_err(|e| format!("创建汽水登录二维码失败：{e}"))?;
        let status = response.status();
        let set_cookies = response_cookies(response.headers());
        let text = response
            .text()
            .await
            .map_err(|e| format!("读取汽水登录二维码失败：{e}"))?;
        if !status.is_success() {
            return Err(format!("汽水登录接口返回 HTTP {status}"));
        }
        let body: Value =
            serde_json::from_str(&text).map_err(|e| format!("汽水登录数据格式错误：{e}"))?;
        let data = body.get("data").unwrap_or(&body);
        let token = first_text(data, &["token"]);
        if token.is_empty() {
            let message = first_text(&body, &["message"]);
            return Err(if message.is_empty() {
                "汽水登录二维码创建失败".to_string()
            } else {
                message
            });
        }
        let image = first_text(data, &["qrcode"]);
        if image.is_empty() {
            return Err("汽水没有返回登录二维码".to_string());
        }
        let expires_at = first_i64(data, &["expire_time"])
            .filter(|value| *value > 0)
            .map(|value| value as u128 * 1_000)
            .unwrap_or_else(|| now_ms() + 5 * 60_000);
        if let Ok(mut slot) = login_session().lock() {
            *slot = Some(LoginSession {
                token: token.clone(),
                cookies: merge_cookies("", &set_cookies),
                expires_at,
            });
        }
        Ok(QrCreate {
            key: token,
            image,
            ..Default::default()
        })
    }

    pub async fn poll_login(&self, token: &str) -> Result<QrPoll, String> {
        let session = login_session()
            .lock()
            .map_err(|_| "汽水登录会话不可用".to_string())?
            .clone()
            .filter(|session| session.token == token)
            .ok_or_else(|| "登录会话不存在，请刷新二维码".to_string())?;
        if now_ms() >= session.expires_at {
            return Ok(QrPoll {
                status: "expired".to_string(),
                message: "二维码已过期".to_string(),
                ..Default::default()
            });
        }

        let url = format!("{PASSPORT_BASE}/check_qrconnect/?{}", passport_query());
        let body = form_body(&[
            ("need_logo", "false"),
            ("need_short_url", "false"),
            ("is_frontier", "true"),
            ("token", token),
            ("is_new_login", "1"),
            ("next", "https://api.qishui.com"),
        ]);
        let response = self
            .http
            .post(url)
            .header("User-Agent", PASSPORT_UA)
            .header("Accept", "application/json")
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Cookie", &session.cookies)
            .body(body)
            .send()
            .await
            .map_err(|e| format!("轮询汽水登录状态失败：{e}"))?;
        let status_code = response.status();
        let set_cookies = response_cookies(response.headers());
        let text = response
            .text()
            .await
            .map_err(|e| format!("读取汽水登录状态失败：{e}"))?;
        if !status_code.is_success() {
            return Err(format!("汽水登录接口返回 HTTP {status_code}"));
        }
        let cookies = merge_cookies(&session.cookies, &set_cookies);
        if let Ok(mut slot) = login_session().lock() {
            if let Some(current) = slot.as_mut() {
                current.cookies = cookies.clone();
            }
        }
        if has_login_cookie(&cookies) {
            return Ok(QrPoll {
                status: "success".to_string(),
                cookie: cookies,
                ..Default::default()
            });
        }

        let body: Value =
            serde_json::from_str(&text).map_err(|e| format!("汽水登录数据格式错误：{e}"))?;
        let data = body.get("data").unwrap_or(&body);
        let error_code = first_i64(data, &["error_code"]).unwrap_or(0);
        let account_flow = first_text(data, &["account_flow"]).to_ascii_lowercase();
        let status = first_text(data, &["status"]).to_ascii_lowercase();
        let (status, message) = if error_code == 7 {
            ("waiting", "二维码请求冷却中")
        } else if error_code == 2046 || account_flow == "verify" {
            ("verify", "汽水要求短信验证，请改用 Cookie 登录")
        } else if status == "expired" {
            ("expired", "二维码已过期")
        } else if status == "confirmed" || status == "scanned" {
            ("scanned", "已扫码，请在手机上确认")
        } else {
            ("waiting", "")
        };
        Ok(QrPoll {
            status: status.to_string(),
            message: message.to_string(),
            ..Default::default()
        })
    }

    /// 汽水官方手机号短信登录。验证码会话只保存在本机内存中。
    pub async fn send_login_code(&self, mobile: &str) -> Result<String, String> {
        let mobile = require_chinese_mobile(mobile)?;
        let previous = sms_login_session()
            .lock()
            .map_err(|_| "汽水验证码会话不可用".to_string())?
            .clone()
            .filter(|session| {
                session.mobile == mobile && now_ms().saturating_sub(session.sent_at) < 10 * 60_000
            });
        let url = format!("{PASSPORT_BASE}/send_code/?{}", passport_sms_query());
        let body = form_body(&[("mobile", format!("+86 {mobile}").as_str()), ("type", "24")]);
        let mut request = self
            .http
            .post(url)
            .header("User-Agent", PASSPORT_UA)
            .header("Accept", "application/json, text/plain, */*")
            .header("Content-Type", "application/x-www-form-urlencoded")
            .body(body);
        if let Some(session) = previous.as_ref() {
            request = request.header("Cookie", &session.cookies);
        }
        let response = request
            .send()
            .await
            .map_err(|e| format!("发送汽水验证码失败：{e}"))?;
        let status = response.status();
        let set_cookies = response_cookies(response.headers());
        let text = response
            .text()
            .await
            .map_err(|e| format!("读取汽水验证码结果失败：{e}"))?;
        if !status.is_success() {
            return Err(format!("汽水验证码接口返回 HTTP {status}"));
        }
        let body: Value =
            serde_json::from_str(&text).map_err(|e| format!("汽水验证码数据格式错误：{e}"))?;
        let data = body.get("data").unwrap_or(&Value::Null);
        if let Some(error) = passport_error(&body, data) {
            return Err(error);
        }
        let base = previous
            .as_ref()
            .map(|session| session.cookies.as_str())
            .unwrap_or("");
        let cookies = merge_cookies(base, &set_cookies);
        *sms_login_session()
            .lock()
            .map_err(|_| "汽水验证码会话不可用".to_string())? = Some(SmsLoginSession {
            mobile,
            cookies,
            sent_at: now_ms(),
        });
        Ok("验证码已发送".to_string())
    }

    pub async fn login_with_sms(&self, mobile: &str, code: &str) -> Result<String, String> {
        let mobile = require_chinese_mobile(mobile)?;
        let code = code.trim();
        if code.len() != 4 || !code.chars().all(|ch| ch.is_ascii_digit()) {
            return Err("请输入 4 位验证码".to_string());
        }
        let session = sms_login_session()
            .lock()
            .map_err(|_| "汽水验证码会话不可用".to_string())?
            .clone()
            .filter(|session| session.mobile == mobile)
            .filter(|session| now_ms().saturating_sub(session.sent_at) < 10 * 60_000)
            .ok_or_else(|| "验证码会话已失效，请重新获取".to_string())?;
        let url = format!("{PASSPORT_BASE}/sms_login/?{}", passport_sms_query());
        let body = form_body(&[("mobile", format!("+86 {mobile}").as_str()), ("code", code)]);
        let response = self
            .http
            .post(url)
            .header("User-Agent", PASSPORT_UA)
            .header("Accept", "application/json, text/plain, */*")
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Cookie", &session.cookies)
            .body(body)
            .send()
            .await
            .map_err(|e| format!("汽水短信登录失败：{e}"))?;
        let status = response.status();
        let set_cookies = response_cookies(response.headers());
        let text = response
            .text()
            .await
            .map_err(|e| format!("读取汽水短信登录结果失败：{e}"))?;
        if !status.is_success() {
            return Err(format!("汽水短信登录接口返回 HTTP {status}"));
        }
        let cookies = merge_cookies(&session.cookies, &set_cookies);
        if has_login_cookie(&cookies) {
            if let Ok(mut slot) = sms_login_session().lock() {
                *slot = None;
            }
            return Ok(cookies);
        }
        let body: Value =
            serde_json::from_str(&text).map_err(|e| format!("汽水短信登录数据格式错误：{e}"))?;
        let data = body.get("data").unwrap_or(&Value::Null);
        let error_code = first_i64(data, &["error_code"]).unwrap_or(0);
        if error_code == 2046 {
            return Err("汽水触发安全验证，请改用扫码或 Cookie 登录".to_string());
        }
        Err(passport_error(&body, data).unwrap_or_else(|| "验证码错误或已失效".to_string()))
    }

    pub fn clear_sms_login_session() {
        if let Ok(mut slot) = sms_login_session().lock() {
            *slot = None;
        }
    }

    pub async fn account(&self, cookie: &str) -> Result<Account, String> {
        let cookie = cookie.trim();
        if !has_login_cookie(cookie) {
            return Err("Cookie 中缺少汽水登录态".to_string());
        }
        let body = self.fetch_pc_json("/me", cookie).await?;
        let me = body
            .get("my_info")
            .or_else(|| body.get("data").and_then(|value| value.get("my_info")))
            .unwrap_or(&Value::Null);
        let user_id = first_i64(me, &["id", "user_id"]).unwrap_or(0);
        if user_id <= 0 {
            return Err("汽水登录状态已失效".to_string());
        }
        let nickname = first_text(me, &["nickname", "public_name"]);
        let avatar = first_value(
            me,
            &[
                "larger_avatar_url",
                "avatar_larger",
                "avatar_url",
                "avatar_thumb",
            ],
        );
        Ok(Account {
            user_id,
            nickname: if nickname.is_empty() {
                format!("汽水用户 {user_id}")
            } else {
                nickname
            },
            avatar_url: image_url(avatar),
        })
    }

    pub async fn user_playlists(&self, cookie: &str, uid: i64) -> Result<Vec<PlayList>, String> {
        let cookie = cookie.trim();
        if !has_login_cookie(cookie) {
            return Ok(Vec::new());
        }
        let user_id = if uid > 0 {
            uid.to_string()
        } else {
            let body = self.fetch_pc_json("/me", cookie).await?;
            first_i64(
                body.get("my_info")
                    .or_else(|| body.get("data").and_then(|value| value.get("my_info")))
                    .unwrap_or(&Value::Null),
                &["id", "user_id"],
            )
            .map(|value| value.to_string())
            .unwrap_or_default()
        };
        if user_id.is_empty() {
            return Ok(Vec::new());
        }
        let path = format!(
            "/user/playlist?{}",
            pc_query(&[
                ("user_id", user_id.as_str()),
                ("cursor", ""),
                ("count", "100"),
            ])
        );
        let body = self.fetch_pc_json(&path, cookie).await?;
        let list = body
            .get("playlists")
            .or_else(|| body.get("data").and_then(|value| value.get("playlists")))
            .and_then(Value::as_array)
            .cloned()
            .unwrap_or_default();
        let mut playlists = Vec::new();
        for item in list {
            let Some(id) = first_i64(&item, &["id"]) else {
                continue;
            };
            let name = first_text(&item, &["title", "name"]);
            if name.is_empty() {
                continue;
            }
            let cover = image_url(first_value(&item, &["url_cover"]));
            let owner = item.get("owner").unwrap_or(&Value::Null);
            playlists.push(PlayList {
                id,
                name,
                desc: first_text(&item, &["desc", "description"]),
                img: cover.clone(),
                img700: cover,
                total: first_i64(&item, &["count_tracks"]).unwrap_or(0),
                uname: first_text(owner, &["public_name", "nickname"]),
                source: "qs".to_string(),
                ..Default::default()
            });
        }
        Ok(playlists)
    }

    pub async fn playlist_info(
        &self,
        cookie: &str,
        id: i64,
        page_no: i64,
        page_size: i64,
    ) -> Result<PlayList, String> {
        let page_no = page_no.max(1);
        let page_size = page_size.clamp(1, 100);
        let cursor = ((page_no - 1) * page_size).to_string();
        let count = page_size.to_string();
        let id_text = id.to_string();
        let path = format!(
            "/playlist/detail?{}",
            pc_query(&[
                ("playlist_id", id_text.as_str()),
                ("cursor", cursor.as_str()),
                ("count", count.as_str()),
            ])
        );
        let body = self.fetch_pc_json(&path, cookie).await?;
        let meta = body.get("playlist").unwrap_or(&Value::Null);
        let title = first_text(meta, &["title", "name"]);
        let cover = image_url(first_value(meta, &["url_cover"]));
        let owner = meta.get("owner").unwrap_or(&Value::Null);
        let mut songs = Vec::new();
        let mut seen = std::collections::HashSet::new();
        for item in body
            .get("media_resources")
            .and_then(Value::as_array)
            .into_iter()
            .flatten()
        {
            if first_text(item, &["type"]) != "" && first_text(item, &["type"]) != "track" {
                continue;
            }
            let entity = item.get("entity").unwrap_or(&Value::Null);
            let track = entity
                .get("track_wrapper")
                .and_then(|value| value.get("track"))
                .or_else(|| entity.get("track"))
                .unwrap_or(&Value::Null);
            let Some(music) = music_from_playlist_track(track, &cover) else {
                continue;
            };
            if seen.insert(music.source_id.clone()) {
                songs.push(music);
            }
        }
        let total = first_i64(&body, &["total", "total_count"])
            .or_else(|| first_i64(meta, &["count_tracks"]))
            .unwrap_or(cursor.parse::<i64>().unwrap_or(0) + songs.len() as i64);
        Ok(PlayList {
            id,
            name: if title.is_empty() {
                format!("汽水歌单 {id}")
            } else {
                title
            },
            desc: first_text(meta, &["desc", "description"]),
            img: cover.clone(),
            img700: cover,
            total,
            uname: first_text(owner, &["public_name", "nickname"]),
            source: "qs".to_string(),
            music_list: songs,
            ..Default::default()
        })
    }

    pub async fn play_info(&self, music: &Music, quality: &str) -> Result<PlayInfo, String> {
        let track_id = track_id_of(music)?;
        let detail = self.fetch_track_detail(track_id).await?;
        let full_duration = track_duration_seconds(detail.primary_track().duration);
        let mut candidates = Vec::new();
        if let Some(value) = detail.track_player.video_model.as_ref() {
            collect_streams(value, 0.0, &mut candidates);
        }
        if candidates.iter().all(|candidate| candidate.encrypted) {
            candidates.clear();
        }
        if candidates.is_empty() && !detail.track_player.url_player_info.trim().is_empty() {
            if let Ok(value) = self
                .fetch_player_info(&detail.track_player.url_player_info)
                .await
            {
                collect_streams(&value, full_duration as f64, &mut candidates);
            }
        }

        let encrypted_only =
            !candidates.is_empty() && candidates.iter().all(|candidate| candidate.encrypted);
        let plain: Vec<StreamCandidate> = candidates
            .iter()
            .filter(|candidate| !candidate.encrypted && !candidate.url.trim().is_empty())
            .cloned()
            .collect();
        if plain.is_empty() {
            return Err(if encrypted_only {
                "该汽水歌曲使用版权加密流，当前版本无法直接播放".to_string()
            } else {
                "汽水没有返回可播放音源".to_string()
            });
        }
        let mut selected = select_stream(&plain, quality);
        if selected.duration <= 0.0 {
            selected.duration = full_duration as f64;
        }
        if full_duration > 0
            && selected.duration > 0.0
            && selected.duration + 5.0 < full_duration as f64
        {
            return Err(format!(
                "该汽水歌曲仅提供 {:.0} 秒试听，需要汽水会员权益才能播放完整版",
                selected.duration
            ));
        }

        let format = normalize_format(&selected.format, &selected.url);
        Ok(PlayInfo {
            bitrate: selected.bitrate,
            duration: selected.duration.round().max(0.0) as i64,
            format,
            music_id: music.id,
            url: secure_url(&selected.url),
            source: "qs".to_string(),
        })
    }

    pub async fn lyric(&self, music: &Music) -> Result<String, String> {
        let detail = self.fetch_track_detail(track_id_of(music)?).await?;
        let raw = if !detail.seo_track.lyric.content.trim().is_empty() {
            detail.seo_track.lyric.content
        } else {
            detail.lyric.content
        };
        let lyric = timed_lyric_to_lrc(&raw);
        if lyric.trim().is_empty() {
            return Err("该汽水歌曲暂无歌词".to_string());
        }
        Ok(lyric)
    }

    async fn fetch_track_detail(&self, track_id: &str) -> Result<TrackDetailResponse, String> {
        let mut url =
            reqwest::Url::parse(SEO_TRACK_URL).map_err(|e| format!("汽水歌曲地址错误：{e}"))?;
        url.query_pairs_mut()
            .append_pair("track_id", track_id)
            .append_pair("device_platform", "web");
        let mut request = self.http.get(url).header("User-Agent", WEB_UA);
        if !self.cookie.is_empty() {
            request = request.header("Cookie", &self.cookie);
        }
        let response = request
            .send()
            .await
            .map_err(|e| format!("获取汽水歌曲失败：{e}"))?;
        let status = response.status();
        let body = response
            .bytes()
            .await
            .map_err(|e| format!("读取汽水歌曲失败：{e}"))?;
        if !status.is_success() {
            return Err(format!("汽水歌曲接口返回 HTTP {status}"));
        }
        if body.is_empty() {
            return Err("汽水歌曲接口返回空数据".to_string());
        }
        serde_json::from_slice(&body).map_err(|e| format!("汽水歌曲信息格式错误：{e}"))
    }

    async fn fetch_player_info(&self, url: &str) -> Result<Value, String> {
        let mut request = self.http.get(url).header("User-Agent", WEB_UA);
        if !self.cookie.is_empty() {
            request = request.header("Cookie", &self.cookie);
        }
        let response = request
            .send()
            .await
            .map_err(|e| format!("获取汽水播放信息失败：{e}"))?;
        let status = response.status();
        let body = response
            .bytes()
            .await
            .map_err(|e| format!("读取汽水播放信息失败：{e}"))?;
        if !status.is_success() {
            return Err(format!("汽水播放信息接口返回 HTTP {status}"));
        }
        serde_json::from_slice(&body).map_err(|e| format!("汽水播放信息格式错误：{e}"))
    }

    async fn fetch_pc_json(&self, path: &str, cookie: &str) -> Result<Value, String> {
        let separator = if path.contains('?') { '&' } else { '?' };
        let url = format!("{PC_BASE}{path}{separator}{}", pc_query(&[]));
        let response = self
            .http
            .get(url)
            .header("User-Agent", PC_UA)
            .header("Accept", "application/json")
            .header("Cookie", cookie)
            .header("x-luna-background-type", "foreground")
            .header("x-luna-is-background-req", "0")
            .header("x-luna-is-local-user", "1")
            .send()
            .await
            .map_err(|e| format!("请求汽水账号数据失败：{e}"))?;
        let status = response.status();
        let text = response
            .text()
            .await
            .map_err(|e| format!("读取汽水账号数据失败：{e}"))?;
        if !status.is_success() {
            return Err(format!("汽水账号接口返回 HTTP {status}"));
        }
        if text.trim().is_empty() {
            return Err("汽水账号接口返回空数据".to_string());
        }
        serde_json::from_str(&text).map_err(|e| format!("汽水账号数据格式错误：{e}"))
    }
}

impl TrackDetailResponse {
    fn primary_track(&self) -> &SodaTrack {
        if !self.seo_track.track.id.trim().is_empty() {
            &self.seo_track.track
        } else {
            &self.track
        }
    }
}

fn login_session() -> &'static Mutex<Option<LoginSession>> {
    LOGIN_SESSION.get_or_init(|| Mutex::new(None))
}

fn sms_login_session() -> &'static Mutex<Option<SmsLoginSession>> {
    SMS_LOGIN_SESSION.get_or_init(|| Mutex::new(None))
}

fn now_ms() -> u128 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_millis())
        .unwrap_or(0)
}

fn response_cookies(headers: &reqwest::header::HeaderMap) -> Vec<String> {
    headers
        .get_all(SET_COOKIE)
        .iter()
        .filter_map(|value| value.to_str().ok())
        .map(str::to_string)
        .collect()
}

fn passport_query() -> String {
    let now = now_ms().to_string();
    let next = (now_ms() + 1).to_string();
    form_body(&[
        ("passport_jssdk_version", "2.4.13"),
        ("passport_jssdk_type", "normal"),
        ("is_from_ttaccountsdk", "1"),
        ("aid", APP_ID),
        ("language", "zh"),
        ("is_new_login", "1"),
        ("is_from_iesaccountsaas", "1"),
        ("device_id", &now),
        ("install_id", &next),
        ("did", &now),
        ("iid", &next),
        ("device_platform", "PC"),
        ("version_code", "3.3.0"),
        ("account_sdk_source", "web"),
        ("p_js_v", "2.4.13"),
        ("p_js_t", "pro"),
        ("p_zt", "3.3.5"),
        ("p_ver", "1.0.29"),
        ("request_host", "app://resources"),
        ("p_bd", "1.0.0.41"),
    ])
}

fn passport_sms_query() -> String {
    let now = now_ms().to_string();
    let next = (now_ms() + 1).to_string();
    form_body(&[
        ("passport_jssdk_version", "3.0.29"),
        ("passport_jssdk_type", "normal"),
        ("account_sdk_source", "web"),
        ("is_from_ttaccountsdk", "1"),
        ("aid", APP_ID),
        ("language", "zh"),
        ("is_new_login", "1"),
        ("is_from_iesaccountsaas", "1"),
        ("device_id", &now),
        ("install_id", &next),
        ("did", &now),
        ("iid", &next),
        ("device_platform", "PC"),
        ("version_code", "2.1.0"),
    ])
}

fn pc_query(extra: &[(&str, &str)]) -> String {
    let now = now_ms().to_string();
    let next = (now_ms() + 1).to_string();
    let mut pairs = vec![
        ("aid", APP_ID),
        ("app_name", "luna_pc"),
        ("region", "cn"),
        ("geo_region", "cn"),
        ("os_region", "cn"),
        ("device_id", now.as_str()),
        ("iid", next.as_str()),
        ("version_name", "3.3.0"),
        ("version_code", "30030000"),
        ("channel", "official"),
        ("ac", "wifi"),
        ("tz_name", "Asia/Shanghai"),
        ("device_platform", "windows"),
        ("device_type", "Windows"),
        ("os_version", "Windows 11"),
        ("fp", now.as_str()),
    ];
    pairs.extend_from_slice(extra);
    form_body(&pairs)
}

fn form_body(values: &[(&str, &str)]) -> String {
    values
        .iter()
        .map(|(key, value)| format!("{}={}", url_encode(key), url_encode(value)))
        .collect::<Vec<_>>()
        .join("&")
}

fn url_encode(value: &str) -> String {
    let mut output = String::with_capacity(value.len());
    for byte in value.bytes() {
        if byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_' | b'.' | b'~') {
            output.push(byte as char);
        } else if byte == b' ' {
            output.push('+');
        } else {
            output.push_str(&format!("%{byte:02X}"));
        }
    }
    output
}

fn first_value<'a>(value: &'a Value, keys: &[&str]) -> Option<&'a Value> {
    keys.iter()
        .filter_map(|key| value.get(*key))
        .find(|value| !value.is_null())
}

fn first_text(value: &Value, keys: &[&str]) -> String {
    first_value(value, keys)
        .and_then(|value| match value {
            Value::String(text) => Some(text.trim().to_string()),
            Value::Number(number) => Some(number.to_string()),
            Value::Bool(flag) => Some(flag.to_string()),
            _ => None,
        })
        .unwrap_or_default()
}

fn first_i64(value: &Value, keys: &[&str]) -> Option<i64> {
    first_value(value, keys).and_then(|value| match value {
        Value::Number(number) => number.as_i64(),
        Value::String(text) => text.trim().parse::<i64>().ok(),
        _ => None,
    })
}

fn passport_error(body: &Value, data: &Value) -> Option<String> {
    let error_code = first_i64(data, &["error_code"]).unwrap_or(0);
    let description = first_text(data, &["description"]);
    let message = first_text(body, &["message"]);
    if error_code == 0
        && description.is_empty()
        && (message.is_empty()
            || message.eq_ignore_ascii_case("success")
            || message.eq_ignore_ascii_case("ok"))
    {
        return None;
    }
    Some(if !description.is_empty() {
        description
    } else if message.eq_ignore_ascii_case("error") {
        "登录失败，请稍后重试".to_string()
    } else if message.is_empty() {
        "登录失败，请稍后重试".to_string()
    } else {
        message
    })
}

fn require_chinese_mobile(value: &str) -> Result<String, String> {
    let digits: String = value.chars().filter(|ch| ch.is_ascii_digit()).collect();
    let mobile = if digits.len() > 11 {
        digits[digits.len() - 11..].to_string()
    } else {
        digits
    };
    if mobile.len() == 11 && mobile.starts_with('1') && mobile.chars().all(|ch| ch.is_ascii_digit())
    {
        Ok(mobile)
    } else {
        Err("请输入正确的手机号".to_string())
    }
}

fn image_url(value: Option<&Value>) -> String {
    let Some(value) = value else {
        return String::new();
    };
    if let Some(text) = value.as_str() {
        return secure_url(text);
    }
    let direct = first_text(value, &["url", "avatar_url"]);
    if direct.starts_with("http") || direct.starts_with("//") {
        return secure_url(&direct);
    }
    if let Some(first) = value
        .get("urls")
        .and_then(Value::as_array)
        .and_then(|urls| urls.first())
        .and_then(Value::as_str)
    {
        if first.starts_with("http") || first.starts_with("//") {
            return secure_url(first);
        }
    }
    let uri = first_text(value, &["uri"]);
    let prefix = first_text(value, &["template_prefix"]);
    if !uri.is_empty() && !prefix.is_empty() {
        return format!("https://p3-luna.douyinpic.com/img/{uri}~{prefix}-resize:200:200.png");
    }
    if direct.is_empty() {
        String::new()
    } else {
        secure_url(&direct)
    }
}

fn music_from_playlist_track(track: &Value, fallback_cover: &str) -> Option<Music> {
    let source_id = first_text(track, &["id"]);
    let name = first_text(track, &["name", "title"]);
    if source_id.is_empty() || name.is_empty() {
        return None;
    }
    let id = source_id.parse::<i64>().ok()?;
    let artist = track
        .get("artists")
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
        .map(|artist| first_text(artist, &["name"]))
        .filter(|name| !name.is_empty())
        .collect::<Vec<_>>()
        .join(" / ");
    let album = track.get("album").unwrap_or(&Value::Null);
    let cover = image_url(first_value(album, &["url_cover"]));
    let cover = if cover.is_empty() {
        fallback_cover.to_string()
    } else {
        cover
    };
    let duration = first_i64(track, &["duration"]).unwrap_or(0);
    Some(Music {
        id,
        name,
        artist,
        album: first_text(album, &["name"]),
        pic: cover.clone(),
        pic120: cover.clone(),
        album_pic: cover,
        source: "qs".to_string(),
        source_id,
        duration: track_duration_seconds(duration),
        ..Default::default()
    })
}

fn has_login_cookie(cookie: &str) -> bool {
    cookie.split(';').any(|part| {
        let Some((name, value)) = part.trim().split_once('=') else {
            return false;
        };
        matches!(
            name.trim(),
            "sessionid" | "sessionid_ss" | "sid_tt" | "sid_guard"
        ) && !value.trim().is_empty()
            && value.trim() != "0"
    })
}

fn merge_cookies(base: &str, set_cookies: &[String]) -> String {
    let mut merged = std::collections::BTreeMap::new();
    for part in base.split(';') {
        if let Some((name, value)) = part.trim().split_once('=') {
            if !name.trim().is_empty() {
                merged.insert(name.trim().to_string(), value.trim().to_string());
            }
        }
    }
    for header in set_cookies {
        let pair = header.split(';').next().unwrap_or_default();
        let Some((name, value)) = pair.split_once('=') else {
            continue;
        };
        let name = name.trim();
        let value = value.trim();
        if value.is_empty() && header.to_ascii_lowercase().contains("max-age=0") {
            merged.remove(name);
        } else if !name.is_empty() {
            merged.insert(name.to_string(), value.to_string());
        }
    }
    merged
        .into_iter()
        .map(|(name, value)| format!("{name}={value}"))
        .collect::<Vec<_>>()
        .join("; ")
}

fn secure_url(url: &str) -> String {
    let url = url.trim();
    if let Some(rest) = url.strip_prefix("//") {
        format!("https://{rest}")
    } else if let Some(rest) = url.strip_prefix("http://") {
        format!("https://{rest}")
    } else {
        url.to_string()
    }
}

fn track_id_of(music: &Music) -> Result<&str, String> {
    let id = music.source_id.trim();
    if !id.is_empty() {
        Ok(id)
    } else if music.id > 0 {
        // Music 借用期间无法返回临时字符串，因此调用方应始终保留 source_id。
        Err("汽水歌曲缺少 sourceId".to_string())
    } else {
        Err("汽水歌曲 ID 无效".to_string())
    }
}

fn track_duration_seconds(duration: i64) -> i64 {
    if duration > 1_000 {
        duration / 1_000
    } else {
        duration
    }
}

fn normalized_json(value: &Value) -> Value {
    let mut current = value.clone();
    for _ in 0..3 {
        let Value::String(text) = &current else {
            break;
        };
        match serde_json::from_str::<Value>(text) {
            Ok(parsed) => current = parsed,
            Err(_) => break,
        }
    }
    current
}

fn collect_streams(value: &Value, inherited_duration: f64, output: &mut Vec<StreamCandidate>) {
    let value = normalized_json(value);
    collect_streams_inner(&value, inherited_duration, output);
}

fn collect_streams_inner(
    value: &Value,
    inherited_duration: f64,
    output: &mut Vec<StreamCandidate>,
) {
    match value {
        Value::Object(map) => {
            let own_duration = first_f64(
                map,
                &["video_duration", "duration", "Duration", "videoDuration"],
            );
            let duration = if own_duration > 0.0 {
                normalize_seconds(own_duration)
            } else {
                inherited_duration
            };
            let main_url = first_string(
                map,
                &[
                    "main_url",
                    "MainPlayUrl",
                    "MainPlayURL",
                    "main_play_url",
                    "main_url",
                    "url",
                    "URL",
                    "play_url",
                ],
            );
            let backup_url = first_string(
                map,
                &[
                    "backup_url",
                    "BackupPlayUrl",
                    "BackupPlayURL",
                    "backup_play_url",
                    "backupUrls",
                ],
            );
            let url = if main_url.trim().is_empty() {
                backup_url
            } else {
                main_url
            };
            if !url.trim().is_empty() {
                let meta = map.get("video_meta").and_then(Value::as_object);
                let encrypt = map.get("encrypt_info").and_then(Value::as_object);
                let play_auth = first_string(map, &["play_auth", "PlayAuth"]);
                let encrypted = !play_auth.trim().is_empty()
                    || encrypt.is_some_and(|info| {
                        truthy(info.get("encrypt"))
                            || !first_string(info, &["spade_a", "SpadeA", "play_auth"])
                                .trim()
                                .is_empty()
                    });
                let own_format = first_string(map, &["format", "Format"]);
                let format = if own_format.trim().is_empty() {
                    meta.map(|m| first_string(m, &["vtype", "format", "codec_type"]))
                        .unwrap_or_default()
                } else {
                    own_format
                };
                let bitrate = map_i64(map, &["bitrate", "Bitrate", "bit_rate", "BitRate"]).max(
                    meta.map(|m| map_i64(m, &["real_bitrate", "bitrate", "br"]))
                        .unwrap_or(0),
                );
                output.push(StreamCandidate {
                    url,
                    duration,
                    format,
                    bitrate,
                    encrypted,
                });
            }
            for child in map.values() {
                collect_streams_inner(child, duration, output);
            }
        }
        Value::Array(items) => {
            for item in items {
                collect_streams_inner(item, inherited_duration, output);
            }
        }
        _ => {}
    }
}

fn first_string(map: &serde_json::Map<String, Value>, keys: &[&str]) -> String {
    keys.iter()
        .filter_map(|key| map.get(*key))
        .find_map(|value| match value {
            Value::String(text) => Some(text.trim().to_string()),
            Value::Number(number) => Some(number.to_string()),
            _ => None,
        })
        .unwrap_or_default()
}

fn first_f64(map: &serde_json::Map<String, Value>, keys: &[&str]) -> f64 {
    keys.iter()
        .filter_map(|key| map.get(*key))
        .find_map(|value| match value {
            Value::Number(number) => number.as_f64(),
            Value::String(text) => text.trim().parse::<f64>().ok(),
            _ => None,
        })
        .unwrap_or(0.0)
}

fn map_i64(map: &serde_json::Map<String, Value>, keys: &[&str]) -> i64 {
    keys.iter()
        .filter_map(|key| map.get(*key))
        .find_map(|value| match value {
            Value::Number(number) => number.as_i64(),
            Value::String(text) => text.trim().parse::<i64>().ok(),
            _ => None,
        })
        .unwrap_or(0)
}

fn truthy(value: Option<&Value>) -> bool {
    match value {
        Some(Value::Bool(value)) => *value,
        Some(Value::Number(value)) => value.as_i64().unwrap_or(0) != 0,
        Some(Value::String(value)) => {
            matches!(value.trim().to_ascii_lowercase().as_str(), "1" | "true")
        }
        _ => false,
    }
}

fn normalize_seconds(duration: f64) -> f64 {
    if duration > 10_000.0 {
        duration / 1_000.0
    } else {
        duration
    }
}

fn select_stream(candidates: &[StreamCandidate], quality: &str) -> StreamCandidate {
    let mut values = candidates.to_vec();
    values.sort_by_key(|candidate| candidate.bitrate);
    if quality == "128kmp3" {
        return values.first().cloned().unwrap_or_default();
    }
    let below_320: Vec<_> = values
        .iter()
        .filter(|candidate| candidate.bitrate == 0 || candidate.bitrate <= 321_000)
        .cloned()
        .collect();
    if quality == "320kmp3" && !below_320.is_empty() {
        return below_320.last().cloned().unwrap_or_default();
    }
    values.last().cloned().unwrap_or_default()
}

impl Default for StreamCandidate {
    fn default() -> Self {
        Self {
            url: String::new(),
            duration: 0.0,
            format: String::new(),
            bitrate: 0,
            encrypted: false,
        }
    }
}

fn normalize_format(format: &str, url: &str) -> String {
    let lower = format.trim().to_ascii_lowercase();
    if lower.contains("mp3") || url.to_ascii_lowercase().contains(".mp3") {
        "mp3".to_string()
    } else {
        "m4a".to_string()
    }
}

fn timed_lyric_to_lrc(raw: &str) -> String {
    if raw.trim().is_empty() {
        return String::new();
    }
    if raw
        .lines()
        .filter(|line| !line.trim().is_empty())
        .all(|line| !line.trim_start().starts_with('[') || line.trim_start().contains(']'))
        && raw.contains("[00:")
    {
        return raw.to_string();
    }
    let mut output = Vec::new();
    for line in raw.lines() {
        let line = line.trim();
        let Some(after_open) = line.strip_prefix('[') else {
            continue;
        };
        let Some(close) = after_open.find(']') else {
            continue;
        };
        let timing = &after_open[..close];
        let Some((start, _duration)) = timing.split_once(',') else {
            continue;
        };
        let Ok(start_ms) = start.trim().parse::<i64>() else {
            continue;
        };
        let text = strip_angle_tags(&after_open[close + 1..]);
        output.push(format!("{}{}", lrc_timestamp(start_ms), text.trim_end()));
    }
    output.join("\n")
}

fn strip_angle_tags(text: &str) -> String {
    let mut output = String::with_capacity(text.len());
    let mut in_tag = false;
    for ch in text.chars() {
        match ch {
            '<' => in_tag = true,
            '>' => in_tag = false,
            _ if !in_tag => output.push(ch),
            _ => {}
        }
    }
    output
}

fn lrc_timestamp(milliseconds: i64) -> String {
    let milliseconds = milliseconds.max(0);
    let minutes = milliseconds / 60_000;
    let seconds = (milliseconds % 60_000) / 1_000;
    let centiseconds = (milliseconds % 1_000) / 10;
    format!("[{minutes:02}:{seconds:02}.{centiseconds:02}]")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn converts_timed_soda_lyric_to_lrc() {
        let raw = "[61000,1200]<0,200,0>你<200,300,0>好\n[62500,900]世界";
        assert_eq!(timed_lyric_to_lrc(raw), "[01:01.00]你好\n[01:02.50]世界");
    }

    #[test]
    fn selects_quality_target() {
        let candidates = vec![
            StreamCandidate {
                url: "low".into(),
                bitrate: 64_000,
                ..Default::default()
            },
            StreamCandidate {
                url: "high".into(),
                bitrate: 256_000,
                ..Default::default()
            },
            StreamCandidate {
                url: "hires".into(),
                bitrate: 900_000,
                ..Default::default()
            },
        ];
        assert_eq!(select_stream(&candidates, "128kmp3").url, "low");
        assert_eq!(select_stream(&candidates, "320kmp3").url, "high");
        assert_eq!(select_stream(&candidates, "hiresflac").url, "hires");
    }

    #[tokio::test]
    #[ignore]
    async fn live_search_playback_and_lyric() {
        use std::io::Cursor;

        use rodio::Source;

        let soda = Soda::new("").unwrap();
        let music = Music {
            id: 7_079_108_477_955_622_943,
            name: "怪不得".to_string(),
            source: "qs".to_string(),
            source_id: "7079108477955622943".to_string(),
            duration: 263,
            ..Default::default()
        };
        let info = soda.play_info(&music, "320kmp3").await.unwrap();
        assert!(info.url.starts_with("https://"));
        assert!(info.duration >= 250);
        assert!(!soda.lyric(&music).await.unwrap().is_empty());

        let audio = soda
            .http
            .get(&info.url)
            .header("User-Agent", WEB_UA)
            .send()
            .await
            .unwrap()
            .bytes()
            .await
            .unwrap();
        let decoder = rodio::Decoder::new(Cursor::new(audio.to_vec())).unwrap();
        assert!(decoder.total_duration().unwrap().as_secs() >= 250);

        let preview = Music {
            id: 7_079_108_424_620_836_900,
            name: "芳草地".to_string(),
            source: "qs".to_string(),
            source_id: "7079108424620836900".to_string(),
            duration: 237,
            ..Default::default()
        };
        assert!(soda
            .play_info(&preview, "320kmp3")
            .await
            .unwrap_err()
            .contains("试听"));
    }
}
