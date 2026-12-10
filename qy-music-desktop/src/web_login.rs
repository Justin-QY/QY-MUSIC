//! 桌面端网页登录窗口。
//!
//! 使用系统 WebView2 打开平台官网，登录成功后从 CookieManager 读取
//! 完整 Cookie（包含 HttpOnly），再交给主界面调用服务端换取账号信息。
//! 全程在本地完成，Cookie 不会经过额外服务器。

use std::collections::HashSet;
use std::io::{BufRead, Read, Write};
use std::path::PathBuf;
use std::sync::mpsc::{channel, Receiver, Sender, TryRecvError};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use base64::Engine as _;

use winit::application::ApplicationHandler;
use winit::dpi::LogicalSize;
use winit::event::WindowEvent;
use winit::event_loop::{ActiveEventLoop, ControlFlow, EventLoop};
use winit::window::{Window, WindowId};
use wry::{WebContext, WebView, WebViewBuilder};

const DESKTOP_UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 \
(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

#[derive(Debug)]
pub enum Event {
    /// 登录成功，抓到了一段可用的 Cookie。
    Cookie { platform: String, cookie: String },
    /// 用户关闭了登录窗口。
    Closed,
    /// 窗口或 WebView2 创建失败。
    Failed { error: String },
}

struct LoginConfig {
    url: &'static str,
    cookie_urls: &'static [&'static str],
    keys: &'static [&'static str],
    title: &'static str,
}

fn config_for(platform: &str) -> LoginConfig {
    match platform {
        "qq" => LoginConfig {
            url: "https://y.qq.com/",
            cookie_urls: &[
                "https://y.qq.com/",
                "https://u.y.qq.com/",
                "https://c.y.qq.com/",
                "https://graph.qq.com/",
                "https://ssl.ptlogin2.qq.com/",
            ],
            keys: &["qqmusic_key=", "qm_keyst="],
            title: "登录 QQ 音乐",
        },
        "kg" => LoginConfig {
            url: "https://www.kugou.com/",
            cookie_urls: &[
                "https://www.kugou.com/",
                "https://m.kugou.com/",
                "https://login-user.kugou.com/",
            ],
            // 未登录时也会下发 userid=0，需要额外校验 uid > 0
            keys: &["userid="],
            title: "登录酷狗概念版",
        },
        "qs" => LoginConfig {
            url: "https://music.douyin.com/",
            cookie_urls: &["https://music.douyin.com/", "https://api.qishui.com/"],
            keys: &["sessionid=", "sessionid_ss=", "sid_tt=", "sid_guard="],
            title: "登录汽水音乐",
        },
        _ => LoginConfig {
            url: "https://music.163.com/#/login",
            cookie_urls: &["https://music.163.com/"],
            keys: &["MUSIC_U="],
            title: "登录网易云音乐",
        },
    }
}

fn cookie_value<'a>(cookie: &'a str, name: &str) -> Option<&'a str> {
    cookie.split(';').find_map(|part| {
        let part = part.trim();
        let (key, value) = part.split_once('=')?;
        if key == name {
            Some(value)
        } else {
            None
        }
    })
}

fn matches_cookie(platform: &str, cookie: &str, keys: &[&str]) -> bool {
    let mut matched = false;
    for key in keys {
        let name = key.trim_end_matches('=');
        if cookie_value(cookie, name).is_some_and(|v| !v.trim().is_empty()) {
            matched = true;
            break;
        }
    }
    if !matched {
        return false;
    }
    if platform == "kg" {
        let uid = cookie_value(cookie, "userid")
            .and_then(|v| v.trim().parse::<i64>().ok())
            .unwrap_or(0);
        return uid > 0;
    }
    true
}

fn read_cookies(webview: &WebView, config: &LoginConfig) -> String {
    let mut seen: HashSet<String> = HashSet::new();
    let mut parts: Vec<String> = Vec::new();
    for url in config.cookie_urls {
        let Ok(cookies) = webview.cookies_for_url(url) else {
            continue;
        };
        for cookie in cookies {
            let name = cookie.name().to_string();
            if seen.insert(name.clone()) {
                parts.push(format!("{name}={}", cookie.value()));
            }
        }
    }
    parts.join("; ")
}

/// 清理一小时前的登录临时目录（异常退出时可能残留）。
fn clean_stale_dirs() {
    let Ok(entries) = std::fs::read_dir(std::env::temp_dir()) else {
        return;
    };
    for entry in entries.flatten() {
        let name = entry.file_name();
        let Some(name) = name.to_str() else { continue };
        if !name.starts_with("qymusic-web-login-") {
            continue;
        }
        let stale = entry
            .metadata()
            .and_then(|meta| meta.modified())
            .ok()
            .and_then(|modified| SystemTime::now().duration_since(modified).ok())
            .is_some_and(|age| age >= Duration::from_secs(3600));
        if stale {
            let _ = std::fs::remove_dir_all(entry.path());
        }
    }
}

