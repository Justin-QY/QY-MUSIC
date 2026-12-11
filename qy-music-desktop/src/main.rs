#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod api;
mod audio;
mod model;
#[cfg(windows)]
mod mv_window;
mod soda;
mod store;
mod theme;
#[cfg(windows)]
mod web_login;
mod ws;

#[cfg(not(windows))]
mod web_login {
    use std::sync::mpsc::{channel, Receiver, Sender};

    #[derive(Debug)]
    pub enum Event {
        Cookie { platform: String, cookie: String },
        Closed,
        Failed { error: String },
    }

    pub fn start(_platform: &str) -> (Receiver<Event>, Sender<()>) {
        let (tx, rx) = channel();
        drop(tx);
        (rx, channel().0)
    }
}

#[cfg(not(windows))]
mod mv_window {
    use crate::model::MvInfo;

    pub struct Session;

    impl Session {
        pub fn close(&self) {}
    }

    pub fn start(_info: &MvInfo) -> Result<Session, String> {
        Err("MV 播放仅支持 Windows".to_string())
    }
}

use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc::Sender;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use eframe::egui;
use egui::{
    Align, Align2, Color32, FontId, Frame, Layout, Rect, Response, RichText, Sense, Stroke,
    StrokeKind, TextureHandle, TextureOptions, Vec2,
};

use api::Api;
use audio::{AudioCmd, AudioStatus};
use model::{
    Account, AccountAuth, CredentialDto, LxScript, LxStatus, Music, MusicRank, MvInfo, Page,
    PlayInfo, PlayList, SyncQueue, SyncSnapshot, SyncTrack, UpdateInfo,
};
use store::{audio_cache_dir, audio_cache_marker, trim_audio_cache, PlatformAccount, Store};
use theme::{Icon, Palette, ACCENT};

const DESKTOP_VERSION: &str = env!("CARGO_PKG_VERSION");
const DESKTOP_BUILD_CODE: u64 = 200;

#[derive(Clone, Copy, PartialEq, Eq)]
enum PageKind {
    Home,
    Ranks,
    Search,
    Favorites,
    Cloud,
    Settings,
    PlaylistView,
    RankView,
}

enum Msg {
    SyncEvent(u64, Box<Msg>),
    Home {
        playlists: Vec<PlayList>,
        ranks: Vec<MusicRank>,
    },
    HomeFailed,
    HomeCloudSongs(String, Vec<Music>),
    HomeCloudLists(String, Vec<PlayList>),
    Playlist {
        data: PlayList,
        page: i64,
        append: bool,
    },
    Rank {
        data: MusicRank,
        page: i64,
        append: bool,
    },
    Search {
        data: Page<Music>,
        page: i64,
        append: bool,
    },
    TrackReady {
        token: u64,
        path: PathBuf,
        duration: f64,
        /// 文件还在下载时带上的进度
        stream: Option<Arc<audio::DownloadState>>,
    },
    /// 当前这首歌加载失败（解析不到地址 / 下载失败）
    TrackFailed {
        token: u64,
        error: String,
    },
    Cover {
        url: String,
        image: egui::ColorImage,
    },
    CoverFailed(String),
    Lyric {
        key: (String, i64),
        text: String,
    },
    Account {
        platform: String,
        cookie: String,
        account: Account,
    },
    CloudEvent {
        platform: String,
        cookie: String,
        message: Box<Msg>,
    },
    CloudLiked(Vec<Music>),
    CloudPlaylists(Vec<PlayList>),
    CloudDailySongs(Vec<Music>),
    CloudDailyLists(Vec<PlayList>),
    CloudLoaded,
    CloudLoginFailed(String),
    SodaSmsCodeSent,
    SodaSmsLogin(String),
    SodaSmsFailed(String),
    QrImage {
        generation: u64,
        image: egui::ColorImage,
    },
    QrStatus {
        generation: u64,
        status: String,
    },
    QrSuccess {
        generation: u64,
        platform: String,
        cookie: String,
    },
    QrFailed {
        generation: u64,
        error: String,
    },
    LxStatus(LxStatus),
    LxScripts(Vec<LxScript>),
    LxToast(String),
    LxTest(api::LxTestItem),
    MvReady(MvInfo),
    MvFailed(String),
    DesktopUpdate(UpdateInfo),
    DesktopUpdateFailed(String),
    DesktopUpdateDownloaded(PathBuf),
    SearchFailed,
    SyncSnapshot(SyncSnapshot),
    SyncQueue(SyncQueue),
    SyncQueueView(SyncQueue),
    SyncFailed(String),
    /// 稍后补一次上报（音频状态是异步更新的，命令发出后要等一小会儿才准）
    SyncReportNow,
    SyncReported(Result<SyncSnapshot, String>, i64, u64, i64),
    /// 长连接推来了一份最新状态（原始 JSON）
    SyncPush(String),
    /// 长连接连上 / 断开
    SyncSocket(bool),
    AccountAuth(AccountAuth),
    AccountCredentials(String, Vec<CredentialDto>),
    AccountCodeSent,
    AccountResetOk,
    AccountFailed(String),
    Err(String),
}

#[derive(Clone)]
struct SyncSender {
    generation: u64,
    tx: tokio::sync::mpsc::UnboundedSender<Msg>,
}

impl SyncSender {
    fn send(&self, message: Msg) -> Result<(), tokio::sync::mpsc::error::SendError<Msg>> {
        self.tx
            .send(Msg::SyncEvent(self.generation, Box::new(message)))
    }
}

struct PlaylistDetail {
    id: i64,
    source: String,
    meta: Option<PlayList>,
    songs: Vec<Music>,
    page: i64,
    total: i64,
    loading: bool,
    requested: i64,
}

struct RankDetail {
    id: i64,
    meta: Option<MusicRank>,
    songs: Vec<Music>,
    page: i64,
    total: i64,
    loading: bool,
    requested: i64,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum LoginMethod {
    Qr,
    Phone,
    Web,
    Cookie,
}

impl LoginMethod {
    fn key(self) -> &'static str {
        match self {
            LoginMethod::Qr => "qr",
            LoginMethod::Phone => "phone",
            LoginMethod::Web => "web",
            LoginMethod::Cookie => "cookie",
        }
    }
}

struct WebLoginSession {
    platform: String,
    rx: std::sync::mpsc::Receiver<web_login::Event>,
    close_tx: std::sync::mpsc::Sender<()>,
}

struct CloudState {
    platform: String,
    cookie_input: String,
    account: Option<Account>,
    liked: Vec<Music>,
    playlists: Vec<PlayList>,
    daily_songs: Vec<Music>,
    daily_lists: Vec<PlayList>,
    loading: bool,
    loaded: bool,
    login_method: LoginMethod,
    qr_generation: u64,
    qr_platform: String,
    qr_texture: Option<TextureHandle>,
    qr_status: String,
    qr_busy: bool,
    phone_input: String,
    sms_code_input: String,
    sms_sending: bool,
    sms_cooldown_until: Option<Instant>,
    sms_status: String,
}

impl CloudState {
    fn new(store: &Store) -> Self {
        let platform = "wy".to_string();
        let acc = store.platform("wy").clone();
        Self {
            platform,
            cookie_input: acc.cookie.clone(),
            account: if acc.logged_in() {
                Some(Account {
                    user_id: acc.uid,
                    nickname: acc.nickname.clone(),
                    avatar_url: acc.avatar.clone(),
                })
            } else {
                None
            },
            liked: Vec::new(),
            playlists: Vec::new(),
            daily_songs: Vec::new(),
            daily_lists: Vec::new(),
            loading: false,
            loaded: false,
            login_method: LoginMethod::Qr,
            qr_generation: 0,
            qr_platform: String::new(),
            qr_texture: None,
            qr_status: String::new(),
            qr_busy: false,
            phone_input: String::new(),
            sms_code_input: String::new(),
            sms_sending: false,
            sms_cooldown_until: None,
            sms_status: String::new(),
        }
    }
}

struct PlayerState {
    queue: Vec<Music>,
    index: Option<usize>,
    token: u64,
    loading: bool,
    /// 当前这首歌加载失败（解析不到地址 / 下载失败），按播放时重新加载
    load_failed: bool,
    volume: f32,
    audio_tx: Sender<AudioCmd>,
    status: Arc<Mutex<AudioStatus>>,
    seek_preview: Option<f64>,
}

impl PlayerState {
    fn current(&self) -> Option<&Music> {
        self.index.and_then(|i| self.queue.get(i))
    }
}

/// 跨设备同步的本地状态（UI 线程持有，轮询结果通过 Msg 回来）
#[derive(Default)]
struct SyncClient {
    snapshot: Option<SyncSnapshot>,
    last_command_version: i64,
    last_queue_version: i64,
    shared_queue: Vec<Music>,
    shared_queue_version: i64,
    queue_fetch_pending: bool,
    last_reported_queue_size: i64,
    /// 上次上报的队列内容指纹，内容变了（即使首数一样）就重新上报整份队列
    last_queue_signature: u64,
    /// 拉到队列后要应用的 (index, position_ms, playing)
    pending: Option<(i64, i64, bool)>,
    /// 新歌加载完成后要补的 seek（秒）
    pending_seek: Option<f64>,
    last_report: Option<Instant>,
    report_busy: bool,
    received_at: Option<Instant>,
    last_attach: Option<Instant>,
    /// 上一轮本机是否是出声设备，用来区分「被切走」和「用户在本机点播放」
    was_active: bool,
    /// 正在接入账号会话，避免每秒重复发 attach
    attach_busy: bool,
    /// 上次推送平台登录态的时间
    last_credential_sync: Option<Instant>,
    /// 加载完成后因为「不是出声设备」被按住暂停，等用户点播放再放
    paused_by_sync: bool,
    /// 用户在本机点了播放、正在接管出声：以本机为准，不被旧状态拉回去
    takeover_pending: bool,
    /// 长连接是否在：在的话状态靠推送，轮询只做兜底
    socket_up: bool,
    busy: bool,
    error: Option<String>,
}

struct LrcLine {
    t: f64,
    text: String,
}

enum SongAction {
    Play(usize),
    Favorite(usize),
    Queue(usize),
}

struct TextureCache {
    map: HashMap<String, TextureHandle>,
    pending: HashSet<String>,
    tx: tokio::sync::mpsc::UnboundedSender<Msg>,
    rt: tokio::runtime::Handle,
    http: reqwest::Client,
}

impl TextureCache {
    fn new(rt: tokio::runtime::Handle, tx: tokio::sync::mpsc::UnboundedSender<Msg>) -> Self {
        Self {
            map: HashMap::new(),
            pending: HashSet::new(),
            tx,
            rt,
            http: reqwest::Client::new(),
        }
    }

    fn get(&mut self, ctx: &egui::Context, url: &str) -> Option<TextureHandle> {
        if url.trim().is_empty() {
            return None;
        }
        if let Some(texture) = self.map.get(url) {
            return Some(texture.clone());
        }
        if self.pending.insert(url.to_string()) {
            let url_owned = url.to_string();
            let tx = self.tx.clone();
            let http = self.http.clone();
            let ctx = ctx.clone();
            self.rt.spawn(async move {
                let result = async {
                    let resp = http.get(&url_owned).send().await.ok()?;
                    if !resp.status().is_success() {
                        return None;
                    }
                    let bytes = resp.bytes().await.ok()?;
                    let image = image::load_from_memory(&bytes).ok()?;
                    let image = image.thumbnail(512, 512).to_rgba8();
                    let (w, h) = image.dimensions();
                    Some(egui::ColorImage::from_rgba_unmultiplied(
                        [w as usize, h as usize],
                        image.as_raw(),
                    ))
                }
                .await;
                match result {
                    Some(image) => {
                        let _ = tx.send(Msg::Cover {
                            url: url_owned,
                            image,
                        });
                    }
                    None => {
                        let _ = tx.send(Msg::CoverFailed(url_owned));
                    }
                }
                // 让界面及时重绘
                ctx.request_repaint();
            });
        }
        None
    }
}

struct App {
    rt: tokio::runtime::Runtime,
    tx: tokio::sync::mpsc::UnboundedSender<Msg>,
    rx: tokio::sync::mpsc::UnboundedReceiver<Msg>,
    api: Api,
    store: Store,

    page: PageKind,
    back_page: PageKind,

    home_playlists: Vec<PlayList>,
    home_ranks: Vec<MusicRank>,
    home_loading: bool,
    home_cloud_songs: Vec<Music>,
    home_cloud_lists: Vec<PlayList>,

    search_keyword: String,
    search_source: String,
    search_results: Vec<Music>,
    search_page: i64,
    search_total: i64,
    search_loading: bool,
    /// 已经提交过搜索的关键字；`None` 表示还没搜过，显示居中的搜索落地页。
    search_submitted: Option<String>,
    /// 搜索框是否自动获得焦点（进入搜索页 / 点击历史词时用）。
    search_focus: bool,

    detail: Option<PlaylistDetail>,
    rank_detail: Option<RankDetail>,
    cloud: CloudState,

    player: PlayerState,
    textures: TextureCache,

    web_login: Option<WebLoginSession>,
    web_login_pending: Option<String>,
    mv_window: Option<mv_window::Session>,
    mv_loading: bool,
    desktop_update: Option<UpdateInfo>,
    desktop_update_checking: bool,
    desktop_update_downloading: bool,
    lx_status: Option<LxStatus>,
    lx_scripts: Vec<LxScript>,
    lx_loaded: bool,
    lx_loading: bool,
    lx_import_open: bool,
    lx_import_name: String,
    lx_import_code: String,
    lx_testing: bool,
    /// 最近一次落雪测试结果，按平台收集（wy / qq / kg）。
    lx_test_items: Vec<api::LxTestItem>,
    toast: Option<(String, Instant)>,
    last_error: Option<String>,
    fav_tab_songs: bool,
    queue_open: bool,
    lyrics_open: bool,
    lyric_lines: Vec<LrcLine>,
    lyric_for: Option<(String, i64)>,
    lyric_current: usize,
    lyric_scroll_line: Option<usize>,
    theme_dirty: bool,
    sync: SyncClient,
    device_sync_open: bool,
    device_name_editing: bool,
    device_name_input: String,
    /// 底栏「出声设备」小窗
    device_picker_open: bool,
    sync_gen: Arc<AtomicU64>,
    /// 长连接线程和轮询任务共享的「长连接是否在」标志
    sync_socket_up: Arc<AtomicBool>,
    account_error: Option<String>,
    account_email_input: String,
    account_password_input: String,
    /// 邮箱验证码输入
    account_code_input: String,
    /// login / register / reset
    account_mode: String,
    account_password_visible: bool,
    account_terms_checked: bool,
    account_terms_open: bool,
    /// 本地随机人机验证：输入正确后才允许提交当前账户操作
    account_security_code: String,
    account_security_input: String,
    account_security_error: bool,
    /// 验证码重发倒计时结束时间
    account_code_cooldown: Option<Instant>,
}

/// 查询参数里用到的简单百分号编码（会话 id、设备 id、令牌都是普通字符）
fn url_enc(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for byte in value.bytes() {
        match byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(byte as char)
            }
            _ => out.push_str(&format!("%{byte:02X}")),
        }
    }
    out
}

fn new_account_security_code() -> String {
    use rand::Rng;

    const ALPHABET: &[u8] = b"ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    let mut rng = rand::thread_rng();
    (0..4)
        .map(|_| ALPHABET[rng.gen_range(0..ALPHABET.len())] as char)
        .collect()
}

/// 同一会话里版本号更小的状态是过期的（长连接推送和轮询结果可能乱序到达）
fn sync_diagnostic(message: &str) {
    if let Some(path) = std::env::var_os("QYMUSIC_DIAGNOSTIC_LOG") {
        use std::io::Write;
        if let Ok(mut file) = std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(path)
        {
            let _ = writeln!(file, "{message}");
        }
    }
}

fn is_stale_snapshot(current: Option<&SyncSnapshot>, incoming: &SyncSnapshot) -> bool {
    match current {
        Some(current) => {
            current.state.session_id == incoming.state.session_id
                && (incoming.state.version < current.state.version
                    || incoming.state.version == current.state.version
                        && incoming.server_time < current.server_time)
        }
        None => false,
    }
}

impl App {
    fn sync_sender(&self) -> SyncSender {
        SyncSender {
            generation: self.sync_gen.load(Ordering::SeqCst),
            tx: self.tx.clone(),
        }
    }
    fn new(cc: &eframe::CreationContext<'_>) -> Self {
        theme::setup_fonts(&cc.egui_ctx);

        let rt = tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .build()
            .expect("无法创建异步运行时");
        let (tx, rx) = tokio::sync::mpsc::unbounded_channel();
        let store = Store::load();
        let audio = audio::spawn();
        let _ = audio.tx.send(AudioCmd::SetVolume(store.volume));

        let api = Api::new(&store.catalog_source);
        api.set_account_token(&store.account_token);
        let cloud = CloudState::new(&store);
        let player = PlayerState {
            queue: Vec::new(),
            index: None,
            token: 0,
            loading: false,
            load_failed: false,
            volume: store.volume,
            audio_tx: audio.tx,
            status: audio.status,
            seek_preview: None,
        };
        let textures = TextureCache::new(rt.handle().clone(), tx.clone());

        let mut app = App {
            rt,
            tx,
            rx,
            api,
            store,
            page: PageKind::Home,
            back_page: PageKind::Home,
            home_playlists: Vec::new(),
            home_ranks: Vec::new(),
            home_loading: false,
            home_cloud_songs: Vec::new(),
            home_cloud_lists: Vec::new(),
            search_keyword: String::new(),
            search_source: "wy".to_string(),
            search_results: Vec::new(),
            search_page: 0,
            search_total: 0,
            search_loading: false,
            search_submitted: None,
            search_focus: true,
            detail: None,
            rank_detail: None,
            cloud,
            player,
            textures,
            web_login: None,
            web_login_pending: None,
            mv_window: None,
            mv_loading: false,
            desktop_update: None,
            desktop_update_checking: false,
            desktop_update_downloading: false,
            lx_status: None,
            lx_scripts: Vec::new(),
            lx_loaded: false,
            lx_loading: false,
            lx_import_open: false,
            lx_import_name: "custom.js".to_string(),
            lx_import_code: String::new(),
            lx_testing: false,
            lx_test_items: Vec::new(),
            toast: None,
            last_error: None,
            fav_tab_songs: true,
            queue_open: false,
            lyrics_open: false,
            lyric_lines: Vec::new(),
            lyric_for: None,
            lyric_current: 0,
            lyric_scroll_line: None,
            theme_dirty: true,
            sync: SyncClient::default(),
            device_sync_open: false,
            device_name_editing: false,
            device_name_input: String::new(),
            device_picker_open: false,
            sync_gen: Arc::new(AtomicU64::new(0)),
            sync_socket_up: Arc::new(AtomicBool::new(false)),
            account_error: None,
            account_email_input: String::new(),
            account_password_input: String::new(),
            account_code_input: String::new(),
            account_mode: "login".to_string(),
            account_password_visible: false,
            account_terms_checked: false,
            account_terms_open: false,
            account_security_code: new_account_security_code(),
            account_security_input: String::new(),
            account_security_error: false,
            account_code_cooldown: None,
        };
        app.load_home();
        app.ensure_device_identity();
        app.start_sync_poll();
        if app.account_logged_in() {
            app.start_account_attach();
            app.download_credentials();
        }
        app
    }

    fn apply_theme(&mut self, ctx: &egui::Context) {
        if !self.theme_dirty {
            return;
        }
        self.theme_dirty = false;
        theme::apply(ctx, self.store.theme == "light");
    }

    fn save_store(&self) {
        self.store.save();
    }

    fn check_desktop_update(&mut self) {
        if self.desktop_update_checking || self.desktop_update_downloading {
            return;
        }
        self.desktop_update_checking = true;
        let api = self.api.clone();
        let tx = self.tx.clone();
        self.rt.spawn(async move {
            let message = match api.latest_update().await {
                Ok(info) => Msg::DesktopUpdate(info),
                Err(error) => Msg::DesktopUpdateFailed(error),
            };
            let _ = tx.send(message);
        });
    }

    fn download_desktop_update(&mut self) {
        let Some(info) = self.desktop_update.clone() else {
            return;
        };
        if self.desktop_update_downloading {
            return;
        }
        let url = info.desktop_url.clone();
        if url.trim().is_empty() {
            self.toast("更新下载地址不可用");
            return;
        }
        let file_name = url
            .split('?')
            .next()
            .and_then(|value| value.rsplit('/').next())
            .filter(|value| {
                let name = value.to_ascii_lowercase();
                name.ends_with(".zip") || name.ends_with(".exe")
            })
            .map(str::to_string)
            .unwrap_or_else(|| format!("QY-MUSIC-Desktop-{}.zip", info.version_name));
        let dir = dirs::download_dir().unwrap_or_else(std::env::temp_dir);
        let path = dir.join(file_name);
        self.desktop_update_downloading = true;
        let api = self.api.clone();
        let tx = self.tx.clone();
        let expected_md5 = info.desktop_md5.clone();
        self.rt.spawn(async move {
            let message = match api.download_update(&url, &path, &expected_md5).await {
                Ok(()) => Msg::DesktopUpdateDownloaded(path),
                Err(error) => Msg::DesktopUpdateFailed(error),
            };
            let _ = tx.send(message);
        });
    }

    // ------------------------------------------------------------------ 跨设备同步

