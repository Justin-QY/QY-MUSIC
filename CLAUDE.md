# QYmusic 仓库（客户端镜像 + Java 服务端）

完整工作区说明见 `C:\OldData\mk\CLAUDE.md`。

## 内容

- `qy-music-android/`：Android 客户端**镜像**。真正开发目录是 `C:\OldData\mk\android\workspace`，改完需要同步过来再提交。
- `qy-music-desktop/`：Windows 桌面端（Rust + egui）。本地编译目录是 `C:\Users\GM\Desktop\qymusic-desktop`；原独立仓库 `Justin-QY/qymusic-desktop` 已停止维护。
- `qy-music-server/`：Spring Boot 服务端源码（Maven），线上 jar 为 `/opt/qy-music/qy-music-server.jar`，容器 `qy-music-backend`。
- `deploy/`：服务端部署相关文件。

## 客户端同步

```powershell
robocopy C:\OldData\mk\android\workspace\app\src\main `
  C:\OldData\mk\QYmusic\qy-music-android\app\src\main /MIR
Copy-Item C:\OldData\mk\android\workspace\app\build.gradle.kts `
  C:\OldData\mk\QYmusic\qy-music-android\app\build.gradle.kts -Force
```

## 服务端构建

```powershell
cd C:\OldData\mk\QYmusic\qy-music-server
..\..\apache-maven-3.9.16\bin\mvn.cmd -DskipTests package
```

- 部署前先确认线上 jar 与源码版本一致
- 不要直接改服务器上的 jar；改源码后构建、上传、`docker restart qy-music-backend`
- 音源脚本目录：服务器 `/opt/qy-music/lx`（当前 3 个脚本）

## 提交与发版

- 提交前确认 `app/src/main` 已同步
- Release 只上传 APK，tag：`v<版本>-b<versionCode>`
- **打包/部署前必须得到用户确认**

SSH 私钥：`C:\OldData\mk\mk_deploy`（不要提交，不要输出内容）。
