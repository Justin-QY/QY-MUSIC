# QY MUSIC 的 rodio 兼容补丁

基于 crates.io rodio 0.19.0，保留 MIT / Apache-2.0 许可证。

- `ReadSeekSource` 在不改变原始游标位置的情况下获取文件长度，让 Symphonia 0.5.5 正确读取 M4A/MP4 容器。
- 初始化期间遇到 SeekError 返回解码错误，不终止音频线程。
- 修正 Symphonia 时长的小数秒到纳秒换算。

复现媒体：QQ 音乐《心房》的 M4A；旧版初始化直接 panic，界面停在 0 秒。
媒体仅保存在本地缓存，不随仓库分发。使用 QYMUSIC_TEST_AUDIO 指定本地文件，运行音频线程集成测试。