    fn ensure_device_identity(&mut self) {
        let mut changed = false;
        if self.store.device_id.trim().is_empty() {
            let host = std::env::var("COMPUTERNAME")
                .or_else(|_| std::env::var("HOSTNAME"))
                .unwrap_or_else(|_| "windows".to_string());
            let stamp = std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_millis())
                .unwrap_or(0);
            self.store.device_id = format!("{:x}", md5::compute(format!("{host}-{stamp}")));
            changed = true;
        }
        if self.store.device_name.trim().is_empty() {
            self.store.device_name = std::env::var("COMPUTERNAME")
                .or_else(|_| std::env::var("HOSTNAME"))
                .unwrap_or_else(|_| "Windows 电脑".to_string());
            changed = true;
        }
        if changed {
            self.save_store();
        }
        self.api
            .set_device_info(&self.store.device_id, &self.store.device_name);
    }

    fn save_device_name(&mut self) {
        let Some(name) = normalize_device_name(&self.device_name_input) else {
            self.account_error = Some("设备名称需为 1–40 个字符".to_string());
            return;
        };
        self.store.device_name = name.clone();
        self.device_name_input = name;
        self.device_name_editing = false;
        self.account_error = None;
        self.api
            .set_device_info(&self.store.device_id, &self.store.device_name);
        // 重新接入时服务端会同时刷新登录会话和同步设备名称。
        self.store.sync_session_id.clear();
        self.store.sync_token.clear();
        self.sync = SyncClient::default();
        self.save_store();
        self.start_sync_poll();
        self.start_account_attach();
        self.toast("设备名称已更新".to_string());
    }

    fn sync_joined(&self) -> bool {
        !self.store.sync_session_id.trim().is_empty() && !self.store.sync_token.trim().is_empty()
    }

    fn sync_is_active(&self) -> bool {
        self.sync
            .snapshot
            .as_ref()
            .map(|s| s.state.active_device_id == self.store.device_id)
            .unwrap_or(false)
    }

    /// 别的设备在出声时的播放信息：歌曲、进度（秒）、是否在播、出声设备名。
    /// 本机出声或还没接入同步时返回 None。
    fn remote_playback(&self) -> Option<(Option<SyncTrack>, f64, bool, String)> {
        if !self.sync_joined() {
            return None;
        }
        let snapshot = self.sync.snapshot.as_ref()?;
        let state = &snapshot.state;
        if state.active_device_id.trim().is_empty()
            || state.active_device_id == self.store.device_id
        {
            return None;
        }
        let elapsed = if state.playing {
            (snapshot.server_time - state.updated_at).max(0) as f64 / 1000.0
                + self
                    .sync
                    .received_at
                    .map(|t| t.elapsed().as_secs_f64())
                    .unwrap_or(0.0)
        } else {
            0.0
        };
        let mut position = state.position_ms.max(0) as f64 / 1000.0 + elapsed;
        if let Some(duration) = state.track.as_ref().map(|t| t.duration).filter(|d| *d > 0) {
            position = position.min(duration as f64);
        }
        let device_name = snapshot
            .devices
            .iter()
            .find(|d| d.id == state.active_device_id)
            .map(|d| d.name.clone())
            .filter(|n| !n.trim().is_empty())
            .unwrap_or_else(|| "其他设备".to_string());
        Some((state.track.clone(), position, state.playing, device_name))
    }

    /// 发一条遥控命令（play / pause / prev / next / seek）
    fn send_sync_kind(&mut self, kind: &str) {
        self.send_sync_command(serde_json::json!({ "type": kind }));
    }

    /// 每次会话变化都重新起一个轮询任务；旧任务靠 generation 自行退出
    fn start_sync_poll(&mut self) {
        self.sync_gen.fetch_add(1, Ordering::SeqCst);
        self.sync.socket_up = false;
        self.start_sync_socket();
        if !self.sync_joined() {
            return;
        }
        let generation = self.sync_gen.load(Ordering::SeqCst);
        let gen = self.sync_gen.clone();
        let api = self.api.clone();
        let tx = self.sync_sender();
        let session = self.store.sync_session_id.clone();
        let device = self.store.device_id.clone();
        let token = self.store.sync_token.clone();
        let socket_up = self.sync_socket_up.clone();
        self.rt.spawn(async move {
            let mut tick: u64 = 0;
            loop {
                if gen.load(Ordering::SeqCst) != generation {
                    break;
                }
                tick += 1;
                // 长连接在的时候状态靠推送，轮询只做兜底（每 10 秒一次）；连不上才每秒轮询
                if !socket_up.load(Ordering::SeqCst) || tick % 10 == 0 {
                    match api.sync_state(&session, &device, &token).await {
                        Ok(snapshot) => {
                            let _ = tx.send(Msg::SyncSnapshot(snapshot));
                        }
                        Err(e) => {
                            let _ = tx.send(Msg::SyncFailed(e));
                        }
                    }
                }
                tokio::time::sleep(Duration::from_millis(1000)).await;
            }
        });
    }

    /// 设备同步的长连接：服务器一有变化就推过来，命令不再等下一次轮询。
    ///
    /// 阻塞 I/O，放在独立线程里；会话变化时靠 generation 让旧线程自己退出。
    fn start_sync_socket(&mut self) {
        self.sync_socket_up.store(false, Ordering::SeqCst);
        if !self.sync_joined() {
            return;
        }
        let generation = self.sync_gen.load(Ordering::SeqCst);
        let gen = self.sync_gen.clone();
        let up = self.sync_socket_up.clone();
        let tx = self.sync_sender();
        let session = self.store.sync_session_id.clone();
        let device = self.store.device_id.clone();
        let token = self.store.sync_token.clone();
        let account = self.api.account_token();
        let spawned = std::thread::Builder::new()
            .name("sync-ws".to_string())
            .spawn(move || {
                let mut backoff = 2u64;
                'outer: loop {
                    if gen.load(Ordering::SeqCst) != generation {
                        break;
                    }
                    let path = format!(
                        "/sync/ws?sessionId={}&deviceId={}&token={}",
                        url_enc(&session),
                        url_enc(&device),
                        url_enc(&token)
                    );
                    let headers = vec![("Authorization".to_string(), format!("Bearer {account}"))];
                    let mut conn = match ws::WsConn::connect(&path, &headers) {
                        Ok(conn) => conn,
                        Err(e) => {
                            if e.contains("拒绝") {
                                // 服务端不让连（会话或账号对不上）：让主循环清掉会话重新接入
                                let _ = tx.send(Msg::SyncFailed(
                                    "会话或令牌失效，请重新接入".to_string(),
                                ));
                                break 'outer;
                            }
                            std::thread::sleep(Duration::from_secs(backoff));
                            backoff = (backoff * 2).min(30);
                            continue;
                        }
                    };
                    if gen.load(Ordering::SeqCst) != generation {
                        conn.close();
                        break;
                    }
                    up.store(true, Ordering::SeqCst);
                    let _ = tx.send(Msg::SyncSocket(true));
                    let mut last_ping = Instant::now();
                    let mut last_alive = Instant::now();
                    loop {
                        if gen.load(Ordering::SeqCst) != generation {
                            conn.close();
                            break 'outer;
                        }
                        match conn.recv() {
                            Ok(ws::Incoming::Text(text)) => {
                                last_alive = Instant::now();
                                let _ = tx.send(Msg::SyncPush(text));
                            }
                            Ok(ws::Incoming::Alive) => {
                                last_alive = Instant::now();
                            }
                            Ok(ws::Incoming::Idle) => {}
                            Ok(ws::Incoming::Closed) | Err(_) => break,
                        }
                        if last_ping.elapsed() >= Duration::from_secs(20) {
                            if conn.send_ping().is_err() {
                                break;
                            }
                            last_ping = Instant::now();
                        }
                        if last_alive.elapsed() > Duration::from_secs(60) {
                            break;
                        }
                    }
                    up.store(false, Ordering::SeqCst);
                    let _ = tx.send(Msg::SyncSocket(false));
                    std::thread::sleep(Duration::from_secs(2));
                    backoff = 2;
                }
                if gen.load(Ordering::SeqCst) == generation {
                    up.store(false, Ordering::SeqCst);
                    let _ = tx.send(Msg::SyncSocket(false));
                }
            });
        if spawned.is_err() {
            self.sync_socket_up.store(false, Ordering::SeqCst);
        }
    }

    fn request_sync_queue(&mut self, index: i64, position_ms: i64, playing: bool) {
        let api = self.api.clone();
        let tx = self.sync_sender();
        let session = self.store.sync_session_id.clone();
        let device = self.store.device_id.clone();
        let token = self.store.sync_token.clone();
        self.rt.spawn(async move {
            match api.sync_queue(&session, &device, &token).await {
                Ok(queue) => {
                    let _ = tx.send(Msg::SyncQueue(queue));
                }
                Err(e) => {
                    let _ = tx.send(Msg::SyncFailed(e));
                }
            }
        });
        self.sync.pending = Some((index, position_ms, playing));
    }

    fn request_select_output(&mut self, target: String) {
        let api = self.api.clone();
        let tx = self.sync_sender();
        let session = self.store.sync_session_id.clone();
        let device = self.store.device_id.clone();
        let token = self.store.sync_token.clone();
        self.rt.spawn(async move {
            match api.sync_select(&session, &device, &token, &target).await {
                Ok(snapshot) => {
                    let _ = tx.send(Msg::SyncSnapshot(snapshot));
                }
                Err(e) => {
                    let _ = tx.send(Msg::SyncFailed(e));
                }
            }
        });
    }

    fn refresh_shared_queue(&mut self) {
        if self.sync.queue_fetch_pending || !self.sync_joined() {
            return;
        }
        self.sync.queue_fetch_pending = true;
        let api = self.api.clone();
        let tx = self.sync_sender();
        let session = self.store.sync_session_id.clone();
        let device = self.store.device_id.clone();
        let token = self.store.sync_token.clone();
        self.rt.spawn(async move {
            match api.sync_queue(&session, &device, &token).await {
                Ok(queue) => {
                    let _ = tx.send(Msg::SyncQueueView(queue));
                }
                Err(error) => {
                    let _ = tx.send(Msg::SyncFailed(error));
                }
            }
        });
    }

    fn send_sync_command(&mut self, body: serde_json::Value) {
        let api = self.api.clone();
        let tx = self.sync_sender();
        let session = self.store.sync_session_id.clone();
        let device = self.store.device_id.clone();
        let token = self.store.sync_token.clone();
        self.rt.spawn(async move {
            match api.sync_command(&session, &device, &token, body).await {
                Ok(snapshot) => {
                    let _ = tx.send(Msg::SyncSnapshot(snapshot));
                }
                Err(e) => {
                    let _ = tx.send(Msg::SyncFailed(e));
                }
            }
        });
    }

    /// 本机是出声设备时立即上报一次（切歌 / 播放暂停 / 加载结果）。
    ///
    /// 原来只靠每 2 秒的定时上报，另一台设备按「下一首」时拿到的可能是旧索引。
    fn report_now(&mut self) {
        if !self.sync_joined() {
            return;
        }
        let active = self
            .sync
            .snapshot
            .as_ref()
            .map(|s| s.state.active_device_id == self.store.device_id)
            .unwrap_or(false);
        if active {
            self.send_sync_report();
        }
    }

    /// 稍等音频线程处理完命令再上报，避免报出去的还是旧状态
    fn report_soon(&mut self) {
        let tx = self.sync_sender();
        self.rt.spawn(async move {
            tokio::time::sleep(Duration::from_millis(180)).await;
            let _ = tx.send(Msg::SyncReportNow);
        });
    }

    fn send_sync_report(&mut self) {
        if self.sync.report_busy || self.sync.pending.is_some() || self.player.loading {
            return;
        }
        // 音频线程必须已加载当前歌曲并应用当前命令，旧的 0 秒/暂停状态不能回写服务器。
        if self.player.index.is_some()
            && self
                .player
                .status
                .lock()
                .map(|s| {
                    s.token != self.player.token
                        || s.command_version != self.sync.last_command_version
                })
                .unwrap_or(true)
        {
            return;
        }
        self.sync.report_busy = true;
        let status_position = self.player.status.lock().map(|s| s.position).unwrap_or(0.0);
        let playing = self.is_playing();
        let index = self.player.index.unwrap_or(0) as i64;
        let track = self.player.current().map(SyncTrack::from_music);
        let count = self.player.queue.len() as i64;
        // 队列指纹：换了同样首数的歌单时首数不变，但内容变了，也要重新上报
        let signature = self.player.queue.iter().fold(count as u64, |acc, music| {
            acc.rotate_left(7)
                ^ (music.id as u64)
                ^ music
                    .source
                    .bytes()
                    .fold(0x9e37_u64, |a, b| (a ^ (b as u64)).wrapping_mul(31))
        });
        let queue = if count != self.sync.last_reported_queue_size
            || signature != self.sync.last_queue_signature
        {
            Some(
                self.player
                    .queue
                    .iter()
                    .map(SyncTrack::from_music)
                    .collect::<Vec<_>>(),
            )
        } else {
            None
        };
        let mut body = serde_json::json!({
            "positionMs": (status_position * 1000.0) as i64,
            "playing": playing,
            "index": index,
            "track": track,
            "appliedCommandVersion": self.sync.last_command_version,
        });
        if let Some(queue) = queue {
            if let Some(map) = body.as_object_mut() {
                map.insert(
                    "queue".into(),
                    serde_json::to_value(queue).unwrap_or_default(),
                );
            }
        }

        let api = self.api.clone();
        let tx = self.sync_sender();
        let session = self.store.sync_session_id.clone();
        let device = self.store.device_id.clone();
        let token = self.store.sync_token.clone();
        let applied_version = self.sync.last_command_version;
        self.rt.spawn(async move {
            let result = api.sync_report(&session, &device, &token, body).await;
            let _ = tx.send(Msg::SyncReported(result, count, signature, applied_version));
        });
    }

    fn apply_sync_snapshot(&mut self, snapshot: SyncSnapshot) {
        if !self.sync_joined() || snapshot.state.session_id != self.store.sync_session_id {
            return;
        }
        let self_id = self.store.device_id.clone();
        let active = snapshot.state.active_device_id == self_id;
        let was_active = self.sync.was_active;
        let command_version = snapshot.state.command_version;
        let queue_version = snapshot.state.queue_version;
        let index = snapshot.state.index;
        let position_ms = snapshot.state.position_ms
            + if snapshot.state.playing {
                (snapshot.server_time - snapshot.state.updated_at).max(0)
            } else {
                0
            };
        let playing = snapshot.state.playing;
        self.sync.received_at = Some(Instant::now());
        self.sync.snapshot = Some(snapshot);

        if queue_version != self.sync.shared_queue_version {
            self.refresh_shared_queue();
        }

        if !active {
            if let Some(track) = self
                .sync
                .snapshot
                .as_ref()
                .and_then(|s| s.state.track.clone())
            {
                let key = (track.source.clone(), track.id);
                if self.lyric_for.as_ref() != Some(&key) {
                    self.lyric_for = Some(key.clone());
                    self.lyric_lines.clear();
                    let api = self.api.clone();
                    let soda_cookie = self.store.soda.cookie.clone();
                    let tx = self.sync_sender();
                    self.rt.spawn(async move {
                        if let Ok(text) = api.lyric(&track.to_music(), &soda_cookie).await {
                            let _ = tx.send(Msg::Lyric { key, text });
                        }
                    });
                }
            }
            if was_active || self.is_playing() {
                // 即使音频设备暂不可用，也把暂停排入音频线程，避免设备恢复后旧任务发声。
                let _ = self.player.audio_tx.send(AudioCmd::SetPaused(true));
            }
            self.sync.was_active = false;
            self.sync.last_command_version = command_version;
            return;
        }

        self.sync.was_active = true;
        if command_version == self.sync.last_command_version && was_active {
            return;
        }
        self.sync.last_command_version = command_version;
        if playing
            && self
                .player
                .status
                .lock()
                .map(|s| !s.available)
                .unwrap_or(true)
        {
            self.send_sync_kind("pause");
            self.toast("电脑暂时没有可用音频设备，已保留进度并暂停。连接扬声器后点播放重试");
        }

        if self.sync.takeover_pending {
            // 刚接管出声：以本机为准，不能被上一台设备的歌和进度拉回去
            self.sync.takeover_pending = false;
            self.sync.paused_by_sync = false;
            self.sync.last_queue_version = queue_version;
            self.sync.last_reported_queue_size = -1;
            self.report_now();
            return;
        }

        if !was_active
            && self
                .sync
                .snapshot
                .as_ref()
                .map(|s| s.state.queue_size == 0)
                .unwrap_or(false)
            && !self.player.queue.is_empty()
        {
            self.sync.last_reported_queue_size = -1;
            self.report_now();
            return;
        }
        if !was_active || queue_version != self.sync.last_queue_version {
            // 刚成为出声设备：不管队列版本有没有变，都先拉一次对方的队列再接着播。
            // 否则本机还没播过歌（队列为空）时，成了出声设备却什么都不播
            self.request_sync_queue(index, position_ms, playing);
            return;
        }
        self.apply_sync_state(index, position_ms, playing);
    }

    fn apply_sync_state(&mut self, index: i64, position_ms: i64, playing: bool) {
        sync_diagnostic(&format!(
            "apply index={index} position={position_ms} playing={playing} loading={} failed={}",
            self.player.loading, self.player.load_failed
        ));
        // 这首歌之前没加载成功，而对方要求播放：重新加载这首歌（不跳过）
        if self.player.load_failed && playing && self.player.index == Some(index.max(0) as usize) {
            self.player.load_failed = false;
            self.start_current();
            self.sync.pending_seek = Some(position_ms as f64 / 1000.0);
            return;
        }
        if self.player.loading && self.player.index == Some(index.max(0) as usize) {
            self.sync.pending_seek = Some(position_ms as f64 / 1000.0);
            return;
        }
        let target = index.max(0) as usize;
        if target < self.player.queue.len() && self.player.index != Some(target) {
            self.play_at(target);
            self.sync.pending_seek = Some(position_ms as f64 / 1000.0);
        } else {
            let _ = self.player.audio_tx.send(AudioCmd::ApplySync {
                position: position_ms as f64 / 1000.0,
                playing,
                command_version: self.sync.last_command_version,
            });
        }
    }

    fn account_logged_in(&self) -> bool {
        !self.store.account_token.trim().is_empty()
    }

    /// 已登录账号但还没同步会话：接入账号下的同步会话
    fn start_account_attach(&mut self) {
        if !self.account_logged_in()
            || self.sync_joined()
            || self.sync.attach_busy
            || self
                .sync
                .last_attach
                .map(|t| t.elapsed() < Duration::from_secs(5))
                .unwrap_or(false)
        {
            return;
        }
        self.sync.attach_busy = true;
        self.sync.last_attach = Some(Instant::now());
        let api = self.api.clone();
        let tx = self.sync_sender();
        let token = self.store.account_token.clone();
        let device = self.store.device_id.clone();
        let name = self.store.device_name.clone();
        self.rt.spawn(async move {
            match api.sync_attach(&token, &device, &name).await {
                Ok(snapshot) => {
                    let _ = tx.send(Msg::SyncSnapshot(snapshot));
                }
                Err(e) => {
                    let _ = tx.send(Msg::AccountFailed(e));
                }
            }
        });
    }

    fn account_login(&mut self, register: bool) {
        let email = self.account_email_input.trim().to_string();
        let password = self.account_password_input.clone();
        let code = self.account_code_input.trim().to_string();
        if !self.account_security_ready() {
            self.account_error = Some("请输入正确的安全验证码".to_string());
            return;
        }
        if email.is_empty() || password.is_empty() {
            self.account_error = Some("请输入邮箱和密码".to_string());
            return;
        }
        if register && code.is_empty() {
            self.account_error = Some("请输入邮箱验证码".to_string());
            return;
        }
        self.account_error = None;
        let api = self.api.clone();
        let tx = self.tx.clone();
        self.rt.spawn(async move {
            let result = if register {
                api.account_register(&email, &password, &code).await
            } else {
                api.account_login(&email, &password).await
            };
            match result {
                Ok(auth) => {
                    let _ = tx.send(Msg::AccountAuth(auth));
                }
                Err(e) => {
                    let _ = tx.send(Msg::AccountFailed(e));
                }
            }
        });
    }

    /// 发送邮箱验证码（register=注册，reset=找回密码），成功后进入 60 秒倒计时
    fn account_send_code(&mut self) {
        let email = self.account_email_input.trim().to_string();
        if email.is_empty() {
            self.account_error = Some("请先输入邮箱".to_string());
            return;
        }
        let purpose = if self.account_mode == "register" {
            "register"
        } else {
            "reset"
        };
        self.account_error = None;
        self.account_code_cooldown = Some(Instant::now() + Duration::from_secs(60));
        let api = self.api.clone();
        let tx = self.tx.clone();
        self.rt.spawn(async move {
            match api.account_send_code(&email, purpose).await {
                Ok(_) => {
                    let _ = tx.send(Msg::AccountCodeSent);
                }
                Err(e) => {
                    let _ = tx.send(Msg::AccountFailed(e));
                }
            }
        });
    }

    /// 找回密码：邮箱 + 验证码 + 新密码
    fn account_reset_password(&mut self) {
        let email = self.account_email_input.trim().to_string();
        let code = self.account_code_input.trim().to_string();
        let password = self.account_password_input.clone();
        if !self.account_security_ready() {
            self.account_error = Some("请输入正确的安全验证码".to_string());
            return;
        }
        if email.is_empty() || password.is_empty() {
            self.account_error = Some("请输入邮箱和新密码".to_string());
            return;
        }
        if code.is_empty() {
            self.account_error = Some("请输入邮箱验证码".to_string());
            return;
        }
        self.account_error = None;
        let api = self.api.clone();
        let tx = self.tx.clone();
        self.rt.spawn(async move {
            match api.account_reset_password(&email, &code, &password).await {
                Ok(_) => {
                    let _ = tx.send(Msg::AccountResetOk);
                }
                Err(e) => {
                    let _ = tx.send(Msg::AccountFailed(e));
                }
            }
        });
    }

    fn reset_account_security(&mut self) {
        self.account_security_code = new_account_security_code();
        self.account_security_input.clear();
        self.account_security_error = false;
    }

    fn account_security_ready(&self) -> bool {
        let input = self.account_security_input.trim();
        input.chars().count() == 4 && input.eq_ignore_ascii_case(&self.account_security_code)
    }

    fn account_logout(&mut self) {
        let api = self.api.clone();
        let session = self.store.sync_session_id.clone();
        let device = self.store.device_id.clone();
        let sync_token = self.store.sync_token.clone();
        let account_token = self.store.account_token.clone();
        if (!session.is_empty() && !sync_token.is_empty()) || !account_token.is_empty() {
            self.rt.spawn(async move {
                if !session.is_empty() && !sync_token.is_empty() {
                    let _ = api.sync_leave(&session, &device, &sync_token).await;
                }
                if !account_token.is_empty() {
                    let _ = api.account_logout(&account_token).await;
                }
            });
        }
        self.store.account_token.clear();
        self.store.account_email.clear();
        self.store.account_expires_at = 0;
        self.store.netease = PlatformAccount::default();
        self.store.qq = PlatformAccount::default();
        self.store.kugou = PlatformAccount::default();
        self.store.soda = PlatformAccount::default();
        self.store.credential_updated_at.clear();
        self.store.sync_session_id.clear();
        self.store.sync_token.clear();
        self.api.set_account_token("");
        self.sync = SyncClient::default();
        self.reset_account_security();
        self.account_mode = "login".to_string();
        self.save_store();
        self.start_sync_poll();
        self.toast("已退出登录");
    }

    fn download_credentials(&mut self) {
        let token = self.store.account_token.clone();
        if token.is_empty() {
            return;
        }
        let api = self.api.clone();
        let tx = self.tx.clone();
        self.rt.spawn(async move {
            match api.account_credentials(&token).await {
                Ok(list) => {
                    let _ = tx.send(Msg::AccountCredentials(token, list));
                }
                Err(e) => {
                    let _ = tx.send(Msg::AccountFailed(e));
                }
            }
        });
    }

    /// 每分钟把本地平台登录态推一次云端；本地已退出登录的平台则删除云端记录
    fn upload_credentials(&mut self) {
        let token = self.store.account_token.clone();
        if token.is_empty() {
            return;
        }
        for platform in ["wy", "qq", "kg", "qs"] {
            let account = self.store.platform(platform).clone();
            let known = self
                .store
                .credential_updated_at
                .get(platform)
                .copied()
                .unwrap_or(0);
            let api = self.api.clone();
            let tx = self.tx.clone();
            let token = token.clone();
            let p = platform.to_string();
            if account.cookie.trim().is_empty() {
                if known > 0 {
                    self.store.credential_updated_at.insert(p.clone(), 0);
                    self.rt.spawn(async move {
                        let _ = api.account_delete_credential(&token, &p).await;
                    });
                }
                continue;
            }
            self.rt.spawn(async move {
                if let Ok(dto) = api
                    .account_put_credential(
                        &token,
                        &p,
                        &account.cookie,
                        &account.uid.to_string(),
                        &account.nickname,
                        &account.avatar,
                    )
                    .await
                {
                    let _ = tx.send(Msg::AccountCredentials(token, vec![dto]));
                }
            });
        }
        self.save_store();
    }

    fn apply_credentials(&mut self, list: Vec<CredentialDto>) {
        let mut changed = false;
        for dto in list {
            if dto.cookie.trim().is_empty() {
                continue;
            }
            let local = self
                .store
                .credential_updated_at
                .get(&dto.platform)
                .copied()
                .unwrap_or(0);
            if dto.updated_at < local {
                continue;
            }
            let account = self.store.platform_mut(&dto.platform);
            account.cookie = dto.cookie.clone();
            account.uid = dto.uid.parse().unwrap_or(0);
            account.nickname = dto.nickname.clone();
            account.avatar = dto.avatar.clone();
            self.store
                .credential_updated_at
                .insert(dto.platform.clone(), dto.updated_at);
            changed = true;
        }
        if changed {
            self.save_store();
        }
    }

    fn toast(&mut self, text: impl Into<String>) {
        self.toast = Some((text.into(), Instant::now()));
    }

    // ------------------------------------------------------------------ 数据加载

    fn load_home(&mut self) {
        if self.home_loading {
            return;
        }
        self.home_loading = true;
        let api = self.api.clone();
        let tx = self.tx.clone();
        self.rt.spawn(async move {
            let playlists = api.recommend_playlists().await;
            let ranks = api.index_ranks().await;
            match (playlists, ranks) {
                (Ok(p), Ok(r)) => {
                    let _ = tx.send(Msg::Home {
                        playlists: p.data,
                        ranks: r,
                    });
                }
                (p, r) => {
                    let err = p.err().or_else(|| r.err()).unwrap_or_default();
                    let _ = tx.send(Msg::Err(err));
                    let _ = tx.send(Msg::HomeFailed);
                }
            }
        });
        if !self.store.netease.cookie.is_empty() {
            self.load_home_cloud();
        }
    }

    fn load_home_cloud(&mut self) {
        let cookie = self.store.netease.cookie.clone();
        if cookie.is_empty() {
            return;
        }
        let api = self.api.clone();
        let tx = self.tx.clone();
        self.rt.spawn(async move {
            if let Ok(songs) = api.account_recommend_songs(&cookie).await {
                let _ = tx.send(Msg::HomeCloudSongs(cookie.clone(), songs));
            }
            if let Ok(lists) = api.account_recommend_playlists(&cookie).await {
                let _ = tx.send(Msg::HomeCloudLists(cookie.clone(), lists));
            }
        });
    }

    fn open_playlist(&mut self, id: i64) {
        let source = self.store.catalog_source.clone();
        self.open_playlist_source(id, &source);
    }

    fn open_playlist_source(&mut self, id: i64, source: &str) {
        self.back_page = self.page;
        self.page = PageKind::PlaylistView;
        self.detail = Some(PlaylistDetail {
            id,
            source: source.to_string(),
            meta: None,
            songs: Vec::new(),
            page: 0,
            total: 0,
            loading: true,
            requested: 0,
        });
        self.request_playlist_page(id, 1, false);
    }

    fn request_playlist_page(&mut self, id: i64, page: i64, append: bool) {
        if let Some(detail) = self.detail.as_mut() {
            detail.loading = true;
            detail.requested = page;
        }
        let api = self.api.clone();
        let tx = self.tx.clone();
        let source = self
            .detail
            .as_ref()
            .map(|detail| detail.source.clone())
            .unwrap_or_else(|| self.store.catalog_source.clone());
        let soda_cookie = self.store.soda.cookie.clone();
        self.rt.spawn(async move {
            match api.playlist_info(&source, id, page, 30, &soda_cookie).await {
                Ok(data) => {
                    let _ = tx.send(Msg::Playlist { data, page, append });
                }
                Err(e) => {
                    let _ = tx.send(Msg::Err(e));
                }
            }
        });
    }

    fn open_rank(&mut self, rank: MusicRank) {
        self.back_page = self.page;
        self.page = PageKind::RankView;
        self.rank_detail = Some(RankDetail {
            id: rank.id,
            meta: Some(rank.clone()),
            songs: Vec::new(),
            page: 0,
            total: rank.num,
            loading: true,
            requested: 0,
        });
        self.request_rank_page(rank.id, 1, false);
    }

    fn request_rank_page(&mut self, id: i64, page: i64, append: bool) {
        if let Some(detail) = self.rank_detail.as_mut() {
            detail.loading = true;
            detail.requested = page;
        }
        let api = self.api.clone();
        let tx = self.tx.clone();
        self.rt.spawn(async move {
            match api.rank_songs(id, page, 30).await {
                Ok(data) => {
                    let _ = tx.send(Msg::Rank { data, page, append });
                }
                Err(e) => {
                    let _ = tx.send(Msg::Err(e));
                }
            }
        });
    }

    fn do_search(&mut self, reset: bool) {
        let keyword = self.search_keyword.trim().to_string();
        if keyword.is_empty() {
            return;
        }
        let page = if reset { 1 } else { self.search_page + 1 };
        self.search_loading = true;
        if reset {
            self.search_submitted = Some(keyword.clone());
            self.store.push_search_history(&keyword);
            self.save_store();
        }
        let source = self.search_source.clone();
        let api = self.api.clone();
        let tx = self.tx.clone();
        self.rt.spawn(async move {
            match api.search(&source, &keyword, page, 20).await {
                Ok(data) => {
                    let _ = tx.send(Msg::Search {
                        data,
                        page,
                        append: !reset,
                    });
                }
                Err(e) => {
                    let _ = tx.send(Msg::Err(e));
                    let _ = tx.send(Msg::SearchFailed);
                }
            }
        });
    }

    fn select_cloud_platform(&mut self, platform: &str) {
        if self.cloud.platform != platform {
            soda::Soda::clear_sms_login_session();
        }
        self.cloud.platform = platform.to_string();
        if platform != "qs" && self.cloud.login_method == LoginMethod::Phone {
            self.set_login_method(LoginMethod::Qr);
        }
        self.cloud.sms_status.clear();
        self.cloud.sms_sending = false;
        let acc = self.store.platform(platform).clone();
        self.cloud.cookie_input = acc.cookie.clone();
        self.cloud.account = if acc.logged_in() {
            Some(Account {
                user_id: acc.uid,
                nickname: acc.nickname.clone(),
                avatar_url: acc.avatar.clone(),
            })
        } else {
            None
        };
        self.cloud.liked.clear();
        self.cloud.playlists.clear();
        self.cloud.daily_songs.clear();
        self.cloud.daily_lists.clear();
        self.cloud.loaded = false;
        self.cloud.loading = false;
        self.close_web_login();
        self.reset_qr();
        self.cloud_enter();
    }

    fn cloud_enter(&mut self) {
        let platform = self.cloud.platform.clone();
        let acc = self.store.platform(&platform).clone();
        if acc.logged_in() && !self.cloud.loaded && !self.cloud.loading {
            self.load_cloud_data();
        } else if !acc.logged_in()
            && self.cloud.login_method == LoginMethod::Qr
            && self.cloud.qr_platform != platform
        {
            self.start_qr_login();
        }
    }

    fn load_cloud_data(&mut self) {
        let platform = self.cloud.platform.clone();
        let acc = self.store.platform(&platform).clone();
        if !acc.logged_in() {
            return;
        }
        self.cloud.loading = true;
        let api = self.api.clone();
        let tx = self.tx.clone();
        let cookie = acc.cookie.clone();
        let uid = acc.uid;
        self.rt.spawn(async move {
            let send = |message: Msg| {
                let _ = tx.send(Msg::CloudEvent {
                    platform: platform.clone(),
                    cookie: cookie.clone(),
                    message: Box::new(message),
                });
            };
            if let Ok(v) = api.cloud_liked(&platform, &cookie, uid).await {
                send(Msg::CloudLiked(v));
            }
            if let Ok(v) = api.cloud_playlists(&platform, &cookie, uid).await {
                send(Msg::CloudPlaylists(v));
            }
            if platform == "wy" {
                if let Ok(v) = api.account_recommend_songs(&cookie).await {
                    send(Msg::CloudDailySongs(v));
                }
                if let Ok(v) = api.account_recommend_playlists(&cookie).await {
                    send(Msg::CloudDailyLists(v));
                }
            }
            send(Msg::CloudLoaded);
        });
    }

    fn login_cloud(&mut self) {
        let platform = self.cloud.platform.clone();
        let cookie = self.cloud.cookie_input.trim().to_string();
        self.login_with_cookie(&platform, cookie);
    }

    fn login_with_cookie(&mut self, platform: &str, cookie: String) {
        if cookie.trim().is_empty() {
            self.toast("请先粘贴 Cookie");
            return;
        }
        self.cloud.loading = true;
        let platform = platform.to_string();
        let api = self.api.clone();
        let tx = self.tx.clone();
        self.rt.spawn(async move {
            match api.account(&platform, &cookie).await {
                Ok(account) => {
                    let _ = tx.send(Msg::Account {
                        platform,
                        cookie,
                        account,
                    });
                }
                Err(e) => {
                    let _ = tx.send(Msg::CloudLoginFailed(format!("登录失败：{e}")));
                }
            }
        });
    }

    fn set_login_method(&mut self, method: LoginMethod) {
        if self.cloud.login_method == method {
            return;
        }
        self.cloud.login_method = method;
        match method {
            LoginMethod::Qr => {
                self.close_web_login();
                self.start_qr_login();
            }
            LoginMethod::Phone => {
                self.close_web_login();
                self.reset_qr();
                self.cloud.sms_status.clear();
            }
            LoginMethod::Web => {
                self.reset_qr();
            }
            LoginMethod::Cookie => {
                self.close_web_login();
                self.reset_qr();
            }
        }
    }

    fn send_soda_sms(&mut self) {
        let Some(mobile) = normalized_chinese_mobile(&self.cloud.phone_input) else {
            self.cloud.sms_status = "请输入正确的手机号".to_string();
            return;
        };
        if self.cloud.sms_sending
            || self
                .cloud
                .sms_cooldown_until
                .is_some_and(|until| until > Instant::now())
        {
            return;
        }
        self.cloud.sms_sending = true;
        self.cloud.sms_status.clear();
        let api = self.api.clone();
        let tx = self.tx.clone();
        self.rt.spawn(async move {
            let message = match api.soda_send_code(&mobile).await {
                Ok(_) => Msg::SodaSmsCodeSent,
                Err(error) => Msg::SodaSmsFailed(error),
            };
            let _ = tx.send(message);
        });
    }

    fn login_soda_sms(&mut self) {
        let Some(mobile) = normalized_chinese_mobile(&self.cloud.phone_input) else {
            self.cloud.sms_status = "请输入正确的手机号".to_string();
            return;
        };
        let code = self.cloud.sms_code_input.trim().to_string();
        if code.len() != 4 || !code.chars().all(|ch| ch.is_ascii_digit()) {
            self.cloud.sms_status = "请输入 4 位验证码".to_string();
            return;
        }
        self.cloud.sms_sending = true;
        self.cloud.sms_status.clear();
        let api = self.api.clone();
        let tx = self.tx.clone();
        self.rt.spawn(async move {
            let message = match api.soda_sms_login(&mobile, &code).await {
                Ok(cookie) => Msg::SodaSmsLogin(cookie),
                Err(error) => Msg::SodaSmsFailed(error),
            };
            let _ = tx.send(message);
        });
    }

    // ------------------------------------------------------------------ 扫码登录

    fn reset_qr(&mut self) {
        self.cloud.qr_generation = self.cloud.qr_generation.wrapping_add(1);
        self.cloud.qr_platform.clear();
        self.cloud.qr_texture = None;
        self.cloud.qr_status.clear();
        self.cloud.qr_busy = false;
    }

    fn start_qr_login(&mut self) {
        let platform = self.cloud.platform.clone();
        self.reset_qr();
        let generation = self.cloud.qr_generation;
        self.cloud.qr_platform = platform.clone();
        self.cloud.qr_status = "正在获取二维码…".to_string();
        self.cloud.qr_busy = true;

        let api = self.api.clone();
        let tx = self.tx.clone();
        self.rt.spawn(async move {
            let mut created = None;
            let mut last_error = String::new();
            for _ in 0..2 {
                match api.qr_create(&platform).await {
                    Ok(result) if !result.image.trim().is_empty() => {
                        created = Some(result);
                        break;
                    }
                    Ok(_) => last_error = "二维码图片为空".to_string(),
                    Err(e) => last_error = e,
                }
            }
            let Some(created) = created else {
                let _ = tx.send(Msg::QrFailed {
                    generation,
                    error: if last_error.is_empty() {
                        "二维码获取失败，请刷新".to_string()
                    } else {
                        last_error
                    },
                });
                return;
            };
            let session = created.session_id(&platform).to_string();
            if let Some(image) = decode_base64_image(&created.image) {
                let _ = tx.send(Msg::QrImage { generation, image });
            } else {
                let _ = tx.send(Msg::QrFailed {
                    generation,
                    error: "二维码图片解析失败，请刷新".to_string(),
                });
                return;
            }
            if session.is_empty() {
                let _ = tx.send(Msg::QrFailed {
                    generation,
                    error: "二维码信息缺失，请刷新".to_string(),
                });
                return;
            }

            let mut failures = 0;
            for _ in 0..90 {
                tokio::time::sleep(Duration::from_millis(2000)).await;
                match api.qr_poll(&platform, &session).await {
                    Ok(poll) => {
                        failures = 0;
                        match poll.status_or_waiting() {
                            "success" => {
                                let _ = tx.send(Msg::QrSuccess {
                                    generation,
                                    platform,
                                    cookie: poll.cookie,
                                });
                                return;
                            }
                            "scanned" => {
                                let _ = tx.send(Msg::QrStatus {
                                    generation,
                                    status: "已扫码，请在手机上确认".to_string(),
                                });
                            }
                            "expired" => {
                                let _ = tx.send(Msg::QrStatus {
                                    generation,
                                    status: "二维码已过期，请刷新".to_string(),
                                });
                                return;
                            }
                            "failed" => {
                                let _ = tx.send(Msg::QrStatus {
                                    generation,
                                    status: "登录已取消".to_string(),
                                });
                                return;
                            }
                            "verify" => {
                                let _ = tx.send(Msg::QrStatus {
                                    generation,
                                    status: if poll.message.trim().is_empty() {
                                        "汽水要求短信验证，请改用 Cookie 登录".to_string()
                                    } else {
                                        poll.message
                                    },
                                });
                                return;
                            }
                            _ => {}
                        }
                    }
                    Err(_) => {
                        failures += 1;
                        if failures >= 3 {
                            let _ = tx.send(Msg::QrStatus {
                                generation,
                                status: "网络异常，请刷新二维码".to_string(),
                            });
                            return;
                        }
                    }
                }
            }
            let _ = tx.send(Msg::QrStatus {
                generation,
                status: "二维码已超时，请刷新".to_string(),
            });
        });
    }

    // ------------------------------------------------------------------ 网页登录

    fn start_web_login(&mut self) {
        self.close_web_login();
        let platform = self.cloud.platform.clone();
        let (rx, close_tx) = web_login::start(&platform);
        self.web_login = Some(WebLoginSession {
            platform,
            rx,
            close_tx,
        });
        self.web_login_pending = None;
        self.toast("已打开网页登录窗口");
    }

    fn close_web_login(&mut self) {
        if let Some(session) = self.web_login.take() {
            let _ = session.close_tx.send(());
        }
        self.web_login_pending = None;
    }

    fn poll_web_login(&mut self) {
        let mut events = Vec::new();
        let mut disconnected = false;
        if let Some(session) = self.web_login.as_ref() {
            loop {
                match session.rx.try_recv() {
                    Ok(event) => events.push(event),
                    Err(std::sync::mpsc::TryRecvError::Empty) => break,
                    Err(std::sync::mpsc::TryRecvError::Disconnected) => {
                        disconnected = true;
                        break;
                    }
                }
            }
        }
        for event in events {
            match event {
                web_login::Event::Cookie { platform, cookie } => {
                    self.web_login_pending = Some(platform.clone());
                    self.login_with_cookie(&platform, cookie);
                }
                web_login::Event::Closed => {
                    self.web_login = None;
                }
                web_login::Event::Failed { error } => {
                    self.web_login = None;
                    self.toast(error);
                }
            }
        }
        if disconnected {
            self.web_login = None;
        }
    }

    // ------------------------------------------------------------------ 音源脚本

    fn load_lx(&mut self) {
        if self.lx_loading {
            return;
        }
        self.lx_loaded = true;
        self.fetch_lx();
    }

    /// 「刷新」：只重新读取状态与脚本列表，不触发服务端重载，代价小。
    fn refresh_lx(&mut self) {
        if self.lx_loading {
            return;
        }
        self.fetch_lx();
    }

    fn fetch_lx(&mut self) {
        self.lx_loading = true;
        let api = self.api.clone();
        let tx = self.tx.clone();
        self.rt.spawn(async move {
            if let Ok(status) = api.lx_status().await {
                let _ = tx.send(Msg::LxStatus(status));
            }
            match api.lx_scripts().await {
                Ok(scripts) => {
                    let _ = tx.send(Msg::LxScripts(scripts));
                }
                Err(e) => {
                    let _ = tx.send(Msg::LxToast(format!("读取音源脚本失败：{e}")));
                }
            }
        });
    }

    /// 「重载引擎」：让服务端重新加载全部脚本（/lx/reload），再读取最新状态。
    fn reload_lx(&mut self) {
        if self.lx_loading {
            return;
        }
        self.lx_loading = true;
        self.lx_loaded = true;
        let api = self.api.clone();
        let tx = self.tx.clone();
        self.rt.spawn(async move {
            match api.lx_reload().await {
                Ok(_) => {
                    let _ = tx.send(Msg::LxToast("音源脚本已重新加载".to_string()));
                }
                Err(e) => {
                    let _ = tx.send(Msg::LxToast(format!("刷新音源失败：{e}")));
                }
            }
            if let Ok(status) = api.lx_status().await {
                let _ = tx.send(Msg::LxStatus(status));
            }
            if let Ok(scripts) = api.lx_scripts().await {
                let _ = tx.send(Msg::LxScripts(scripts));
            } else {
                let _ = tx.send(Msg::LxToast("读取音源脚本失败".to_string()));
            }
            // 由界面在收到结果后解除 loading 状态
            let _ = tx.send(Msg::LxToast(String::new()));
        });
    }

    /// 「测试」：对网易云 / QQ / 酷狗各取 5 首样例歌曲，强制只走落雪解析一次，
    /// 结果分别收集后展示在「落雪 LX 脚本」行右侧。
    fn test_lx(&mut self) {
        if self.lx_testing {
            return;
        }
        self.lx_testing = true;
        self.lx_test_items.clear();
        let quality = self.store.quality.clone();
        let qq_cookie = self.store.qq.cookie.clone();
        let kg_cookie = self.store.kugou.cookie.clone();
        let soda_cookie = self.store.soda.cookie.clone();
        for platform in ["wy", "qq", "kg"] {
            let api = self.api.clone();
            let tx = self.tx.clone();
            let quality = quality.clone();
            let qq_cookie = qq_cookie.clone();
            let kg_cookie = kg_cookie.clone();
            let soda_cookie = soda_cookie.clone();
            self.rt.spawn(async move {
                let item = api
                    .lx_test_platform(platform, &quality, &qq_cookie, &kg_cookie, &soda_cookie)
                    .await;
                let _ = tx.send(Msg::LxTest(item));
            });
        }
    }

    /// 某脚本在本次测试中各平台的命中情况，按展示顺序返回 (平台, 标签, 命中数, 总数)。
    fn lx_script_platform_hits(&self, id: &str) -> [(&'static str, &'static str, usize, usize); 3] {
        [("kg", "酷狗"), ("wy", "网易云"), ("qq", "QQ音源")].map(|(key, label)| {
            match self.lx_test_items.iter().find(|item| item.platform == key) {
                Some(item) => (
                    key,
                    label,
                    item.hits.get(id).copied().unwrap_or(0),
                    item.total,
                ),
                None => (key, label, 0, 0),
            }
        })
    }

    fn import_lx(&mut self) {
        let name = self.lx_import_name.trim().to_string();
        let code = self.lx_import_code.clone();
        if code.trim().is_empty() {
            self.toast("请先粘贴脚本内容");
            return;
        }
        let filename = if name.is_empty() {
            "custom.js".to_string()
        } else if name.ends_with(".js") {
            name
        } else {
            format!("{name}.js")
        };
        self.lx_loading = true;
        let api = self.api.clone();
        let tx = self.tx.clone();
        self.rt.spawn(async move {
            match api.lx_import(&filename, &code).await {
                Ok(_) => {
                    let _ = tx.send(Msg::LxToast("脚本已导入并热加载".to_string()));
                    if let Ok(scripts) = api.lx_scripts().await {
                        let _ = tx.send(Msg::LxScripts(scripts));
                    }
                    if let Ok(status) = api.lx_status().await {
                        let _ = tx.send(Msg::LxStatus(status));
                    }
                }
                Err(e) => {
                    let _ = tx.send(Msg::LxToast(format!("导入失败：{e}")));
                }
            }
        });
    }

    fn logout_cloud(&mut self) {
        let platform = self.cloud.platform.clone();
        let acc = self.store.platform_mut(&platform);
        *acc = PlatformAccount::default();
        self.home_cloud_songs.clear();
        self.home_cloud_lists.clear();
        self.save_store();
        self.cloud.account = None;
        self.cloud.cookie_input.clear();
        self.cloud.liked.clear();
        self.cloud.playlists.clear();
        self.cloud.daily_songs.clear();
        self.cloud.daily_lists.clear();
        self.cloud.loaded = false;
        self.cloud.loading = false;
        self.close_web_login();
        self.reset_qr();
        soda::Soda::clear_sms_login_session();
        self.cloud.sms_sending = false;
        self.cloud.sms_status.clear();
        self.cloud.login_method = LoginMethod::Qr;
        self.toast("已退出云端账号");
        if self.page == PageKind::Cloud {
            self.start_qr_login();
        }
    }

    // ------------------------------------------------------------------ 播放

    fn play_list(&mut self, songs: Vec<Music>, start: usize) {
        if songs.is_empty() {
            return;
        }
        if self.sync_joined() {
            self.send_sync_command(serde_json::json!({
                "type": "setQueue", "queue": songs.iter().map(SyncTrack::from_music).collect::<Vec<_>>(),
                "index": start.min(songs.len() - 1), "positionMs": 0, "playing": true,
            }));
            return;
        }
        self.player.queue = songs;
        self.player.index = Some(start.min(self.player.queue.len().saturating_sub(1)));
        self.start_current();
    }

    fn play_at(&mut self, index: usize) {
        if index >= self.player.queue.len() {
            return;
        }
        self.player.index = Some(index);
        self.start_current();
        // 切歌的瞬间就上报，另一台设备按「下一首」时拿到的才是新索引
        self.report_now();
    }

    fn start_current(&mut self) {
        let Some(index) = self.player.index else {
            return;
        };
        let Some(music) = self.player.queue.get(index).cloned() else {
            return;
        };
        self.player.token = self.player.token.wrapping_add(1);
        let token = self.player.token;
        self.player.loading = true;
        self.player.load_failed = false;
        // 换歌的瞬间就把上一首停掉，不要让旧歌在新歌加载期间继续响
        let _ = self.player.audio_tx.send(AudioCmd::Stop);
        self.player.seek_preview = None;
        self.lyric_lines.clear();
        self.lyric_current = 0;
        self.lyric_for = None;
        self.lyric_scroll_line = None;

        let quality = self.store.quality.clone();
        let qq_cookie = self.store.qq.cookie.clone();
        let kg_cookie = self.store.kugou.cookie.clone();
        let soda_cookie = self.store.soda.cookie.clone();
        let play_soda_cookie = soda_cookie.clone();
        let official = self.store.official_source;
        let lx = self.store.lx_source;
        let api = self.api.clone();
        let tx = self.tx.clone();
        let play_music = music.clone();
        self.rt.spawn(async move {
            let fail = |error: String| {
                let _ = tx.send(Msg::TrackFailed { token, error });
            };
            if !official && !lx {
                fail("请至少在「播放音源」设置里启用一个音源".to_string());
                return;
            }

            let info = match api
                .play_info(
                    &play_music,
                    &quality,
                    &qq_cookie,
                    &kg_cookie,
                    &play_soda_cookie,
                    official,
                    lx,
                )
                .await
            {
                Ok(info) if !info.url.trim().is_empty() => info,
                Ok(_) => {
                    fail("该歌曲暂无可用音源，请换一首试试".to_string());
                    return;
                }
                Err(e) => {
                    fail(format!("获取播放地址失败：{e}"));
                    return;
                }
            };
            let path = audio_cache_path(&play_music, &info);
            let marker = audio_cache_marker(&path);
            if marker.exists() {
                let _ = tokio::fs::remove_file(&path).await;
                let _ = tokio::fs::remove_file(&marker).await;
            }
            if !path.exists() {
                let _ = trim_audio_cache(None);
            }
            let duration = if info.duration > 0 {
                info.duration as f64
            } else {
                play_music.duration as f64
            };
            // 边下载边播放：文件没缓存时，等第一批数据落盘就交给播放器，
            // 不再等整首歌下完，切歌后不用干等
            let mut stream = None;
            if !path.exists() {
                let state = Arc::new(audio::DownloadState::default());
                let download_state = state.clone();
                let dest = path.clone();
                let play_url = info.url.clone();
                let tx_failed = tx.clone();
                let failed_token = token;
                let state_for_wait = state.clone();
                tokio::spawn(async move {
                    let for_download = download_state.clone();
                    if let Err(e) = api.download_streamed(&play_url, &dest, for_download).await {
                        download_state.failed.store(true, Ordering::SeqCst);
                        let _ = tx_failed.send(Msg::TrackFailed {
                            token: failed_token,
                            error: e,
                        });
                    } else {
                        let _ = trim_audio_cache(Some(&dest));
                    }
                });
                let deadline = tokio::time::Instant::now() + Duration::from_secs(20);
                while !state_for_wait.started.load(Ordering::SeqCst)
                    && !state_for_wait.failed.load(Ordering::SeqCst)
                    && tokio::time::Instant::now() < deadline
                {
                    tokio::time::sleep(Duration::from_millis(40)).await;
                }
                if state_for_wait.failed.load(Ordering::SeqCst) {
                    return;
                }
                stream = Some(state);
            }
            let _ = tx.send(Msg::TrackReady {
                token,
                path,
                duration,
                stream,
            });
        });

        let api = self.api.clone();
        let tx = self.tx.clone();
        let soda_cookie = self.store.soda.cookie.clone();
        let key = (music.source.clone(), music.id);
        self.rt.spawn(async move {
            if let Ok(text) = api.lyric(&music, &soda_cookie).await {
                let _ = tx.send(Msg::Lyric { key, text });
            }
        });
    }

    fn open_mv(&mut self, music: Music) {
        self.mv_loading = true;
        if self
            .remote_playback()
            .map(|(_, _, playing, _)| playing)
            .unwrap_or_else(|| self.is_playing())
        {
            self.toggle_play();
        }
        let qq_cookie = self.store.qq.cookie.clone();
        let kg_cookie = self.store.kugou.cookie.clone();
        let api = self.api.clone();
        let tx = self.tx.clone();
        self.rt.spawn(async move {
            match api.mv_info(&music, &qq_cookie, &kg_cookie).await {
                Ok(info) => {
                    let _ = tx.send(Msg::MvReady(info));
                }
                Err(error) => {
                    let _ = tx.send(Msg::MvFailed(error));
                }
            }
        });
    }

    fn is_playing(&self) -> bool {
        self.player
            .status
            .lock()
            .map(|s| s.playing)
            .unwrap_or(false)
    }

    fn toggle_play(&mut self) {
        if self.sync_joined() {
            let playing = self
                .sync
                .snapshot
                .as_ref()
                .map(|s| s.state.playing)
                .unwrap_or(false);
            self.send_sync_kind(if playing { "pause" } else { "play" });
            return;
        }
        if self.player.index.is_none() {
            return;
        }
        // 这首歌上次没加载成功：按播放键时重新加载，而不是对空播放器取消暂停
        if self.player.load_failed {
            self.player.load_failed = false;
            self.start_current();
            return;
        }
        let playing = self.is_playing();
        if !playing && self.sync_joined() && self.sync.paused_by_sync && !self.sync_is_active() {
            // 歌曲加载好了但因为「不是出声设备」被按住：用户在本机点播放 = 主动接管出声
            self.sync.paused_by_sync = false;
            self.sync.takeover_pending = true;
            let self_id = self.store.device_id.clone();
            self.request_select_output(self_id);
        }
        let _ = self.player.audio_tx.send(AudioCmd::SetPaused(playing));
        self.report_soon();
    }

    fn next_track(&mut self) {
        if self.player.queue.is_empty() {
            return;
        }
        let current = self.player.index.unwrap_or(0);
        let next = (current + 1) % self.player.queue.len();
        self.play_at(next);
    }

    fn prev_track(&mut self) {
        if self.player.queue.is_empty() {
            return;
        }
        let current = self.player.index.unwrap_or(0);
        let prev = (current + self.player.queue.len() - 1) % self.player.queue.len();
        self.play_at(prev);
    }

    fn seek_to(&mut self, position: f64) {
        let _ = self.player.audio_tx.send(AudioCmd::Seek(position));
    }

    fn toggle_favorite(&mut self, music: &Music) {
        if let Some(pos) = self
            .store
            .favorite_songs
            .iter()
            .position(|m| m.id == music.id && m.source == music.source)
        {
            self.store.favorite_songs.remove(pos);
            self.toast("已取消收藏");
        } else {
            self.store.favorite_songs.push(music.clone());
            self.toast("已收藏");
        }
        self.save_store();
    }

    fn toggle_favorite_playlist(&mut self, playlist: &PlayList) {
        let source = if playlist.source.is_empty() {
            self.store.catalog_source.clone()
        } else {
            playlist.source.clone()
        };
        let legacy_source = self.store.catalog_source.clone();
        if let Some(pos) = self.store.favorite_playlists.iter().position(|item| {
            item.id == playlist.id
                && if item.source.is_empty() {
                    legacy_source == source
                } else {
                    item.source == source
                }
        }) {
            self.store.favorite_playlists.remove(pos);
            self.toast("已取消收藏歌单");
        } else {
            let mut favorite = playlist.clone();
            favorite.source = source;
            self.store.favorite_playlists.push(favorite);
            self.toast("已收藏歌单");
        }
        self.save_store();
    }

    fn enqueue(&mut self, music: &Music) {
        if self.sync_joined() {
            if self.sync.queue_fetch_pending {
                self.toast("正在同步队列，请稍后再试");
                return;
            }
            let mut tracks: Vec<SyncTrack> = self
                .sync
                .shared_queue
                .iter()
                .map(SyncTrack::from_music)
                .collect();
            tracks.push(SyncTrack::from_music(music));
            if let Some(snapshot) = self.sync.snapshot.as_ref() {
                let state = &snapshot.state;
                self.send_sync_command(serde_json::json!({"type":"setQueue", "queue": tracks,
                    "index": state.index, "positionMs": state.position_ms, "playing": state.playing}));
            }
            return;
        }
        let music = music.clone();
        self.player.queue.push(music.clone());
        if self.player.index.is_none() {
            self.player.index = Some(0);
            self.start_current();
        } else {
            self.toast(format!("{} 已加入播放队列", music.name));
        }
    }

    // ------------------------------------------------------------------ 消息处理

    fn handle_msg(&mut self, ctx: &egui::Context, msg: Msg) {
        match msg {
            Msg::SyncEvent(generation, message) => {
                if generation == self.sync_gen.load(Ordering::SeqCst) {
                    self.handle_msg(ctx, *message);
                }
            }
            Msg::SyncReported(result, count, signature, applied_version) => {
                self.sync.report_busy = false;
                match result {
                    Ok(snapshot) => {
                        if snapshot.state.command_version == applied_version {
                            self.sync.last_reported_queue_size = count;
                            self.sync.last_queue_signature = signature;
                            self.sync.last_queue_version = snapshot.state.queue_version;
                        }
                        self.handle_msg(ctx, Msg::SyncSnapshot(snapshot));
                    }
                    Err(error) => self.handle_msg(ctx, Msg::SyncFailed(error)),
                }
            }
            Msg::Home { playlists, ranks } => {
                self.home_loading = false;
                self.home_playlists = playlists;
                self.home_ranks = ranks;
            }
            Msg::HomeFailed => {
                self.home_loading = false;
            }
            Msg::HomeCloudSongs(cookie, songs) => {
                if cookie == self.store.netease.cookie {
                    self.home_cloud_songs = songs;
                }
            }
            Msg::HomeCloudLists(cookie, lists) => {
                if cookie == self.store.netease.cookie {
                    self.home_cloud_lists = lists;
                }
            }
            Msg::Playlist { data, page, append } => {
                let songs = data.music_list.clone();
                let total = data.total;
                if let Some(detail) = self.detail.as_mut() {
                    if append {
                        let existing: HashSet<(String, i64)> = detail
                            .songs
                            .iter()
                            .map(|m| (m.source.clone(), m.id))
                            .collect();
                        for song in songs {
                            if !existing.contains(&(song.source.clone(), song.id)) {
                                detail.songs.push(song);
                            }
                        }
                    } else {
                        detail.songs = songs;
                    }
                    detail.meta = Some(data);
                    detail.page = page;
                    detail.total = total;
                    detail.loading = false;
                }
            }
            Msg::Rank { data, page, append } => {
                let songs = data.music_list.clone();
                let total = data.num;
                if let Some(detail) = self.rank_detail.as_mut() {
                    if append {
                        detail.songs.extend(songs);
                    } else {
                        detail.songs = songs;
                    }
                    detail.meta = Some(data);
                    detail.page = page;
                    detail.total = total;
                    detail.loading = false;
                }
            }
            Msg::Search { data, page, append } => {
                if append {
                    self.search_results.extend(data.data);
                } else {
                    self.search_results = data.data;
                }
                self.search_total = data.total;
                self.search_page = page;
                self.search_loading = false;
            }
            Msg::SearchFailed => {
                self.search_loading = false;
            }
            Msg::TrackReady {
                token,
                path,
                duration,
                stream,
            } => {
                sync_diagnostic(&format!(
                    "ready token={token}/{} duration={duration} seek={:?}",
                    self.player.token, self.sync.pending_seek
                ));
                if token != self.player.token {
                    return;
                }
                self.player.loading = false;
                self.player.load_failed = false;
                let _ = self.player.audio_tx.send(AudioCmd::Load {
                    path,
                    duration,
                    stream,
                    token,
                    position: self.sync.pending_seek.take().unwrap_or(0.0),
                    playing: if self.sync_joined() {
                        self.sync_is_active()
                            && self
                                .sync
                                .snapshot
                                .as_ref()
                                .map(|s| s.state.playing)
                                .unwrap_or(false)
                    } else {
                        true
                    },
                    command_version: self.sync.last_command_version,
                });
                // 加载完成的瞬间按「谁在出声、对方是不是在播」决定要不要出声，
                // 不能一律开播：否则本机不是出声设备时会抢回来，或者把对方暂停的歌放起来
                if self.sync_joined() {
                    let active = self
                        .sync
                        .snapshot
                        .as_ref()
                        .map(|s| s.state.active_device_id == self.store.device_id)
                        .unwrap_or(false);
                    let server_playing = self
                        .sync
                        .snapshot
                        .as_ref()
                        .map(|s| s.state.playing)
                        .unwrap_or(true);
                    if !active {
                        self.sync.paused_by_sync = true;
                        let _ = self.player.audio_tx.send(AudioCmd::SetPaused(true));
                    } else if !server_playing {
                        let _ = self.player.audio_tx.send(AudioCmd::SetPaused(true));
                    }
                }
                self.report_soon();
            }
            Msg::TrackFailed { token, error } => {
                sync_diagnostic(&format!("load failed token={token}: {error}"));
                if token != self.player.token {
                    return;
                }
                self.player.loading = false;
                self.player.load_failed = true;
                // 索引已经指向新歌：旧歌不能继续响，否则两端显示的歌和实际出声对不上
                let _ = self.player.audio_tx.send(AudioCmd::SetPaused(true));
                self.toast(format!("{error}，点播放键可重试"));
                if self.sync_is_active() {
                    self.send_sync_kind("pause");
                }
                self.report_soon();
            }
            Msg::SyncReportNow => {
                self.report_now();
            }
            Msg::Cover { url, image } => {
                self.textures.pending.remove(&url);
                let texture = ctx.load_texture(&url, image, TextureOptions::LINEAR);
                self.textures.map.insert(url, texture);
            }
            Msg::CoverFailed(url) => {
                self.textures.pending.remove(&url);
            }
            Msg::Lyric { key, text } => {
                let current = self
                    .remote_playback()
                    .and_then(|(track, _, _, _)| track)
                    .map(|track| (track.source, track.id))
                    .or_else(|| self.player.current().map(|m| (m.source.clone(), m.id)));
                if current.as_ref() == Some(&key) {
                    self.lyric_for = Some(key);
                    self.lyric_lines = parse_lrc(&text);
                    self.lyric_current = 0;
                    self.lyric_scroll_line = None;
                }
            }
            Msg::Account {
                platform,
                cookie,
                account,
            } => {
                let acc = self.store.platform_mut(&platform);
                acc.cookie = cookie.clone();
                acc.uid = account.user_id;
                acc.nickname = account.nickname.clone();
                acc.avatar = account.avatar_url.clone();
                self.save_store();
                self.cloud.cookie_input = cookie;
                self.cloud.account = Some(account.clone());
                self.cloud.loaded = false;
                self.cloud.loading = false;
                self.cloud.qr_busy = false;
                self.cloud.sms_sending = false;
                self.cloud.qr_status = "登录成功".to_string();
                self.cloud.sms_status.clear();
                self.cloud.sms_code_input.clear();
                if self.web_login_pending.as_deref() == Some(platform.as_str()) {
                    if let Some(session) = self.web_login.take() {
                        let _ = session.close_tx.send(());
                    }
                    self.web_login_pending = None;
                }
                self.toast(format!("已登录：{}", account.nickname));
                if !self.store.account_token.is_empty() {
                    self.upload_credentials();
                }
                if self.cloud.platform == platform {
                    self.load_cloud_data();
                }
                if platform == "wy" {
                    self.load_home_cloud();
                }
            }
            Msg::CloudLoginFailed(text) => {
                self.cloud.loading = false;
                self.cloud.qr_busy = false;
                self.cloud.sms_sending = false;
                if self.cloud.platform == "qs" && self.cloud.login_method == LoginMethod::Phone {
                    self.cloud.sms_status = text.clone();
                }
                self.toast(text);
            }
            Msg::SodaSmsCodeSent => {
                self.cloud.sms_sending = false;
                self.cloud.sms_cooldown_until = Some(Instant::now() + Duration::from_secs(60));
                self.cloud.sms_status = "验证码已发送".to_string();
                self.toast("验证码已发送");
            }
            Msg::SodaSmsLogin(cookie) => {
                self.cloud.sms_sending = false;
                self.login_with_cookie("qs", cookie);
            }
            Msg::SodaSmsFailed(text) => {
                self.cloud.sms_sending = false;
                self.cloud.loading = false;
                self.cloud.sms_status = text.clone();
                self.toast(text);
            }
            Msg::QrImage { generation, image } => {
                if generation != self.cloud.qr_generation {
                    return;
                }
                let texture =
                    ctx.load_texture(format!("qr-{generation}"), image, TextureOptions::NEAREST);
                self.cloud.qr_texture = Some(texture);
                self.cloud.qr_busy = false;
                self.cloud.qr_status = format!("请使用{}扫码", source_label(&self.cloud.platform));
            }
            Msg::QrStatus { generation, status } => {
                if generation != self.cloud.qr_generation {
                    return;
                }
                if status.contains("过期")
                    || status.contains("超时")
                    || status.contains("取消")
                    || status.contains("异常")
                {
                    self.cloud.qr_busy = false;
                }
                self.cloud.qr_status = status;
            }
            Msg::QrSuccess {
                generation,
                platform,
                cookie,
            } => {
                if generation != self.cloud.qr_generation {
                    return;
                }
                self.cloud.qr_status = "登录成功".to_string();
                self.cloud.qr_busy = false;
                self.login_with_cookie(&platform, cookie);
            }
            Msg::QrFailed { generation, error } => {
                if generation != self.cloud.qr_generation {
                    return;
                }
                self.cloud.qr_busy = false;
                self.cloud.qr_status = error;
            }
            Msg::LxStatus(status) => {
                self.lx_status = Some(status);
                self.lx_loading = false;
            }
            Msg::LxScripts(scripts) => {
                self.lx_scripts = scripts;
                self.lx_loading = false;
            }
            Msg::LxToast(text) => {
                if text.is_empty() {
                    self.lx_loading = false;
                } else {
                    self.lx_loading = false;
                    self.toast(text);
                }
            }
            Msg::LxTest(item) => {
                self.lx_test_items.push(item);
                if self.lx_test_items.len() >= 3 {
                    self.lx_testing = false;
                }
            }
            Msg::MvReady(info) => {
                self.mv_loading = false;
                match mv_window::start(&info) {
                    Ok(session) => {
                        if let Some(old) = self.mv_window.replace(session) {
                            old.close();
                        }
                    }
                    Err(error) => self.toast(error),
                }
            }
            Msg::MvFailed(error) => {
                self.mv_loading = false;
                self.toast(error);
            }
            Msg::DesktopUpdate(info) => {
                self.desktop_update_checking = false;
                if info.version_code > DESKTOP_BUILD_CODE {
                    self.toast(format!("发现桌面版 {}", info.version_name));
                    self.desktop_update = Some(info);
                } else {
                    self.desktop_update = None;
                    self.toast("当前已是最新版本");
                }
            }
            Msg::DesktopUpdateFailed(error) => {
                self.desktop_update_checking = false;
                self.desktop_update_downloading = false;
                self.toast(error);
            }
            Msg::DesktopUpdateDownloaded(path) => {
                self.desktop_update_downloading = false;
                self.toast("更新已下载到下载目录");
                #[cfg(windows)]
                {
                    let _ = std::process::Command::new("explorer")
                        .arg("/select,")
                        .arg(path)
                        .spawn();
                }
                #[cfg(not(windows))]
                {
                    let _ = path;
                }
            }
            Msg::CloudEvent {
                platform,
                cookie,
                message,
            } => {
                if self.cloud.platform == platform
                    && self.store.platform(&platform).cookie == cookie
                {
                    self.handle_msg(ctx, *message);
                }
            }
            Msg::CloudLiked(v) => self.cloud.liked = v,
            Msg::CloudPlaylists(v) => self.cloud.playlists = v,
            Msg::CloudDailySongs(v) => self.cloud.daily_songs = v,
            Msg::CloudDailyLists(v) => self.cloud.daily_lists = v,
            Msg::CloudLoaded => {
                self.cloud.loading = false;
                self.cloud.loaded = true;
            }
            Msg::SyncSnapshot(snapshot) => {
                self.sync.attach_busy = false;
                // attach 的响应里带设备 token：先落盘再起轮询
                if let (Some(token), Some(device_id)) =
                    (snapshot.token.clone(), snapshot.device_id.clone())
                {
                    if !token.is_empty()
                        && device_id == self.store.device_id
                        && self.account_logged_in()
                    {
                        self.store.sync_session_id = snapshot.state.session_id.clone();
                        self.store.sync_token = token;
                        self.save_store();
                        self.sync.busy = false;
                        self.sync.error = None;
                        self.sync.last_command_version = -1;
                        self.sync.last_queue_version = -1;
                        self.sync.last_reported_queue_size = -1;
                        self.sync.was_active = false;
                        self.start_sync_poll();
                    }
                }
                if is_stale_snapshot(self.sync.snapshot.as_ref(), &snapshot) {
                    return;
                }
                self.apply_sync_snapshot(snapshot);
            }
            Msg::SyncPush(text) => {
                // 长连接推来的状态：和轮询结果是同一种数据，只是不用等下一秒
                match serde_json::from_str::<SyncSnapshot>(&text) {
                    Ok(snapshot) => {
                        if !is_stale_snapshot(self.sync.snapshot.as_ref(), &snapshot) {
                            self.sync.attach_busy = false;
                            self.apply_sync_snapshot(snapshot);
                        }
                    }
                    Err(_) => {}
                }
            }
            Msg::SyncSocket(up) => {
                self.sync.socket_up = up;
            }
            Msg::SyncQueue(queue) => {
                if !self.sync_is_active() {
                    self.sync.pending = None;
                    return;
                }
                let latest = self.sync.snapshot.as_ref().map(|s| &s.state);
                if latest
                    .map(|s| queue.version < s.queue_version)
                    .unwrap_or(false)
                {
                    if let Some(state) = latest {
                        self.request_sync_queue(state.index, state.position_ms, state.playing);
                    }
                    return;
                }
                let pending = self.sync.pending.take();
                self.sync.last_queue_version = queue.version;
                let music: Vec<Music> = queue.queue.iter().map(|t| t.to_music()).collect();
                if music.is_empty() {
                    self.player.queue.clear();
                    self.player.index = None;
                    let _ = self.player.audio_tx.send(AudioCmd::Stop);
                    return;
                }
                let pending = self
                    .sync
                    .snapshot
                    .as_ref()
                    .map(|s| {
                        (
                            s.state.index,
                            s.state.position_ms
                                + if s.state.playing {
                                    (s.server_time - s.state.updated_at).max(0)
                                } else {
                                    0
                                },
                            s.state.playing,
                        )
                    })
                    .or(pending);
                let wanted = pending.map(|(i, _, _)| i).unwrap_or(queue.index).max(0) as usize;
                let index = wanted.min(music.len() - 1);
                self.player.queue = music;
                self.player.index = Some(index);
                self.sync.last_reported_queue_size = self.player.queue.len() as i64;
                self.start_current();
                if let Some((_, position_ms, playing)) = pending {
                    self.sync.pending_seek = Some(position_ms as f64 / 1000.0);
                    let _ = self.player.audio_tx.send(AudioCmd::SetPaused(!playing));
                }
            }
            Msg::SyncQueueView(queue) => {
                self.sync.queue_fetch_pending = false;
                if self
                    .sync
                    .snapshot
                    .as_ref()
                    .map(|s| queue.version < s.state.queue_version)
                    .unwrap_or(true)
                {
                    self.refresh_shared_queue();
                    return;
                }
                self.sync.shared_queue_version = queue.version;
                self.sync.shared_queue = queue.queue.iter().map(SyncTrack::to_music).collect();
            }
            Msg::SyncFailed(error) => {
                self.sync.busy = false;
                self.sync.report_busy = false;
                self.sync.queue_fetch_pending = false;
                if self.sync.pending.take().is_some() {
                    self.sync.last_command_version = -1;
                }
                self.sync.error = Some(error.clone());
                if error.contains("会话") || error.contains("令牌") {
                    self.store.sync_session_id.clear();
                    self.store.sync_token.clear();
                    self.save_store();
                    self.sync = SyncClient::default();
                    self.start_sync_poll();
                }
            }
            Msg::AccountAuth(auth) => {
                // 换了账号：必须丢掉上一个账号的同步会话，否则还能控制上一个账号的设备
                let switched =
                    !self.store.account_token.is_empty() && self.store.account_token != auth.token;
                if switched {
                    self.sync_gen.fetch_add(1, Ordering::SeqCst);
                    self.store.netease = PlatformAccount::default();
                    self.store.qq = PlatformAccount::default();
                    self.store.kugou = PlatformAccount::default();
                    self.store.soda = PlatformAccount::default();
                    self.store.credential_updated_at.clear();
                    // 先通知服务端离开上一个账号的会话（此时带的是上一个账号的凭证）
                    let api = self.api.clone();
                    let old_session = self.store.sync_session_id.clone();
                    let old_token = self.store.sync_token.clone();
                    let old_device = self.store.device_id.clone();
                    if !old_session.is_empty() && !old_token.is_empty() {
                        self.rt.spawn(async move {
                            let _ = api.sync_leave(&old_session, &old_device, &old_token).await;
                        });
                    }
                    self.store.sync_session_id.clear();
                    self.store.sync_token.clear();
                    self.sync = SyncClient::default();
                }
                self.store.account_token = auth.token.clone();
                self.store.account_email = auth.email.clone();
                self.store.account_expires_at = auth.expires_at;
                // 同步请求都带上账号凭证，服务端据此核对会话归属
                self.api.set_account_token(&self.store.account_token);
                self.account_error = None;
                self.account_password_input.clear();
                self.account_code_input.clear();
                self.account_mode = "login".to_string();
                self.save_store();
                self.toast(format!("已登录 {}", auth.email));
                self.sync.last_credential_sync = Some(Instant::now());
                if switched {
                    self.start_sync_poll();
                }
                self.download_credentials();
                self.start_account_attach();
            }
            Msg::AccountCodeSent => {
                self.toast("验证码已发送，请查收邮件");
            }
            Msg::AccountResetOk => {
                self.account_error = None;
                self.account_password_input.clear();
                self.account_code_input.clear();
                self.account_mode = "login".to_string();
                self.toast("密码已重置，请用新密码登录");
            }
            Msg::AccountCredentials(token, list) => {
                if token == self.store.account_token {
                    self.apply_credentials(list);
                }
            }
            Msg::AccountFailed(error) => {
                if error.contains("会话已失效")
                    || error.contains("HTTP 401")
                    || error.contains("服务器返回 401")
                {
                    self.account_logout();
                    self.account_error = Some("QY账号登录已失效，请重新登录".to_string());
                    return;
                }
                self.account_error = Some(error);
                // 发送验证码失败时不要让用户白等 60 秒
                self.account_code_cooldown = None;
                self.sync.attach_busy = false;
            }
            Msg::Err(text) => {
                self.player.loading = false;
                self.last_error = Some(text.clone());
                self.toast(text);
            }
        }
    }

    // ------------------------------------------------------------------ 界面

    fn nav_panel(&mut self, ctx: &egui::Context) {
        let p = Palette::from_ctx(ctx);
        egui::SidePanel::left("nav")
            .exact_width(220.0)
            .resizable(false)
            .frame(
                Frame::new()
                    .fill(p.panel)
                    .inner_margin(egui::Margin::symmetric(14, 20)),
            )
            .show(ctx, |ui| {
                ui.add_space(10.0);
                ui.label(
                    RichText::new("浏览")
                        .size(10.5)
                        .color(p.weak)
                        .extra_letter_spacing(1.5),
                );
                ui.add_space(6.0);

                let items = [
                    (PageKind::Home, "发现音乐", Icon::Home),
                    (PageKind::Ranks, "排行榜", Icon::Rank),
                    (PageKind::Search, "搜索", Icon::Search),
                    (PageKind::Favorites, "我的收藏", Icon::Heart),
                    (PageKind::Cloud, "云端账号", Icon::Cloud),
                    (PageKind::Settings, "设置", Icon::Settings),
                ];
                for (page, label, icon) in items {
                    let selected = self.page == page
                        || (page == PageKind::Home
                            && (self.page == PageKind::PlaylistView
                                || self.page == PageKind::RankView));
                    if theme::nav_item(ui, icon, label, selected).clicked() {
                        self.page = page;
                        match page {
                            PageKind::Home | PageKind::Ranks => {
                                if self.home_playlists.is_empty() && !self.home_loading {
                                    self.load_home();
                                }
                                if page == PageKind::Home
                                    && !self.store.netease.cookie.is_empty()
                                    && self.home_cloud_songs.is_empty()
                                {
                                    self.load_home_cloud();
                                }
                            }
                            PageKind::Cloud => self.cloud_enter(),
                            PageKind::Search => self.search_focus = true,
                            _ => {}
                        }
                    }
                    ui.add_space(2.0);
                }

                ui.with_layout(Layout::bottom_up(Align::LEFT), |ui| {
                    ui.add_space(10.0);
                    ui.label(
                        RichText::new(format!("v{DESKTOP_VERSION} · Windows"))
                            .size(10.5)
                            .color(p.weak),
                    );
                    ui.add_space(8.0);
                    ui.separator();
                });
            });
    }

    fn central(&mut self, ctx: &egui::Context) {
        let p = Palette::from_ctx(ctx);
        egui::CentralPanel::default()
            .frame(
                Frame::new()
                    .fill(p.bg)
                    .inner_margin(egui::Margin::symmetric(28, 20)),
            )
            .show(ctx, |ui| {
                if let Some(error) = self.last_error.clone() {
                    Frame::new()
                        .fill(p.accent_alpha(34))
                        .corner_radius(10)
                        .inner_margin(egui::Margin::symmetric(14, 9))
                        .show(ui, |ui| {
                            ui.horizontal(|ui| {
                                ui.label(
                                    RichText::new(format!("加载失败：{error}"))
                                        .color(p.accent)
                                        .size(12.0),
                                );
                                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                                    if ui.small_button("关闭").clicked() {
                                        self.last_error = None;
                                    }
                                });
                            });
                        });
                    ui.add_space(10.0);
                }
                let page = self.page;
                match page {
                    PageKind::PlaylistView => {
                        self.playlist_page(ui);
                        return;
                    }
                    PageKind::RankView => {
                        self.rank_page(ui);
                        return;
                    }
                    _ => {}
                }
                egui::ScrollArea::vertical()
                    .auto_shrink([false, false])
                    .show(ui, |ui| match page {
                        PageKind::Home => self.home_page(ui),
                        PageKind::Ranks => self.ranks_page(ui),
                        PageKind::Search => self.search_page(ui),
                        PageKind::Favorites => self.favorites_page(ui),
                        PageKind::Cloud => self.cloud_page(ui),
                        PageKind::Settings => self.settings_page(ui),
                        _ => {}
                    });
            });
    }

    fn home_page(&mut self, ui: &mut egui::Ui) {
        let p = Palette::for_ui(ui);
        ui.horizontal(|ui| {
            theme::page_title(ui, "发现音乐", "为你精选的歌单与榜单");
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                if ui
                    .add(egui::Button::new(RichText::new("刷新").size(13.0)))
                    .clicked()
                {
                    self.load_home();
                }
                if self.home_loading {
                    ui.spinner();
                }
            });
        });
        ui.add_space(16.0);
        hero_banner(ui, &p);

        theme::section_title(ui, "推荐歌单");
        if self.home_playlists.is_empty() {
            empty_hint(ui, "暂无推荐歌单");
        } else {
            let clicked = playlist_grid(ui, &mut self.textures, &self.home_playlists, 6);
            if let Some(index) = clicked {
                let id = self.home_playlists[index].id;
                self.open_playlist(id);
                return;
            }
        }

        if !self.home_cloud_songs.is_empty() {
            theme::section_title(ui, "我的每日推荐");
            let songs = self.home_cloud_songs.clone();
            let favs = Api::favorite_keys(&self.store.favorite_songs);
            let current = self.player.current().map(|m| (m.source.clone(), m.id));
            let playing = self.is_playing();
            if let Some(action) = song_list(
                ui,
                &mut self.textures,
                &songs,
                current,
                playing,
                &favs,
                true,
            ) {
                match action {
                    SongAction::Play(i) => self.play_list(songs.clone(), i),
                    SongAction::Favorite(i) => {
                        let music = songs[i].clone();
                        self.toggle_favorite(&music);
                    }
                    SongAction::Queue(i) => {
                        let music = songs[i].clone();
                        self.enqueue(&music);
                    }
                }
            }
        }

        if !self.home_cloud_lists.is_empty() {
            theme::section_title(ui, "账号推荐歌单");
            let clicked = playlist_grid(ui, &mut self.textures, &self.home_cloud_lists, 6);
            if let Some(index) = clicked {
                let id = self.home_cloud_lists[index].id;
                self.open_playlist(id);
                return;
            }
        }

        theme::section_title(ui, "排行榜");
        if self.home_ranks.is_empty() {
            empty_hint(ui, "暂无排行榜");
        } else {
            let clicked = rank_list(ui, &mut self.textures, &self.home_ranks);
            if let Some(index) = clicked {
                let rank = self.home_ranks[index].clone();
                self.open_rank(rank);
            }
        }
        ui.add_space(8.0);
    }

    fn ranks_page(&mut self, ui: &mut egui::Ui) {
        ui.horizontal(|ui| {
            theme::page_title(ui, "排行榜", "各平台热门榜单，实时更新");
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                if ui
                    .add(egui::Button::new(RichText::new("刷新").size(13.0)))
                    .clicked()
                {
                    self.load_home();
                }
                if self.home_loading {
                    ui.spinner();
                }
            });
        });
        ui.add_space(16.0);
        if self.home_ranks.is_empty() {
            empty_hint(ui, "暂无数据");
        } else {
            let clicked = rank_list(ui, &mut self.textures, &self.home_ranks);
            if let Some(index) = clicked {
                let rank = self.home_ranks[index].clone();
                self.open_rank(rank);
            }
        }
    }

    fn search_page(&mut self, ui: &mut egui::Ui) {
        if self.search_submitted.is_none() {
            self.search_landing(ui);
        } else {
            self.search_results(ui);
        }
    }

    /// 搜索落地页：还没提交搜索时显示。居中大标题 + 大搜索框 + 平台切换，
    /// 下方左边「搜索历史」右边「热门榜单」（榜单复用首页已加载的 /rank/index）。
    fn search_landing(&mut self, ui: &mut egui::Ui) {
        let p = Palette::for_ui(ui);
        let history = self.store.search_history.clone();
        let ranks: Vec<MusicRank> = self.home_ranks.iter().take(6).cloned().collect();

        // 填满可视高度，让 hero 区块在页面里垂直居中。
        ui.set_min_height(ui.available_height());
        ui.vertical_centered(|ui| {
            let width = (ui.available_width() - 40.0).clamp(360.0, 720.0);
            ui.set_max_width(width);

            ui.add_space((ui.available_height() * 0.12).min(72.0).max(12.0));
            let (logo, _) = ui.allocate_exact_size(Vec2::splat(44.0), Sense::hover());
            ui.painter()
                .rect_filled(logo, egui::CornerRadius::same(12), p.accent);
            theme::paint_icon(
                ui.painter(),
                Rect::from_center_size(logo.center(), Vec2::splat(24.0)),
                Icon::Search,
                Color32::WHITE,
            );
            ui.add_space(14.0);
            ui.label(
                RichText::new("想听点什么？")
                    .font(theme::display(30.0))
                    .color(p.text)
                    .strong(),
            );
            ui.add_space(4.0);
            ui.label(
                RichText::new("在网易云 / QQ音乐 / 酷狗 / 汽水中查找歌曲、歌手或专辑")
                    .size(13.0)
                    .color(p.weak),
            );
            ui.add_space(22.0);

            // 大搜索框：圆角胶囊 + 搜索按钮内嵌在右侧。
            let frame = Frame::new()
                .fill(p.card)
                .corner_radius(28)
                .stroke(Stroke::new(1.5_f32, p.stroke_strong))
                .inner_margin(egui::Margin::symmetric(22, 6));
            let response = frame.show(ui, |ui| {
                ui.set_min_height(52.0);
                ui.horizontal(|ui| {
                    let (icon_rect, _) = ui.allocate_exact_size(Vec2::splat(24.0), Sense::hover());
                    theme::paint_icon(ui.painter(), icon_rect, Icon::Search, p.weak);
                    ui.add_space(6.0);
                    let input = ui.add(
                        egui::TextEdit::singleline(&mut self.search_keyword)
                            .frame(false)
                            .hint_text("输入歌名、歌手或专辑，回车搜索")
                            .font(FontId::proportional(16.0))
                            .desired_width((ui.available_width() - 116.0).max(160.0)),
                    );
                    if self.search_focus {
                        input.request_focus();
                        self.search_focus = false;
                    }
                    if input.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter)) {
                        self.do_search(true);
                    }
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        if theme::accent_button(ui, "搜索").clicked() {
                            self.do_search(true);
                        }
                    });
                });
            });
            // 点击输入框附近任意空白也把焦点给输入框，省得用户非得点中文字区。
            if response.response.hovered() && ui.input(|i| i.pointer.any_click()) {
                self.search_focus = true;
            }

            ui.add_space(14.0);
            ui.vertical_centered(|ui| {
                if theme::segmented(
                    ui,
                    &mut self.search_source,
                    &[
                        ("wy", "网易云"),
                        ("qq", "QQ音乐"),
                        ("kg", "酷狗"),
                        ("qs", "汽水"),
                    ],
                ) && !self.search_keyword.trim().is_empty()
                {
                    self.do_search(true);
                }
            });
        });

        // 下方：搜索历史 / 热门榜单。
        let has_history = !history.is_empty();
        let has_ranks = !ranks.is_empty();
        if has_history || has_ranks {
            ui.add_space(36.0);
            ui.horizontal(|ui| {
                let half = (ui.available_width() - 24.0) / 2.0;
                ui.allocate_ui_with_layout(
                    Vec2::new(half, 0.0),
                    Layout::top_down(Align::LEFT),
                    |ui| {
                        ui.set_width(half);
                        if has_history {
                            self.search_history_block(ui, &history);
                        }
                    },
                );
                ui.add_space(24.0);
                ui.allocate_ui_with_layout(
                    Vec2::new(half, 0.0),
                    Layout::top_down(Align::LEFT),
                    |ui| {
                        ui.set_width(half);
                        if has_ranks {
                            self.search_ranks_block(ui, &ranks);
                        }
                    },
                );
            });
        }
    }

    /// 「搜索历史」：一排可点的标签，每个标签悬停时右侧出现 × 可单条删除，右上角可清空。
    fn search_history_block(&mut self, ui: &mut egui::Ui, history: &[String]) {
        let p = Palette::for_ui(ui);
        ui.horizontal(|ui| {
            theme::section_title(ui, "搜索历史");
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                if ui
                    .add(
                        egui::Button::new(RichText::new("清空").size(11.5).color(p.weak))
                            .frame(false),
                    )
                    .on_hover_text("清空全部搜索历史")
                    .clicked()
                {
                    self.store.clear_search_history();
                    self.save_store();
                }
            });
        });
        ui.add_space(2.0);
        let mut remove: Option<String> = None;
        let mut picked: Option<String> = None;
        // 标签云：按可用宽度自动换行，宽度不一的标签也能自然流动。
        ui.horizontal_wrapped(|ui| {
            ui.spacing_mut().item_spacing = egui::vec2(10.0, 10.0);
            for keyword in history {
                match search_tag(ui, keyword, p.weak) {
                    TagAction::Click => picked = Some(keyword.clone()),
                    TagAction::Remove => remove = Some(keyword.clone()),
                    TagAction::None => {}
                }
            }
        });
        if let Some(keyword) = remove {
            self.store.remove_search_history(&keyword);
            self.save_store();
        }
        if let Some(keyword) = picked {
            self.search_keyword = keyword;
            self.do_search(true);
        }
    }

    /// 「热门榜单」：复用首页已加载的榜单，点击直达榜单详情。
    fn search_ranks_block(&mut self, ui: &mut egui::Ui, ranks: &[MusicRank]) {
        let p = Palette::for_ui(ui);
        theme::section_title(ui, "热门榜单");
        ui.add_space(2.0);
        let mut clicked: Option<usize> = None;
        for (index, rank) in ranks.iter().enumerate() {
            let (row, response) =
                ui.allocate_exact_size(Vec2::new(ui.available_width(), 44.0), Sense::click());
            let hovered = response.hovered();
            let painter = ui.painter().clone();
            if hovered {
                painter.rect_filled(row, egui::CornerRadius::same(10), p.hover());
            }
            // 名次：前三名高亮。
            let num_color = match index {
                0 => p.accent,
                1 => Color32::from_rgb(240, 140, 60),
                2 => Color32::from_rgb(220, 180, 60),
                _ => p.weak,
            };
            painter.text(
                egui::pos2(row.left() + 4.0, row.center().y),
                Align2::LEFT_CENTER,
                format!("{}", index + 1),
                theme::display(15.0),
                num_color,
            );
            painter.text(
                egui::pos2(row.left() + 34.0, row.center().y),
                Align2::LEFT_CENTER,
                ellipsize(&rank.name, 14),
                theme::display(14.0),
                p.text,
            );
            painter.text(
                egui::pos2(row.right() - 4.0, row.center().y),
                Align2::RIGHT_CENTER,
                format!("{} 首", rank.num),
                FontId::proportional(11.0),
                p.weak,
            );
            if response.clicked() {
                clicked = Some(index);
            }
        }
        if let Some(index) = clicked {
            let rank = ranks[index].clone();
            self.open_rank(rank);
        }
    }

    /// 搜索结果视图：顶部紧凑搜索栏 + 结果列表。
    fn search_results(&mut self, ui: &mut egui::Ui) {
        let p = Palette::for_ui(ui);
        ui.horizontal(|ui| {
            theme::page_title(ui, "搜索", "");
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                if ui
                    .add(
                        egui::Button::new(RichText::new("返回").size(12.5).color(p.weak))
                            .frame(false),
                    )
                    .on_hover_text("回到搜索首页")
                    .clicked()
                {
                    self.search_submitted = None;
                    self.search_results.clear();
                    self.search_total = 0;
                    self.search_page = 0;
                    self.search_keyword.clear();
                    self.search_focus = true;
                }
            });
        });
        ui.add_space(10.0);

        Frame::new()
            .fill(p.card)
            .corner_radius(12)
            .stroke(Stroke::new(1.0_f32, p.stroke))
            .inner_margin(egui::Margin::symmetric(14, 8))
            .show(ui, |ui| {
                ui.horizontal(|ui| {
                    let (icon_rect, _) = ui.allocate_exact_size(Vec2::splat(20.0), Sense::hover());
                    theme::paint_icon(ui.painter(), icon_rect, Icon::Search, p.weak);
                    ui.add_space(2.0);
                    let response = ui.add(
                        egui::TextEdit::singleline(&mut self.search_keyword)
                            .frame(false)
                            .hint_text("输入歌名、歌手或专辑")
                            .font(FontId::proportional(14.5))
                            .desired_width(320.0),
                    );
                    let enter =
                        response.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
                    if theme::accent_button(ui, "搜索").clicked() || enter {
                        self.do_search(true);
                    }
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        let changed = theme::segmented(
                            ui,
                            &mut self.search_source,
                            &[
                                ("wy", "网易云"),
                                ("qq", "QQ音乐"),
                                ("kg", "酷狗"),
                                ("qs", "汽水"),
                            ],
                        );
                        if changed && !self.search_keyword.trim().is_empty() {
                            self.do_search(true);
                        }
                    });
                });
            });
        ui.add_space(14.0);

        if self.search_loading {
            ui.horizontal(|ui| {
                ui.spinner();
                ui.label(RichText::new("搜索中…").size(12.0).color(p.weak));
            });
            ui.add_space(6.0);
        }
        if self.search_results.is_empty() {
            if !self.search_loading {
                empty_hint(ui, "没有找到相关歌曲，换个关键字试试");
            }
            return;
        }
        ui.label(
            RichText::new(format!(
                "「{}」共 {} 首 · 已加载 {} 首",
                self.search_submitted.clone().unwrap_or_default(),
                self.search_total,
                self.search_results.len()
            ))
            .size(12.0)
            .color(p.weak),
        );
        ui.add_space(6.0);
        let songs = self.search_results.clone();
        let favs = Api::favorite_keys(&self.store.favorite_songs);
        let current = self.player.current().map(|m| (m.source.clone(), m.id));
        let playing = self.is_playing();
        if let Some(action) = song_list(
            ui,
            &mut self.textures,
            &songs,
            current,
            playing,
            &favs,
            true,
        ) {
            match action {
                SongAction::Play(i) => self.play_list(songs.clone(), i),
                SongAction::Favorite(i) => {
                    let music = songs[i].clone();
                    self.toggle_favorite(&music);
                }
                SongAction::Queue(i) => {
                    let music = songs[i].clone();
                    self.enqueue(&music);
                }
            }
        }
        if self.search_results.len() < self.search_total as usize {
            ui.add_space(12.0);
            ui.vertical_centered(|ui| {
                if ui
                    .add(
                        egui::Button::new(RichText::new("加载更多").size(13.0))
                            .min_size(egui::vec2(160.0, 34.0)),
                    )
                    .clicked()
                {
                    self.do_search(false);
                }
            });
        }
    }

    fn favorites_page(&mut self, ui: &mut egui::Ui) {
        ui.horizontal(|ui| {
            theme::page_title(ui, "我的收藏", "本地收藏的歌曲与歌单");
            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                if self.fav_tab_songs && !self.store.favorite_songs.is_empty() {
                    if theme::accent_button(ui, "播放全部").clicked() {
                        let songs = self.store.favorite_songs.clone();
                        self.play_list(songs, 0);
                    }
                }
            });
        });
        ui.add_space(16.0);

        let mut tab = if self.fav_tab_songs {
            "songs".to_string()
        } else {
            "lists".to_string()
        };
        if theme::segmented(ui, &mut tab, &[("songs", "歌曲"), ("lists", "歌单")]) {
            self.fav_tab_songs = tab == "songs";
        }
        ui.add_space(12.0);

        if self.fav_tab_songs {
            if self.store.favorite_songs.is_empty() {
                empty_hint(ui, "还没有收藏歌曲");
                return;
            }
            let songs = self.store.favorite_songs.clone();
            let favs = Api::favorite_keys(&self.store.favorite_songs);
            let current = self.player.current().map(|m| (m.source.clone(), m.id));
            let playing = self.is_playing();
            if let Some(action) = song_list(
                ui,
                &mut self.textures,
                &songs,
                current,
                playing,
                &favs,
                true,
            ) {
                match action {
                    SongAction::Play(i) => self.play_list(songs.clone(), i),
                    SongAction::Favorite(i) => {
                        let music = songs[i].clone();
                        self.toggle_favorite(&music);
                    }
                    SongAction::Queue(i) => {
                        let music = songs[i].clone();
                        self.enqueue(&music);
                    }
                }
            }
        } else {
            if self.store.favorite_playlists.is_empty() {
                empty_hint(ui, "还没有收藏歌单");
                return;
            }
            let playlists = self.store.favorite_playlists.clone();
            let clicked = playlist_grid(ui, &mut self.textures, &playlists, 6);
            if let Some(index) = clicked {
                let playlist = &playlists[index];
                let source = if playlist.source.is_empty() {
                    self.store.catalog_source.clone()
                } else {
                    playlist.source.clone()
                };
                self.open_playlist_source(playlist.id, &source);
            }
        }
    }

    fn cloud_page(&mut self, ui: &mut egui::Ui) {
        let p = Palette::for_ui(ui);
        theme::page_title(
            ui,
            "云端账号",
            "扫码 / 网页 / Cookie 登录，同步我喜欢的音乐与歌单",
        );
        ui.add_space(16.0);

        let mut platform = self.cloud.platform.clone();
        if theme::segmented(
            ui,
            &mut platform,
            &[
                ("wy", "网易云"),
                ("qq", "QQ音乐"),
                ("kg", "酷狗"),
                ("qs", "汽水"),
            ],
        ) {
            self.select_cloud_platform(&platform);
        }
        ui.add_space(14.0);

        let logged_in = self.store.platform(&self.cloud.platform).logged_in();
        if !logged_in {
            let platform_name = source_label(&self.cloud.platform);
            let mut method = self.cloud.login_method.key().to_string();
            let mut new_method = None;
            theme::card(ui, |ui| {
                ui.label(
                    RichText::new(format!("登录{platform_name}"))
                        .font(theme::display(20.0))
                        .color(p.text),
                );
                ui.add_space(4.0);
                ui.label(
                    RichText::new("扫码、网页登录或手动粘贴 Cookie，登录信息只保存在本机。")
                        .size(12.0)
                        .color(p.weak),
                );
                ui.add_space(12.0);
                let methods: &[(&str, &str)] = if self.cloud.platform == "qs" {
                    &[("qr", "扫码"), ("phone", "手机号"), ("cookie", "Cookie")]
                } else {
                    &[("qr", "扫码"), ("web", "网页登录"), ("cookie", "Cookie")]
                };
                if theme::segmented(ui, &mut method, methods) {
                    new_method = Some(match method.as_str() {
                        "phone" => LoginMethod::Phone,
                        "web" => LoginMethod::Web,
                        "cookie" => LoginMethod::Cookie,
                        _ => LoginMethod::Qr,
                    });
                }
                ui.add_space(16.0);

                match method.as_str() {
                    "phone" => {
                        ui.horizontal(|ui| {
                            ui.label(RichText::new("+86").size(14.0).color(p.text));
                            Frame::new()
                                .fill(p.input)
                                .corner_radius(10)
                                .stroke(Stroke::new(1.0_f32, p.stroke))
                                .inner_margin(egui::Margin::same(8))
                                .show(ui, |ui| {
                                    ui.add(
                                        egui::TextEdit::singleline(&mut self.cloud.phone_input)
                                            .frame(false)
                                            .char_limit(11)
                                            .hint_text("手机号")
                                            .desired_width(180.0),
                                    );
                                });
                        });
                        ui.add_space(8.0);
                        ui.horizontal(|ui| {
                            Frame::new()
                                .fill(p.input)
                                .corner_radius(10)
                                .stroke(Stroke::new(1.0_f32, p.stroke))
                                .inner_margin(egui::Margin::same(8))
                                .show(ui, |ui| {
                                    ui.add(
                                        egui::TextEdit::singleline(&mut self.cloud.sms_code_input)
                                            .frame(false)
                                            .char_limit(4)
                                            .hint_text("验证码")
                                            .desired_width(120.0),
                                    );
                                });
                            let remaining = self
                                .cloud
                                .sms_cooldown_until
                                .and_then(|until| {
                                    until.checked_duration_since(Instant::now()).map(|left| {
                                        left.as_secs() + u64::from(left.subsec_nanos() > 0)
                                    })
                                })
                                .unwrap_or(0);
                            let send_text = if remaining > 0 {
                                format!("重新获取 {remaining}s")
                            } else {
                                "获取验证码".to_string()
                            };
                            let can_send = !self.cloud.sms_sending && remaining == 0;
                            if ui
                                .add_enabled(
                                    can_send,
                                    egui::Button::new(RichText::new(send_text).size(12.5)),
                                )
                                .clicked()
                            {
                                self.send_soda_sms();
                            }
                            if self.cloud.sms_sending {
                                ui.spinner();
                            }
                        });
                        if !self.cloud.sms_status.is_empty() {
                            ui.add_space(8.0);
                            ui.label(
                                RichText::new(&self.cloud.sms_status)
                                    .size(12.0)
                                    .color(p.weak),
                            );
                        }
                        ui.add_space(10.0);
                        if ui
                            .add_enabled(
                                !self.cloud.sms_sending,
                                egui::Button::new(RichText::new("登录").size(13.0)),
                            )
                            .clicked()
                        {
                            self.login_soda_sms();
                        }
                    }
                    "web" => {
                        ui.vertical_centered(|ui| {
                            let open = self
                                .web_login
                                .as_ref()
                                .is_some_and(|s| s.platform == self.cloud.platform);
                            if open {
                                ui.label(
                                    RichText::new("登录窗口已打开，请在弹出的窗口中完成登录")
                                        .size(13.0)
                                        .color(p.text),
                                );
                                ui.add_space(10.0);
                                if ui.button("关闭登录窗口").clicked() {
                                    self.close_web_login();
                                }
                            } else {
                                ui.label(
                                    RichText::new(
                                        "在独立窗口中打开平台官网，登录成功后自动抓取 Cookie",
                                    )
                                    .size(13.0)
                                    .color(p.weak),
                                );
                                ui.add_space(12.0);
                                if theme::accent_button(ui, "打开网页登录").clicked() {
                                    self.start_web_login();
                                }
                            }
                        });
                    }
                    "cookie" => {
                        ui.label(
                            RichText::new("在浏览器登录对应平台后，复制完整 Cookie 粘贴到下方。")
                                .size(12.0)
                                .color(p.weak),
                        );
                        ui.add_space(8.0);
                        Frame::new()
                            .fill(p.input)
                            .corner_radius(10)
                            .stroke(Stroke::new(1.0_f32, p.stroke))
                            .inner_margin(egui::Margin::same(8))
                            .show(ui, |ui| {
                                ui.add(
                                    egui::TextEdit::multiline(&mut self.cloud.cookie_input)
                                        .frame(false)
                                        .hint_text("粘贴 Cookie…")
                                        .desired_rows(3)
                                        .desired_width(f32::INFINITY),
                                );
                            });
                        ui.add_space(10.0);
                        ui.horizontal(|ui| {
                            if theme::accent_button(ui, "登录").clicked() {
                                self.login_cloud();
                            }
                            if self.cloud.loading {
                                ui.spinner();
                            }
                        });
                    }
                    _ => {
                        ui.vertical_centered(|ui| {
                            Frame::new()
                                .fill(Color32::WHITE)
                                .corner_radius(14)
                                .inner_margin(egui::Margin::same(10))
                                .show(ui, |ui| {
                                    if let Some(texture) = self.cloud.qr_texture.as_ref() {
                                        ui.add(egui::Image::new(egui::load::SizedTexture::new(
                                            texture.id(),
                                            Vec2::splat(220.0),
                                        )));
                                    } else {
                                        let (rect, _) = ui.allocate_exact_size(
                                            Vec2::splat(220.0),
                                            Sense::hover(),
                                        );
                                        ui.painter().text(
                                            rect.center(),
                                            Align2::CENTER_CENTER,
                                            "二维码加载中…",
                                            FontId::proportional(13.0),
                                            Color32::from_rgb(120, 120, 130),
                                        );
                                    }
                                });
                            ui.add_space(10.0);
                            let status = if self.cloud.qr_status.is_empty() {
                                "正在获取二维码…"
                            } else {
                                self.cloud.qr_status.as_str()
                            };
                            ui.label(RichText::new(status).size(13.0).color(p.weak));
                            ui.add_space(6.0);
                            if self.cloud.qr_busy {
                                ui.add_space(2.0);
                                ui.spinner();
                            } else if ui.button("刷新二维码").clicked() {
                                self.start_qr_login();
                            }
                        });
                    }
                }
            });
            if let Some(method) = new_method {
                self.set_login_method(method);
            }
            return;
        }

        let nickname = self
            .cloud
            .account
            .as_ref()
            .map(|a| a.nickname.clone())
            .unwrap_or_default();
        let uid = self
            .cloud
            .account
            .as_ref()
            .map(|a| a.user_id)
            .unwrap_or_default();
        let avatar = self
            .cloud
            .account
            .as_ref()
            .map(|a| a.avatar_url.clone())
            .unwrap_or_default();
        theme::card(ui, |ui| {
            ui.horizontal(|ui| {
                let (rect, _) = ui.allocate_exact_size(Vec2::splat(56.0), Sense::hover());
                let texture = self.textures.get(ui.ctx(), &avatar).map(|t| t.id());
                theme::paint_cover(ui, rect, 28, texture, &p);
                ui.add_space(4.0);
                ui.vertical(|ui| {
                    ui.label(
                        RichText::new(if nickname.is_empty() {
                            "已登录".to_string()
                        } else {
                            nickname.clone()
                        })
                        .font(theme::display(19.0))
                        .color(p.text),
                    );
                    ui.label(
                        RichText::new(format!(
                            "UID {uid} · {}",
                            source_label(&self.cloud.platform)
                        ))
                        .size(12.0)
                        .color(p.weak),
                    );
                });
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    if ui
                        .add(egui::Button::new(RichText::new("退出登录").size(12.5)))
                        .clicked()
                    {
                        self.logout_cloud();
                    }
                    if ui.button("刷新").clicked() {
                        self.cloud.loaded = false;
                        self.load_cloud_data();
                    }
                });
            });
        });
        if self.cloud.loading {
            ui.horizontal(|ui| {
                ui.spinner();
                ui.label(RichText::new("同步云端数据…").size(12.0).color(p.weak));
            });
            ui.add_space(6.0);
        }

        if !self.cloud.daily_songs.is_empty() && self.cloud.platform == "wy" {
            theme::section_title(ui, "每日推荐");
            let songs = self.cloud.daily_songs.clone();
            let favs = Api::favorite_keys(&self.store.favorite_songs);
            let current = self.player.current().map(|m| (m.source.clone(), m.id));
            let playing = self.is_playing();
            if let Some(action) = song_list(
                ui,
                &mut self.textures,
                &songs,
                current,
                playing,
                &favs,
                true,
            ) {
                match action {
                    SongAction::Play(i) => self.play_list(songs.clone(), i),
                    SongAction::Favorite(i) => {
                        let music = songs[i].clone();
                        self.toggle_favorite(&music);
                    }
                    SongAction::Queue(i) => {
                        let music = songs[i].clone();
                        self.enqueue(&music);
                    }
                }
            }
        }

        if !self.cloud.liked.is_empty() {
            theme::section_title(ui, "我喜欢的音乐");
            let songs = self.cloud.liked.clone();
            let favs = Api::favorite_keys(&self.store.favorite_songs);
            let current = self.player.current().map(|m| (m.source.clone(), m.id));
            let playing = self.is_playing();
            if let Some(action) = song_list(
                ui,
                &mut self.textures,
                &songs,
                current,
                playing,
                &favs,
                true,
            ) {
                match action {
                    SongAction::Play(i) => self.play_list(songs.clone(), i),
                    SongAction::Favorite(i) => {
                        let music = songs[i].clone();
                        self.toggle_favorite(&music);
                    }
                    SongAction::Queue(i) => {
                        let music = songs[i].clone();
                        self.enqueue(&music);
                    }
                }
            }
        }

        if !self.cloud.playlists.is_empty() {
            theme::section_title(ui, "我的歌单");
            let playlists = self.cloud.playlists.clone();
            if let Some(index) = playlist_grid(ui, &mut self.textures, &playlists, 6) {
                let source = self.cloud.platform.clone();
                self.open_playlist_source(playlists[index].id, &source);
                return;
            }
        }

        if !self.cloud.daily_lists.is_empty() && self.cloud.platform == "wy" {
            theme::section_title(ui, "账号推荐歌单");
            let playlists = self.cloud.daily_lists.clone();
            if let Some(index) = playlist_grid(ui, &mut self.textures, &playlists, 6) {
                self.open_playlist(playlists[index].id);
            }
        }
    }

    fn settings_page(&mut self, ui: &mut egui::Ui) {
        let p = Palette::for_ui(ui);
        theme::page_title(ui, "设置", "曲库、音质、播放音源、外观与本地缓存");
        ui.add_space(16.0);

        let sync_hint = if self.account_logged_in() {
            format!(
                "已登录 {} · 设备互控、信息备份导入",
                self.store.account_email
            )
        } else {
            "登录后设备互控、信息备份导入".to_string()
        };
        theme::card(ui, |ui| {
            ui.label(theme::title_rich("跨设备同步", 16.0).color(p.text));
            ui.add_space(8.0);
            ui.horizontal(|ui| {
                ui.label(RichText::new(sync_hint).size(13.0).color(p.weak));
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    if ui.button("软件账户").clicked() {
                        if !self.account_logged_in() {
                            self.reset_account_security();
                            self.account_mode = "login".to_string();
                        }
                        self.device_sync_open = true;
                    }
                });
            });
        });
        ui.add_space(12.0);
        if !self.lx_loaded {
            self.load_lx();
        }

        let mut source_changed = false;
        let mut quality_changed = false;
        theme::card(ui, |ui| {
            ui.label(theme::title_rich("播放与外观", 16.0).color(p.text));
            ui.add_space(12.0);

            ui.horizontal(|ui| {
                ui.label(RichText::new("曲库来源").size(13.5).color(p.text));
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    egui::ComboBox::from_id_salt("catalog_source")
                        .width(150.0)
                        .selected_text(source_label(&self.store.catalog_source))
                        .show_ui(ui, |ui| {
                            for (key, label) in [("wy", "网易云"), ("qq", "QQ音乐"), ("kg", "酷狗")]
                            {
                                if ui
                                    .selectable_value(
                                        &mut self.store.catalog_source,
                                        key.to_string(),
                                        label,
                                    )
                                    .changed()
                                {
                                    source_changed = true;
                                }
                            }
                        });
                });
            });
            ui.add_space(10.0);
            ui.horizontal(|ui| {
                ui.label(RichText::new("播放音质").size(13.5).color(p.text));
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    egui::ComboBox::from_id_salt("quality")
                        .width(180.0)
                        .selected_text(quality_label(&self.store.quality))
                        .show_ui(ui, |ui| {
                            quality_changed |= ui
                                .selectable_value(
                                    &mut self.store.quality,
                                    "128kmp3".to_string(),
                                    "标准 128k MP3",
                                )
                                .changed();
                            quality_changed |= ui
                                .selectable_value(
                                    &mut self.store.quality,
                                    "320kmp3".to_string(),
                                    "高品质 320k MP3",
                                )
                                .changed();
                            quality_changed |= ui
                                .selectable_value(
                                    &mut self.store.quality,
                                    "2000kflac".to_string(),
                                    "无损 FLAC",
                                )
                                .changed();
                            quality_changed |= ui
                                .selectable_value(
                                    &mut self.store.quality,
                                    "hiresflac".to_string(),
                                    "Hi-Res 24bit FLAC",
                                )
                                .changed();
                        });
                });
            });
            ui.add_space(10.0);
            ui.horizontal(|ui| {
                ui.label(RichText::new("外观主题").size(13.5).color(p.text));
                let mut changed = false;
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    egui::ComboBox::from_id_salt("theme")
                        .width(150.0)
                        .selected_text(if self.store.theme == "light" {
                            "浅色"
                        } else {
                            "深色"
                        })
                        .show_ui(ui, |ui| {
                            changed |= ui
                                .selectable_value(&mut self.store.theme, "dark".to_string(), "深色")
                                .changed();
                            changed |= ui
                                .selectable_value(
                                    &mut self.store.theme,
                                    "light".to_string(),
                                    "浅色",
                                )
                                .changed();
                        });
                });
                if changed {
                    self.theme_dirty = true;
                    self.save_store();
                }
            });
        });
        if quality_changed {
            self.save_store();
        }
        if source_changed {
            self.api = Api::new(&self.store.catalog_source);
            self.home_playlists.clear();
            self.home_ranks.clear();
            self.home_loading = false;
            self.save_store();
            self.load_home();
        }

        ui.add_space(12.0);
        let desktop_update = self.desktop_update.clone();
        theme::card(ui, |ui| {
            ui.label(theme::title_rich("播放音源", 16.0).color(p.text));
            ui.add_space(4.0);
            ui.label(
                RichText::new("解析顺序：官方音源 → 落雪 LX 脚本")
                    .size(12.0)
                    .color(p.weak),
            );
            ui.add_space(12.0);

            let mut source_changed = false;
            ui.horizontal(|ui| {
                ui.vertical(|ui| {
                    ui.label(RichText::new("官方音源").size(13.5).color(p.text));
                    ui.label(
                        RichText::new("网易云 / QQ / 酷狗服务端原生解析")
                            .size(11.0)
                            .color(p.weak),
                    );
                });
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    source_changed |= theme::toggle(ui, &mut self.store.official_source);
                });
            });
            ui.add_space(8.0);
            ui.horizontal(|ui| {
                ui.vertical(|ui| {
                    ui.label(RichText::new("落雪 LX 脚本").size(13.5).color(p.text));
                    ui.label(
                        RichText::new("服务端加载的落雪 LX 音源脚本")
                            .size(11.0)
                            .color(p.weak),
                    );
                });
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    source_changed |= theme::toggle(ui, &mut self.store.lx_source);
                });
            });

            ui.add_space(14.0);
            ui.separator();
            ui.add_space(10.0);
            ui.horizontal(|ui| {
                ui.label(theme::title_rich("落雪脚本", 14.0).color(p.text));
                let status = self
                    .lx_status
                    .as_ref()
                    .map(|s| {
                        format!(
                            "{} · {} 个脚本 · 超时 {:.0}s",
                            if s.enabled {
                                "引擎已启用"
                            } else {
                                "引擎未启用"
                            },
                            s.scripts,
                            s.timeout_ms as f64 / 1000.0
                        )
                    })
                    .unwrap_or_else(|| "读取中…".to_string());
                ui.label(RichText::new(status).size(11.5).color(p.weak));
                ui.label(RichText::new("· 服务端脚本只读").size(11.0).color(p.weak));
                ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                    if self.lx_loading {
                        ui.spinner();
                    }
                    if ui
                        .small_button("重载引擎")
                        .on_hover_text("调用服务端 /lx/reload，重新加载全部脚本")
                        .clicked()
                    {
                        self.reload_lx();
                    }
                    if ui
                        .small_button("刷新")
                        .on_hover_text("只重新读取脚本列表与状态，不重载引擎")
                        .clicked()
                    {
                        self.refresh_lx();
                    }
                    if ui
                        .small_button("测试")
                        .on_hover_text(
                            "对网易云 / QQ / 酷狗各测 5 首，仅走落雪解析，结果展示在各脚本卡片右侧",
                        )
                        .clicked()
                    {
                        self.test_lx();
                    }
                    if ui
                        .small_button(if self.lx_import_open {
                            "收起导入"
                        } else {
                            "导入脚本"
                        })
                        .clicked()
                    {
                        self.lx_import_open = !self.lx_import_open;
                    }
                });
            });

            if self.lx_import_open {
                ui.add_space(8.0);
                Frame::new()
                    .fill(p.input)
                    .corner_radius(10)
                    .stroke(Stroke::new(1.0_f32, p.stroke))
                    .inner_margin(egui::Margin::same(10))
                    .show(ui, |ui| {
                        ui.horizontal(|ui| {
                            ui.label(RichText::new("文件名").size(12.0).color(p.weak));
                            ui.add(
                                egui::TextEdit::singleline(&mut self.lx_import_name)
                                    .frame(false)
                                    .hint_text("custom.js")
                                    .desired_width(180.0),
                            );
                        });
                        ui.add_space(6.0);
                        ui.add(
                            egui::TextEdit::multiline(&mut self.lx_import_code)
                                .frame(false)
                                .hint_text("粘贴落雪 LX 音源脚本（JS）…")
                                .desired_rows(6)
                                .desired_width(f32::INFINITY),
                        );
                        ui.add_space(8.0);
                        ui.horizontal(|ui| {
                            if theme::accent_button(ui, "导入并热加载").clicked() {
                                self.import_lx();
                            }
                            ui.label(
                                RichText::new("仅导入可信脚本：脚本会写入服务端外部目录并执行")
                                    .size(11.0)
                                    .color(p.weak),
                            );
                        });
                    });
            }

            if self.lx_scripts.is_empty() {
                ui.add_space(8.0);
                ui.label(
                    RichText::new("还没有可用的音源脚本")
                        .size(12.0)
                        .color(p.weak),
                );
            } else {
                ui.add_space(8.0);
                for script in self.lx_scripts.clone() {
                    Frame::new()
                        .fill(p.button)
                        .corner_radius(10)
                        .inner_margin(egui::Margin::symmetric(12, 9))
                        .show(ui, |ui| {
                            ui.horizontal(|ui| {
                                ui.with_layout(Layout::right_to_left(Align::TOP), |ui| {
                                    let origin = if script.is_external() {
                                        "服务器"
                                    } else {
                                        "内置"
                                    };
                                    ui.label(RichText::new(origin).size(10.5).color(p.weak));
                                    // 本次测试中该脚本各平台的命中数，显示在「服务器 / 内置」左侧
                                    if !self.lx_test_items.is_empty() {
                                        ui.add_space(10.0);
                                        let parts = self.lx_script_platform_hits(&script.id);
                                        // right_to_left 布局：反向添加才能按「酷狗 · 网易云 · QQ」从左到右排列
                                        for (idx, (key, label, hit, total)) in
                                            parts.iter().rev().enumerate()
                                        {
                                            if idx > 0 {
                                                ui.label(
                                                    RichText::new("·").size(10.5).color(p.weak),
                                                );
                                            }
                                            let color = if *hit > 0 {
                                                Color32::from_rgb(64, 168, 112)
                                            } else {
                                                p.weak
                                            };
                                            let text = if *total == 0 {
                                                format!("{label} 失败")
                                            } else {
                                                format!("{label} {hit}/{total}")
                                            };
                                            let tip = match self
                                                .lx_test_items
                                                .iter()
                                                .find(|item| item.platform == *key)
                                            {
                                                Some(item) => {
                                                    let mut t = format!(
                                                        "{} 解析 {}/{} 成功 · 耗时 {}ms",
                                                        item.label,
                                                        item.ok,
                                                        item.total,
                                                        item.elapsed_ms
                                                    );
                                                    if !item.note.is_empty() {
                                                        t.push_str(&format!(
                                                            " · 首个失败：{}",
                                                            item.note
                                                        ));
                                                    }
                                                    t.push_str(
                                                        "\n服务端按顺序尝试脚本，0 命中不代表脚本不可用",
                                                    );
                                                    t
                                                }
                                                None => "尚未测试".to_string(),
                                            };
                                            ui.label(RichText::new(text).size(11.0).color(color))
                                                .on_hover_text(tip);
                                        }
                                    }
                                    ui.with_layout(Layout::top_down(Align::LEFT), |ui| {
                                        ui.set_width(ui.available_width());
                                        let title = if script.version.trim().is_empty() {
                                            script.show_name().to_string()
                                        } else {
                                            format!("{} {}", script.show_name(), script.version)
                                        };
                                        ui.label(RichText::new(title).size(13.0).color(p.text));
                                        let author = if script.author.trim().is_empty() {
                                            "未知作者".to_string()
                                        } else {
                                            script.author.clone()
                                        };
                                        ui.label(RichText::new(author).size(10.5).color(p.weak));
                                        let platforms = script.platforms();
                                        if !platforms.is_empty() {
                                            ui.label(
                                                RichText::new(platforms)
                                                    .size(10.5)
                                                    .color(p.weak),
                                            );
                                        }
                                    });
                                });
                            });
                        });
                    ui.add_space(6.0);
                }
            }

            if source_changed {
                if !self.store.official_source && !self.store.lx_source {
                    self.store.official_source = true;
                    self.toast("至少保留一个可用音源");
                }
                self.save_store();
            }
        });

        ui.add_space(12.0);
        theme::card(ui, |ui| {
            ui.label(theme::title_rich("缓存", 16.0).color(p.text));
            ui.add_space(6.0);
            ui.label(
                RichText::new(audio_cache_dir().display().to_string())
                    .size(12.0)
                    .color(p.weak),
            );
            ui.add_space(8.0);
            ui.horizontal(|ui| {
                if ui.button("清理音频缓存").clicked() {
                    let dir = audio_cache_dir();
                    let _ = std::fs::remove_dir_all(&dir);
                    self.toast("音频缓存已清理");
                }
                if ui.button("打开缓存目录").clicked() {
                    let dir = audio_cache_dir();
                    let _ = std::fs::create_dir_all(&dir);
                    let _ = std::process::Command::new("explorer").arg(dir).spawn();
                }
            });
        });

        ui.add_space(12.0);
        theme::card(ui, |ui| {
            ui.label(theme::title_rich("关于", 16.0).color(p.text));
            ui.add_space(6.0);
            ui.label(
                RichText::new(format!(
                    "QY MUSIC 桌面版 v{DESKTOP_VERSION}（build {DESKTOP_BUILD_CODE}）"
                ))
                .size(13.0)
                .color(p.text),
            );
            ui.add_space(4.0);
            ui.label(
                RichText::new(
                    "桌面端支持搜索、推荐、排行榜、歌单、播放队列、收藏、歌词，以及扫码 / 网页 / Cookie 三种云端登录方式。",
                )
                .size(12.0)
                .color(p.weak),
            );
            ui.label(
                RichText::new("播放音源可选择官方与落雪 LX 脚本；桌面端支持在线检查与下载更新。")
                    .size(12.0)
                    .color(p.weak),
            );
            ui.add_space(8.0);
            ui.horizontal(|ui| {
                let check_label = if self.desktop_update_checking {
                    "正在检查…"
                } else {
                    "检查更新"
                };
                if ui
                    .add_enabled(
                        !self.desktop_update_checking && !self.desktop_update_downloading,
                        egui::Button::new(check_label),
                    )
                    .clicked()
                {
                    self.check_desktop_update();
                }
                if let Some(info) = desktop_update.as_ref() {
                    let label = if self.desktop_update_downloading {
                        "正在下载…"
                    } else {
                        "下载更新"
                    };
                    if ui
                        .add_enabled(
                            !self.desktop_update_checking && !self.desktop_update_downloading,
                            egui::Button::new(label),
                        )
                        .clicked()
                    {
                        self.download_desktop_update();
                    }
                    ui.label(
                        RichText::new(format!(
                            "新版 {} · {:.1} MB",
                            info.version_name,
                            info.desktop_size as f64 / 1024.0 / 1024.0
                        ))
                        .size(12.0)
                        .color(p.weak),
                    );
                }
            });
            if let Some(info) = desktop_update.as_ref() {
                if !info.changelog.trim().is_empty() {
                    ui.add_space(6.0);
                    ui.label(RichText::new(&info.changelog).size(12.0).color(p.weak));
                }
            }
        });
        ui.add_space(8.0);
    }

    fn playlist_page(&mut self, ui: &mut egui::Ui) {
        let Some(detail) = self.detail.as_ref() else {
            self.page = self.back_page;
            return;
        };
        let detail_id = detail.id;
        let meta = detail.meta.clone();
        let songs = detail.songs.clone();
        let total = detail.total;
        let loading = detail.loading;
        let page = detail.page;
        let p = Palette::for_ui(ui);

        if ui
            .add(egui::Button::new(RichText::new("← 返回").size(12.5)))
            .clicked()
        {
            self.page = self.back_page;
            return;
        }
        ui.add_space(10.0);

        if let Some(meta) = meta.as_ref() {
            ui.horizontal(|ui| {
                cover_image(ui, &mut self.textures, meta.cover(), Vec2::splat(168.0), 14);
                ui.add_space(8.0);
                ui.vertical(|ui| {
                    ui.label(
                        RichText::new(ellipsize(&meta.name, 30))
                            .font(theme::display(30.0))
                            .color(p.text),
                    );
                    ui.add_space(6.0);
                    ui.label(
                        RichText::new(format!(
                            "{} · {} 首 · {} 次播放",
                            if meta.uname.is_empty() {
                                "未知作者"
                            } else {
                                &meta.uname
                            },
                            meta.total,
                            format_count(meta.listencnt)
                        ))
                        .size(12.5)
                        .color(p.weak),
                    );
                    if !meta.desc.is_empty() {
                        ui.add_space(2.0);
                        ui.label(
                            RichText::new(ellipsize(&meta.desc, 110))
                                .size(12.0)
                                .color(p.weak),
                        );
                    }
                    ui.add_space(12.0);
                    ui.horizontal(|ui| {
                        if theme::accent_button(ui, "播放全部").clicked() && !songs.is_empty() {
                            let songs = songs.clone();
                            self.play_list(songs, 0);
                        }
                        let favorite = self.store.is_favorite_playlist(meta.id);
                        let label = if favorite {
                            "取消收藏歌单"
                        } else {
                            "收藏歌单"
                        };
                        if ui
                            .add(
                                egui::Button::new(RichText::new(label).size(13.0))
                                    .min_size(egui::vec2(104.0, 32.0)),
                            )
                            .clicked()
                        {
                            self.toggle_favorite_playlist(meta);
                        }
                        if loading {
                            ui.spinner();
                        }
                    });
                });
            });
            ui.add_space(16.0);
        }

        if songs.is_empty() {
            if loading {
                ui.spinner();
            } else {
                empty_hint(ui, "暂无歌曲");
            }
            return;
        }

        egui::ScrollArea::vertical()
            .auto_shrink([false, false])
            .show(ui, |ui| {
                let favs = Api::favorite_keys(&self.store.favorite_songs);
                let current = self.player.current().map(|m| (m.source.clone(), m.id));
                let playing = self.is_playing();
                if let Some(action) = song_list(
                    ui,
                    &mut self.textures,
                    &songs,
                    current,
                    playing,
                    &favs,
                    true,
                ) {
                    match action {
                        SongAction::Play(i) => self.play_list(songs.clone(), i),
                        SongAction::Favorite(i) => {
                            let music = songs[i].clone();
                            self.toggle_favorite(&music);
                        }
                        SongAction::Queue(i) => {
                            let music = songs[i].clone();
                            self.enqueue(&music);
                        }
                    }
                }
                if songs.len() < total.max(0) as usize {
                    ui.add_space(12.0);
                    if loading {
                        ui.spinner();
                    } else if ui
                        .add(
                            egui::Button::new(RichText::new("加载更多").size(13.0))
                                .min_size(egui::vec2(160.0, 34.0)),
                        )
                        .clicked()
                    {
                        self.request_playlist_page(detail_id, page + 1, true);
                    }
                }
            });
    }

    fn rank_page(&mut self, ui: &mut egui::Ui) {
        let Some(detail) = self.rank_detail.as_ref() else {
            self.page = self.back_page;
            return;
        };
        let rank_id = detail.id;
        let meta = detail.meta.clone();
        let songs = detail.songs.clone();
        let total = detail.total;
        let loading = detail.loading;
        let page = detail.page;
        let p = Palette::for_ui(ui);

        if ui
            .add(egui::Button::new(RichText::new("← 返回").size(12.5)))
            .clicked()
        {
            self.page = self.back_page;
            return;
        }
        ui.add_space(10.0);

        if let Some(meta) = meta.as_ref() {
            ui.horizontal(|ui| {
                cover_image(ui, &mut self.textures, meta.cover(), Vec2::splat(150.0), 14);
                ui.add_space(8.0);
                ui.vertical(|ui| {
                    ui.label(
                        RichText::new(ellipsize(&meta.name, 28))
                            .font(theme::display(30.0))
                            .color(p.text),
                    );
                    ui.add_space(6.0);
                    ui.label(
                        RichText::new(format!("{} · {}", meta.leader, meta.publish()))
                            .size(12.5)
                            .color(p.weak),
                    );
                    ui.add_space(12.0);
                    ui.horizontal(|ui| {
                        if theme::accent_button(ui, "播放全部").clicked() && !songs.is_empty() {
                            let songs = songs.clone();
                            self.play_list(songs, 0);
                        }
                        if loading {
                            ui.spinner();
                        }
                    });
                });
            });
            ui.add_space(16.0);
        }

        if songs.is_empty() {
            if loading {
                ui.spinner();
            } else {
                empty_hint(ui, "暂无歌曲");
            }
            return;
        }

        egui::ScrollArea::vertical()
            .auto_shrink([false, false])
            .show(ui, |ui| {
                let favs = Api::favorite_keys(&self.store.favorite_songs);
                let current = self.player.current().map(|m| (m.source.clone(), m.id));
                let playing = self.is_playing();
                if let Some(action) = song_list(
                    ui,
                    &mut self.textures,
                    &songs,
                    current,
                    playing,
                    &favs,
                    true,
                ) {
                    match action {
                        SongAction::Play(i) => self.play_list(songs.clone(), i),
                        SongAction::Favorite(i) => {
                            let music = songs[i].clone();
                            self.toggle_favorite(&music);
                        }
                        SongAction::Queue(i) => {
                            let music = songs[i].clone();
                            self.enqueue(&music);
                        }
                    }
                }
                if songs.len() < total.max(0) as usize {
                    ui.add_space(12.0);
                    if loading {
                        ui.spinner();
                    } else if ui
                        .add(
                            egui::Button::new(RichText::new("加载更多").size(13.0))
                                .min_size(egui::vec2(160.0, 34.0)),
                        )
                        .clicked()
                    {
                        self.request_rank_page(rank_id, page + 1, true);
                    }
                }
            });
    }

    fn player_panel(&mut self, ctx: &egui::Context) {
        let p = Palette::from_ctx(ctx);
        // 别的设备在出声时，底栏显示那台设备正在放的歌，按钮变成遥控器
        let remote = self.remote_playback();
        let remote_track = remote.as_ref().and_then(|(track, _, _, _)| track.clone());
        let remote_pos = remote.as_ref().map(|(_, pos, _, _)| *pos).unwrap_or(0.0);
        let remote_playing = remote
            .as_ref()
            .map(|(_, _, playing, _)| *playing)
            .unwrap_or(false);
        let remote_device = remote.as_ref().map(|(_, _, _, name)| name.clone());
        let is_remote = remote.is_some();

        egui::TopBottomPanel::bottom("player")
            .exact_height(104.0)
            .frame(
                Frame::new()
                    .fill(p.panel)
                    .inner_margin(egui::Margin::symmetric(18, 12))
                    .stroke(Stroke::new(1.0_f32, p.stroke)),
            )
            .show(ctx, |ui| {
                let (position, duration, playing) = {
                    let status = self.player.status.lock().unwrap();
                    (status.position, status.duration, status.playing)
                };
                let music = self.player.current().cloned();
                let has_track = music.is_some();
                let total_duration = if is_remote {
                    remote_track
                        .as_ref()
                        .map(|t| t.duration as f64)
                        .unwrap_or(0.0)
                } else if duration > 0.0 {
                    duration
                } else {
                    music.as_ref().map(|m| m.duration as f64).unwrap_or(0.0)
                };
                let shown_pos = if is_remote {
                    remote_pos
                } else {
                    self.player.seek_preview.unwrap_or(position)
                };
                let player_side_width = 280.0;
                let player_gap = 12.0;

                ui.horizontal_centered(|ui| {
                    // ---- 左侧：封面与歌曲信息
                    ui.allocate_ui_with_layout(
                        egui::vec2(player_side_width, 64.0),
                        Layout::left_to_right(Align::Center),
                        |ui| {
                            let cover = if let Some(track) = remote_track.as_ref() {
                                track.pic.clone()
                            } else {
                                music
                                    .as_ref()
                                    .map(|m| m.cover().to_string())
                                    .unwrap_or_default()
                            };
                            let (rect, _) =
                                ui.allocate_exact_size(Vec2::splat(60.0), Sense::hover());
                            let texture = self.textures.get(ui.ctx(), &cover).map(|t| t.id());
                            theme::paint_cover(ui, rect, 12, texture, &p);
                            ui.add_space(10.0);
                            ui.vertical(|ui| {
                                ui.set_width(128.0);
                                if let Some(track) = remote_track.as_ref() {
                                    ui.label(
                                        RichText::new(ellipsize(&track.name, 14))
                                            .size(14.5)
                                            .strong()
                                            .color(p.text),
                                    );
                                    ui.add_space(2.0);
                                    ui.label(
                                        RichText::new(ellipsize(&track.artist, 18))
                                            .size(11.5)
                                            .color(p.weak),
                                    );
                                    ui.add_space(2.0);
                                    ui.label(
                                        RichText::new(format!(
                                            "正在由「{}」出声",
                                            remote_device.clone().unwrap_or_default()
                                        ))
                                        .size(11.0)
                                        .color(p.accent),
                                    );
                                } else if let Some(music) = music.as_ref() {
                                    ui.label(
                                        RichText::new(ellipsize(music.title(), 14))
                                            .size(14.5)
                                            .strong()
                                            .color(p.text),
                                    );
                                    ui.add_space(2.0);
                                    ui.label(
                                        RichText::new(ellipsize(&music.artist, 18))
                                            .size(11.5)
                                            .color(p.weak),
                                    );
                                } else {
                                    ui.label(
                                        RichText::new("未在播放").size(14.5).strong().color(p.text),
                                    );
                                    ui.add_space(2.0);
                                    ui.label(
                                        RichText::new("从歌单或搜索中选择歌曲")
                                            .size(11.5)
                                            .color(p.weak),
                                    );
                                }
                            });
                            if let Some(music) = music.as_ref() {
                                if !is_remote {
                                    let favorite = self.store.is_favorite(music);
                                    if theme::icon_button(ui, Icon::Heart, 30.0, favorite)
                                        .on_hover_text(if favorite {
                                            "取消收藏"
                                        } else {
                                            "收藏"
                                        })
                                        .clicked()
                                    {
                                        self.toggle_favorite(music);
                                    }
                                }
                            }
                        },
                    );

                    // ---- 中间：播放控制与进度
                    ui.add_space(player_gap);
                    // 左右预留相同宽度，保证播放控制组相对整条播放器水平居中。
                    let center_w =
                        (ui.available_width() - (player_side_width + player_gap)).max(240.0);
                    ui.allocate_ui_with_layout(
                        egui::vec2(center_w, 80.0),
                        Layout::top_down(Align::Center),
                        |ui| {
                            ui.spacing_mut().item_spacing.y = 0.0;
                            let controls_w = 36.0 + 14.0 + 46.0 + 14.0 + 36.0;
                            ui.add_space(7.0);
                            ui.allocate_ui_with_layout(
                                egui::vec2(controls_w, 46.0),
                                Layout::left_to_right(Align::Center),
                                |ui| {
                                    ui.spacing_mut().item_spacing.x = 14.0;
                                    if theme::icon_button(ui, Icon::Prev, 36.0, false).clicked() {
                                        if self.sync_joined() {
                                            self.send_sync_kind("prev");
                                        } else {
                                            self.prev_track();
                                        }
                                    }
                                    let can_play =
                                        is_remote || has_track || !self.player.queue.is_empty();
                                    let shown_playing =
                                        if is_remote { remote_playing } else { playing };
                                    if theme::play_button(ui, shown_playing, can_play).clicked() {
                                        if is_remote {
                                            self.send_sync_kind(if remote_playing {
                                                "pause"
                                            } else {
                                                "play"
                                            });
                                        } else if self.player.index.is_none()
                                            && !self.player.queue.is_empty()
                                        {
                                            self.play_at(0);
                                        } else {
                                            self.toggle_play();
                                        }
                                    }
                                    if theme::icon_button(ui, Icon::Next, 36.0, false).clicked() {
                                        if self.sync_joined() {
                                            self.send_sync_kind("next");
                                        } else {
                                            self.next_track();
                                        }
                                    }
                                },
                            );
                            ui.add_space(3.0);
                            ui.horizontal(|ui| {
                                ui.spacing_mut().item_spacing.x = 8.0;
                                let bar_w = (center_w - 160.0).clamp(140.0, 560.0);
                                ui.add_space(((center_w - (bar_w + 80.0)) * 0.5).max(0.0));
                                ui.label(
                                    RichText::new(fmt_time(shown_pos))
                                        .size(11.0)
                                        .monospace()
                                        .color(p.weak),
                                );
                                let fraction = if total_duration > 0.0 {
                                    shown_pos / total_duration
                                } else {
                                    0.0
                                };
                                let bar = theme::progress_bar(ui, bar_w, fraction);
                                if self.sync_joined() {
                                    // 远端进度：拖完把位置发给服务端，由出声设备 seek
                                    if bar.response.drag_stopped() || bar.response.clicked() {
                                        let target =
                                            bar.value.unwrap_or(fraction) * total_duration.max(0.0);
                                        self.send_sync_command(serde_json::json!({
                                            "type": "seek",
                                            "positionMs": (target * 1000.0) as i64,
                                        }));
                                    }
                                } else {
                                    if let Some(f) = bar.value {
                                        self.player.seek_preview =
                                            Some(f * total_duration.max(0.0));
                                    }
                                    if bar.response.drag_stopped() || bar.response.clicked() {
                                        let target =
                                            self.player.seek_preview.take().unwrap_or(shown_pos);
                                        self.seek_to(target);
                                    }
                                }
                                ui.label(
                                    RichText::new(fmt_time(total_duration))
                                        .size(11.0)
                                        .monospace()
                                        .color(p.weak),
                                );
                                if self.player.loading && !is_remote {
                                    ui.spinner();
                                }
                            });
                        },
                    );

                    // ---- 右侧：MV / 出声设备 / 队列 / 歌词 / 音量
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        ui.spacing_mut().item_spacing.x = 6.0;
                        let device_active = is_remote || self.device_picker_open;
                        if theme::icon_button(ui, Icon::Device, 34.0, device_active)
                            .on_hover_text("出声设备")
                            .clicked()
                        {
                            self.device_picker_open = !self.device_picker_open;
                        }
                        if theme::icon_button(ui, Icon::Queue, 34.0, self.queue_open)
                            .on_hover_text("播放队列")
                            .clicked()
                        {
                            self.queue_open = !self.queue_open;
                            if self.queue_open {
                                self.lyrics_open = false;
                            }
                        }
                        let mv_track = remote_track
                            .as_ref()
                            .map(SyncTrack::to_music)
                            .or_else(|| music.clone());
                        if mv_track.as_ref().is_some_and(|track| track.has_mv) {
                            let response =
                                theme::icon_button(ui, Icon::Video, 34.0, self.mv_loading)
                                    .on_hover_text(if self.mv_loading {
                                        "正在获取 MV"
                                    } else {
                                        "播放 MV"
                                    });
                            if response.clicked() && !self.mv_loading {
                                if let Some(track) = mv_track {
                                    self.open_mv(track);
                                }
                            }
                        }
                        if theme::icon_button(ui, Icon::Lyrics, 34.0, self.lyrics_open)
                            .on_hover_text("歌词")
                            .clicked()
                        {
                            self.lyrics_open = !self.lyrics_open;
                            if self.lyrics_open {
                                self.queue_open = false;
                            }
                        }
                        ui.add_space(4.0);
                        let bar = theme::progress_bar(ui, 84.0, self.player.volume as f64);
                        if let Some(v) = bar.value {
                            self.player.volume = v as f32;
                            let _ = self
                                .player
                                .audio_tx
                                .send(AudioCmd::SetVolume(self.player.volume));
                        }
                        if bar.response.drag_stopped() || bar.response.clicked() {
                            self.store.volume = self.player.volume;
                            self.save_store();
                        }
                        let (rect, _) = ui.allocate_exact_size(Vec2::splat(22.0), Sense::hover());
                        theme::paint_icon(ui.painter(), rect, Icon::Volume, p.weak);
                    });
                });
            });
    }

    fn queue_panel(&mut self, ctx: &egui::Context) {
        let p = Palette::from_ctx(ctx);
        let synced = self.sync_joined();
        let songs = if synced {
            self.sync.shared_queue.clone()
        } else {
            self.player.queue.clone()
        };
        let current = if synced {
            self.sync
                .snapshot
                .as_ref()
                .map(|s| s.state.index.max(0) as usize)
        } else {
            self.player.index
        };
        let playing = if synced {
            self.sync
                .snapshot
                .as_ref()
                .map(|s| s.state.playing)
                .unwrap_or(false)
        } else {
            self.is_playing()
        };
        egui::SidePanel::right("queue")
            .default_width(320.0)
            .frame(
                Frame::new()
                    .fill(p.panel)
                    .inner_margin(egui::Margin::symmetric(14, 16)),
            )
            .show(ctx, |ui| {
                ui.horizontal(|ui| {
                    ui.label(theme::title_rich("播放队列", 19.0).color(p.text));
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        if ui
                            .add(egui::Button::new(RichText::new("清空").size(12.0)))
                            .clicked()
                        {
                            if synced {
                                self.send_sync_command(serde_json::json!({"type":"setQueue", "queue":[], "playing":false}));
                            } else {
                                self.player.queue.clear();
                                self.player.index = None;
                                let _ = self.player.audio_tx.send(AudioCmd::Stop);
                            }
                        }
                    });
                });
                ui.add_space(4.0);
                ui.label(
                    RichText::new(format!("{} 首歌曲", songs.len()))
                        .size(11.0)
                        .color(p.weak),
                );
                ui.add_space(8.0);

                let time = ui.ctx().input(|i| i.time) as f32;
                let mut jump = None;
                egui::ScrollArea::vertical()
                    .auto_shrink([false, false])
                    .show(ui, |ui| {
                        for (index, song) in songs.iter().enumerate() {
                            let (rect, response) = ui.allocate_exact_size(
                                egui::vec2(ui.available_width(), 54.0),
                                Sense::click(),
                            );
                            let is_current = current == Some(index);
                            let painter = ui.painter().clone();
                            if is_current {
                                painter.rect_filled(
                                    rect,
                                    egui::CornerRadius::same(10),
                                    p.accent_soft,
                                );
                            } else if response.hovered() {
                                painter.rect_filled(
                                    rect,
                                    egui::CornerRadius::same(10),
                                    p.hover(),
                                );
                            }
                            let mark = Rect::from_center_size(
                                egui::pos2(rect.left() + 20.0, rect.center().y),
                                Vec2::splat(16.0),
                            );
                            if is_current {
                                paint_eq(&painter, mark, p.accent, time, playing);
                            } else {
                                painter.text(
                                    mark.center(),
                                    Align2::CENTER_CENTER,
                                    format!("{}", index + 1),
                                    FontId::monospace(11.0),
                                    p.weak,
                                );
                            }
                            let text_x = rect.left() + 40.0;
                            let title_chars = ((rect.width() - 120.0) / 13.0).max(8.0) as usize;
                            let color = if is_current { p.accent } else { p.text };
                            painter.text(
                                egui::pos2(text_x, rect.center().y - 9.0),
                                Align2::LEFT_CENTER,
                                ellipsize(song.title(), title_chars),
                                FontId::proportional(13.5),
                                color,
                            );
                            painter.text(
                                egui::pos2(text_x, rect.center().y + 10.0),
                                Align2::LEFT_CENTER,
                                ellipsize(&song.artist, title_chars + 4),
                                FontId::proportional(11.0),
                                p.weak,
                            );
                            painter.text(
                                egui::pos2(rect.right() - 10.0, rect.center().y),
                                Align2::RIGHT_CENTER,
                                fmt_time(song.duration as f64),
                                FontId::monospace(10.5),
                                p.weak,
                            );
                            if response.clicked() {
                                jump = Some(index);
                            }
                            ui.add_space(2.0);
                        }
                    });
                if let Some(index) = jump {
                    if synced { self.send_sync_command(serde_json::json!({"type":"playIndex", "index":index})); }
                    else { self.play_at(index); }
                }
            });
    }

    fn lyrics_panel(&mut self, ctx: &egui::Context) {
        let p = Palette::from_ctx(ctx);
        let remote = self.remote_playback();
        egui::SidePanel::right("lyrics")
            .default_width(360.0)
            .frame(
                Frame::new()
                    .fill(p.panel)
                    .inner_margin(egui::Margin::symmetric(18, 16)),
            )
            .show(ctx, |ui| {
                ui.horizontal(|ui| {
                    ui.label(theme::title_rich("歌词", 19.0).color(p.text));
                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        if theme::icon_button(ui, Icon::Close, 28.0, false).clicked() {
                            self.lyrics_open = false;
                        }
                    });
                });
                ui.add_space(2.0);
                let shown_music = remote
                    .as_ref()
                    .and_then(|(track, _, _, _)| track.as_ref())
                    .map(SyncTrack::to_music)
                    .or_else(|| self.player.current().cloned());
                if let Some(music) = shown_music.as_ref() {
                    ui.label(
                        RichText::new(format!(
                            "{} · {}",
                            ellipsize(music.title(), 16),
                            ellipsize(&music.artist, 14)
                        ))
                        .size(11.0)
                        .color(p.weak),
                    );
                }
                ui.add_space(10.0);
                if self.lyric_lines.is_empty() {
                    ui.vertical_centered(|ui| {
                        ui.add_space(60.0);
                        theme::paint_icon(
                            ui.painter(),
                            Rect::from_center_size(
                                egui::pos2(ui.max_rect().center().x, ui.cursor().top() + 16.0),
                                Vec2::splat(30.0),
                            ),
                            Icon::Lyrics,
                            p.weak,
                        );
                        ui.add_space(36.0);
                        ui.label(RichText::new("暂无歌词").size(13.0).color(p.weak));
                    });
                    return;
                }
                let position = remote
                    .as_ref()
                    .map(|(_, position, _, _)| *position)
                    .unwrap_or_else(|| {
                        self.player.status.lock().map(|s| s.position).unwrap_or(0.0)
                    });
                let current = self
                    .lyric_lines
                    .iter()
                    .rposition(|line| line.t <= position + 0.2)
                    .unwrap_or(0);
                self.lyric_current = current;
                let lines = self.lyric_lines.len();
                let mut clicked_at = None;
                let mut scrolled = false;
                egui::ScrollArea::vertical()
                    .auto_shrink([false, false])
                    .show(ui, |ui| {
                        ui.add_space(20.0);
                        for index in 0..lines {
                            let line = &self.lyric_lines[index];
                            let is_current = index == current;
                            let text = RichText::new(line.text.clone()).size(if is_current {
                                17.0
                            } else {
                                13.5
                            });
                            let text = if is_current {
                                text.color(p.accent).strong()
                            } else {
                                text.color(p.weak)
                            };
                            let mut response = None;
                            ui.vertical_centered(|ui| {
                                let r = ui.add(egui::Label::new(text).sense(Sense::click()));
                                response = Some(r);
                            });
                            let response = response.unwrap();
                            if is_current && self.lyric_scroll_line != Some(current) && !scrolled {
                                response.scroll_to_me(Some(Align::Center));
                                scrolled = true;
                            }
                            if response.clicked() {
                                clicked_at = Some(line.t);
                            }
                            ui.add_space(9.0);
                        }
                        ui.add_space(40.0);
                    });
                if scrolled {
                    self.lyric_scroll_line = Some(current);
                }
                if let Some(t) = clicked_at {
                    if self.sync_joined() {
                        self.send_sync_command(
                            serde_json::json!({"type":"seek", "positionMs":(t*1000.0) as i64}),
                        );
                    } else {
                        self.seek_to(t);
                    }
                }
            });
    }

    /// 设备同步窗口：账号登录 / 退出、设备列表、切换出声设备、远程控制
    fn device_sync_window(&mut self, ctx: &egui::Context) {
        if !self.device_sync_open {
            return;
        }
        let logged_in = self.account_logged_in();
        let snapshot = self.sync.snapshot.clone();
        let error = self.account_error.clone();
        let self_id = self.store.device_id.clone();
        let mut open = self.device_sync_open;
        let mut do_login = false;
        let mut do_register = false;
        let mut do_reset = false;
        let mut do_send_code = false;
        let mut do_logout = false;
        let mut do_edit_device_name = false;
        let mut do_save_device_name = false;
        let mut do_cancel_device_name = false;
        let mut select: Option<String> = None;
        let mut command: Option<&'static str> = None;
        let cooldown_left = self
            .account_code_cooldown
            .map(|t| t.saturating_duration_since(Instant::now()).as_secs())
            .unwrap_or(0);
        let window_title = if logged_in {
            "设备同步"
        } else {
            match self.account_mode.as_str() {
                "register" => "账户注册",
                "reset" => "找回密码",
                _ => "账户登录",
            }
        };
        let p = Palette::from_ctx(ctx);

        let mut window = egui::Window::new(window_title)
            .id(egui::Id::new("device_sync_window"))
            .anchor(Align2::CENTER_CENTER, egui::vec2(0.0, 0.0));
        if logged_in {
            window = window.fixed_size([420.0, 520.0]).scroll([false, true]);
        } else {
            // 账户表单保持单列和固定尺寸，三种模式切换时不会伸缩或跳动。
            window = window
                .title_bar(false)
                .fixed_size([430.0, 550.0])
                .scroll([false, false])
                .frame(
                    Frame::new()
                        .fill(p.card)
                        .corner_radius(20)
                        .stroke(Stroke::new(1.0_f32, p.stroke))
                        .inner_margin(egui::Margin::symmetric(16, 16)),
                );
        }

        let mut close_requested = false;
        window
            .resizable(false)
            .collapsible(false)
            .open(&mut open)
            .show(ctx, |ui| {
                if !logged_in {
                    // ---- 账号登录 / 注册 / 找回密码
                    ui.horizontal(|ui| {
                        let (mark, _) = ui.allocate_exact_size(Vec2::splat(32.0), Sense::hover());
                        ui.painter()
                            .rect_filled(mark, egui::CornerRadius::same(10), p.accent_soft);
                        theme::paint_icon(
                            ui.painter(),
                            Rect::from_center_size(mark.center(), Vec2::splat(17.0)),
                            Icon::Cloud,
                            p.accent,
                        );
                        ui.add_space(5.0);
                        ui.label(theme::title_rich(window_title, 24.0).color(p.text));
                        ui.with_layout(Layout::right_to_left(Align::TOP), |ui| {
                            if theme::icon_button(ui, Icon::Close, 32.0, false).clicked() {
                                close_requested = true;
                            }
                        });
                    });
                    if close_requested {
                        return;
                    }
                    ui.add_space(22.0);

                    account_field_label(ui, "邮箱", &p);
                    account_text_field(
                        ui,
                        &mut self.account_email_input,
                        "name@example.com",
                        Icon::Mail,
                    );
                    ui.add_space(12.0);

                    if self.account_mode != "login" {
                        ui.horizontal(|ui| {
                            ui.label(
                                RichText::new("邮箱验证码")
                                    .size(11.5)
                                    .strong()
                                    .color(p.text),
                            );
                            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                                let label = if cooldown_left > 0 {
                                    format!("{cooldown_left}s 后重发")
                                } else {
                                    "获取验证码".to_string()
                                };
                                if ui
                                    .add_enabled(
                                        cooldown_left == 0,
                                        egui::Link::new(
                                            RichText::new(label).size(11.5).color(p.accent),
                                        ),
                                    )
                                    .clicked()
                                {
                                    do_send_code = true;
                                }
                            });
                        });
                        ui.add_space(6.0);
                        account_code_field(ui, &mut self.account_code_input, "请输入 6 位数字");
                        ui.add_space(12.0);
                    }

                    ui.horizontal(|ui| {
                        ui.label(
                            RichText::new(if self.account_mode == "reset" {
                                "新密码"
                            } else {
                                "密码"
                            })
                            .size(11.5)
                            .strong()
                            .color(p.text),
                        );
                        if self.account_mode == "login" {
                            ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                                if ui
                                    .add(egui::Link::new(
                                        RichText::new("忘记密码？").size(11.5).color(p.accent),
                                    ))
                                    .clicked()
                                {
                                    self.account_mode = "reset".to_string();
                                    self.account_error = None;
                                    self.reset_account_security();
                                }
                            });
                        }
                    });
                    ui.add_space(6.0);
                    account_password_field(
                        ui,
                        &mut self.account_password_input,
                        &mut self.account_password_visible,
                    );
                    ui.add_space(12.0);

                    let security_ready = account_security_field(
                        ui,
                        &p,
                        &mut self.account_security_code,
                        &mut self.account_security_input,
                        &mut self.account_security_error,
                    );

                    if let Some(error) = error {
                        ui.add_space(9.0);
                        Frame::new()
                            .fill(p.accent_alpha(18))
                            .corner_radius(10)
                            .inner_margin(egui::Margin::symmetric(11, 7))
                            .show(ui, |ui| {
                                ui.label(
                                    RichText::new(error)
                                        .size(11.5)
                                        .color(Color32::from_rgb(220, 90, 90)),
                                );
                            });
                    }

                    ui.add_space(14.0);
                    let submit_text = match self.account_mode.as_str() {
                        "register" => "注册并登录",
                        "reset" => "重置密码",
                        _ => "登录",
                    };
                    let code_ready = self.account_code_input.trim().len() == 6
                        && self
                            .account_code_input
                            .trim()
                            .chars()
                            .all(|ch| ch.is_ascii_digit());
                    let form_ready = !self.account_email_input.trim().is_empty()
                        && !self.account_password_input.is_empty()
                        && (self.account_mode == "login" || code_ready)
                        && security_ready;
                    if account_primary_button(
                        ui,
                        submit_text,
                        self.account_terms_checked && form_ready,
                    ) {
                        match self.account_mode.as_str() {
                            "register" => do_register = true,
                            "reset" => do_reset = true,
                            _ => do_login = true,
                        }
                    }

                    ui.add_space(9.0);
                    account_terms_box(
                        ui,
                        &mut self.account_terms_checked,
                        &mut self.account_terms_open,
                    );

                    ui.add_space((ui.available_height() - 42.0).max(8.0));
                    ui.separator();
                    ui.add_space(7.0);
                    ui.horizontal(|ui| {
                        let (hint, action, mode) = match self.account_mode.as_str() {
                            "register" => ("已有账户", "直接登录", "login"),
                            "reset" => ("想起密码了", "返回登录", "login"),
                            _ => ("新用户", "创建账户", "register"),
                        };
                        ui.label(RichText::new(hint).size(11.5).color(p.weak));
                        if ui
                            .add(egui::Link::new(
                                RichText::new(action).size(11.5).color(p.accent),
                            ))
                            .clicked()
                        {
                            self.account_mode = mode.to_string();
                            self.account_error = None;
                            self.reset_account_security();
                        }
                    });
                    return;
                }

                if let Some(error) = error {
                    ui.colored_label(Color32::from_rgb(220, 90, 90), error);
                    ui.add_space(6.0);
                }

                ui.label(format!("账号：{}", self.store.account_email));
                ui.add_space(3.0);
                if self.device_name_editing {
                    account_text_field(ui, &mut self.device_name_input, "设备名称", Icon::Device);
                    ui.horizontal(|ui| {
                        if ui.button("保存").clicked() {
                            do_save_device_name = true;
                        }
                        if ui.button("取消").clicked() {
                            do_cancel_device_name = true;
                        }
                    });
                } else {
                    ui.horizontal(|ui| {
                        ui.label(format!("当前设备：{}", self.store.device_name.trim()));
                        ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                            if theme::icon_button(ui, Icon::Edit, 28.0, false).clicked() {
                                do_edit_device_name = true;
                            }
                        });
                    });
                }
                ui.add_space(4.0);

                let Some(snapshot) = snapshot else {
                    ui.label("正在连接同步服务…");
                    ui.add_space(6.0);
                    if ui.button("退出登录").clicked() {
                        do_logout = true;
                    }
                    return;
                };

                let state = &snapshot.state;
                let active_name = snapshot
                    .devices
                    .iter()
                    .find(|d| d.active)
                    .map(|d| d.name.clone())
                    .unwrap_or_else(|| "无".to_string());
                let status = if state.active_device_id == self_id {
                    "已连接 · 输出设备：本机".to_string()
                } else {
                    format!("已连接 · 输出设备：{active_name}")
                };
                ui.label(status);

                if let Some(track) = &state.track {
                    let pos = state.position_ms.max(0);
                    ui.label(format!(
                        "{} - {} · {:02}:{:02}",
                        track.name,
                        track.artist,
                        pos / 60000,
                        (pos / 1000) % 60
                    ));
                } else {
                    ui.label("当前没有歌曲");
                }

                ui.add_space(8.0);
                ui.horizontal(|ui| {
                    if ui.button("播放").clicked() {
                        command = Some("play");
                    }
                    if ui.button("暂停").clicked() {
                        command = Some("pause");
                    }
                    if ui.button("上一首").clicked() {
                        command = Some("prev");
                    }
                    if ui.button("下一首").clicked() {
                        command = Some("next");
                    }
                });

                ui.add_space(8.0);
                ui.label("出声设备");
                for device in &snapshot.devices {
                    let mut label = if device.name.trim().is_empty() {
                        "未命名设备".to_string()
                    } else {
                        device.name.clone()
                    };
                    if !device.platform.trim().is_empty() {
                        label.push_str(&format!("（{}）", device.platform));
                    }
                    if device.id == self_id {
                        label.push_str(" 本机");
                    }
                    if device.active {
                        label.push_str(" 已选为输出");
                    }
                    label = ellipsize(&label, 30);
                    ui.add_enabled_ui(!device.active, |ui| {
                        if ui.button(label).clicked() {
                            select = Some(device.id.clone());
                        }
                    });
                }

                ui.add_space(8.0);
                if ui.button("退出登录").clicked() {
                    do_logout = true;
                }
            });
        if close_requested {
            open = false;
        }

        self.device_sync_open = open;
        if !open {
            self.account_terms_open = false;
            if !logged_in {
                self.reset_account_security();
            }
        }
        if do_login {
            self.account_login(false);
        }
        if do_register {
            self.account_login(true);
        }
        if do_reset {
            self.account_reset_password();
        }
        if do_send_code {
            self.account_send_code();
        }
        if do_edit_device_name {
            self.device_name_input = self.store.device_name.clone();
            self.device_name_editing = true;
            self.account_error = None;
        }
        if do_cancel_device_name {
            self.device_name_editing = false;
            self.account_error = None;
        }
        if do_save_device_name {
            self.save_device_name();
        }
        if do_logout {
            self.account_logout();
        }
        if let Some(target) = select {
            self.request_select_output(target);
        }
        if let Some(kind) = command {
            self.send_sync_command(serde_json::json!({ "type": kind }));
        }
    }

    fn account_terms_window(&mut self, ctx: &egui::Context) {
        if !self.account_terms_open {
            return;
        }
        let p = Palette::from_ctx(ctx);
        let mut open = self.account_terms_open;
        egui::Window::new("用户协议与隐私政策")
            .anchor(Align2::CENTER_CENTER, egui::vec2(0.0, 0.0))
            .open(&mut open)
            .default_width(560.0)
            .min_width(560.0)
            .max_width(560.0)
            .max_height(620.0)
            .resizable(false)
            .collapsible(false)
            .show(ctx, |ui| {
                egui::ScrollArea::vertical()
                    .auto_shrink([false, false])
                    .show(ui, |ui| {
                        ui.label(
                            RichText::new(include_str!("../assets/legal_terms.txt"))
                                .size(12.5)
                                .color(p.text),
                        );
                    });
            });
        self.account_terms_open = open;
    }

    /// 底栏「出声设备」小窗：点设备即可切换由谁出声（Spotify Connect 那种）
    fn device_picker_window(&mut self, ctx: &egui::Context) {
        if !self.device_picker_open {
            return;
        }
        let snapshot = self.sync.snapshot.clone();
        let self_id = self.store.device_id.clone();
        let logged_in = self.account_logged_in();
        let mut open = self.device_picker_open;
        let mut select: Option<String> = None;

        egui::Window::new("出声设备")
            .open(&mut open)
            .default_width(340.0)
            .min_width(340.0)
            .max_width(340.0)
            .max_height(480.0)
            .resizable(false)
            .collapsible(false)
            .scroll([false, true])
            .show(ctx, |ui| {
                if !logged_in {
                    ui.label("未登录账号。登录后同一账号的手机 / 电脑可以互相控制、切换由谁出声。");
                    return;
                }
                let Some(snapshot) = snapshot else {
                    ui.label("正在连接同步服务…");
                    return;
                };
                if snapshot.devices.is_empty() {
                    ui.label("还没有设备接入，用同一个邮箱登录另一台设备即可。");
                    return;
                }
                for device in &snapshot.devices {
                    let mut label = if device.name.trim().is_empty() {
                        "未命名设备".to_string()
                    } else {
                        device.name.clone()
                    };
                    if !device.platform.trim().is_empty() {
                        label.push_str(&format!("（{}）", device.platform));
                    }
                    if device.id == self_id {
                        label.push_str(" 本机");
                    }
                    if device.active {
                        label.push_str(" 已选为输出");
                    }
                    label = ellipsize(&label, 24);
                    ui.add_enabled_ui(!device.active, |ui| {
                        if ui.button(label).clicked() {
                            select = Some(device.id.clone());
                        }
                    });
                }
            });

        self.device_picker_open = open;
        if let Some(target) = select {
            self.request_select_output(target);
        }
    }

    fn toast_ui(&mut self, ctx: &egui::Context) {
        let Some((text, at)) = self.toast.clone() else {
            return;
        };
        let elapsed = at.elapsed();
        if elapsed > Duration::from_secs(3) {
            self.toast = None;
            return;
        }
        let alpha = ((3000.0 - elapsed.as_millis() as f32) / 400.0).clamp(0.0, 1.0);
        egui::Area::new(egui::Id::new("toast"))
            .anchor(Align2::CENTER_BOTTOM, egui::vec2(0.0, -128.0))
            .order(egui::Order::Foreground)
            .interactable(false)
            .show(ctx, |ui| {
                Frame::new()
                    .fill(Color32::from_black_alpha((232.0 * alpha) as u8))
                    .corner_radius(egui::CornerRadius::same(12))
                    .inner_margin(egui::Margin::symmetric(18, 11))
                    .shadow(egui::Shadow {
                        offset: [0, 6],
                        blur: 20,
                        spread: 0,
                        color: Color32::from_black_alpha((80.0 * alpha) as u8),
                    })
                    .show(ui, |ui| {
                        ui.horizontal(|ui| {
                            let (dot, _) = ui.allocate_exact_size(Vec2::splat(6.0), Sense::hover());
                            ui.painter().circle_filled(
                                dot.center(),
                                3.0,
                                ACCENT.gamma_multiply(alpha),
                            );
                            ui.label(
                                RichText::new(text)
                                    .color(Color32::from_white_alpha((255.0 * alpha) as u8))
                                    .size(13.0),
                            );
                        });
                    });
            });
        ctx.request_repaint_after(Duration::from_millis(120));
    }
}

