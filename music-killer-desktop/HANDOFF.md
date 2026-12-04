# QY MUSIC 桌面版 · Agent 交接文档

> 更新日期：2026-12-01
> 交接对象：接手本项目的下一位 agent / 开发者
> 项目根目录：`C:\Users\GM\Desktop\qymusic-desktop`

---

## 0. 一分钟上手（先读这一节）

```bash
# 本机 cargo 不在 Git Bash 的 PATH 里，必须用完整路径
cd /c/Users/GM/Desktop/qymusic-desktop
"$USERPROFILE/.cargo/bin/cargo.exe" build --release
```

**编译前必须先关掉正在运行的 `qymusic-desktop.exe`**，否则会报
`failed to remove file ... qymusic-desktop.exe: 拒绝访问 (os error 5)`。
优雅关闭方式（会触发保存设置）：

```powershell
$h = (Get-Process qymusic-desktop).MainWindowHandle
# PostMessage(hwnd, WM_CLOSE=0x0010, ...)
```

启动程序（推荐走项目自带启动器，源码变了会自动增量编译）：

```bash
powershell.exe -NoProfile -Command "Start-Process wscript.exe -ArgumentList 'C:\Users\GM\Desktop\qymusic-desktop\launch-latest.vbs'"
```

**⚠️ 最重要的注意事项：当前整个桌面端重写都还没有提交。**
`git status` 显示 `Cargo.*`、`README.md`、`src/api.rs`、`src/main.rs`、
`src/model.rs`、`src/store.rs` 为 modified，另有 `build.rs`、`launch-latest.vbs`、
`native/`、`src/theme.rs`、`src/web_login.rs` 未跟踪；`git diff --stat` 约
+3700 / -750 行。**不要执行 `git checkout -- .`、`git reset --hard`、`git clean`**，
否则会丢掉全部工作。接手后建议第一件事是提交一次基线（见第 12 节）。

---

## 1. 项目概述

- **是什么**：Windows 桌面音乐客户端，Rust + egui（eframe 0.31）实现，
  复用 QY MUSIC 服务端 `https://api.qyder.com`，UI 全部自绘（无系统标题栏）。
- **平台**：仅 Windows（WebView2 网页登录、winit、WebView2Loader.dll 均为 Windows 路径）。
- **不含**：Android 客户端代码、后台播放服务、系统媒体通知、APK 更新等移动端能力。
- **数据来源**：网易云（wy，默认）、QQ 音乐（qq）、酷狗（kg）三个曲库。

---

## 2. 技术栈与工具链

| 项 | 值 |
|---|---|
| GUI | `eframe` / `egui` **=0.31.1**（锁死小版本，升级需整体验证） |
| 异步 | `tokio` 多线程 runtime |
| HTTP | `reqwest` 0.12（JSON） |
| 音频 | `rodio` 0.19（symphonia，含 mp4/aac） |
| 网页登录 | `wry` 0.58 + `winit` 0.30（仅 Windows 依赖） |
| 图片 | `image` 0.25（jpeg/png/webp/gif），egui 纹理缓存 |
| 其他 | `serde`/`serde_json`、`md5`、`dirs`、`base64` |

本机实测工具链（2026-12-01）：

```
rustc 1.100.1 — host: x86_64-pc-windows-gnu
cargo 1.100.1
```

构建需要 MinGW-w64（GNU 工具链）。`profile.release`：`opt-level=2`、`lto="thin"`、`strip=true`。

`build.rs`（仅 Windows）把 `native/WebView2Loader.dll` 复制到
`target/release/`，网页登录运行时依赖它。**`native/` 目前未跟踪，提交时务必包含。**

---

## 3. 目录与模块职责

```
qymusic-desktop/
├── Cargo.toml / Cargo.lock
├── build.rs                  # 复制 WebView2Loader.dll 到产物目录
├── launch-latest.vbs         # 一键启动器：源码有改动才增量编译再启动 exe（UTF-16LE 编码）
├── native/WebView2Loader.dll # WebView2 运行时必需（~160KB）
├── README.md                 # 用户向说明（部分内容已过时，见第 10 节）
└── src/
    ├── main.rs      (~4340 行) 全部 UI、页面路由、播放队列、歌词、自绘标题栏、主入口
    ├── theme.rs     (~860 行)  Palette 明暗配色、字体加载、自绘控件与 Icon
    ├── api.rs       (~580 行)  接口客户端：签名、曲库、搜索、播放源、云端、扫码、落雪脚本
    ├── model.rs     (~330 行)  服务端数据模型（含 null 字段容错反序列化）
    ├── audio.rs     (~160 行)  rodio 播放线程 + 命令/状态通道
    ├── store.rs     (~200 行)  本地配置持久化、音源密钥、音频缓存目录
    └── web_login.rs (~470 行)  WebView2 登录窗口（跑在独立子进程）
```

