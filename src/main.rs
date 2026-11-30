#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod api;
mod audio;
mod model;
mod store;

use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::mpsc::Sender;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use eframe::egui;
use egui::{
    Align, Align2, Color32, FontId, Frame, Layout, RichText, Sense, Stroke, TextureHandle,
    TextureOptions, Vec2,
};

use api::Api;
use audio::{AudioCmd, AudioStatus};
use model::{Account, Music, MusicRank, Page, PlayInfo, PlayList};
use store::{audio_cache_dir, PlatformAccount, Store};

const ACCENT: Color32 = Color32::from_rgb(194, 12, 12);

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
    Home {
        playlists: Vec<PlayList>,
        ranks: Vec<MusicRank>,
    },
    HomeFailed,
    HomeCloudSongs(Vec<Music>),
    HomeCloudLists(Vec<PlayList>),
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
    CloudLiked(Vec<Music>),
    CloudPlaylists(Vec<PlayList>),
    CloudDailySongs(Vec<Music>),
    CloudDailyLists(Vec<PlayList>),
    CloudLoaded,
    SearchFailed,
    Err(String),
}

struct PlaylistDetail {
    id: i64,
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
        }
    }
}

struct PlayerState {
    queue: Vec<Music>,
    index: Option<usize>,
    token: u64,
    loading: bool,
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

    detail: Option<PlaylistDetail>,
    rank_detail: Option<RankDetail>,
    cloud: CloudState,

    player: PlayerState,
    textures: TextureCache,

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
}

impl App {
    fn new(cc: &eframe::CreationContext<'_>) -> Self {
        setup_fonts(&cc.egui_ctx);

        let rt = tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .build()
            .expect("无法创建异步运行时");
        let (tx, rx) = tokio::sync::mpsc::unbounded_channel();
        let store = Store::load();
        let audio = audio::spawn();
        let _ = audio.tx.send(AudioCmd::SetVolume(store.volume));

        let api = Api::new(&store.catalog_source);
        let cloud = CloudState::new(&store);
        let player = PlayerState {
            queue: Vec::new(),
            index: None,
            token: 0,
            loading: false,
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
            detail: None,
            rank_detail: None,
            cloud,
            player,
            textures,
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
        };
        app.load_home();
        app
    }

    fn apply_theme(&mut self, ctx: &egui::Context) {
        if !self.theme_dirty {
            return;
        }
        self.theme_dirty = false;
        let mut visuals = if self.store.theme == "light" {
            egui::Visuals::light()
        } else {
            egui::Visuals::dark()
        };
        visuals.selection.bg_fill = ACCENT;
        visuals.selection.stroke = Stroke::new(1.0_f32, Color32::WHITE);
        visuals.hyperlink_color = ACCENT;
        ctx.set_visuals(visuals);
    }