impl eframe::App for App {
    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        self.apply_theme(ctx);
        self.poll_web_login();

        while let Ok(msg) = self.rx.try_recv() {
            self.handle_msg(ctx, msg);
        }

        let (ended, error) = {
            let mut status = self.player.status.lock().unwrap();
            (std::mem::take(&mut status.ended), status.error.take())
        };
        if let Some(error) = error {
            sync_diagnostic(&format!("audio: {error}"));
            self.player.load_failed = true;
            self.player.loading = false;
            self.toast(error);
            if self.sync_is_active() {
                self.send_sync_kind("pause");
            }
        }
        if ended {
            // 本机不是出声设备时不要自动跳下一首，由出声设备推进会话
            if !self.sync_joined() || self.sync_is_active() {
                self.next_track();
            }
        }

        // 出声设备每 2 秒上报一次真实进度
        if self.sync_joined() && self.sync_is_active() {
            let due = self
                .sync
                .last_report
                .map(|t| t.elapsed() >= Duration::from_secs(2))
                .unwrap_or(true);
            if due {
                self.sync.last_report = Some(Instant::now());
                self.send_sync_report();
            }
        }

        // 账号登录后：没有会话就接入；每分钟把平台登录态推一次云端
        if self.account_logged_in() {
            if !self.sync_joined() {
                self.start_account_attach();
            }
            let due = self
                .sync
                .last_credential_sync
                .map(|t| t.elapsed() >= Duration::from_secs(60))
                .unwrap_or(true);
            if due {
                self.sync.last_credential_sync = Some(Instant::now());
                self.upload_credentials();
            }
        }

