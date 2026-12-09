//! 独立 WebView2 MV 播放窗口。
//!
//! eframe 已经占用主进程的 winit 事件循环，因此 MV 窗口和网页登录一样，
//! 通过当前 exe 的 `--mv-window <base64-json>` 子进程运行。

use std::io::Read;
use std::sync::mpsc::{channel, Receiver, Sender};
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use base64::Engine as _;
use winit::application::ApplicationHandler;
use winit::dpi::LogicalSize;
use winit::event::WindowEvent;
use winit::event_loop::{ActiveEventLoop, ControlFlow, EventLoop};
use winit::window::{Window, WindowId};
use wry::{WebContext, WebView, WebViewBuilder};

use crate::model::MvInfo;

const DESKTOP_UA: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) \
AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

pub struct Session {
    close_tx: Sender<()>,
}

impl Session {
    pub fn close(&self) {
        let _ = self.close_tx.send(());
    }
}

/// 启动 MV 窗口。旧的 Session 被替换时会自动关闭旧子进程。
pub fn start(info: &MvInfo) -> Result<Session, String> {
    let json = serde_json::to_vec(info).map_err(|error| format!("序列化 MV 信息失败：{error}"))?;
    let payload = base64::engine::general_purpose::STANDARD.encode(json);
    let (close_tx, close_rx) = channel::<()>();

    std::thread::Builder::new()
        .name("qy-mv-window".to_string())
        .spawn(move || {
            let exe = match std::env::current_exe() {
                Ok(exe) => exe,
                Err(_) => return,
            };
            let mut command = std::process::Command::new(exe);
            command
                .arg("--mv-window")
                .arg(payload)
                .stdin(std::process::Stdio::piped())
                .stdout(std::process::Stdio::null())
                .stderr(std::process::Stdio::null());
            #[cfg(windows)]
            {
                use std::os::windows::process::CommandExt;
                const CREATE_NO_WINDOW: u32 = 0x0800_0000;
                command.creation_flags(CREATE_NO_WINDOW);
            }
            let Ok(mut child) = command.spawn() else {
                return;
            };

            loop {
                match close_rx.recv_timeout(Duration::from_millis(400)) {
                    Ok(()) | Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => {
                        let _ = child.kill();
                        let _ = child.wait();
                        break;
                    }
                    Err(std::sync::mpsc::RecvTimeoutError::Timeout) => {
                        if child.try_wait().ok().flatten().is_some() {
                            break;
                        }
                    }
                }
            }
        })
        .map_err(|error| format!("启动 MV 窗口失败：{error}"))?;

    Ok(Session { close_tx })
}

struct MvWindow {
    info: MvInfo,
    close_rx: Receiver<()>,
    webview: Option<WebView>,
    window: Option<Window>,
    context: Option<WebContext>,
}

impl ApplicationHandler for MvWindow {
    fn resumed(&mut self, event_loop: &ActiveEventLoop) {
        if self.window.is_some() {
            return;
        }
        let title = if self.info.title.trim().is_empty() {
            "QY MUSIC MV".to_string()
        } else {
            format!("QY MUSIC MV · {}", self.info.title)
        };
        let attributes = Window::default_attributes()
            .with_title(title)
            .with_inner_size(LogicalSize::new(1100.0, 720.0))
            .with_min_inner_size(LogicalSize::new(640.0, 420.0));
        let window = match event_loop.create_window(attributes) {
            Ok(window) => window,
            Err(_) => {
                event_loop.exit();
                return;
            }
        };

        let mut context = WebContext::new(Some(unique_data_dir()));
        let builder = WebViewBuilder::new_with_web_context(&mut context)
            .with_html(build_html(&self.info))
            .with_user_agent(DESKTOP_UA)
            .with_devtools(cfg!(debug_assertions));
        match builder.build(&window) {
            Ok(webview) => {
                self.webview = Some(webview);
                self.context = Some(context);
                self.window = Some(window);
            }
            Err(_) => event_loop.exit(),
        }
    }

    fn window_event(
        &mut self,
        event_loop: &ActiveEventLoop,
        _window_id: WindowId,
        event: WindowEvent,
    ) {
        if matches!(event, WindowEvent::CloseRequested | WindowEvent::Destroyed) {
            self.webview = None;
            self.window = None;
            self.context = None;
            event_loop.exit();
        }
    }

    fn about_to_wait(&mut self, event_loop: &ActiveEventLoop) {
        match self.close_rx.try_recv() {
            Ok(()) | Err(std::sync::mpsc::TryRecvError::Disconnected) => {
                self.webview = None;
                self.window = None;
                self.context = None;
                event_loop.exit();
                return;
            }
            Err(std::sync::mpsc::TryRecvError::Empty) => {}
        }
        event_loop.set_control_flow(ControlFlow::WaitUntil(
            std::time::Instant::now() + Duration::from_millis(400),
        ));
    }
}

fn unique_data_dir() -> std::path::PathBuf {
    let stamp = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|value| value.as_millis())
        .unwrap_or(0);
    std::env::temp_dir().join(format!("qymusic-mv-{}-{stamp}", std::process::id()))
}