`src/main.rs` 主要结构：

- `PageKind`：`Home / Ranks / Search / Favorites / Cloud / Settings / PlaylistView / RankView`
- `Msg`：后台任务 → UI 线程的所有消息（加载结果、封面、歌词、账号、落雪……）
- `App`：持有 tokio runtime、`Api`、`Store`、页面状态、播放器、纹理缓存、网页登录会话
- `App::update()`：`apply_theme → poll_web_login → 处理 Msg → title_bar →
  nav_panel → player_panel → queue/lyrics → central → toast_ui`
- 页面函数：`home_page / ranks_page / search_page / favorites_page / cloud_page /
  settings_page / playlist_page / rank_page`
- 公共列表/卡片组件：`song_list / playlist_grid / playlist_card / rank_list / hero_banner`

---

## 4. 运行时架构 / 线程模型

```
┌────────────────────────────── egui 主线程（winit/eframe）──────────────────────────────┐
│  App::update() 每帧：拉取 tokio mpsc 的 Msg、绘制所有面板                                │
└───────────────▲───────────────────────────────────────────────┬─────────────────────────┘
                │ Msg（tokio::sync::mpsc::UnboundedSender）     │ rt.spawn(...)
┌───────────────┴───────────────────────────────────────────────▼─────────────────────────┐
│ tokio 多线程 runtime：接口请求、音频下载、封面/二维码图片加载、歌词获取                  │
└───────────────────────────────┬──────────────────────────────────────────────────────────┘
                                │ AudioCmd（std mpsc）+ Arc<Mutex<AudioStatus>>
┌───────────────────────────────▼──────────────────────────────────────────────────────────┐
│ 常驻音频线程 "qymusic-audio"：rodio OutputStream/Sink，循环 recv_timeout(100ms)          │
└──────────────────────────────────────────────────────────────────────────────────────────┘

网页登录：主进程 spawn 自身 exe `--web-login <platform>` 子进程
  └─ 子进程内 winit EventLoop + wry WebView2 窗口，结果经 stdout 行协议回传
```

- 播放流程：`App::start_current()` → `api.play_info()`（官方/LX）→ 失败且为网易云时
  用第三方 ChKSz 兜底 → 下载到本地缓存（已存在则跳过）→ `Msg::TrackReady` →
  `AudioCmd::Load`。
- 封面：`TextureCache` 异步下载并用 `Msg::Cover` 回传，按 URL 缓存 `TextureHandle`。
- 扫码登录：创建二维码 → 定时轮询 → `Msg::QrSuccess { cookie }` → 写入 Store。

---

## 5. UI 结构与必须遵守的约束

### 5.1 无边框窗口

- `main()` 中 `ViewportBuilder::with_decorations(false)`（main.rs 约 4334 行）。
- `App::title_bar()`（main.rs 约 3640 行）用 `TopBottomPanel::top` 自绘 40px 标题栏：
  左侧小 Logo + “QY MUSIC”，右侧最小化 / 最大化(还原) / 关闭。
- 拖动：`ViewportCommand::StartDrag`；双击标题栏最大化。
- 关闭：`ViewportCommand::Close`，并在 `title_bar()` 内统一 `save_store()`。
- winit 在 Windows 上对无边框窗口仍保留 `WS_CAPTION | WS_SIZEBOX`，在
  `WM_NCCALCSIZE` 中吃掉非客户区，所以 Aero Snap、Win+方向键、边缘拉伸、Alt+F4 都正常。

### 5.2 ⚠️ 标题栏布局坑（2026-12-01 刚修复，勿回退）

**症状**：顶部出现一条贯穿整个窗口的黑色横条（约 48px），且右上角
最小化/最大化/关闭按钮消失，标题文字被裁掉一半。

**根因**：`title_bar()` 里 Logo、标题文字、右侧按钮原先直接写在 egui 默认的
**竖向布局**中，被堆成多行，内容总高约 88px，而面板 `exact_height(40.0)`。
`TopBottomPanel` 会把面板背景与内容裁剪到 40px，但后续面板的光标却按
内容实际高度（88px）继续排布：