        // 先铺满全宽的底部播放器，再放右侧队列/歌词面板，
        // 避免面板挤压底栏导致「队列 / 歌词 / 收藏」按钮被裁掉。
        // 自绘标题栏必须最先画，占据最上方一条，其余面板都在它下面。
        self.title_bar(ctx);
        self.nav_panel(ctx);
        self.player_panel(ctx);
        if self.queue_open {
            self.queue_panel(ctx);
        }
        if self.lyrics_open {
            self.lyrics_panel(ctx);
        }
        self.central(ctx);
        self.device_sync_window(ctx);
        self.account_terms_window(ctx);
        self.device_picker_window(ctx);
        self.toast_ui(ctx);

        ctx.request_repaint_after(Duration::from_millis(200));
    }
}

impl App {
    /// 自绘标题栏：左侧 Logo + 标题（可拖动 / 双击最大化），右侧最小化 / 最大化 / 关闭。
    fn title_bar(&mut self, ctx: &egui::Context) {
        let p = Palette::from_ctx(ctx);
        let maximized = ctx.input(|i| i.viewport().maximized.unwrap_or(false));
        let mut cmd: Option<egui::ViewportCommand> = None;

        egui::TopBottomPanel::top("title_bar")
            .exact_height(40.0)
            .resizable(false)
            .frame(
                Frame::new()
                    .fill(p.panel)
                    .inner_margin(egui::Margin::symmetric(12, 0)),
            )
            .show(ctx, |ui| {
                let full = ui.available_rect_before_wrap();
                // Logo、标题和右侧窗口按钮必须放进同一行水平布局。
                // 若直接写在默认的竖向布局里，内容会堆成多行、总高超过 40px，
                // 面板只按 40px 绘制/裁剪，剩余内容溢出到面板下方：
                // 于是窗口按钮被裁掉不可见，并留下一条黑色未绘制区域。
                ui.horizontal_centered(|ui| {
                    let (logo, _) = ui.allocate_exact_size(Vec2::splat(20.0), Sense::hover());
                    ui.painter()
                        .rect_filled(logo, egui::CornerRadius::same(6), p.accent);
                    theme::paint_icon(
                        ui.painter(),
                        Rect::from_center_size(logo.center(), Vec2::splat(12.0)),
                        Icon::Lyrics,
                        Color32::WHITE,
                    );
                    ui.add_space(6.0);
                    ui.label(
                        RichText::new("QY MUSIC")
                            .font(theme::display(13.0))
                            .color(p.text),
                    );

                    ui.with_layout(Layout::right_to_left(Align::Center), |ui| {
                        if theme::title_bar_button(ui, Icon::Close, true).clicked() {
                            cmd = Some(egui::ViewportCommand::Close);
                        }
                        if theme::title_bar_button(
                            ui,
                            if maximized {
                                Icon::Restore
                            } else {
                                Icon::Maximize
                            },
                            false,
                        )
                        .clicked()
                        {
                            cmd = Some(egui::ViewportCommand::Maximized(!maximized));
                        }
                        if theme::title_bar_button(ui, Icon::Minimize, false).clicked() {
                            cmd = Some(egui::ViewportCommand::Minimized(true));
                        }
                        ui.add_space(4.0);
                    });
                });

                // 整条标题栏（按钮以外）都可以拖动窗口：
                // 用整条面板的矩形减去右侧按钮区，盖一层透明的可交互区域。
                // `full` 已经是扣掉内边距后的内容区，右侧依次是：
                // [关闭][最大化][最小化][4px 间距]，总共 3×46 + 4。
                let buttons_width = 3.0 * 46.0 + 4.0;
                let drag_rect = Rect::from_min_max(
                    full.left_top(),
                    egui::pos2(full.right() - buttons_width, full.bottom()),
                );
                let drag = ui.interact(
                    drag_rect,
                    ui.id().with("title_drag"),
                    Sense::click_and_drag(),
                );
                if drag.double_clicked() {
                    cmd = Some(egui::ViewportCommand::Maximized(!maximized));
                } else if drag.drag_started() {
                    // 交给系统做标题栏拖动：Windows 上 Aero Snap（拖到边缘分屏）同样有效。
                    // 必须用 StartDrag 而不是自己记 OuterPosition：winit 在 Windows 上
                    // 保留了 WS_CAPTION/WS_SIZEBOX 等样式并用 WM_NCCALCSIZE 吃掉非客户区，
                    // 所以 Aero Snap、Win+方向键、边缘拉伸缩放、Alt+F4 都还能正常工作。
                    cmd = Some(egui::ViewportCommand::StartDrag);
                }
            });

        // 关闭前先把设置落盘（无论是我自己的关闭按钮还是 Alt+F4 / 任务栏关闭）。
        // 注意：这里不能再发 Close，否则 close_requested → CancelClose → Close 会死循环。
        let closing = matches!(cmd, Some(egui::ViewportCommand::Close))
            || ctx.input(|i| i.viewport().close_requested());
        if closing {
            self.save_store();
        }

        if let Some(cmd) = cmd {
            ctx.send_viewport_cmd(cmd);
        }
    }
}

