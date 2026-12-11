# QY MUSIC

一个简洁好用的第三方音乐播放器，包含 Android 客户端、Windows 桌面端与服务端，支持网易云 / QQ 音乐 / 酷狗 / 汽水音乐、无损音质、歌词、MV、双端互控、云同步与在线更新。

> 仅供个人学习与技术研究使用，请尊重音乐版权，支持正版。

- Android：Kotlin，minSdk 24 / targetSdk 36
- Windows 桌面：Rust + egui（eframe 0.31）
- 服务端：Java 17 + Spring Boot 3.5 + MyBatis-Plus + MySQL 8 + Redis 7
- 当前版本：Android **2.0.2（202）**；桌面 **2.0.2（202）**

---

## 功能

### 曲库与播放
- **曲库切换**：网易云 / QQ 音乐 / 酷狗支持首页推荐、排行榜、歌手、歌单、搜索、歌词整体换源；汽水音乐支持搜索、播放、歌词、个人歌单与登录态云同步
- **汽水音乐登录**：支持扫码登录与 Cookie 备用登录，登录后可同步个人歌单和平台登录态
- **多路播放解析**：平台原生音源 / 落雪 LX 脚本按顺序解析，失败自动降级
- **音质选择**：128k / 192k / 320k / 无损 FLAC / Hi-Res，默认 128k；拿不到所选音质自动降级
- **移动网络省流量**：开启后使用流量时最高播放 128k
- 播放队列、循环/单曲循环、后台播放、通知栏 / 锁屏 / 蓝牙控制
- 同一 QY 账号下手机与电脑可切换播放设备，并共享歌曲、进度、播放状态和队列

### 播放音源
- 内置「落雪 LX 脚本」解析，默认启用
- 官方音源与落雪 LX 脚本可分别开关，至少保留一个
- 播放音源顺序可调整，解析失败时按顺序自动降级

### 云端管理
- 网易云、QQ 音乐、酷狗、汽水音乐统一管理，可单独启用或停用并拖动排序
- 使用各平台官方图标和统一滑块开关；云端管理卡片不显示阴影
- 启用平台后可在「云端」页登录、切换账号并使用对应平台的个人推荐、歌单、收藏等内容
- 登录后可自定义当前设备名称，新名称会同步显示在手机、电脑的登录设备列表和出声设备选择器中

### 内容
- 首页推荐、排行榜（官方/特色/场景/语言/全球）、歌手、歌单、搜索（歌曲/专辑/歌手/歌单）
- 歌词：支持原文与翻译，可切换是否显示翻译
- 收藏、播放历史、下载（含歌词文件）

### 体验
- 首次启动「用户协议与隐私政策」，需阅读 5 秒后方可同意，不同意直接退出
- 设置页分组：账号管理 / 界面设置 / 音质 / 播放音源 / 通用设置 / 关于与更新
- Apple Style 灰底白卡片界面，深色模式为黑底深色卡片；功能图标、分段选择、滑块开关和拖动控件保持一致
- 可设置主题跟随系统、浅色或深色，并选择是否让首页跟随当前平台账号展示个人推荐
- 一键清除缓存（音频缓存与图片缓存）
- **可选更新**：启动自动检查并弹窗，设置页显示红点；服务端 `minVersionCode` 固定为 0，不强制升级

---

## 目录结构

```
qy-music-android/    Android 客户端（Kotlin）
qy-music-desktop/    Windows 桌面端（Rust + egui）
qy-music-server/     服务端（Maven 多模块）
site/                官网源码
deploy/              Docker 部署文件
apk/                 Release APK 存放目录（产物不入库）
```

各端说明：

- Android：`qy-music-android/`（源码镜像，开发目录见工作区说明）
- Windows：[`qy-music-desktop/README.md`](qy-music-desktop/README.md)
- 服务端：`qy-music-server/`，部署见 `deploy/`
- 模块边界、源码同步与生成物规则：[`docs/STRUCTURE.md`](docs/STRUCTURE.md)

> 三端源码统一在 `Justin-QY/QY-MUSIC`；原桌面端独立仓库 `Justin-QY/qymusic-desktop` 已停止维护。

---

## 客户端构建

环境：JDK 17、Android SDK（compileSdk 36）、Gradle 8.13。

```bash
cd qy-music-android
./gradlew testDebugUnitTest lintVitalRelease assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`

- 包名：`com.qymusic.app`
- 服务端地址在 `app/src/main/java/com/qymusic/app/config/Api.kt` 的 `BASE_API` 中配置
- 签名配置读取项目根目录的 `keystore.properties`（不入库），格式：

```properties
storeFile=/path/to/your.jks
storePassword=******
keyAlias=******
keyPassword=******
```