fn unique_data_dir(platform: &str) -> PathBuf {
    let stamp = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0);
    std::env::temp_dir().join(format!(
        "qymusic-web-login-{platform}-{}-{stamp}",
        std::process::id()
    ))
}

struct LoginWindow {
    platform: String,
    config: LoginConfig,
    tx: Sender<Event>,
    close_rx: Receiver<()>,
    webview: Option<WebView>,
    window: Option<Window>,
    context: Option<WebContext>,
    data_dir: PathBuf,
    last_check: Instant,
    last_cookie: String,
    finished: bool,
    closed_sent: bool,
}

impl LoginWindow {
    fn send_cookie(&mut self, cookie: String) {
        if cookie == self.last_cookie {
            return;
        }
        self.last_cookie = cookie.clone();
        let _ = self.tx.send(Event::Cookie {
            platform: self.platform.clone(),
            cookie,
        });
    }

    fn close(&mut self, event_loop: &ActiveEventLoop) {
        if !self.closed_sent {
            self.closed_sent = true;
            let _ = self.tx.send(Event::Closed);
        }
        // 在事件循环仍运转时先释放 WebView：若留到 exiting() 再析构，
        // WebView2 的关闭回调会因为消息循环已停止而卡死。
        self.webview = None;
        self.window = None;
        self.context = None;
        event_loop.exit();
    }
}

impl ApplicationHandler for LoginWindow {
    fn resumed(&mut self, event_loop: &ActiveEventLoop) {
        if self.window.is_some() {
            return;
        }
        let attributes = Window::default_attributes()
            .with_title(self.config.title)
            .with_inner_size(LogicalSize::new(1000.0, 760.0))
            .with_min_inner_size(LogicalSize::new(720.0, 560.0));
        let window = match event_loop.create_window(attributes) {
            Ok(window) => window,
            Err(error) => {
                let _ = self.tx.send(Event::Failed {
                    error: format!("创建登录窗口失败：{error}"),
                });
                self.finished = true;
                event_loop.exit();
                return;
            }
        };

        let mut context = WebContext::new(Some(self.data_dir.clone()));
        let builder = WebViewBuilder::new_with_web_context(&mut context)
            .with_url(self.config.url)
            .with_user_agent(DESKTOP_UA)
            .with_devtools(cfg!(debug_assertions));
        match builder.build(&window) {
            Ok(webview) => {
                self.webview = Some(webview);
                self.context = Some(context);
                self.window = Some(window);
            }
            Err(error) => {
                let _ = self.tx.send(Event::Failed {
                    error: format!("WebView2 初始化失败：{error}"),
                });
                self.finished = true;
                event_loop.exit();
            }
        }
    }

    fn window_event(
        &mut self,
        event_loop: &ActiveEventLoop,
        _window_id: WindowId,
        event: WindowEvent,
    ) {
        if matches!(event, WindowEvent::CloseRequested) {
            self.close(event_loop);
        }
    }

    fn about_to_wait(&mut self, event_loop: &ActiveEventLoop) {
        if self.finished {
            event_loop.exit();
            return;
        }

        match self.close_rx.try_recv() {
            Ok(()) | Err(TryRecvError::Disconnected) => {
                self.close(event_loop);
                return;
            }
            Err(TryRecvError::Empty) => {}
        }

        if self.last_check.elapsed() >= Duration::from_millis(600) {
            self.last_check = Instant::now();
            if let Some(webview) = self.webview.as_ref() {
                if !self.config.keys.is_empty() {
                    let cookie = read_cookies(webview, &self.config);
                    if !cookie.is_empty()
                        && matches_cookie(&self.platform, &cookie, self.config.keys)
                    {
                        self.send_cookie(cookie);
                    }
                }
            }
        }

        event_loop.set_control_flow(ControlFlow::WaitUntil(
            Instant::now() + Duration::from_millis(500),
        ));
    }

    fn exiting(&mut self, _event_loop: &ActiveEventLoop) {
        // 先销毁 WebView，再删除本次登录使用的临时浏览器数据。
        self.webview = None;
        self.window = None;
        self.context = None;
        // WebView2 的子进程退出需要一点时间，稍等后再删临时数据目录。
        for _ in 0..5 {
            if std::fs::remove_dir_all(&self.data_dir).is_ok() || !self.data_dir.exists() {
                break;
            }
            std::thread::sleep(Duration::from_millis(200));
        }
    }
}

