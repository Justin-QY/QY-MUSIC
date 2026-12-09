# QY MUSIC 1.0.57（103）

## 本次更新

- 新增电脑端与手机端 MV 播放，支持网易云、QQ 音乐、酷狗三平台；电脑端使用独立 WebView2 播放窗口。
- 新增 Windows 在线检查与下载更新，可直接将新版保存到系统下载目录。
- 优化稳定性。
- 手机端重新布局账户登录、账户注册、找回密码页面，改为居中卡片表单，并统一使用 4 位图形验证码。

## 验证

- Android Release lint：`0 errors`。
- Android 正式签名 APK 构建与签名校验通过。
- Windows：`cargo test --release` 通过，正式 Release 构建通过。
- Windows 正式包使用 ZIP，内含 `QY-MUSIC-Desktop-1.0.57.exe` 与 `WebView2Loader.dll`。
- 服务端三平台 MV 解析与 Range 播放已上线验证。
- 正式 APK、Windows 包和更新清单完成 SHA-256 / MD5 校验。