// ---------------------------------------------------------------------- 辅助函数

fn normalize_device_name(value: &str) -> Option<String> {
    let cleaned = value
        .chars()
        .filter(|ch| !ch.is_control())
        .collect::<String>();
    let normalized = cleaned.split_whitespace().collect::<Vec<_>>().join(" ");
    (!normalized.is_empty() && normalized.chars().count() <= 40).then_some(normalized)
}

fn account_field_label(ui: &mut egui::Ui, text: &str, p: &Palette) {
    ui.label(RichText::new(text).size(11.5).strong().color(p.text));
    ui.add_space(6.0);
}

fn account_text_field(ui: &mut egui::Ui, value: &mut String, hint: &str, icon: Icon) -> Response {
    let p = Palette::for_ui(ui);
    Frame::new()
        .fill(p.input)
        .corner_radius(12)
        .stroke(Stroke::new(1.0_f32, p.stroke))
        .inner_margin(egui::Margin::symmetric(13, 7))
        .show(ui, |ui| {
            ui.set_min_height(25.0);
            ui.horizontal(|ui| {
                ui.spacing_mut().item_spacing.x = 9.0;
                let (icon_rect, _) = ui.allocate_exact_size(Vec2::splat(18.0), Sense::hover());
                theme::paint_icon(
                    ui.painter(),
                    Rect::from_center_size(icon_rect.center(), Vec2::splat(16.0)),
                    icon,
                    p.weak,
                );
                ui.add(
                    egui::TextEdit::singleline(value)
                        .frame(false)
                        .hint_text(hint)
                        .font(FontId::proportional(13.0))
                        .desired_width(f32::INFINITY),
                )
            })
            .inner
        })
        .inner
}