## 下载

- **最新 Release**：<https://github.com/Justin-QY/QY-MUSIC/releases/latest>
- **全部版本**：<https://github.com/Justin-QY/QY-MUSIC/releases>
- **客户端更新接口**：`https://api.qyder.com/app/update.json`

Android 客户端内置更新时优先请求自有服务器，失败会自动切换到 GitHub Release；Android 与 Windows 使用独立更新清单，互不覆盖。
桌面端可在设置页在线检查并下载更新。Windows 发行包为 ZIP，请解压后运行，压缩包内需同时保留 `QY-MUSIC-Desktop-*.exe` 与 `WebView2Loader.dll`。

---

## 服务端部署

```bash
cd qy-music-server
mvn -Pprod -DskipTests package

# 或使用 Docker
cd ../deploy
chmod +x deploy.sh
./deploy.sh
```

默认端口 `8002`，需要 MySQL 与 Redis。

### 关键配置 `application.yml`

```yaml
api:
  auth:
    salt: QYMusicNativeSalt   # 客户端签名盐，需与客户端一致

app:
  min-version-code: 0             # 0 = 不强制更新，更新为可选
  update:
    dir: /opt/qy-music/update # 双端更新清单与 APK 所在目录
```

更新目录结构：

```
/opt/qy-music/update/
├── update.json             # Windows 桌面端更新清单
├── android-update.json     # Android 更新清单
└── qy-music-2.0.2.apk      # Android 最新 APK
```

`android-update.json` 示例：

```json
{
  "versionCode": 202,
  "versionName": "2.0.2",
  "url": "/app/qy-music-2.0.2.apk",
  "backupUrl": "https://github.com/Justin-QY/QY-MUSIC/releases/download/v2.0.2-b202/QY-MUSIC-2.0.2.apk",
  "size": 9731464,
  "md5": "192947c325727acdc91b71bc8961528d",
  "minVersionCode": 0,
  "force": false,
  "updateTime": "2026-12-11",
  "changelog": "1. 优化稳定性"
}
```

客户端会通过 `X-Client-Platform` 请求头选择更新清单；旧版 Android 客户端通过 `okhttp/` User-Agent 识别，Windows 桌面端继续读取 `update.json`。Windows 更新包通过清单中的 `desktopUrl` 指向 GitHub Release 内的 ZIP 文件。

---

## 主要接口

| 接口 | 说明 |
|---|---|
| `GET /search/netease` | 网易云搜索 |
| `GET /kg/search` | 酷狗搜索 |
| `GET /qq/search` | QQ 音乐搜索 |
| `GET /qs/search` | 汽水音乐搜索 |
| `GET /playlist/recommend` | 推荐歌单（跟随曲库） |
| `GET /play/info` | 解析播放地址（支持 `bridge`、`source`） |
| `GET /lyric/{id}?translate=` | 歌词，`translate=true` 合并翻译 |
| `GET /lx/scripts` | 服务端已加载的洛雪脚本 |
| `GET /app/update.json` | 按客户端平台返回 Android 或 Windows 更新信息（无需签名） |

接口默认需要 `Sign / Timestamp / Version` 请求头，算法为 `md5(salt + timestamp + versionCode)`。

---

## 版本记录

完整版本记录见 [GitHub Releases](https://github.com/Justin-QY/QY-MUSIC/releases)。

| 平台 | 当前版本 | 更新通道 |
|---|---|---|
| Android | 2.0.2（202） | `android-update.json` |
| Windows 桌面 | 2.0.2（202） | `update.json` |

---

## 开源与致谢

本项目在实现过程中参考并使用了以下开源项目与技术：

- [music-killer](https://github.com/guang518/music-killer)（Apache-2.0）：上游基础项目，项目名沿用其原名，与本项目现在的 QY MUSIC 命名无关
- [LX Music 落雪音乐](https://github.com/lyswhut/lx-music-desktop)：音源脚本运行机制与脚本生态
- [drakeet / drake 系列](https://github.com/liangjingkanji)：Net、BRV、Tooltip、Engine
- 感谢Qplayer提供的登陆插件思路
- AndroidX、Media3、Material Components、Glide、LitePal、KotlinX Serialization

感谢以上项目的作者与贡献者。相关代码遵循其原始开源许可（Apache-2.0），详见仓库 `LICENSE`。

## 免责声明

本项目仅用于学习与技术交流，不提供任何音源存储与分发。所有音乐信息、歌词与播放地址均来自第三方公开接口，版权归各平台与权利人所有。请勿用于商业用途，并支持正版音乐。

如权利人认为内容侵权，可通过 `qyder8@gmail.com` 联系处理。
