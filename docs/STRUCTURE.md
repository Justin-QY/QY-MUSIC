# QY MUSIC 代码结构

## 顶层模块

| 路径 | 职责 | 产物与边界 |
|---|---|---|
| `qy-music-android/` | Android 客户端源码镜像 | Gradle 构建；`app/build/` 不属于源码 |
| `qy-music-desktop/` | Windows 桌面客户端（Rust + egui） | `target/`、本地运行时缓存不属于源码 |
| `qy-music-server/` | Spring Boot 多模块服务端 | Maven `target/`、部署 jar 不属于源码 |
| `deploy/` | 服务端容器与发布配置 | 私密 `.env` 与运行数据不入库 |
| `site/` | 官网源码 | 静态资源；发布包不入库 |

Android 的日常开发目录是 `C:\OldData\mk\android\workspace`，仓库中的
`qy-music-android/` 是提交到 GitHub 的镜像。修改 Android 代码后，需要把
`app/src/main` 和根级 Gradle 配置同步到镜像再提交。

## Android

- `app/src/main/java/com/qymusic/app/account/`：软件账户、验证码、平台凭据同步。
- `app/src/main/java/com/qymusic/app/config/`：服务端地址、接口常量和本地配置。
- `app/src/main/java/com/qymusic/app/service/`：Media3 播放服务与前台通知。
- `app/src/main/java/com/qymusic/app/sync/`：跨设备会话、播放状态和远程命令。
- `app/src/main/java/com/qymusic/app/ui/`：页面、导航和界面状态。
- `app/src/main/java/com/qymusic/app/utils/`：缓存、迁移、歌词和通用工具。
- `app/src/main/res/`：布局、主题、图标与 XML 资源。

媒体缓存上限在 `QYMusicApplication.kt`；云端首页短期缓存由
`utils/CloudDataCache.kt` 管理，并使用系统可清理的 `cacheDir`。

## 桌面端

- `src/main.rs`：应用状态、页面组织和交互。
- `src/api.rs`：服务端 API 与音频下载。
- `src/audio.rs`：播放线程、边下边播和音频命令。
- `src/model.rs`：接口模型。
- `src/store.rs`：本地配置和音频缓存策略。
- `src/ws.rs`：跨设备同步 WebSocket。

音频缓存的唯一有效文件是最终媒体路径；同名的 `.qypart` 文件只表示下载尚未完成。
缓存总量按最近使用时间限制在 512 MB。

## 服务端

- `qy-music-server`：Controller、Service、Filter、同步和第三方曲库适配。
- `qy-music-pojo`：API 数据传输对象和领域模型。
- `qy-music-common`：公共结果、异常、注解和常量。

客户端业务接口均需要 `Sign`、`Timestamp`、`Version` 请求头；软件账户与同步接口分别使用
JWT 和每台设备自己的同步令牌。系统自动备份已关闭，平台 Cookie 和账户状态只通过应用内
加密备份流程导出。

## 禁止入仓

- `target/`、`build/`、`.gradle/` 等编译缓存。
- 根目录截图、UI 层级 XML、旧 APK、`releases/` 和本地回归输出。
- 签名文件、SSH 私钥、服务端 `.env`、Cookie、令牌和运行时数据库。
