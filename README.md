# QY MUSIC 桌面版

使用 **Rust + egui** 实现的 Windows 桌面音乐客户端，复用 QY MUSIC 服务端（`https://api.qyder.com`）。

> 本仓库是独立的桌面端实现，不包含 Android 客户端代码。

## 功能

- **发现音乐**：推荐歌单、排行榜、账号每日推荐（网易云登录后）
- **排行榜**：榜单列表与歌曲详情，支持分页加载
- **搜索**：网易云 / QQ 音乐 / 酷狗，三平台切换
- **歌单**：歌单详情、播放全部、收藏歌单、分页加载
- **播放器**：播放 / 暂停、上一首 / 下一首、进度拖动、音量调节、播放队列
- **歌词**：LRC 解析、逐行高亮、点击歌词跳转
- **收藏**：歌曲收藏，本地 JSON 持久化
- **云端账号**：Cookie 登录网易云 / QQ 音乐 / 酷狗，展示每日推荐、我喜欢的音乐、我的歌单

## 已移除的手机端专属功能

- 扫码登录（桌面端改用 Cookie 登录）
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

## 使用说明

1. 首次启动显示「发现音乐」，自动加载推荐歌单与排行榜。
2. 搜索页选择平台后输入关键字，回车或点击「搜索」。
3. 播放的歌曲会先缓存到系统缓存目录，再由 rodio 播放，支持进度拖动。
4. 云端账号页粘贴浏览器 Cookie 登录；Cookie 只保存在本机
   `%APPDATA%\qymusic-desktop\config.json`。
5. 收藏、音量、音质、主题等设置同样保存在本地配置文件中。

## 目录结构

```
src/
├── main.rs     界面、页面路由、播放队列与歌词
├── api.rs      接口客户端（签名、曲库、云端）
├── model.rs    服务端数据模型
├── audio.rs    rodio 播放线程
└── store.rs    本地配置与音频缓存目录
```