- 按钮画在 40px 裁剪区之外 → 不可见；
- 40–88px 之间没有任何面板绘制 → 露出窗口底色，即黑条。

**修复**（main.rs `title_bar()` 内，约 3659 行）：把三部分包进
`ui.horizontal_centered(|ui| { ... })`，使整行高度正好 40px。

**今后改标题栏的规则**：

1. 标题栏内所有内容必须在**单行**里（`horizontal` / `horizontal_centered`），不要用默认竖向布局堆叠。
2. 标题栏高度固定 40px；`title_bar_button` 每个 46×32。
3. 拖动热区宽度硬编码为 `3.0 * 46.0 + 4.0`（main.rs 约 3700 行），
   如果改动按钮尺寸/数量，必须同步更新这个值，否则会盖住按钮点击。
4. 面板调用顺序不能乱：`title_bar` 必须最先调用，面板按顺序瓜分空间。

### 5.3 主题与控件

- `theme.rs::Palette::of(light)` 是唯一配色来源（明/暗两套），`Palette::from_ctx / for_ui` 取当前主题。
- 主色 `ACCENT = rgb(232,44,58)`，圆角、间距在 `apply()` / `spacing()` 统一设置。
- 字体：Windows 系统字体（`segoeui.ttf` / `msyh.ttc` / `msyhbd.ttc`），
  `display()` 返回标题字体族。
- `theme::apply()` 会调用 `ctx.set_theme(...)` 并发送 `ViewportCommand::SetTheme`，
  让系统标题栏/DWM 跟随明暗（虽然本程序无系统标题栏，仍保留此调用）。
- 自绘图标集中在 `theme::Icon` + `paint_icon()`，新增图标需在枚举与 match 中同时补。
- 主题切换：设置页修改 `store.theme` 后置 `theme_dirty = true`，下一帧 `apply_theme` 生效。

---

## 6. 数据与持久化

| 内容 | 路径 | 说明 |
|---|---|---|
| 配置 / 收藏 / Cookie / 历史 | `%APPDATA%\qymusic-desktop\config.json` | `dirs::config_dir()`，明文 JSON |
| 音频缓存 | `%LOCALAPPDATA%\qymusic-desktop\audio\` | `dirs::cache_dir()`，播放前下载 |
| 网页登录临时目录 | 系统临时目录下按平台/唯一后缀 | 子进程启动时清理过期目录 |
| 编译日志（启动器） | `%TEMP%\qymusic-desktop-build.log` | launch-latest.vbs 写入 |

`Store` 字段（store.rs）：`volume`、`catalog_source`（wy/qq/kg）、`quality`、
`theme`（light/dark）、`official_source`、`lx_source`、`third_party_source`、
`third_party_key`、三个平台的 `PlatformAccount`（cookie/nickname/uid 等）、
`favorite_songs`、`favorite_playlists`、`search_history`（最多 10 条）。

第三方密钥取值顺序（`Store::third_party_key()`）：
设置页手填 > 编译期环境变量 `CHKSZ_API_KEY`（`option_env!`）> 空。

---

## 7. 接口层（api.rs）

- Base：`https://api.qyder.com`
- 签名（与 Android 客户端一致）：
  `Sign = md5("QYMusicNativeSalt" + Timestamp(ms) + "85")`，
  请求头 `Sign` / `Timestamp` / `Version: 85`。
- 曲库前缀：`catalog_source` 为 `qq` / `kg` 时，曲库路径加 `/qq` `/kg` 前缀；
  搜索、歌词则按歌曲自身的 `source` 选路径。
- 主要接口：
  - 曲库：`/playlist/recommend`、`/rank/index`、`/playlist/info`、`/rank/getMusicList`
  - 搜索：`/search/netease`、`/qq/search`、`/kg/search`
  - 播放：`/play/info`（参数 `native`/`lx` 控制服务端音源顺序）、`/lyric/{id}`、`/qq/lyric/{id}`、`/kg/lyric/{id}`
  - 第三方：`https://api.chksz.com/api/163_music`（仅网易云兜底，客户端直连）
  - 扫码：`/login/qr/{netease|qq|kugou}` + `/poll`
  - 落雪：`/lx/status`、`/lx/scripts`、`/lx/reload`、`/lx/import`、`/lx/test`
  - 云端：`/netease|qq|kg/user/account`、`/liked`、`/playlists`、
    `/netease/user/recommend/songs`、`/netease/user/recommend/playlists`