fn account_code_field(ui: &mut egui::Ui, value: &mut String, hint: &str) -> Response {
    let p = Palette::for_ui(ui);
    Frame::new()
        .fill(p.input)
        .corner_radius(12)
        .stroke(Stroke::new(1.0_f32, p.stroke))
        .inner_margin(egui::Margin::symmetric(13, 7))
        .show(ui, |ui| {
            ui.set_min_height(25.0);
            ui.horizontal(|ui| {
                ui.spacing_mut().item_spacing.x = 9.0;
                let (badge, _) = ui.allocate_exact_size(Vec2::splat(20.0), Sense::hover());
                ui.painter()
                    .rect_filled(badge, egui::CornerRadius::same(6), p.accent_soft);
                ui.painter().text(
                    badge.center(),
                    Align2::CENTER_CENTER,
                    "•••",
                    FontId::new(8.0, egui::FontFamily::Name("display".into())),
                    p.accent,
                );
                ui.add(
                    egui::TextEdit::singleline(value)
                        .frame(false)
                        .hint_text(hint)
                        .font(FontId::proportional(13.0))
                        .desired_width(f32::INFINITY),
                )
            })
            .inner
        })
        .inner
}

fn account_security_field(
    ui: &mut egui::Ui,
    p: &Palette,
    code: &mut String,
    input: &mut String,
    error: &mut bool,
) -> bool {
    let seed = code.bytes().fold(0x811C_9DC5_u32, |hash, byte| {
        (hash ^ byte as u32).wrapping_mul(0x0100_0193)
    });
    let random01 = |salt: u32| {
        let mut value = seed ^ salt.wrapping_mul(0x9E37_79B9);
        value ^= value >> 16;
        value = value.wrapping_mul(0x85EB_CA6B);
        value ^= value >> 13;
        value as f32 / u32::MAX as f32
    };

    ui.horizontal(|ui| {
        let width = ui.available_width();
        let challenge_width = 154.0_f32.min((width * 0.42).max(132.0));
        let (challenge, challenge_response) =
            ui.allocate_exact_size(Vec2::new(challenge_width, 50.0), Sense::click());
        ui.painter()
            .rect_filled(challenge, egui::CornerRadius::same(12), p.input);
        ui.painter().rect_stroke(
            challenge,
            egui::CornerRadius::same(12),
            Stroke::new(
                1.0_f32,
                if challenge_response.hovered() {
                    p.stroke_strong
                } else {
                    p.stroke
                },
            ),
            egui::StrokeKind::Inside,
        );

        let line_points = (0..=28)
            .map(|step| {
                let t = step as f32 / 28.0;
                egui::pos2(
                    challenge.left() + 8.0 + t * (challenge.width() - 16.0),
                    challenge.center().y
                        + (t * std::f32::consts::TAU * 1.35 + random01(10) * std::f32::consts::TAU)
                            .sin()
                            * 6.0,
                )
            })
            .collect();
        ui.painter().add(egui::Shape::line(
            line_points,
            Stroke::new(1.0_f32, p.accent_alpha(38)),
        ));

        let chars: Vec<char> = code.chars().collect();
        let step = (challenge.width() - 31.0) / chars.len().max(1) as f32;
        let start_x = challenge.left() + 10.0 + step * 0.5;
        for (index, ch) in chars.iter().enumerate() {
            let offset = (random01(200 + index as u32) * 7.0) - 3.5;
            let angle = (random01(220 + index as u32) - 0.5) * 0.22;
            let color = if index % 3 == 1 { p.text } else { p.accent };
            let family = if index % 2 == 0 {
                egui::FontFamily::Monospace
            } else {
                egui::FontFamily::Name("display".into())
            };
            let galley =
                ui.painter()
                    .layout_no_wrap(ch.to_string(), FontId::new(20.0, family), color);
            let position = egui::pos2(start_x + index as f32 * step, challenge.center().y + offset)
                - galley.size() * 0.5;
            ui.painter()
                .add(egui::epaint::TextShape::new(position, galley, color).with_angle(angle));
        }

        theme::paint_icon(
            ui.painter(),
            Rect::from_center_size(
                egui::pos2(challenge.right() - 13.0, challenge.center().y),
                Vec2::splat(13.0),
            ),
            Icon::Refresh,
            if challenge_response.hovered() {
                p.text
            } else {
                p.weak
            },
        );
        if challenge_response
            .on_hover_text("看不清？点击换一张")
            .clicked()
        {
            *code = new_account_security_code();
            input.clear();
            *error = false;
        }

        ui.add_space(5.0);
        let response = Frame::new()
            .fill(p.input)
            .corner_radius(12)
            .stroke(Stroke::new(
                1.0_f32,
                if *error {
                    Color32::from_rgb(220, 90, 90)
                } else {
                    p.stroke
                },
            ))
            .inner_margin(egui::Margin::symmetric(12, 7))
            .show(ui, |ui| {
                ui.set_min_height(25.0);
                ui.horizontal(|ui| {
                    ui.spacing_mut().item_spacing.x = 8.0;
                    let (icon_rect, _) = ui.allocate_exact_size(Vec2::splat(18.0), Sense::hover());
                    theme::paint_icon(
                        ui.painter(),
                        Rect::from_center_size(icon_rect.center(), Vec2::splat(16.0)),
                        Icon::Lock,
                        p.weak,
                    );
                    ui.add(
                        egui::TextEdit::singleline(input)
                            .frame(false)
                            .hint_text("输入验证码")
                            .char_limit(4)
                            .font(FontId::proportional(13.5))
                            .desired_width(f32::INFINITY),
                    )
                })
                .inner
            })
            .inner;
        if response.changed() {
            input.retain(|ch| ch.is_ascii_alphanumeric());
            input.make_ascii_uppercase();
            *error = false;
        }
    });

    let complete = input.chars().count() == 4;
    let valid = complete && input.eq_ignore_ascii_case(code);
    if complete && !valid {
        *error = true;
    }
    if *error {
        ui.add_space(3.0);
        ui.label(
            RichText::new("验证码不正确")
                .size(11.0)
                .color(Color32::from_rgb(220, 90, 90)),
        );
    }
    valid
}