/// 启动一个独立的网页登录窗口，返回事件接收端和关闭信号发送端。
///
/// winit 在 Windows 上每个进程只允许创建一次事件循环，而主界面的 eframe
/// 已经占用了它。因此登录窗口放在当前 exe 的子进程（`--web-login`）里运行，
/// 子进程把结果按行写入 stdout 回传给主进程。
pub fn start(platform: &str) -> (Receiver<Event>, Sender<()>) {
    let (tx, rx) = channel();
    let (close_tx, close_rx) = channel();
    let platform = platform.to_string();
    std::thread::Builder::new()
        .name("qy-web-login".to_string())
        .spawn(move || {
            let exe = match std::env::current_exe() {
                Ok(exe) => exe,
                Err(error) => {
                    let _ = tx.send(Event::Failed {
                        error: format!("定位程序路径失败：{error}"),
                    });
                    return;
                }
            };
            let mut command = std::process::Command::new(exe);
            command
                .arg("--web-login")
                .arg(&platform)
                // 保留 stdin 管道：主进程退出时管道关闭，子进程随后自动退出。
                .stdin(std::process::Stdio::piped())
                .stdout(std::process::Stdio::piped())
                .stderr(std::process::Stdio::null());
            #[cfg(windows)]
            {
                use std::os::windows::process::CommandExt;
                const CREATE_NO_WINDOW: u32 = 0x0800_0000;
                command.creation_flags(CREATE_NO_WINDOW);
            }
            let mut child = match command.spawn() {
                Ok(child) => child,
                Err(error) => {
                    let _ = tx.send(Event::Failed {
                        error: format!("启动登录窗口失败：{error}"),
                    });
                    return;
                }
            };
            let stdout = child.stdout.take();
            let child = Arc::new(Mutex::new(child));
            // 主界面点击关闭时结束子进程
            let child_for_close = child.clone();
            std::thread::spawn(move || {
                let _ = close_rx.recv();
                if let Ok(mut child) = child_for_close.lock() {
                    let _ = child.kill();
                }
            });

            if let Some(stdout) = stdout {
                let reader = std::io::BufReader::new(stdout);
                for line in reader.lines() {
                    let Ok(line) = line else { break };
                    if let Some(payload) = line.strip_prefix("COOKIE ") {
                        if let Ok(bytes) =
                            base64::engine::general_purpose::STANDARD.decode(payload.trim())
                        {
                            if let Ok(cookie) = String::from_utf8(bytes) {
                                if tx
                                    .send(Event::Cookie {
                                        platform: platform.clone(),
                                        cookie,
                                    })
                                    .is_err()
                                {
                                    break;
                                }
                            }
                        }
                    } else if line == "CLOSED" {
                        let _ = tx.send(Event::Closed);
                        break;
                    } else if let Some(error) = line.strip_prefix("FAILED ") {
                        let _ = tx.send(Event::Failed {
                            error: error.to_string(),
                        });
                        break;
                    }
                }
            }
            if let Ok(mut child) = child.lock() {
                let _ = child.wait();
            };
        })
        .ok();
    (rx, close_tx)
}

/// 子进程入口：真正创建网页登录窗口，把结果写到 stdout。
pub fn run_child(platform: &str) -> ! {
    let (tx, rx) = channel::<Event>();
    let writer = std::thread::spawn(move || {
        let stdout = std::io::stdout();
        let mut out = std::io::BufWriter::new(stdout.lock());
        for event in rx {
            let line = match event {
                Event::Cookie { cookie, .. } => format!(
                    "COOKIE {}",
                    base64::engine::general_purpose::STANDARD.encode(cookie.as_bytes())
                ),
                Event::Closed => "CLOSED".to_string(),
                Event::Failed { error } => {
                    format!("FAILED {}", error.replace(['\r', '\n'], " "))
                }
            };
            if writeln!(out, "{line}").is_err() {
                break;
            }
            let _ = out.flush();
        }
    });

    clean_stale_dirs();
    let config = config_for(platform);
    let data_dir = unique_data_dir(platform);
    // 主进程退出后 stdin 管道关闭，借此通知登录窗口关闭。
    let (close_tx, close_rx) = channel::<()>();
    std::thread::spawn(move || {
        let mut stdin = std::io::stdin();
        let mut buf = [0u8; 64];
        loop {
            match stdin.read(&mut buf) {
                Ok(0) | Err(_) => break,
                Ok(_) => {}
            }
        }
        let _ = close_tx.send(());
    });
    let mut app = LoginWindow {
        platform: platform.to_string(),
        config,
        tx,
        close_rx,
        window: None,
        webview: None,
        context: None,
        data_dir,
        last_check: Instant::now(),
        last_cookie: String::new(),
        finished: false,
        closed_sent: false,
    };
    let code = match EventLoop::new() {
        Ok(event_loop) => {
            let _ = event_loop.run_app(&mut app);
            0
        }
        Err(error) => {
            let _ = app.tx.send(Event::Failed {
                error: format!("创建登录窗口事件循环失败：{error}"),
            });
            1
        }
    };
    drop(app);
    let _ = writer.join();
    std::process::exit(code);
}