- 音源顺序：服务端按 **官方 → 落雪 LX → 第三方** 依次解析；客户端通过
  `native=0` / `lx=0` 让服务端跳过被关闭的来源。第三方 ChKSz 只在官方+LX 都失败时对
  `source == "wy"` 的歌曲兜底。
- `model.rs` 对服务端常见的 `null` 字段做了 `deserialize_with` 容错，新增模型字段时照抄该写法。

---

## 8. 网页登录子进程（web_login.rs）

- **为什么要子进程**：winit 在 Windows 上每个进程只允许一个 EventLoop，
  主界面的 eframe 已占用；所以登录窗口用当前 exe 的 `--web-login <platform>` 子进程运行。
- 主进程 `start(platform)` 返回事件接收端 + 关闭信号发送端：
  - 子进程 stdout 行协议：`COOKIE <base64>` / `CLOSED` / `FAILED <msg>`；
  - 子进程 stdin 保留管道，主进程退出或关闭登录时管道断开 → 子进程自动退出；
  - 子进程使用 `CREATE_NO_WINDOW`，不弹控制台。
- 平台配置 `config_for()`：登录 URL、需要检查的 Cookie 域名、Cookie 键名：
  - 网易云：`MUSIC_U=`
  - QQ：`qqmusic_key=` / `qm_keyst=`
  - 酷狗：`userid=`（需额外校验 `uid > 0`，未登录也会下发 userid=0）
- 子进程用 WebView2 独立 user-data-dir，登录后每 200ms 读 Cookie，命中即回传。

---

## 9. 构建 / 运行 / 发布

### 9.1 构建

```bash
cd /c/Users/GM/Desktop/qymusic-desktop
# 先确认程序没在运行
"$USERPROFILE/.cargo/bin/cargo.exe" build --release
```

产物：

- `target/release/qymusic-desktop.exe`
- `target/release/WebView2Loader.dll`（由 build.rs 复制）

可选：编译期内置第三方密钥 `CHKSZ_API_KEY=chksz_xxx`。

### 9.2 启动

- 直接运行 exe；或双击桌面快捷方式。
- 桌面快捷方式：`C:\Users\GM\Desktop\QY MUSIC 桌面版.lnk`，
  目标 `launch-latest.vbs`，工作目录为项目根。
- `launch-latest.vbs` 逻辑：比较 `src\*.rs` / `Cargo.toml` 的修改时间与
  exe 的修改时间，**只有更新才**执行 `cargo build --release`（日志写到
  `%TEMP%\qymusic-desktop-build.log`），然后启动 exe。
  - 注意：它**不看** `build.rs`、`native/`、`Cargo.lock` 以外的其它文件；
    改了这些内容时请手动 `cargo build --release`。

### 9.3 发布 / 拷贝给他人

至少需要同目录的两份文件：`qymusic-desktop.exe` + `WebView2Loader.dll`。
目标机器需要安装 WebView2 Runtime（Win10/11 一般自带）。
无安装包、无自更新。

### 9.4 验证 UI 的小技巧

窗口被别的窗口遮挡时，用 PrintWindow 抓取窗口自身内容（对验证界面很有用）：

```powershell
# 见本次会话使用的脚本；关键：PrintWindow(hwnd, hdc, 2 /*PW_RENDERFULLCONTENT*/)
# 再用 System.Drawing.Bitmap.Save 到临时 png，最后用 Read 工具查看
```

---

## 10. 已知问题 / 技术债 / 建议下一步

1. **所有工作未提交**（最高优先级）：建议先提交当前基线，再继续开发。
2. **README 有失效引用**：文中提到 `修复桌面快捷方式.cmd` 与
   `QY MUSIC 桌面版.lnk.bak`，但仓库和桌面都不存在这两个文件。
   需要的话应补一个快捷方式修复脚本，或删掉这段描述。
