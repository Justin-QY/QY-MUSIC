# App 在线更新目录

放两个文件，后端会自动对外提供：

- `update.json`：Windows 桌面端版本信息
- `android-update.json`：Android 版本信息
- `qy-music-x.y.z.apk`：安装包本体（`/app/qy-music-x.y.z.apk`）

`android-update.json` 格式：

```json
{
  "versionCode": 203,
  "versionName": "2.0.3",
  "url": "/app/qy-music-2.0.3.apk",
  "size": 9731475,
  "md5": "ffaffe71721ed05c5bbf47fbf4e9f6db",
  "changelog": "1. 新增设置页\n2. 支持在线更新",
  "updateTime": "2026-12-12",
  "force": false
}
```

发布新版本的步骤：

```bash
# 1. 上传 APK
scp QY-MUSIC-2.0.3.apk root@<server>:/opt/qy-music/update/qy-music-2.0.3.apk

# 2. 生成 MD5 / 大小
md5sum /opt/qy-music/update/qy-music-2.0.3.apk
stat -c%s /opt/qy-music/update/qy-music-2.0.3.apk

# 3. 修改 update.json（versionCode 必须大于当前线上版本）
vi /opt/qy-music/update/update.json
```

`/app/update.json` 会根据 `X-Client-Platform` 或 `User-Agent` 自动选择对应清单；旧版 Android 通过 OkHttp 请求时也会返回 Android 清单。Windows 桌面端继续读取 `update.json`。

客户端启动时会在后台检查（6 小时一次），设置页也有「检查更新」可手动触发。
下载后会校验 MD5 与签名，签名不一致的安装包不会被安装。

> 官网 `yy.qyder.com` 只作为落地页，下载按钮统一指向 GitHub Release，不再上传 APK。
> 这里的 APK 仅用于 App 内置更新（`/app/qy-music-x.y.apk`）。