fn account_password_field(ui: &mut egui::Ui, value: &mut String, visible: &mut bool) -> Response {
    let p = Palette::for_ui(ui);
    Frame::new()
        .fill(p.input)
        .corner_radius(12)
        .stroke(Stroke::new(1.0_f32, p.stroke))
        .inner_margin(egui::Margin::symmetric(13, 7))
        .show(ui, |ui| {
            ui.set_min_height(25.0);
            ui.horizontal(|ui| {
                ui.spacing_mut().item_spacing.x = 8.0;
                let (icon_rect, _) = ui.allocate_exact_size(Vec2::splat(18.0), Sense::hover());
                theme::paint_icon(
                    ui.painter(),
                    Rect::from_center_size(icon_rect.center(), Vec2::splat(16.0)),
                    Icon::Lock,
                    p.weak,
                );
                let input_width = (ui.available_width() - 36.0).max(100.0);
                let response = ui.add(
                    egui::TextEdit::singleline(value)
                        .frame(false)
                        .hint_text("请输入密码")
                        .password(!*visible)
                        .font(FontId::proportional(13.5))
                        .desired_width(input_width),
                );
                let icon = if *visible { Icon::EyeOff } else { Icon::Eye };
                if theme::icon_button(ui, icon, 28.0, false)
                    .on_hover_text(if *visible {
                        "隐藏密码"
                    } else {
                        "显示密码"
                    })
                    .clicked()
                {
                    *visible = !*visible;
                }
                response
            })
            .inner
        })
        .inner
}