3. **无自动化测试、无 CI**。目前验证靠手工运行 + 截图。
4. **窗口位置/大小不持久化**：每次启动都回到 1280×840 居中默认位置。
5. **标题栏硬编码**：40px 高度、按钮 46×32、拖动热区 `3*46+4` 三处需人工保持一致。
6. **单实例未做互斥**：重复启动会开多个进程/窗口；两次启动还可能争抢同一个音频缓存文件。
7. **Cookie / 第三方密钥明文保存**在 `config.json`，无加密。
8. **服务端强耦合**：签名盐、Version=85、所有接口路径都按现有服务端；
   服务端改动会直接影响客户端，Android 端与桌面端共用同一套接口。
9. **启动器触发条件不完整**：只监控 `src/*.rs` 与 `Cargo.toml`；
   修改 `build.rs` / `native/WebView2Loader.dll` 不会触发自动重编。
10. **音频缓存只增不减**：设置页有「清理音频缓存」，但没有 LRU/容量上限。
    另外 `Api::download()` 直接 `write` 到最终路径（非临时文件 + rename），
    下载中断会留下半截文件；而播放只判断 `path.exists()`，下次会直接复用坏文件。
    修法建议：写 `.part` 再 rename，或校验大小/解码失败时删除重下。
11. **边角状态**：网页登录子进程崩溃、网络中断等依赖 `Msg::Err` 弹出 toast；
    没有重试队列 / 断点续传。

### 建议的优先级

1. `git add -A && git commit` 建立基线（先确认不要把 `target/` 加进去，已在 .gitignore）。
2. 修 README 的失效引用；补快捷方式修复脚本（或删描述）。
3. 增加单实例互斥（命名 Mutex）。
4. 持久化窗口位置/大小（可在 `Store` 增加 window 字段，退出时保存）。
5. 补最少的冒烟测试/脚本化 UI 截图流程。

---

## 11. 2026-12-01 本次改动记录

- **修复无边框标题栏 bug**：黑块遮挡 + 最小化/最大化/关闭不显示。
  - 文件：`src/main.rs`，`App::title_bar()`。
  - 改法：把 Logo、标题、窗口按钮包进 `ui.horizontal_centered(...)`。
  - 已重新 `cargo build --release`，并重启应用验证：标题栏完整、三个窗口按钮可见、黑块消失。
- **创建桌面快捷方式**：`C:\Users\GM\Desktop\QY MUSIC 桌面版.lnk`，
  指向 `launch-latest.vbs`，图标使用 release exe。
- **清理过程**：编译前用 `WM_CLOSE` 优雅关闭了旧实例（会保存设置），再重新编译启动。

当前运行中的进程：启动器拉起的 release 版（验证时窗口位于屏幕左上附近）。

---

## 12. 常用命令速查

```bash
# 版本
"$USERPROFILE/.cargo/bin/cargo.exe" --version
"$USERPROFILE/.cargo/bin/rustc.exe" -vV

# 编译（先关程序！）
cd /c/Users/GM/Desktop/qymusic-desktop
"$USERPROFILE/.cargo/bin/cargo.exe" build --release

# 检查（不产出可执行文件，不会占用 exe）
"$USERPROFILE/.cargo/bin/cargo.exe" check

# 启动（走启动器，自动按需编译）
powershell.exe -NoProfile -Command "Start-Process wscript.exe -ArgumentList 'C:\Users\GM\Desktop\qymusic-desktop\launch-latest.vbs'"

# 优雅关闭
powershell.exe -NoProfile -Command "
Add-Type 'using System;using System.Runtime.InteropServices;public static class M{[DllImport(\"user32.dll\")]public static extern bool PostMessage(IntPtr h,uint m,IntPtr w,IntPtr l);}'
\$h=(Get-Process qymusic-desktop).MainWindowHandle
[void][M]::PostMessage(\$h,0x0010,[IntPtr]::Zero,[IntPtr]::Zero)"

# Git 基线提交（建议接手后立即执行）
git add -A
git commit -m "桌面端重写：自绘 UI/主题、音源与落雪、网页登录、启动器"
```

---

## 13. 交接清单

- [ ] 确认没有正在运行的实例占用 exe
- [ ] 阅读第 0、5.2、10 节（分别对应构建、标题栏大坑、待办）
- [ ] 检查 `git status`，建立基线提交（**不要丢弃未提交改动**）
- [ ] 确认 `native/WebView2Loader.dll` 会被提交
- [ ] 手工冒烟：启动 → 发现音乐 → 搜索 → 播放 → 设置切换明暗 → 最小化/最大化/关闭 → 网页登录
- [ ] 若改 UI 文案/页面，确认构建日志落在 `%TEMP%\qymusic-desktop-build.log`