fn build_html(info: &MvInfo) -> String {
    let payload = serde_json::to_string(info)
        .unwrap_or_else(|_| "{}".to_string())
        .replace('<', "\\u003c")
        .replace('\u{2028}', "\\u2028")
        .replace('\u{2029}', "\\u2029");
    format!(
        r#"<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>QY MUSIC MV</title>
<style>
:root{{color-scheme:dark;--red:#e82c3a;--text:#f4f4f7;--weak:#a4a4b2;--glass:rgba(18,18,24,.72);--line:rgba(255,255,255,.12)}}
*{{box-sizing:border-box}}html,body{{width:100%;height:100%;margin:0;background:#09090c;color:var(--text);font-family:"Microsoft YaHei UI","Segoe UI",sans-serif}}
body{{display:grid;place-items:center;overflow:hidden}}
body::before{{content:"";position:fixed;inset:-40px;background-image:var(--cover);background-size:cover;background-position:center;filter:blur(42px) saturate(1.35);opacity:.32;transform:scale(1.12)}}
.shell{{position:relative;width:min(94vw,1180px);border:1px solid var(--line);border-radius:24px;overflow:hidden;background:var(--glass);box-shadow:0 28px 90px rgba(0,0,0,.55);backdrop-filter:blur(28px) saturate(1.25)}}
.stage{{position:relative;aspect-ratio:16/9;background:#000}}video{{position:absolute;inset:0;width:100%;height:100%;background:#000}}
.error{{position:absolute;inset:0;display:none;place-items:center;text-align:center;padding:32px;background:linear-gradient(135deg,#15151b,#09090c);color:var(--weak);font-size:14px;line-height:1.7}}
.bar{{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:18px;align-items:center;padding:16px 20px 18px}}
.title{{font-size:20px;font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}}
.artist{{margin-top:5px;color:var(--weak);font-size:13px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}}
.tools{{display:flex;gap:10px;align-items:center}}
select{{appearance:none;color:var(--text);background:rgba(255,255,255,.08);border:1px solid var(--line);border-radius:999px;padding:9px 36px 9px 14px;font:inherit;outline:none;cursor:pointer}}
.badge{{font-size:11px;letter-spacing:.08em;padding:8px 11px;border-radius:999px;background:rgba(232,44,58,.15);color:#ff8f98;border:1px solid rgba(232,44,58,.28)}}
@media(max-width:640px){{.shell{{width:100vw;height:100vh;border-radius:0;display:flex;flex-direction:column;justify-content:center}}.bar{{grid-template-columns:1fr}}.tools{{justify-content:flex-start}}}}
</style>
</head>
<body>
<main class="shell" id="shell">
  <div class="stage">
    <video id="video" controls autoplay playsinline preload="metadata"></video>
    <div class="error" id="error"></div>
  </div>
  <div class="bar">
    <div><div class="title" id="title"></div><div class="artist" id="artist"></div></div>
    <div class="tools"><span class="badge" id="source"></span><select id="quality" aria-label="MV 清晰度"></select></div>
  </div>
</main>
<script id="payload" type="application/json">{payload}</script>
<script>
const info=JSON.parse(document.getElementById('payload').textContent);
const video=document.getElementById('video');
const quality=document.getElementById('quality');
const error=document.getElementById('error');
document.getElementById('title').textContent=info.title||'MV';
document.getElementById('artist').textContent=info.artist||'';
document.getElementById('source').textContent=({{wy:'网易云',qq:'QQ音乐',kg:'酷狗'}})[info.source]||'MV';
if(info.cover)document.body.style.setProperty('--cover',`url(${{JSON.stringify(info.cover)}})`);
const variants=Array.isArray(info.variants)?info.variants.filter(v=>v&&v.url):[];
variants.forEach((v,i)=>{{const o=document.createElement('option');o.value=String(i);o.textContent=v.label||'默认';quality.appendChild(o)}});
function play(index){{const v=variants[Number(index)];if(!v)return;error.style.display='none';video.src=v.url;video.play().catch(()=>{{}})}}
quality.addEventListener('change',()=>play(quality.value));
video.addEventListener('error',()=>{{const v=variants[Number(quality.value)];error.textContent=`当前设备无法播放${{v&&v.format?v.format.toUpperCase():'该视频'}}，请切换清晰度后重试`;error.style.display='grid'}});
if(variants.length)play(0);else{{error.textContent='该 MV 当前没有可用播放地址';error.style.display='grid'}}
</script>
</body>
</html>"#
    )
}

/// 子进程入口：重新创建 WebView2 并播放主进程传入的 MV。
pub fn run_child(payload: &str) -> ! {
    let decoded = base64::engine::general_purpose::STANDARD.decode(payload.trim());
    let info = decoded
        .ok()
        .and_then(|bytes| serde_json::from_slice::<MvInfo>(&bytes).ok());
    let Some(info) = info else {
        std::process::exit(2);
    };

    let (close_tx, close_rx) = channel::<()>();
    std::thread::spawn(move || {
        let mut stdin = std::io::stdin();
        let mut buffer = [0u8; 64];
        loop {
            match stdin.read(&mut buffer) {
                Ok(0) | Err(_) => break,
                Ok(_) => {}
            }
        }
        let _ = close_tx.send(());
    });

    let mut app = MvWindow {
        info,
        close_rx,
        webview: None,
        window: None,
        context: None,
    };
    let code = match EventLoop::new() {
        Ok(event_loop) => {
            let _ = event_loop.run_app(&mut app);
            0
        }
        Err(_) => 1,
    };
    drop(app);
    std::process::exit(code);
}