fn account_primary_button(ui: &mut egui::Ui, text: &str, enabled: bool) -> bool {
    let p = Palette::for_ui(ui);
    let width = ui.available_width();
    let response = ui.add_enabled_ui(enabled, |ui| {
        let (rect, response) = ui.allocate_exact_size(egui::vec2(width, 42.0), Sense::click());
        let (fill, text_color) = if !enabled {
            (p.button, p.weak)
        } else if response.hovered() {
            (p.accent_hover, Color32::WHITE)
        } else {
            (p.accent, Color32::WHITE)
        };
        ui.painter()
            .rect_filled(rect, egui::CornerRadius::same(12), fill);
        ui.painter().text(
            rect.center(),
            Align2::CENTER_CENTER,
            text,
            FontId::new(14.0, egui::FontFamily::Name("display".into())),
            text_color,
        );
        if enabled && response.hovered() {
            ui.ctx().set_cursor_icon(egui::CursorIcon::PointingHand);
        }
        response
    });
    enabled && response.inner.clicked()
}

fn account_terms_box(ui: &mut egui::Ui, checked: &mut bool, terms_open: &mut bool) {
    let p = Palette::for_ui(ui);
    ui.horizontal_wrapped(|ui| {
        ui.spacing_mut().item_spacing.x = 5.0;
        ui.checkbox(
            checked,
            RichText::new("我已阅读并同意").size(11.5).color(p.weak),
        );
        if ui
            .add(egui::Link::new(
                RichText::new("用户协议").size(11.5).color(p.accent),
            ))
            .clicked()
        {
            *terms_open = true;
        }
        ui.label(RichText::new("和").size(11.5).color(p.weak));
        if ui
            .add(egui::Link::new(
                RichText::new("隐私政策").size(11.5).color(p.accent),
            ))
            .clicked()
        {
            *terms_open = true;
        }
    });
}

fn hero_banner(ui: &mut egui::Ui, p: &Palette) {
    let width = ui.available_width();
    let (rect, _) = ui.allocate_exact_size(egui::vec2(width, 150.0), Sense::hover());
    let painter = ui.painter();
    painter.rect_filled(rect, egui::CornerRadius::same(18), p.card);
    painter.rect_stroke(
        rect,
        egui::CornerRadius::same(18),
        Stroke::new(1.0_f32, p.stroke),
        StrokeKind::Inside,
    );
    painter.circle_filled(
        egui::pos2(rect.right() - 100.0, rect.center().y),
        58.0,
        p.accent_soft,
    );
    theme::paint_icon(
        painter,
        Rect::from_center_size(
            egui::pos2(rect.right() - 112.0, rect.center().y + 2.0),
            Vec2::splat(112.0),
        ),
        Icon::Lyrics,
        p.accent,
    );
    painter.text(
        egui::pos2(rect.left() + 32.0, rect.top() + 34.0),
        Align2::LEFT_TOP,
        "发现好音乐",
        theme::display(31.0),
        p.text,
    );
    painter.text(
        egui::pos2(rect.left() + 34.0, rect.top() + 86.0),
        Align2::LEFT_TOP,
        "推荐歌单 · 排行榜 · 跨平台搜索",
        FontId::proportional(13.0),
        p.weak,
    );
}

fn decode_base64_image(raw: &str) -> Option<egui::ColorImage> {
    use base64::Engine as _;
    let raw = raw.trim();
    let payload = raw
        .split_once(',')
        .map(|(_, payload)| payload)
        .unwrap_or(raw);
    let bytes = base64::engine::general_purpose::STANDARD
        .decode(payload)
        .or_else(|_| base64::engine::general_purpose::STANDARD_NO_PAD.decode(payload))
        .ok()?;
    let image = image::load_from_memory(&bytes).ok()?;
    let image = image.thumbnail(600, 600).to_rgba8();
    let (width, height) = image.dimensions();
    Some(egui::ColorImage::from_rgba_unmultiplied(
        [width as usize, height as usize],
        image.as_raw(),
    ))
}

fn empty_hint(ui: &mut egui::Ui, text: &str) {
    let p = Palette::for_ui(ui);
    ui.add_space(26.0);
    ui.vertical_centered(|ui| {
        ui.label(RichText::new(text).size(13.0).color(p.weak));
    });
    ui.add_space(26.0);
}

fn paint_eq(painter: &egui::Painter, rect: Rect, color: Color32, time: f32, playing: bool) {
    let bar_w = (rect.width() * 0.17).max(2.0);
    for i in 0..3 {
        let phase = time * (3.0 + i as f32 * 1.4) + i as f32 * 1.9;
        let level = if playing {
            0.35 + 0.65 * (0.5 + 0.5 * phase.sin())
        } else {
            0.32
        };
        let height = (rect.height() * level).max(3.0);
        let x = rect.left() + i as f32 * rect.width() * 0.32;
        painter.rect_filled(
            Rect::from_center_size(
                egui::pos2(x + bar_w * 0.5, rect.center().y),
                egui::vec2(bar_w, height),
            ),
            egui::CornerRadius::same(1),
            color,
        );
    }
}

fn source_label(source: &str) -> &'static str {
    match source {
        "qq" => "QQ音乐",
        "kg" => "酷狗",
        "qs" => "汽水",
        _ => "网易云",
    }
}

fn quality_label(quality: &str) -> &'static str {
    match quality {
        "128kmp3" => "标准 128k MP3",
        "hiresflac" => "Hi-Res 24bit FLAC",
        "2000kflac" => "无损 FLAC",
        "320kmp3" | "192kmp3" => "高品质 320k MP3",
        _ => "高品质 320k MP3",
    }
}

fn normalized_chinese_mobile(input: &str) -> Option<String> {
    let digits: String = input.chars().filter(|ch| ch.is_ascii_digit()).collect();
    let mobile = if digits.len() > 11 {
        &digits[digits.len() - 11..]
    } else {
        digits.as_str()
    };
    (mobile.len() == 11 && mobile.starts_with('1')).then(|| mobile.to_string())
}

fn ellipsize(text: &str, max_chars: usize) -> String {
    let count = text.chars().count();
    if count <= max_chars {
        return text.to_string();
    }
    let mut out: String = text.chars().take(max_chars.saturating_sub(1)).collect();
    out.push('…');
    out
}

fn fmt_time(seconds: f64) -> String {
    let total = seconds.max(0.0) as u64;
    format!("{:02}:{:02}", total / 60, total % 60)
}

fn format_count(count: i64) -> String {
    if count >= 100_000_000 {
        format!("{:.1}亿", count as f64 / 100_000_000.0)
    } else if count >= 10_000 {
        format!("{:.1}万", count as f64 / 10_000.0)
    } else {
        count.to_string()
    }
}

fn audio_cache_path(music: &Music, info: &PlayInfo) -> PathBuf {
    let ext = if info.format.is_empty() {
        "mp3".to_string()
    } else {
        info.format
            .chars()
            .filter(|c| c.is_ascii_alphanumeric())
            .take(6)
            .collect::<String>()
    };
    let ext = if ext.is_empty() {
        "mp3".to_string()
    } else {
        ext
    };
    audio_cache_dir().join(format!(
        "{}_{}.{}",
        music.source_or_default(),
        music.id,
        ext
    ))
}

fn cover_image(ui: &mut egui::Ui, textures: &mut TextureCache, url: &str, size: Vec2, corner: u8) {
    let (rect, _) = ui.allocate_exact_size(size, Sense::hover());
    let p = Palette::for_ui(ui);
    let texture = textures.get(ui.ctx(), url).map(|t| t.id());
    theme::paint_cover(ui, rect, corner, texture, &p);
}

fn playlist_grid(
    ui: &mut egui::Ui,
    textures: &mut TextureCache,
    playlists: &[PlayList],
    max_cols: usize,
) -> Option<usize> {
    if playlists.is_empty() {
        return None;
    }
    let spacing = 16.0;
    let available = ui.available_width();
    let target = 178.0;
    let cols =
        (((available + spacing) / (target + spacing)).floor() as usize).clamp(2, max_cols.max(2));
    let card_width = ((available - spacing * (cols - 1) as f32) / cols as f32).clamp(90.0, 208.0);
    let mut clicked = None;
    for row_start in (0..playlists.len()).step_by(cols) {
        ui.horizontal(|ui| {
            ui.spacing_mut().item_spacing.x = spacing;
            for index in row_start..(row_start + cols).min(playlists.len()) {
                if playlist_card(ui, textures, &playlists[index], card_width) {
                    clicked = Some(index);
                }
            }
        });
        ui.add_space(spacing);
    }
    clicked
}

fn playlist_card(
    ui: &mut egui::Ui,
    textures: &mut TextureCache,
    playlist: &PlayList,
    width: f32,
) -> bool {
    let p = Palette::for_ui(ui);
    let padding = 8.0;
    let cover_size = width - padding * 2.0;
    let height = cover_size + 64.0;
    let (rect, response) = ui.allocate_exact_size(egui::vec2(width, height), Sense::click());
    let painter = ui.painter().clone();
    let hovered = response.hovered();
    painter.rect_filled(
        rect,
        egui::CornerRadius::same(12),
        if hovered { p.card_hover } else { p.card },
    );
    painter.rect_stroke(
        rect,
        egui::CornerRadius::same(12),
        Stroke::new(1.0_f32, if hovered { p.stroke_strong } else { p.stroke }),
        egui::StrokeKind::Inside,
    );

    let cover_rect = Rect::from_min_size(
        rect.min + egui::vec2(padding, padding),
        egui::vec2(cover_size, cover_size),
    );
    let texture = textures.get(ui.ctx(), playlist.cover()).map(|t| t.id());
    theme::paint_cover(ui, cover_rect, 9, texture, &p);

    if hovered {
        painter.rect_filled(
            cover_rect,
            egui::CornerRadius::same(9),
            Color32::from_black_alpha(45),
        );
        painter.circle_filled(cover_rect.center(), 22.0, p.accent);
        theme::paint_icon(
            &painter,
            Rect::from_center_size(cover_rect.center(), Vec2::splat(22.0)),
            Icon::Play,
            Color32::WHITE,
        );
    }

    let text_x = rect.left() + padding + 2.0;
    let max_chars = ((width - padding * 2.0 - 4.0) / 13.5).max(6.0) as usize;
    painter.text(
        egui::pos2(text_x, cover_rect.bottom() + 9.0),
        Align2::LEFT_TOP,
        ellipsize(&playlist.name, max_chars),
        FontId::proportional(13.5),
        if hovered { p.accent } else { p.text },
    );
    let sub = if playlist.total > 0 {
        format!("{} 首", playlist.total)
    } else {
        format!("{} 播放", format_count(playlist.listencnt))
    };
    painter.text(
        egui::pos2(text_x, cover_rect.bottom() + 30.0),
        Align2::LEFT_TOP,
        sub,
        FontId::proportional(11.0),
        p.weak,
    );
    response.clicked()
}

fn rank_list(ui: &mut egui::Ui, textures: &mut TextureCache, ranks: &[MusicRank]) -> Option<usize> {
    let p = Palette::for_ui(ui);
    let mut clicked = None;
    for (index, rank) in ranks.iter().enumerate() {
        let height = 100.0;
        let (rect, response) =
            ui.allocate_exact_size(egui::vec2(ui.available_width(), height), Sense::click());
        let painter = ui.painter().clone();
        let hovered = response.hovered();
        painter.rect_filled(
            rect,
            egui::CornerRadius::same(14),
            if hovered { p.card_hover } else { p.card },
        );
        painter.rect_stroke(
            rect,
            egui::CornerRadius::same(14),
            Stroke::new(1.0_f32, if hovered { p.stroke_strong } else { p.stroke }),
            egui::StrokeKind::Inside,
        );

        let cover_rect = Rect::from_min_size(
            egui::pos2(rect.left() + 12.0, rect.center().y - 38.0),
            Vec2::splat(76.0),
        );
        let texture = textures.get(ui.ctx(), rank.cover()).map(|t| t.id());
        theme::paint_cover(ui, cover_rect, 10, texture, &p);

        let text_x = cover_rect.right() + 16.0;
        painter.text(
            egui::pos2(text_x, rect.top() + 18.0),
            Align2::LEFT_TOP,
            ellipsize(&rank.name, 26),
            theme::display(17.0),
            p.text,
        );
        painter.text(
            egui::pos2(text_x, rect.top() + 45.0),
            Align2::LEFT_TOP,
            format!("{} · {} 首", rank.leader, rank.num),
            FontId::proportional(11.5),
            p.weak,
        );
        let preview = rank
            .music_list
            .iter()
            .take(2)
            .map(|m| format!("{} - {}", m.name, m.artist))
            .collect::<Vec<_>>()
            .join("  /  ");
        if !preview.is_empty() {
            let width_chars = ((rect.width() - 190.0) / 11.5).max(10.0) as usize;
            painter.text(
                egui::pos2(text_x, rect.top() + 68.0),
                Align2::LEFT_TOP,
                ellipsize(&preview, width_chars),
                FontId::proportional(11.0),
                p.weak,
            );
        }
        if hovered {
            let center = egui::pos2(rect.right() - 30.0, rect.center().y);
            painter.circle_filled(center, 18.0, p.accent_soft);
            theme::paint_icon(
                &painter,
                Rect::from_center_size(center, Vec2::splat(18.0)),
                Icon::Play,
                p.accent,
            );
        }
        if response.clicked() {
            clicked = Some(index);
        }
        ui.add_space(8.0);
    }
    clicked
}

fn song_list(
    ui: &mut egui::Ui,
    textures: &mut TextureCache,
    songs: &[Music],
    current: Option<(String, i64)>,
    playing: bool,
    favorites: &HashSet<(String, i64)>,
    show_index: bool,
) -> Option<SongAction> {
    let p = Palette::for_ui(ui);
    let mut action = None;
    let row_height = 58.0;
    let time = ui.ctx().input(|i| i.time) as f32;

    for (index, song) in songs.iter().enumerate() {
        let (rect, response) =
            ui.allocate_exact_size(egui::vec2(ui.available_width(), row_height), Sense::click());
        let is_current = current
            .as_ref()
            .is_some_and(|(source, id)| source == &song.source && *id == song.id);
        let hovered = response.hovered();
        let painter = ui.painter().clone();

        if is_current {
            painter.rect_filled(rect, egui::CornerRadius::same(10), p.accent_soft);
            painter.rect_filled(
                Rect::from_center_size(
                    egui::pos2(rect.left() + 1.0, rect.center().y),
                    egui::vec2(3.0, 20.0),
                ),
                egui::CornerRadius::same(2),
                p.accent,
            );
        } else if hovered {
            painter.rect_filled(rect, egui::CornerRadius::same(10), p.hover());
        }

        let mut text_x = rect.left() + 14.0;
        if show_index {
            let marker = Rect::from_center_size(
                egui::pos2(rect.left() + 22.0, rect.center().y),
                Vec2::splat(16.0),
            );
            if is_current {
                paint_eq(&painter, marker, p.accent, time, playing);
            } else {
                painter.text(
                    marker.center(),
                    Align2::CENTER_CENTER,
                    format!("{:02}", index + 1),
                    FontId::monospace(11.5),
                    p.weak,
                );
            }
            text_x = rect.left() + 42.0;
        }

        let thumb_rect = Rect::from_min_size(
            egui::pos2(text_x, rect.center().y - 19.0),
            Vec2::splat(38.0),
        );
        let texture = textures.get(ui.ctx(), song.cover()).map(|t| t.id());
        theme::paint_cover(ui, thumb_rect, 6, texture, &p);
        text_x = thumb_rect.right() + 12.0;

        let reserved = 150.0;
        let text_width = (rect.right() - reserved - text_x).max(60.0);
        let title_chars = (text_width / 13.5).max(8.0) as usize;
        painter.text(
            egui::pos2(text_x, rect.center().y - 9.5),
            Align2::LEFT_CENTER,
            ellipsize(song.title(), title_chars),
            FontId::proportional(13.5),
            if is_current { p.accent } else { p.text },
        );
        let artist_chars = (text_width / 11.5).max(10.0) as usize;
        painter.text(
            egui::pos2(text_x, rect.center().y + 10.5),
            Align2::LEFT_CENTER,
            ellipsize(&song.artist, artist_chars),
            FontId::proportional(11.0),
            p.weak,
        );

        painter.text(
            egui::pos2(rect.right() - 108.0, rect.center().y),
            Align2::RIGHT_CENTER,
            fmt_time(song.duration as f64),
            FontId::monospace(10.5),
            p.weak,
        );

        let is_favorite = favorites.contains(&(song.source.clone(), song.id));
        let favorite_rect = Rect::from_center_size(
            egui::pos2(rect.right() - 60.0, rect.center().y),
            Vec2::splat(28.0),
        );
        let favorite_response =
            ui.interact(favorite_rect, ui.id().with(("fav", index)), Sense::click());
        if favorite_response.hovered() {
            painter.circle_filled(favorite_rect.center(), 12.0, p.hover());
        }
        theme::paint_icon(
            &painter,
            Rect::from_center_size(favorite_rect.center(), Vec2::splat(16.0)),
            Icon::Heart,
            if is_favorite {
                p.accent
            } else if favorite_response.hovered() {
                p.text
            } else {
                p.weak
            },
        );

        let mut add_clicked = false;
        if hovered || is_current {
            let add_rect = Rect::from_center_size(
                egui::pos2(rect.right() - 26.0, rect.center().y),
                Vec2::splat(28.0),
            );
            let add_response = ui.interact(add_rect, ui.id().with(("add", index)), Sense::click());
            if add_response.hovered() {
                painter.circle_filled(add_rect.center(), 12.0, p.hover());
            }
            theme::paint_icon(
                &painter,
                Rect::from_center_size(add_rect.center(), Vec2::splat(15.0)),
                Icon::Plus,
                if add_response.hovered() {
                    p.text
                } else {
                    p.weak
                },
            );
            add_clicked = add_response.clicked();
        }

        if favorite_response.clicked() {
            action = Some(SongAction::Favorite(index));
        } else if add_clicked {
            action = Some(SongAction::Queue(index));
        } else if response.clicked() {
            action = Some(SongAction::Play(index));
        }
        ui.add_space(2.0);
    }
    action
}

fn parse_lrc(raw: &str) -> Vec<LrcLine> {
    let mut lines = Vec::new();
    for line in raw.lines() {
        let mut rest = line.trim();
        let mut times = Vec::new();
        while rest.starts_with('[') {
            if let Some(end) = rest.find(']') {
                if let Some(time) = parse_time_tag(&rest[1..end]) {
                    times.push(time);
                }
                rest = &rest[end + 1..];
            } else {
                break;
            }
        }
        let text = rest.trim();
        if text.is_empty() {
            continue;
        }
        for time in times {
            lines.push(LrcLine {
                t: time,
                text: text.to_string(),
            });
        }
    }
    lines.sort_by(|a, b| a.t.partial_cmp(&b.t).unwrap_or(std::cmp::Ordering::Equal));
    lines
}

fn parse_time_tag(tag: &str) -> Option<f64> {
    let mut parts = tag.split(':');
    let minutes: f64 = parts.next()?.trim().parse().ok()?;
    let seconds: f64 = parts.next()?.trim().parse().ok()?;
    Some(minutes * 60.0 + seconds)
}

// ------------------------------------------------------------------ 搜索页控件

/// 搜索历史标签的交互结果。
enum TagAction {
    None,
    Click,
    Remove,
}

/// 圆角胶囊标签：点击触发搜索；悬停时右侧出现 × 可单条删除。
fn search_tag(ui: &mut egui::Ui, text: &str, color: Color32) -> TagAction {
    let p = Palette::for_ui(ui);
    let font = FontId::proportional(13.0);
    let text_w = ui
        .painter()
        .layout_no_wrap(text.to_owned(), font.clone(), color)
        .size()
        .x;
    // 右侧预留 × 的位置（悬停时才画出来，但宽度固定，避免抖动）。
    let width = text_w + 30.0;
    let (rect, response) = ui.allocate_exact_size(Vec2::new(width, 32.0), Sense::click());
    let hovered = response.hovered();
    ui.painter().rect_filled(
        rect,
        egui::CornerRadius::same(16),
        if hovered { p.card_hover } else { p.card },
    );
    ui.painter().rect_stroke(
        rect,
        egui::CornerRadius::same(16),
        Stroke::new(1.0_f32, if hovered { p.stroke_strong } else { p.stroke }),
        egui::StrokeKind::Inside,
    );
    ui.painter().text(
        egui::pos2(rect.left() + 14.0, rect.center().y),
        Align2::LEFT_CENTER,
        text,
        font,
        if hovered { p.text } else { color },
    );

    // × 按钮：悬停标签时才显示，单独一个 hit 区域。
    let close_rect = Rect::from_center_size(
        egui::pos2(rect.right() - 14.0, rect.center().y),
        Vec2::splat(18.0),
    );
    let close = ui.interact(close_rect, response.id.with("remove"), Sense::click());
    if hovered || close.hovered() {
        theme::paint_icon(
            ui.painter(),
            Rect::from_center_size(close_rect.center(), Vec2::splat(10.0)),
            Icon::Close,
            if close.hovered() { p.text } else { p.weak },
        );
    }
    if close.clicked() {
        return TagAction::Remove;
    }
    if response.clicked() {
        return TagAction::Click;
    }
    TagAction::None
}

/// 窗口图标：内嵌 assets/icon.png，任务栏、Alt+Tab 和窗口角标都用这张图。
fn window_icon() -> std::sync::Arc<egui::IconData> {
    let bytes = include_bytes!("../assets/icon.png");
    let image = image::load_from_memory(bytes)
        .expect("内置窗口图标解码失败")
        .to_rgba8();
    let (width, height) = image.dimensions();
    std::sync::Arc::new(egui::IconData {
        rgba: image.into_raw(),
        width,
        height,
    })
}

#[cfg(test)]
mod tests {
    use super::normalize_device_name;

    #[test]
    fn normalizes_device_names() {
        assert_eq!(
            normalize_device_name("  客厅 \n 电脑  ").as_deref(),
            Some("客厅 电脑")
        );
        assert_eq!(normalize_device_name(" \n\t "), None);
        assert_eq!(normalize_device_name(&"我".repeat(41)), None);
    }
}

fn main() -> eframe::Result<()> {
    // 网页登录子进程模式：本进程只负责打开 WebView2 登录窗口。
    #[cfg(windows)]
    {
        let mut args = std::env::args().skip(1);
        if args.next().as_deref() == Some("--web-login") {
            let platform = args.next().unwrap_or_else(|| "netease".to_string());
            web_login::run_child(&platform);
        }
        let mut args = std::env::args().skip(1);
        if args.next().as_deref() == Some("--mv-window") {
            let payload = args.next().unwrap_or_default();
            mv_window::run_child(&payload);
        }
    }
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_icon(window_icon())
            .with_inner_size([1280.0, 840.0])
            .with_min_inner_size([1000.0, 660.0])
            .with_title("QY MUSIC 桌面版")
            // 去掉系统自带的标题栏（含最小化/最大化/关闭按钮），
            // 改由 title_bar() 自绘，这样界面能保持整体风格统一。
            .with_decorations(false),
        // 首次打开时由系统按当前显示器工作区居中；之后仍由用户自行拖动。
        centered: true,
        ..Default::default()
    };
    eframe::run_native(
        "QY MUSIC 桌面版",
        options,
        Box::new(|cc| Ok(Box::new(App::new(cc)) as Box<dyn eframe::App>)),
    )
}