    fn save_store(&self) {
        self.store.save();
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
                let _ = tx.send(Msg::HomeCloudSongs(songs));
            }
            if let Ok(lists) = api.account_recommend_playlists(&cookie).await {
                let _ = tx.send(Msg::HomeCloudLists(lists));
            }
        });
    }

    fn open_playlist(&mut self, id: i64) {
        self.back_page = self.page;
        self.page = PageKind::PlaylistView;
        self.detail = Some(PlaylistDetail {
            id,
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
        self.rt.spawn(async move {
            match api.playlist_info(id, page, 30).await {
                Ok(data) => {
                    let _ = tx.send(Msg::Playlist {
                        data,
                        page,
                        append,
                    });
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
                    let _ = tx.send(Msg::Rank {
                        data,
                        page,
                        append,
                    });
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
        self.cloud.platform = platform.to_string();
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
        self.cloud_enter();
    }

    fn cloud_enter(&mut self) {
        let platform = self.cloud.platform.clone();
        let acc = self.store.platform(&platform).clone();
        if acc.logged_in() && !self.cloud.loaded && !self.cloud.loading {
            self.load_cloud_data();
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
            if let Ok(v) = api.cloud_liked(&platform, &cookie, uid).await {
                let _ = tx.send(Msg::CloudLiked(v));
            }
            if let Ok(v) = api.cloud_playlists(&platform, &cookie, uid).await {
                let _ = tx.send(Msg::CloudPlaylists(v));
            }
            if platform == "wy" {
                if let Ok(v) = api.account_recommend_songs(&cookie).await {
                    let _ = tx.send(Msg::CloudDailySongs(v));
                }
                if let Ok(v) = api.account_recommend_playlists(&cookie).await {
                    let _ = tx.send(Msg::CloudDailyLists(v));
                }
            }
            let _ = tx.send(Msg::CloudLoaded);
        });
    }

    fn login_cloud(&mut self) {
        let platform = self.cloud.platform.clone();
        let cookie = self.cloud.cookie_input.trim().to_string();
        if cookie.is_empty() {
            self.toast("请先粘贴 Cookie");
            return;
        }
        self.cloud.loading = true;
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
                    let _ = tx.send(Msg::Err(format!("登录失败：{e}")));
                }
            }
        });
    }

    fn logout_cloud(&mut self) {
        let platform = self.cloud.platform.clone();
        let acc = self.store.platform_mut(&platform);
        *acc = PlatformAccount::default();
        self.save_store();
        self.cloud.account = None;
        self.cloud.cookie_input.clear();
        self.cloud.liked.clear();
        self.cloud.playlists.clear();
        self.cloud.daily_songs.clear();
        self.cloud.daily_lists.clear();
        self.cloud.loaded = false;
        self.toast("已退出云端账号");
    }

    // ------------------------------------------------------------------ 播放

    fn play_list(&mut self, songs: Vec<Music>, start: usize) {
        if songs.is_empty() {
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
        self.lyric_lines.clear();
        self.lyric_current = 0;
        self.lyric_for = None;
        self.lyric_scroll_line = None;

        let quality = self.store.quality.clone();
        let qq_cookie = self.store.qq.cookie.clone();
        let kg_cookie = self.store.kugou.cookie.clone();
        let api = self.api.clone();
        let tx = self.tx.clone();
        let play_music = music.clone();
        self.rt.spawn(async move {
            let info = match api
                .play_info(&play_music, &quality, &qq_cookie, &kg_cookie)
                .await
            {
                Ok(info) => info,
                Err(e) => {
                    let _ = tx.send(Msg::Err(format!("获取播放地址失败：{e}")));
                    return;
                }
            };
            if info.url.trim().is_empty() {
                let _ = tx.send(Msg::Err("没有可用的播放地址".to_string()));
                return;
            }
            let path = audio_cache_path(&play_music, &info);
            if !path.exists() {
                if let Err(e) = api.download(&info.url, &path).await {
                    let _ = tx.send(Msg::Err(e));
                    return;
                }
            }
            let duration = if info.duration > 0 {
                info.duration as f64
            } else {
                play_music.duration as f64
            };
            let _ = tx.send(Msg::TrackReady {
                token,
                path,
                duration,
            });
        });

        let api = self.api.clone();
        let tx = self.tx.clone();
        let key = (music.source.clone(), music.id);
        self.rt.spawn(async move {
            if let Ok(text) = api.lyric(&music).await {
                let _ = tx.send(Msg::Lyric { key, text });
            }
        });
    }

    fn toggle_play(&mut self) {
        if self.player.index.is_none() {
            return;
        }
        let playing = self
            .player
            .status
            .lock()
            .map(|s| s.playing)
            .unwrap_or(false);
        let _ = self.player.audio_tx.send(AudioCmd::SetPaused(playing));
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
        if let Some(pos) = self
            .store
            .favorite_playlists
            .iter()
            .position(|p| p.id == playlist.id)
        {
            self.store.favorite_playlists.remove(pos);
            self.toast("已取消收藏歌单");
        } else {
            self.store.favorite_playlists.push(playlist.clone());
            self.toast("已收藏歌单");
        }
        self.save_store();
    }

    fn enqueue(&mut self, music: &Music) {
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
            Msg::Home { playlists, ranks } => {
                self.home_loading = false;
                self.home_playlists = playlists;
                self.home_ranks = ranks;
            }
            Msg::HomeFailed => {
                self.home_loading = false;
            }
            Msg::HomeCloudSongs(songs) => {
                self.home_cloud_songs = songs;
            }
            Msg::HomeCloudLists(lists) => {
                self.home_cloud_lists = lists;
            }
            Msg::Playlist {
                data,
                page,
                append,
            } => {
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
            Msg::Rank {
                data,
                page,
                append,
            } => {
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
            Msg::Search {
                data,
                page,
                append,
            } => {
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
            } => {
                if token != self.player.token {
                    return;
                }
                self.player.loading = false;
                let _ = self.player.audio_tx.send(AudioCmd::Load { path, duration });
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
                    .player
                    .current()
                    .map(|m| (m.source.clone(), m.id));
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
                self.toast(format!("已登录：{}", account.nickname));
                if self.cloud.platform == platform {
                    self.load_cloud_data();
                }
                if platform == "wy" {
                    self.load_home_cloud();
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
            Msg::Err(text) => {
                self.player.loading = false;
                self.last_error = Some(text.clone());
                self.toast(text);
            }
        }
    }

    // ------------------------------------------------------------------ 界面

    fn nav_panel(&mut self, ctx: &egui::Context) {
        egui::SidePanel::left("nav")
            .exact_width(196.0)
            .resizable(false)
            .show(ctx, |ui| {
                ui.add_space(18.0);
                ui.horizontal(|ui| {
                    ui.label(RichText::new("QY").size(26.0).strong().color(ACCENT));
                    ui.label(RichText::new("MUSIC").size(20.0).strong());
                });
                ui.label(
                    RichText::new("桌面版")
                        .size(11.0)
                        .color(ui.visuals().weak_text_color()),
                );
                ui.add_space(22.0);

                let items = [
                    (PageKind::Home, "发现音乐"),
                    (PageKind::Ranks, "排行榜"),
                    (PageKind::Search, "搜索"),
                    (PageKind::Favorites, "我的收藏"),
                    (PageKind::Cloud, "云端账号"),
                    (PageKind::Settings, "设置"),
                ];
                let width = ui.available_width();
                for (page, label) in items {
                    let selected = self.page == page
                        || (page == PageKind::Home
                            && (self.page == PageKind::PlaylistView
                                || self.page == PageKind::RankView));
                    let button = egui::Button::new(RichText::new(label).size(15.0))
                        .selected(selected)
                        .min_size(egui::vec2(width, 36.0));
                    if ui.add(button).clicked() {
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
                            _ => {}
                        }
                    }
                    ui.add_space(4.0);
                }

                ui.with_layout(Layout::bottom_up(Align::LEFT), |ui| {
                    ui.add_space(14.0);
                    ui.label(
                        RichText::new("v0.1.0 · Rust + egui")
                            .size(11.0)
                            .color(ui.visuals().weak_text_color()),
                    );
                    ui.label(
                        RichText::new("已移除手机端专属功能")
                            .size(11.0)
                            .color(ui.visuals().weak_text_color()),
                    );
                    ui.add_space(6.0);
                });
            });
    }

    fn central(&mut self, ctx: &egui::Context) {
        egui::CentralPanel::default().show(ctx, |ui| {
            if let Some(error) = self.last_error.clone() {
                ui.horizontal(|ui| {
                    ui.label(
                        RichText::new(format!("加载失败：{error}"))
                            .color(Color32::from_rgb(255, 120, 110))
                            .size(12.0),
                    );
                    if ui.small_button("关闭").clicked() {
                        self.last_error = None;
                    }
                });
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
        ui.add_space(6.0);
        ui.horizontal(|ui| {
            ui.heading("发现音乐");
            if ui.button("刷新").clicked() {
                self.load_home();
            }
            if self.home_loading {
                ui.spinner();
            }
        });
        ui.add_space(4.0);

        section_title(ui, "推荐歌单");
        if self.home_playlists.is_empty() {
            ui.label(RichText::new("暂无推荐歌单").color(ui.visuals().weak_text_color()));
        } else {
            let clicked = playlist_grid(ui, &mut self.textures, &self.home_playlists, 6);
            if let Some(index) = clicked {
                let id = self.home_playlists[index].id;
                self.open_playlist(id);
                return;
            }
        }

        if !self.home_cloud_songs.is_empty() {
            section_title(ui, "我的每日推荐");
            let songs = self.home_cloud_songs.clone();
            let favs = Api::favorite_keys(&self.store.favorite_songs);
            let current = self.player.current().map(|m| m.id);
            if let Some(action) = song_list(ui, &mut self.textures, &songs, current, &favs, true) {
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
            section_title(ui, "账号推荐歌单");
            let clicked = playlist_grid(ui, &mut self.textures, &self.home_cloud_lists, 6);
            if let Some(index) = clicked {
                let id = self.home_cloud_lists[index].id;
                self.open_playlist(id);
                return;
            }
        }

        section_title(ui, "排行榜");
        if self.home_ranks.is_empty() {
            ui.label(RichText::new("暂无排行榜").color(ui.visuals().weak_text_color()));
        } else {
            let clicked = rank_list(ui, &mut self.textures, &self.home_ranks);
            if let Some(index) = clicked {
                let rank = self.home_ranks[index].clone();
                self.open_rank(rank);
            }
        }
    }

    fn ranks_page(&mut self, ui: &mut egui::Ui) {
        ui.add_space(6.0);
        ui.horizontal(|ui| {
            ui.heading("排行榜");
            if ui.button("刷新").clicked() {
                self.load_home();
            }
            if self.home_loading {
                ui.spinner();
            }
        });
        ui.add_space(4.0);
        if self.home_ranks.is_empty() {
            ui.label(RichText::new("暂无数据").color(ui.visuals().weak_text_color()));
        } else {
            let clicked = rank_list(ui, &mut self.textures, &self.home_ranks);
            if let Some(index) = clicked {
                let rank = self.home_ranks[index].clone();
                self.open_rank(rank);
            }
        }
    }

    fn search_page(&mut self, ui: &mut egui::Ui) {
        ui.add_space(6.0);
        ui.heading("搜索");
        ui.add_space(4.0);
        ui.horizontal(|ui| {
            let response = ui.add(
                egui::TextEdit::singleline(&mut self.search_keyword)
                    .hint_text("输入歌名、歌手或专辑")
                    .desired_width(340.0),
            );
            let enter = response.lost_focus() && ui.input(|i| i.key_pressed(egui::Key::Enter));
            if ui.button("搜索").clicked() || enter {
                self.do_search(true);
            }
            ui.add_space(16.0);
            for (source, label) in [("wy", "网易云"), ("qq", "QQ音乐"), ("kg", "酷狗")] {
                if ui
                    .selectable_label(self.search_source == source, label)
                    .clicked()
                    && self.search_source != source
                {
                    self.search_source = source.to_string();
                    if !self.search_keyword.trim().is_empty() {
                        self.do_search(true);
                    }
                }
            }
        });
        ui.add_space(6.0);

        if self.search_loading {
            ui.spinner();
        }
        if self.search_results.is_empty() {
            ui.label(
                RichText::new("输入关键字后按 Enter 搜索")
                    .color(ui.visuals().weak_text_color()),
            );
            return;
        }
        ui.label(
            RichText::new(format!(
                "共 {} 首，已加载 {} 首",
                self.search_total,
                self.search_results.len()
            ))
            .size(12.0)
            .color(ui.visuals().weak_text_color()),
        );
        let songs = self.search_results.clone();
        let favs = Api::favorite_keys(&self.store.favorite_songs);
        let current = self.player.current().map(|m| m.id);
        if let Some(action) = song_list(ui, &mut self.textures, &songs, current, &favs, true) {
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
            ui.add_space(8.0);
            if ui.button("加载更多").clicked() {
                self.do_search(false);
            }
        }
    }

    fn favorites_page(&mut self, ui: &mut egui::Ui) {
        ui.add_space(6.0);
        ui.heading("我的收藏");
        ui.add_space(4.0);
        ui.horizontal(|ui| {
            if ui
                .selectable_label(self.fav_tab_songs, "歌曲")
                .clicked()
            {
                self.fav_tab_songs = true;
            }
            if ui
                .selectable_label(!self.fav_tab_songs, "歌单")
                .clicked()
            {
                self.fav_tab_songs = false;
            }
            if self.fav_tab_songs && !self.store.favorite_songs.is_empty() {
                if ui.button("播放全部").clicked() {
                    let songs = self.store.favorite_songs.clone();
                    self.play_list(songs, 0);
                }
            }
        });
        ui.add_space(6.0);

        if self.fav_tab_songs {
            if self.store.favorite_songs.is_empty() {
                ui.label(RichText::new("还没有收藏歌曲").color(ui.visuals().weak_text_color()));
                return;
            }
            let songs = self.store.favorite_songs.clone();
            let favs = Api::favorite_keys(&self.store.favorite_songs);
            let current = self.player.current().map(|m| m.id);
            if let Some(action) = song_list(ui, &mut self.textures, &songs, current, &favs, true) {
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
                ui.label(RichText::new("还没有收藏歌单").color(ui.visuals().weak_text_color()));
                return;
            }
            let playlists = self.store.favorite_playlists.clone();
            let clicked = playlist_grid(ui, &mut self.textures, &playlists, 6);
            if let Some(index) = clicked {
                let id = playlists[index].id;
                self.open_playlist(id);
            }
        }
    }

    fn cloud_page(&mut self, ui: &mut egui::Ui) {
        ui.add_space(6.0);
        ui.heading("云端账号");
        ui.label(
            RichText::new("桌面版使用 Cookie 登录，不包含扫码与手机端专属入口")
                .size(12.0)
                .color(ui.visuals().weak_text_color()),
        );
        ui.add_space(6.0);
        ui.horizontal(|ui| {
            for (platform, label) in [("wy", "网易云"), ("qq", "QQ音乐"), ("kg", "酷狗")] {
                if ui
                    .selectable_label(self.cloud.platform == platform, label)
                    .clicked()
                    && self.cloud.platform != platform
                {
                    self.select_cloud_platform(platform);
                }
            }
        });
        ui.add_space(8.0);

        let logged_in = self
            .store
            .platform(&self.cloud.platform)
            .logged_in();
        if !logged_in {
            Frame::new()
                .fill(ui.visuals().faint_bg_color)
                .corner_radius(egui::CornerRadius::same(8))
                .inner_margin(egui::Margin::same(12))
                .show(ui, |ui| {
                    ui.label("粘贴浏览器 Cookie：");
                    ui.add(
                        egui::TextEdit::multiline(&mut self.cloud.cookie_input)
                            .desired_rows(3)
                            .desired_width(f32::INFINITY),
                    );
                    ui.horizontal(|ui| {
                        if ui.button("登录").clicked() {
                            self.login_cloud();
                        }
                        if self.cloud.loading {
                            ui.spinner();
                        }
                    });
                });
            return;
        }

        ui.horizontal(|ui| {
            let nickname = self
                .cloud
                .account
                .as_ref()
                .map(|a| a.nickname.clone())
                .unwrap_or_default();
            ui.label(RichText::new(format!("已登录：{nickname}")).strong());
            if let Some(account) = self.cloud.account.as_ref() {
                ui.label(
                    RichText::new(format!("UID {}", account.user_id))
                        .size(12.0)
                        .color(ui.visuals().weak_text_color()),
                );
            }
            if ui.button("刷新").clicked() {
                self.cloud.loaded = false;
                self.load_cloud_data();
            }
            if ui.button("退出登录").clicked() {
                self.logout_cloud();
            }
        });
        if self.cloud.loading {
            ui.spinner();
        }
        ui.add_space(6.0);

        if !self.cloud.daily_songs.is_empty() && self.cloud.platform == "wy" {
            section_title(ui, "每日推荐");
            let songs = self.cloud.daily_songs.clone();
            let favs = Api::favorite_keys(&self.store.favorite_songs);
            let current = self.player.current().map(|m| m.id);
            if let Some(action) = song_list(ui, &mut self.textures, &songs, current, &favs, true) {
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
            section_title(ui, "我喜欢的音乐");
            let songs = self.cloud.liked.clone();
            let favs = Api::favorite_keys(&self.store.favorite_songs);
            let current = self.player.current().map(|m| m.id);
            if let Some(action) = song_list(ui, &mut self.textures, &songs, current, &favs, true) {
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
            section_title(ui, "我的歌单");
            let playlists = self.cloud.playlists.clone();
            if let Some(index) = playlist_grid(ui, &mut self.textures, &playlists, 6) {
                self.open_playlist(playlists[index].id);
                return;
            }
        }

        if !self.cloud.daily_lists.is_empty() && self.cloud.platform == "wy" {
            section_title(ui, "账号推荐歌单");
            let playlists = self.cloud.daily_lists.clone();
            if let Some(index) = playlist_grid(ui, &mut self.textures, &playlists, 6) {
                self.open_playlist(playlists[index].id);
            }
        }
    }

    fn settings_page(&mut self, ui: &mut egui::Ui) {
        ui.add_space(6.0);
        ui.heading("设置");
        ui.add_space(10.0);

        let mut source_changed = false;
        ui.horizontal(|ui| {
            ui.label("曲库来源");
            egui::ComboBox::from_id_salt("catalog_source")
                .selected_text(source_label(&self.store.catalog_source))
                .show_ui(ui, |ui| {
                    for (key, label) in [("wy", "网易云"), ("qq", "QQ音乐"), ("kg", "酷狗")] {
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
        if source_changed {
            self.api = Api::new(&self.store.catalog_source);
            self.home_playlists.clear();
            self.home_ranks.clear();
            self.home_loading = false;
            self.save_store();
            self.load_home();
        }

        ui.horizontal(|ui| {
            ui.label("播放音质");
            egui::ComboBox::from_id_salt("quality")
                .selected_text(quality_label(&self.store.quality))
                .show_ui(ui, |ui| {
                    ui.selectable_value(
                        &mut self.store.quality,
                        "320kmp3".to_string(),
                        "320k MP3",
                    );
                    ui.selectable_value(
                        &mut self.store.quality,
                        "2000kflac".to_string(),
                        "无损 FLAC",
                    );
                });
        });

        ui.horizontal(|ui| {
            ui.label("外观主题");
            let mut changed = false;
            egui::ComboBox::from_id_salt("theme")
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
                        .selectable_value(&mut self.store.theme, "light".to_string(), "浅色")
                        .changed();
                });
            if changed {
                self.theme_dirty = true;
                self.save_store();
            }
        });

        ui.add_space(14.0);
        ui.separator();
        ui.add_space(10.0);
        ui.label(RichText::new("缓存").strong());
        ui.label(
            RichText::new(audio_cache_dir().display().to_string())
                .size(12.0)
                .color(ui.visuals().weak_text_color()),
        );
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

        ui.add_space(14.0);
        ui.separator();
        ui.add_space(10.0);
        ui.label(RichText::new("关于").strong());
        ui.label("QY MUSIC 桌面版 v0.1.0（Rust + egui）");
        ui.label(
            RichText::new(
                "本版本仅保留桌面端能力：搜索、推荐、排行榜、歌单、播放队列、收藏、歌词与云端 Cookie 登录。",
            )
            .size(12.0)
            .color(ui.visuals().weak_text_color()),
        );
        ui.label(
            RichText::new("不包含手机端专属功能：扫码登录、后台播放服务、系统媒体通知、Shizuku / 超级岛、APK 更新。")
                .size(12.0)
                .color(ui.visuals().weak_text_color()),
        );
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

        ui.add_space(6.0);
        if ui.button("← 返回").clicked() {
            self.page = self.back_page;
            return;
        }
        ui.add_space(6.0);

        if let Some(meta) = meta.as_ref() {
            ui.horizontal(|ui| {
                cover_image(ui, &mut self.textures, meta.cover(), Vec2::splat(150.0), 10);
                ui.vertical(|ui| {
                    ui.label(RichText::new(&meta.name).size(24.0).strong());
                    ui.label(
                        RichText::new(format!(
                            "{} · {} 首 · 播放 {}",
                            if meta.uname.is_empty() {
                                "未知作者"
                            } else {
                                &meta.uname
                            },
                            meta.total,
                            format_count(meta.listencnt)
                        ))
                        .size(12.0)
                        .color(ui.visuals().weak_text_color()),
                    );
                    if !meta.desc.is_empty() {
                        ui.label(
                            RichText::new(ellipsize(&meta.desc, 110))
                                .size(12.0)
                                .color(ui.visuals().weak_text_color()),
                        );
                    }
                    ui.horizontal(|ui| {
                        if ui.button("播放全部").clicked() && !songs.is_empty() {
                            let songs = songs.clone();
                            self.play_list(songs, 0);
                        }
                        let favorite = self.store.is_favorite_playlist(meta.id);
                        let label = if favorite { "取消收藏歌单" } else { "收藏歌单" };
                        if ui.button(label).clicked() {
                            self.toggle_favorite_playlist(meta);
                        }
                        if loading {
                            ui.spinner();
                        }
                    });
                });
            });
            ui.add_space(10.0);
            ui.separator();
        }

        if songs.is_empty() {
            if loading {
                ui.spinner();
            } else {
                ui.label(RichText::new("暂无歌曲").color(ui.visuals().weak_text_color()));
            }
            return;
        }

        egui::ScrollArea::vertical()
            .auto_shrink([false, false])
            .show(ui, |ui| {
                let favs = Api::favorite_keys(&self.store.favorite_songs);
                let current = self.player.current().map(|m| m.id);
                if let Some(action) =
                    song_list(ui, &mut self.textures, &songs, current, &favs, true)
                {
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
                    ui.add_space(8.0);
                    if loading {
                        ui.spinner();
                    } else if ui.button("加载更多").clicked() {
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

        ui.add_space(6.0);
        if ui.button("← 返回").clicked() {
            self.page = self.back_page;
            return;
        }
        ui.add_space(6.0);

        if let Some(meta) = meta.as_ref() {
            ui.horizontal(|ui| {
                cover_image(ui, &mut self.textures, meta.cover(), Vec2::splat(130.0), 10);
                ui.vertical(|ui| {
                    ui.label(RichText::new(&meta.name).size(24.0).strong());
                    ui.label(
                        RichText::new(format!("{} · {}", meta.leader, meta.publish()))
                            .size(12.0)
                            .color(ui.visuals().weak_text_color()),
                    );
                    if ui.button("播放全部").clicked() && !songs.is_empty() {
                        let songs = songs.clone();
                        self.play_list(songs, 0);
                    }
                    if loading {
                        ui.spinner();
                    }
                });
            });
            ui.add_space(10.0);
            ui.separator();
        }

        if songs.is_empty() {
            if loading {
                ui.spinner();
            } else {
                ui.label(RichText::new("暂无歌曲").color(ui.visuals().weak_text_color()));
            }
            return;
        }

        egui::ScrollArea::vertical()
            .auto_shrink([false, false])
            .show(ui, |ui| {
                let favs = Api::favorite_keys(&self.store.favorite_songs);
                let current = self.player.current().map(|m| m.id);
                if let Some(action) =
                    song_list(ui, &mut self.textures, &songs, current, &favs, true)
                {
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
                    ui.add_space(8.0);
                    if loading {
                        ui.spinner();
                    } else if ui.button("加载更多").clicked() {
                        self.request_rank_page(rank_id, page + 1, true);
                    }
                }
            });
    }

    fn player_panel(&mut self, ctx: &egui::Context) {
        let panel_fill = ctx.style().visuals.panel_fill;
        egui::TopBottomPanel::bottom("player")
            .exact_height(94.0)
            .frame(
                Frame::new()
                    .fill(panel_fill)
                    .inner_margin(egui::Margin::symmetric(16, 10))
                    .stroke(Stroke::new(
                        1.0_f32,
                        ctx.style().visuals.widgets.noninteractive.bg_stroke.color,
                    )),
            )
            .show(ctx, |ui| {
                let (position, duration, playing) = {
                    let status = self.player.status.lock().unwrap();
                    (status.position, status.duration, status.playing)
                };
                let music = self.player.current().cloned();
                ui.horizontal_centered(|ui| {
                    if let Some(music) = music.as_ref() {
                        cover_image(
                            ui,
                            &mut self.textures,
                            music.cover(),
                            Vec2::splat(58.0),
                            8,
                        );
                        ui.add_space(8.0);
                        ui.vertical(|ui| {
                            ui.set_width(190.0);
                            ui.label(RichText::new(ellipsize(music.title(), 18)).size(14.0).strong());
                            ui.label(
                                RichText::new(ellipsize(&music.artist, 22))
                                    .size(12.0)
                                    .color(ui.visuals().weak_text_color()),
                            );
                        });
                    } else {
                        ui.allocate_space(egui::vec2(58.0, 58.0));
                        ui.add_space(8.0);
                        ui.vertical(|ui| {
                            ui.set_width(190.0);
                            ui.label(RichText::new("未在播放").size(14.0).strong());
                            ui.label(
                                RichText::new("从歌单或搜索中选择歌曲")
                                    .size(12.0)
                                    .color(ui.visuals().weak_text_color()),
                            );
                        });
                    }

                    ui.add_space(10.0);
                    let prev = ui.add_sized([62.0, 30.0], egui::Button::new("上一首"));
                    let play = ui.add_sized(
                        [66.0, 30.0],
                        egui::Button::new(if playing { "暂停" } else { "播放" }),
                    );
                    let next = ui.add_sized([62.0, 30.0], egui::Button::new("下一首"));
                    if prev.clicked() {
                        self.prev_track();
                    }
                    if play.clicked() {
                        self.toggle_play();
                    }
                    if next.clicked() {
                        self.next_track();
                    }

                    ui.add_space(10.0);
                    let total_duration = if duration > 0.0 {
                        duration
                    } else {
                        music.as_ref().map(|m| m.duration as f64).unwrap_or(0.0)
                    };
                    ui.label(
                        RichText::new(fmt_time(if let Some(preview) = self.player.seek_preview {
                            preview
                        } else {
                            position
                        }))
                        .size(12.0)
                        .monospace(),
                    );
                    let slider_width = (ui.available_width() - 300.0).clamp(120.0, 380.0);
                    let mut value = self.player.seek_preview.unwrap_or(position);
                    let progress = ui.add_sized(
                        [slider_width, 18.0],
                        egui::Slider::new(&mut value, 0.0..=total_duration.max(0.1))
                            .show_value(false),
                    );
                    if progress.dragged() {
                        self.player.seek_preview = Some(value);
                    }
                    if progress.drag_stopped() || progress.clicked() {
                        let target = self.player.seek_preview.take().unwrap_or(value);
                        self.seek_to(target);
                    }
                    ui.label(RichText::new(fmt_time(total_duration)).size(12.0).monospace());

                    ui.add_space(8.0);
                    ui.label(RichText::new("音量").size(12.0));
                    let mut volume = self.player.volume;
                    let volume_resp = ui.add_sized(
                        [86.0, 18.0],
                        egui::Slider::new(&mut volume, 0.0..=1.0).show_value(false),
                    );
                    if volume_resp.changed() {
                        self.player.volume = volume;
                        let _ = self.player.audio_tx.send(AudioCmd::SetVolume(volume));
                    }
                    if volume_resp.drag_stopped() || volume_resp.clicked() {
                        self.store.volume = self.player.volume;
                        self.save_store();
                    }

                    ui.add_space(6.0);
                    let queue_label = if self.queue_open { "收起队列" } else { "队列" };
                    if ui.button(queue_label).clicked() {
                        self.queue_open = !self.queue_open;
                    }
                    let lyric_label = if self.lyrics_open { "收起歌词" } else { "歌词" };
                    if ui.button(lyric_label).clicked() {
                        self.lyrics_open = !self.lyrics_open;
                    }
                    if let Some(music) = music.as_ref() {
                        let favorite = self.store.is_favorite(music);
                        let label = if favorite { "已收藏" } else { "收藏" };
                        if ui.button(label).clicked() {
                            self.toggle_favorite(music);
                        }
                    }
                    if self.player.loading {
                        ui.spinner();
                    }
                });
            });
    }

    fn queue_panel(&mut self, ctx: &egui::Context) {
        egui::SidePanel::right("queue")
            .default_width(320.0)
            .resizable(true)
            .show(ctx, |ui| {
                ui.add_space(8.0);
                ui.horizontal(|ui| {
                    ui.heading("播放队列");
                    if ui.button("清空").clicked() {
                        self.player.queue.clear();
                        self.player.index = None;
                        let _ = self.player.audio_tx.send(AudioCmd::Stop);
                    }
                });
                ui.separator();
                let songs = self.player.queue.clone();
                let current = self.player.index;
                let mut jump = None;
                egui::ScrollArea::vertical()
                    .auto_shrink([false, false])
                    .show(ui, |ui| {
                        for (index, song) in songs.iter().enumerate() {
                            let label = format!(
                                "{}. {} - {}",
                                index + 1,
                                song.title(),
                                song.artist
                            );
                            if ui
                                .selectable_label(current == Some(index), label)
                                .clicked()
                            {
                                jump = Some(index);
                            }
                        }
                    });
                if let Some(index) = jump {
                    self.play_at(index);
                }
            });
    }

    fn lyrics_panel(&mut self, ctx: &egui::Context) {
        egui::SidePanel::right("lyrics")
            .default_width(360.0)
            .resizable(true)
            .show(ctx, |ui| {
                ui.add_space(8.0);
                ui.heading("歌词");
                ui.separator();
                if self.lyric_lines.is_empty() {
                    ui.label(
                        RichText::new("暂无歌词")
                            .color(ui.visuals().weak_text_color()),
                    );
                    return;
                }
                let position = self
                    .player
                    .status
                    .lock()
                    .map(|s| s.position)
                    .unwrap_or(0.0);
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
                        for index in 0..lines {
                            let line = &self.lyric_lines[index];
                            let is_current = index == current;
                            let text = RichText::new(line.text.clone()).size(if is_current {
                                17.0
                            } else {
                                14.0
                            });
                            let text = if is_current {
                                text.color(ACCENT).strong()
                            } else {
                                text.color(ui.visuals().weak_text_color())
                            };
                            let response = ui.add(egui::Label::new(text).sense(Sense::click()));
                            if is_current
                                && self.lyric_scroll_line != Some(current)
                                && !scrolled
                            {
                                response.scroll_to_me(Some(Align::Center));
                                scrolled = true;
                            }
                            if response.clicked() {
                                clicked_at = Some(line.t);
                            }
                        }
                    });
                if scrolled {
                    self.lyric_scroll_line = Some(current);
                }
                if let Some(t) = clicked_at {
                    self.seek_to(t);
                }
            });
    }

    fn toast_ui(&mut self, ctx: &egui::Context) {
        let Some((text, at)) = self.toast.clone() else {
            return;
        };
        if at.elapsed() > Duration::from_secs(3) {
            self.toast = None;
            return;
        }
        egui::Area::new(egui::Id::new("toast"))
            .anchor(Align2::CENTER_BOTTOM, egui::vec2(0.0, -110.0))
            .order(egui::Order::Foreground)
            .show(ctx, |ui| {
                Frame::new()
                    .fill(Color32::from_black_alpha(225))
                    .corner_radius(egui::CornerRadius::same(8))
                    .inner_margin(egui::Margin::symmetric(18, 10))
                    .show(ui, |ui| {
                        ui.label(RichText::new(text).color(Color32::WHITE).size(13.0));
                    });
            });
    }
}

impl eframe::App for App {
    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        self.apply_theme(ctx);

        while let Ok(msg) = self.rx.try_recv() {
            self.handle_msg(ctx, msg);
        }

        let (ended, error) = {
            let mut status = self.player.status.lock().unwrap();
            (
                std::mem::take(&mut status.ended),
                status.error.take(),
            )
        };
        if let Some(error) = error {
            self.toast(error);
        }
        if ended {
            self.next_track();
        }

        // 先铺满全宽的底部播放器，再放右侧队列/歌词面板，
        // 避免面板挤压底栏导致「队列 / 歌词 / 收藏」按钮被裁掉。
        self.nav_panel(ctx);
        self.player_panel(ctx);
        if self.queue_open {
            self.queue_panel(ctx);
        }
        if self.lyrics_open {
            self.lyrics_panel(ctx);
        }
        self.central(ctx);
        self.toast_ui(ctx);

        ctx.request_repaint_after(Duration::from_millis(200));
    }
}

// ---------------------------------------------------------------------- 辅助函数

fn setup_fonts(ctx: &egui::Context) {
    let mut fonts = egui::FontDefinitions::default();
    // Windows 自带黑体，避免中文显示为方块
    for path in [
        "C:\\Windows\\Fonts\\simhei.ttf",
        "C:\\Windows\\Fonts\\msyh.ttc",
    ] {
        if let Ok(bytes) = std::fs::read(path) {
            fonts.font_data.insert(
                "cjk".to_string(),
                Arc::new(egui::FontData::from_owned(bytes)),
            );
            if let Some(family) = fonts.families.get_mut(&egui::FontFamily::Proportional) {
                family.insert(0, "cjk".to_string());
            }
            if let Some(family) = fonts.families.get_mut(&egui::FontFamily::Monospace) {
                family.push("cjk".to_string());
            }
            break;
        }
    }
    ctx.set_fonts(fonts);
}

fn section_title(ui: &mut egui::Ui, title: &str) {
    ui.add_space(16.0);
    ui.label(RichText::new(title).size(18.0).strong());
    ui.add_space(6.0);
}

fn source_label(source: &str) -> &'static str {
    match source {
        "qq" => "QQ音乐",
        "kg" => "酷狗",
        _ => "网易云",
    }
}

fn quality_label(quality: &str) -> &'static str {
    match quality {
        "2000kflac" => "无损 FLAC",
        _ => "320k MP3",
    }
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

fn cover_placeholder_fill(ui: &egui::Ui) -> Color32 {
    ui.visuals().extreme_bg_color
}

fn cover_image(
    ui: &mut egui::Ui,
    textures: &mut TextureCache,
    url: &str,
    size: Vec2,
    corner: u8,
) {
    let (rect, _) = ui.allocate_exact_size(size, Sense::hover());
    let rounding = egui::CornerRadius::same(corner);
    let painter = ui.painter();
    painter.rect_filled(rect, rounding, cover_placeholder_fill(ui));
    if let Some(texture) = textures.get(ui.ctx(), url) {
        painter.image(
            texture.id(),
            rect,
            egui::Rect::from_min_max(egui::pos2(0.0, 0.0), egui::pos2(1.0, 1.0)),
            Color32::WHITE,
        );
    } else {
        painter.text(
            rect.center(),
            Align2::CENTER_CENTER,
            "QY",
            FontId::proportional(13.0),
            ui.visuals().weak_text_color(),
        );
    }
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
    let spacing = 14.0;
    let available = ui.available_width();
    let target = 168.0;
    let cols = (((available + spacing) / (target + spacing)).floor() as usize)
        .clamp(2, max_cols.max(2));
    let card_width = ((available - spacing * (cols - 1) as f32) / cols as f32).max(90.0);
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
    let cover_size = width;
    let height = cover_size + 50.0;
    let (rect, response) =
        ui.allocate_exact_size(egui::vec2(width, height), Sense::click());
    let cover_rect =
        egui::Rect::from_min_size(rect.min, egui::vec2(cover_size, cover_size));
    let rounding = egui::CornerRadius::same(8);
    let painter = ui.painter();
    painter.rect_filled(cover_rect, rounding, cover_placeholder_fill(ui));
    if let Some(texture) = textures.get(ui.ctx(), playlist.cover()) {
        painter.image(
            texture.id(),
            cover_rect,
            egui::Rect::from_min_max(egui::pos2(0.0, 0.0), egui::pos2(1.0, 1.0)),
            Color32::WHITE,
        );
    } else {
        painter.text(
            cover_rect.center(),
            Align2::CENTER_CENTER,
            "QY",
            FontId::proportional(16.0),
            ui.visuals().weak_text_color(),
        );
    }
    if response.hovered() {
        painter.rect_filled(cover_rect, rounding, Color32::from_black_alpha(55));
    }
    let max_chars = (width / 14.0).max(6.0) as usize;
    painter.text(
        egui::pos2(rect.left(), cover_rect.bottom() + 6.0),
        Align2::LEFT_TOP,
        ellipsize(&playlist.name, max_chars),
        FontId::proportional(14.0),
        ui.visuals().text_color(),
    );
    let sub = if playlist.total > 0 {
        format!("{} 首", playlist.total)
    } else {
        format!("{} 播放", format_count(playlist.listencnt))
    };
    painter.text(
        egui::pos2(rect.left(), cover_rect.bottom() + 28.0),
        Align2::LEFT_TOP,
        sub,
        FontId::proportional(11.0),
        ui.visuals().weak_text_color(),
    );
    response.clicked()
}

fn rank_list(
    ui: &mut egui::Ui,
    textures: &mut TextureCache,
    ranks: &[MusicRank],
) -> Option<usize> {
    let mut clicked = None;
    for (index, rank) in ranks.iter().enumerate() {
        let height = 104.0;
        let (rect, response) =
            ui.allocate_exact_size(egui::vec2(ui.available_width(), height), Sense::click());
        let painter = ui.painter();
        if response.hovered() {
            painter.rect_filled(rect, egui::CornerRadius::same(8), ui.visuals().faint_bg_color);
        }
        let cover_rect = egui::Rect::from_min_size(
            egui::pos2(rect.left() + 8.0, rect.center().y - 42.0),
            Vec2::splat(84.0),
        );
        painter.rect_filled(
            cover_rect,
            egui::CornerRadius::same(6),
            cover_placeholder_fill(ui),
        );
        if let Some(texture) = textures.get(ui.ctx(), rank.cover()) {
            painter.image(
                texture.id(),
                cover_rect,
                egui::Rect::from_min_max(egui::pos2(0.0, 0.0), egui::pos2(1.0, 1.0)),
                Color32::WHITE,
            );
        }
        let text_x = cover_rect.right() + 14.0;
        painter.text(
            egui::pos2(text_x, rect.top() + 14.0),
            Align2::LEFT_TOP,
            ellipsize(&rank.name, 28),
            FontId::proportional(16.0),
            ui.visuals().text_color(),
        );
        painter.text(
            egui::pos2(text_x, rect.top() + 40.0),
            Align2::LEFT_TOP,
            format!("{} · {} 首", rank.leader, rank.num),
            FontId::proportional(12.0),
            ui.visuals().weak_text_color(),
        );
        let preview = rank
            .music_list
            .iter()
            .take(2)
            .map(|m| format!("{} - {}", m.name, m.artist))
            .collect::<Vec<_>>()
            .join("  /  ");
        if !preview.is_empty() {
            let width_chars = ((rect.width() - 140.0) / 12.0).max(10.0) as usize;
            painter.text(
                egui::pos2(text_x, rect.top() + 66.0),
                Align2::LEFT_TOP,
                ellipsize(&preview, width_chars),
                FontId::proportional(11.0),
                ui.visuals().weak_text_color(),
            );
        }
        if response.clicked() {
            clicked = Some(index);
        }
        ui.add_space(4.0);
    }
    clicked
}

fn song_list(
    ui: &mut egui::Ui,
    textures: &mut TextureCache,
    songs: &[Music],
    current: Option<i64>,
    favorites: &HashSet<(String, i64)>,
    show_index: bool,
) -> Option<SongAction> {
    let mut action = None;
    let row_height = 52.0;
    for (index, song) in songs.iter().enumerate() {
        let (rect, response) =
            ui.allocate_exact_size(egui::vec2(ui.available_width(), row_height), Sense::click());
        let is_current = current == Some(song.id);
        // Painter 是句柄，克隆后可以在同一行里继续创建子按钮的交互区域
        let painter = ui.painter().clone();
        if response.hovered() || is_current {
            let fill = if is_current {
                ui.visuals().selection.bg_fill.gamma_multiply(0.35)
            } else {
                ui.visuals().faint_bg_color
            };
            painter.rect_filled(rect, egui::CornerRadius::same(8), fill);
        }

        let mut text_x = rect.left() + 10.0;
        if show_index {
            painter.text(
                egui::pos2(rect.left() + 12.0, rect.center().y),
                Align2::LEFT_CENTER,
                format!("{:02}", index + 1),
                FontId::monospace(12.0),
                ui.visuals().weak_text_color(),
            );
            text_x = rect.left() + 42.0;
        }

        let thumb_rect = egui::Rect::from_min_size(
            egui::pos2(text_x, rect.center().y - 18.0),
            Vec2::splat(36.0),
        );
        painter.rect_filled(
            thumb_rect,
            egui::CornerRadius::same(5),
            cover_placeholder_fill(ui),
        );
        if let Some(texture) = textures.get(ui.ctx(), song.cover()) {
            painter.image(
                texture.id(),
                thumb_rect,
                egui::Rect::from_min_max(egui::pos2(0.0, 0.0), egui::pos2(1.0, 1.0)),
                Color32::WHITE,
            );
        }
        text_x = thumb_rect.right() + 10.0;

        let reserved = 168.0;
        let text_width = (rect.right() - reserved - text_x).max(60.0);
        let title_chars = (text_width / 14.0).max(8.0) as usize;
        painter.text(
            egui::pos2(text_x, rect.center().y - 9.0),
            Align2::LEFT_CENTER,
            ellipsize(song.title(), title_chars),
            FontId::proportional(14.0),
            ui.visuals().text_color(),
        );
        let artist_chars = (text_width / 12.0).max(10.0) as usize;
        painter.text(
            egui::pos2(text_x, rect.center().y + 10.0),
            Align2::LEFT_CENTER,
            ellipsize(&song.artist, artist_chars),
            FontId::proportional(11.0),
            ui.visuals().weak_text_color(),
        );

        painter.text(
            egui::pos2(rect.right() - 104.0, rect.center().y),
            Align2::RIGHT_CENTER,
            fmt_time(song.duration as f64),
            FontId::monospace(11.0),
            ui.visuals().weak_text_color(),
        );

        let is_favorite = favorites.contains(&(song.source.clone(), song.id));
        let favorite_rect = egui::Rect::from_center_size(
            egui::pos2(rect.right() - 62.0, rect.center().y),
            Vec2::splat(26.0),
        );
        let favorite_response =
            ui.interact(favorite_rect, ui.id().with(("fav", index)), Sense::click());
        painter.text(
            favorite_rect.center(),
            Align2::CENTER_CENTER,
            if is_favorite { "♥" } else { "♡" },
            FontId::proportional(15.0),
            if is_favorite {
                ACCENT
            } else {
                ui.visuals().weak_text_color()
            },
        );

        let add_rect = egui::Rect::from_center_size(
            egui::pos2(rect.right() - 26.0, rect.center().y),
            Vec2::splat(26.0),
        );
        let add_response = ui.interact(add_rect, ui.id().with(("add", index)), Sense::click());
        painter.text(
            add_rect.center(),
            Align2::CENTER_CENTER,
            "+",
            FontId::proportional(17.0),
            ui.visuals().weak_text_color(),
        );

        if favorite_response.clicked() {
            action = Some(SongAction::Favorite(index));
        } else if add_response.clicked() {
            action = Some(SongAction::Queue(index));
        } else if response.clicked() {
            action = Some(SongAction::Play(index));
        }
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

fn main() -> eframe::Result<()> {
    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default()
            .with_inner_size([1280.0, 840.0])
            .with_min_inner_size([1000.0, 660.0])
            .with_title("QY MUSIC 桌面版"),
        ..Default::default()
    };
    eframe::run_native(
        "QY MUSIC 桌面版",
        options,
        Box::new(|cc| Ok(Box::new(App::new(cc)) as Box<dyn eframe::App>)),
    )
}
