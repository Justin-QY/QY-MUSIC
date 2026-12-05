# QY MUSIC 桌面版（Windows）

使用 **Rust + egui** 实现的 Windows 桌面音乐客户端，复用 QY MUSIC 服务端（`https://api.qyder.com`）。

> 本目录是 [QY-MUSIC](https://github.com/Justin-QY/QYmusic) 仓库的桌面端子项目：
> Android 客户端在 `qy-music-android/`，服务端在 `qy-music-server/`。
> 桌面端可以单独构建，不依赖其它子项目。
>
> 原独立仓库 `Justin-QY/qymusic-desktop` 已停止维护，桌面端只在本仓库更新。

## 功能

- **发现音乐**：推荐歌单、排行榜、账号每日推荐（网易云登录后）
- **排行榜**：榜单列表与歌曲详情，支持分页加载
- **搜索**：网易云 / QQ 音乐 / 酷狗，三平台切换；搜索落地页居中大搜索框 + 搜索历史（本地保存，可单条删除 / 清空）+ 热门榜单速览
- **歌单**：歌单详情、播放全部、收藏歌单、分页加载
- **播放器**：播放 / 暂停、上一首 / 下一首、进度拖动、音量调节、播放队列
- **歌词**：LRC 解析、逐行高亮、点击歌词跳转
- **收藏**：歌曲收藏，本地 JSON 持久化
- **云端账号**：扫码 / 网页 / Cookie 三种登录方式，支持网易云 / QQ 音乐 / 酷狗，展示每日推荐、我喜欢的音乐、我的歌单
- **播放音源**：官方音源、落雪 LX 脚本、第三方 ChKSz 音源可分别开关；设置页可查看 / 刷新 / 重载 / 测试 / 导入落雪脚本
- **无边框窗口**：去掉系统标题栏，自绘标题栏（最小化 / 最大化 / 关闭、拖动、双击最大化），保留 Aero Snap 与边缘拉伸

## 已移除的手机端专属功能

- 后台播放服务 / 系统媒体通知（桌面窗口关闭即停止）
- Shizuku、小米超级岛等系统增强
- APK 更新、启动页、移动端布局与底部导航

## 技术栈

| 模块 | 选型 |
|---|---|
| GUI | `eframe` / `egui` 0.31 |
| 异步运行时 | `tokio` |
| HTTP | `reqwest`（Windows 原生 TLS） |
| 音频 | `rodio` 0.19（symphonia 解码） |
| 数据 | `serde` / `serde_json` |
| 封面 | `image` + egui 纹理缓存 |

接口请求与 Android 客户端一致：`Sign = md5("QYMusicNativeSalt" + Timestamp + Version)`，`Version` 固定为 `85`。

## 构建

需要 Rust（`x86_64-pc-windows-gnu`）与 MinGW-w64 工具链：

```powershell
# 安装 Rust（GNU 主机）
rustup-init.exe -y --default-host x86_64-pc-windows-gnu --profile minimal

# 安装 MinGW-w64（winget）
winget install BrechtSanders.WinLibs.POSIX.UCRT

# 编译
cargo build --release
```

产物：`target\release\qymusic-desktop.exe`

可选用环境变量内置第三方音源密钥（不设置时在设置页手动填写）：

```powershell
$env:CHKSZ_API_KEY = "chksz_xxx"
cargo build --release
```

`native/WebView2Loader.dll` 会在构建时由 `build.rs` 复制到可执行文件旁，网页登录依赖它。

### 桌面快捷方式（自动启动最新版）

`launch-latest.vbs` 是推荐的一键启动器：它比较 `src\*.rs` / `Cargo.toml` 与
`target\release\qymusic-desktop.exe` 的修改时间，**只有源码更新时才增量编译**，
然后启动 release 版；平时启动不编译，秒开。

桌面上的「QY MUSIC 桌面版」快捷方式已指向这个启动器（原快捷方式备份为
`QY MUSIC 桌面版.lnk.bak`）。如果快捷方式失效，双击项目里的
`修复桌面快捷方式.cmd` 即可重建。编译日志在 `%TEMP%\qymusic-desktop-build.log`。

## 使用说明

1. 首次启动显示「发现音乐」，自动加载推荐歌单与排行榜。
2. 搜索页先看到居中的大搜索框：输入关键字后回车或点「搜索」；下方「搜索历史」里的标签点一下直接搜，
   悬停时右侧出现 × 可删除单条；「热门榜单」复用首页数据，点击直达榜单详情。有结果后切回紧凑搜索栏，
   右上角「返回」回到搜索落地页。
3. 播放的歌曲会先缓存到系统缓存目录，再由 rodio 播放，支持进度拖动。
4. 云端账号页可选择扫码、网页登录或粘贴 Cookie。网页登录使用系统 WebView2
   打开独立登录窗口（随主程序自动退出），登录后获取 Cookie，保存在
   `%APPDATA%\qymusic-desktop\config.json`。登录 QY 账号后，平台凭据还会通过 HTTPS
   同步到服务端并加密存储，供同一账号的手机和电脑使用。退出 QY 账号会清除本机平台凭据。
5. 设置页的「播放音源」可开关官方 / 落雪 LX / 第三方 ChKSz。「刷新」只重新读取脚本列表与状态；
   「重载引擎」会让服务端重新加载全部脚本；「测试」用样例歌曲强制只走落雪解析一次，确认能取到播放地址
   （显示歌曲、耗时、来源与域名）；服务端脚本只读，可通过「导入脚本」添加新脚本。
6. 收藏、音量、音质、主题、搜索历史等设置同样保存在本地配置文件中。
7. 窗口没有系统标题栏：按住顶部 40px 的自绘标题栏拖动，双击最大化；右上角三个按钮分别为最小化 / 最大化 / 关闭。
   拖到屏幕边缘仍可 Aero Snap 分屏，拖动窗口边缘仍可改变大小，Alt+F4 照常退出（退出前自动保存设置）。

## 部署说明

设备同步需要配套的 1.0.50 服务端和客户端。两端登录同一 QY 账号后共享队列、歌曲、进度与播放状态；
播放控件控制当前选定的输出设备，设备面板用于接续切换输出。长连接断开后自动重连并以 HTTP 轮询兜底。

开发回归可设置 `QYMUSIC_DATA_DIR` 使用独立配置及音频缓存目录，避免影响日常账号和收藏。
真实音频线程测试使用 `QYMUSIC_TEST_AUDIO` 指向本地音频，运行
`cargo test --release audio::tests::resume_paused_track_and_ack_remote_controls -- --ignored`。

## 目录结构

```
src/
├── main.rs     界面、页面路由、播放队列与歌词、自绘标题栏（`title_bar()`）
├── theme.rs    配色、字体、自绘控件与全局样式
├── api.rs      接口客户端（签名、曲库、云端、扫码、落雪脚本）
├── model.rs    服务端数据模型
├── audio.rs    rodio 播放线程
├── web_login.rs 系统 WebView2 网页登录窗口与 Cookie 抓取
└── store.rs    本地配置与音频缓存目录
```

## 无边框窗口的实现

分两步，都在 `main.rs`：

1. `main()` 里 `ViewportBuilder::with_decorations(false)` 关掉系统标题栏。
2. `App::title_bar()` 用 `TopBottomPanel::top` 自绘一条 40px 的标题栏，并在 `update()` 里
   **最先**调用（egui 面板按调用顺序瓜分空间，先画的在最上面，侧栏 / 底栏 / 内容区都会自动让开）。

拖动交给 `ViewportCommand::StartDrag`，由 winit 转成 `WM_NCLBUTTONDOWN(HTCAPTION)`。
winit 在 Windows 上对无边框窗口仍保留 `WS_CAPTION | WS_SIZEBOX` 等样式，仅在 `WM_NCCALCSIZE`
里把非客户区吃掉，所以 Aero Snap、Win + 方向键、边缘拉伸、Alt + F4 都不用自己实现。

关闭按钮发 `ViewportCommand::Close`，下一帧 `close_requested()` 为真时 eframe 退出；
退出前（无论点的是自绘按钮还是 Alt + F4 / 任务栏关闭）统一在 `title_bar()` 里落盘设置。
