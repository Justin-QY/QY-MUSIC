use std::fs::File;
use std::io::{BufReader, Read, Seek, SeekFrom};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc::{channel, Receiver, Sender};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use rodio::{Decoder, OutputStream, Sink};

fn safe_decoder<R: Read + Seek + Send + Sync + 'static>(reader: R) -> Result<Decoder<R>, String> {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| Decoder::new(reader)))
        .map_err(|_| "音频解码器异常，请重试或切换歌曲".to_string())?
        .map_err(|e| e.to_string())
}

pub enum AudioCmd {
    Load {
        path: PathBuf,
        duration: f64,
        token: u64,
        position: f64,
        playing: bool,
        command_version: i64,
        /// 正在边下载边播放时，用它知道文件写到了哪里
        stream: Option<Arc<DownloadState>>,
    },
    SetPaused(bool),
    ApplySync {
        position: f64,
        playing: bool,
        command_version: i64,
    },
    Seek(f64),
    SetVolume(f32),
    Stop,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn invalid_media_returns_error() {
        assert!(safe_decoder(std::io::Cursor::new(b"not an audio file".to_vec())).is_err());
    }

    /// 覆盖真实 M4A 的初始化、时长、解码及跳转；不要求音频输出设备。
    #[test]
    #[ignore]
    fn cached_media_decodes_and_seeks() {
        use rodio::Source;
        let file = File::open(std::env::var("QYMUSIC_TEST_AUDIO").expect("测试音频路径")).unwrap();
        let mut decoder = safe_decoder(BufReader::new(file)).expect("解码不能 panic");
        assert!(decoder.channels() > 0);
        assert!(decoder.sample_rate() > 0);
        assert!(decoder.total_duration().unwrap().as_secs_f64() > 90.0);
        assert!(decoder.by_ref().take(48000).any(|sample| sample != 0));
        decoder.try_seek(Duration::from_secs(60)).unwrap();
        assert!(decoder.by_ref().take(48000).any(|sample| sample != 0));
    }

    /// 需要本机音频设备和 QYMUSIC_TEST_AUDIO 指定的媒体文件；用于发版前验证真实音频线程。
    #[test]
    #[ignore]
    fn resume_paused_track_and_ack_remote_controls() {
        let path = PathBuf::from(std::env::var("QYMUSIC_TEST_AUDIO").expect("测试音频路径"));
        let audio = spawn();
        audio
            .tx
            .send(AudioCmd::Load {
                path,
                duration: 218.0,
                stream: None,
                token: 7,
                position: 60.0,
                playing: false,
                command_version: 10,
            })
            .unwrap();
        let deadline = std::time::Instant::now() + Duration::from_secs(15);
        loop {
            let st = audio.status.lock().unwrap();
            assert!(st.error.is_none(), "{:?}", st.error);
            if st.token == 7 {
                assert_eq!(st.command_version, 10);
                assert!(!st.playing);
                assert!((st.position - 60.0).abs() < 0.1);
                break;
            }
            assert!(std::time::Instant::now() < deadline, "音频线程未确认加载");
            drop(st);
            std::thread::sleep(Duration::from_millis(50));
        }
        audio
            .tx
            .send(AudioCmd::ApplySync {
                position: 60.0,
                playing: true,
                command_version: 11,
            })
            .unwrap();
        std::thread::sleep(Duration::from_secs(2));
        {
            let st = audio.status.lock().unwrap();
            assert!(st.error.is_none(), "{:?}", st.error);
            assert_eq!(st.command_version, 11);
            assert!(st.playing);
            assert!(st.position > 61.0, "实际进度={}", st.position);
        }
        audio
            .tx
            .send(AudioCmd::ApplySync {
                position: 90.0,
                playing: false,
                command_version: 12,
            })
            .unwrap();
        std::thread::sleep(Duration::from_millis(300));
        let st = audio.status.lock().unwrap();
        assert_eq!(st.command_version, 12);
        assert!(!st.playing);
        assert!((st.position - 90.0).abs() < 0.1);
        audio.tx.send(AudioCmd::Stop).unwrap();
    }
}

/// 边下载边播放的进度，由下载任务更新、音频线程读取
#[derive(Default)]
pub struct DownloadState {
    /// 已经写入文件的字节数
    pub len: AtomicU64,
    /// 文件总大小（响应头里有 Content-Length 时才有）
    pub total: AtomicU64,
    /// 第一批数据已经落盘
    pub started: AtomicBool,
    pub done: AtomicBool,
    pub failed: AtomicBool,
}

/// 读取一个还在被写入的文件：读到当前末尾时等待，直到下载完成或失败。
pub struct GrowingFile {
    file: File,
    state: Arc<DownloadState>,
}

impl GrowingFile {
    pub fn open(path: &std::path::Path, state: Arc<DownloadState>) -> std::io::Result<Self> {
        Ok(Self {
            file: File::open(path)?,
            state,
        })
    }
}

impl Read for GrowingFile {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        loop {
            let available = self.state.len.load(Ordering::Acquire);
            let position = self.file.stream_position()?;
            if position < available {
                // 只读到已经写入的末尾，不越界
                let limit = (available - position).min(buf.len() as u64) as usize;
                return self.file.read(&mut buf[..limit]);
            }
            if self.state.done.load(Ordering::Acquire) {
                return Ok(0);
            }
            if self.state.failed.load(Ordering::Acquire) {
                return Err(std::io::Error::new(
                    std::io::ErrorKind::Other,
                    "音频下载中断",
                ));
            }
            std::thread::sleep(Duration::from_millis(30));
        }
    }
}

impl Seek for GrowingFile {
    fn seek(&mut self, pos: SeekFrom) -> std::io::Result<u64> {
        match pos {
            SeekFrom::End(offset) => {
                let total = self.state.total.load(Ordering::Acquire);
                if total == 0 {
                    return Err(std::io::Error::new(
                        std::io::ErrorKind::Unsupported,
                        "文件大小未知",
                    ));
                }
                let target = total as i64 + offset;
                if target < 0 {
                    return Err(std::io::Error::new(
                        std::io::ErrorKind::InvalidInput,
                        "seek 到文件开头之前",
                    ));
                }
                self.file.seek(SeekFrom::Start(target as u64))
            }
            other => self.file.seek(other),
        }
    }
}

#[derive(Default)]
pub struct AudioStatus {
    pub available: bool,
    pub token: u64,
    pub command_version: i64,
    pub position: f64,
    pub duration: f64,
    pub playing: bool,
    pub ended: bool,
    pub error: Option<String>,
}

pub struct AudioHandle {
    pub tx: Sender<AudioCmd>,
    pub status: Arc<Mutex<AudioStatus>>,
}

pub fn spawn() -> AudioHandle {
    let (tx, rx) = channel::<AudioCmd>();
    let status = Arc::new(Mutex::new(AudioStatus::default()));
    let thread_status = status.clone();

    std::thread::Builder::new()
        .name("qymusic-audio".to_string())
        .spawn(move || audio_loop(rx, thread_status))
        .expect("无法启动音频线程");

    AudioHandle { tx, status }
}

fn audio_loop(rx: Receiver<AudioCmd>, status: Arc<Mutex<AudioStatus>>) {
    let mut notified = false;
    let (_stream, handle) = loop {
        match OutputStream::try_default() {
            Ok(v) => break v,
            Err(e) => {
                if !notified {
                    status.lock().unwrap().error =
                        Some(format!("音频设备暂不可用：{e}，连接扬声器后将自动重试"));
                    notified = true;
                }
                std::thread::sleep(Duration::from_secs(2));
            }
        }
    };
    status.lock().unwrap().available = true;

    let mut sink: Option<Sink> = None;
    let mut volume: f32 = 0.8;
    let mut loaded = false;

    loop {
        match rx.recv_timeout(Duration::from_millis(100)) {
            Ok(AudioCmd::Load {
                path,
                duration,
                stream,
                token,
                position,
                playing,
                command_version,
            }) => {
                if let Some(old) = sink.take() {
                    old.stop();
                }
                loaded = false;
                {
                    let mut st = status.lock().unwrap();
                    st.playing = false;
                    st.ended = false;
                }
                let new_sink = match Sink::try_new(&handle) {
                    Ok(s) => s,
                    Err(e) => {
                        status.lock().unwrap().error = Some(format!("播放器初始化失败：{e}"));
                        continue;
                    }
                };
                new_sink.set_volume(volume);
                new_sink.pause();
                let load_error: Option<String> = match stream {
                    // 文件还在下载：从已写入的部分开始解码，后面的数据到了自动接着放。
                    // 下载中的数据在 `xxx.part` 里，全部下完才会改名成最终文件名，所以这里读 part
                    Some(state) => {
                        let mut part = path.clone();
                        part.set_extension("part");
                        match GrowingFile::open(&part, state) {
                            Ok(file) => safe_decoder(BufReader::new(file))
                                .map(|decoder| new_sink.append(decoder))
                                .err()
                                .map(|e| format!("解码音频失败：{e}")),
                            Err(e) => Some(format!("打开音频失败：{e}")),
                        }
                    }
                    None => match File::open(&path) {
                        Ok(file) => safe_decoder(BufReader::new(file))
                            .map(|decoder| new_sink.append(decoder))
                            .err()
                            .map(|e| format!("解码音频失败：{e}")),
                        Err(e) => Some(format!("打开音频失败：{e}")),
                    },
                };
                if let Some(error) = load_error {
                    status.lock().unwrap().error = Some(error);
                    continue;
                }
                let target = position.clamp(0.0, duration.max(0.0));
                if target > 0.0 {
                    if let Err(e) = new_sink.try_seek(Duration::from_secs_f64(target)) {
                        status.lock().unwrap().error = Some(format!("恢复播放进度失败：{e}"));
                        continue;
                    }
                }
                if playing {
                    new_sink.play();
                } else {
                    new_sink.pause();
                }
                sink = Some(new_sink);
                loaded = true;
                let mut st = status.lock().unwrap();
                st.token = token;
                st.command_version = command_version;
                st.position = target;
                st.duration = duration;
                st.playing = playing;
                st.ended = false;
                st.error = None;
            }
            Ok(AudioCmd::SetPaused(paused)) => {
                if let Some(s) = sink.as_ref() {
                    if paused {
                        s.pause();
                    } else if !s.empty() {
                        s.play();
                    }
                    let mut st = status.lock().unwrap();
                    st.playing = !paused && !s.empty();
                }
            }
            Ok(AudioCmd::ApplySync {
                position,
                playing,
                command_version,
            }) => {
                if let Some(s) = sink.as_ref() {
                    let target = position.clamp(0.0, status.lock().unwrap().duration.max(0.0));
                    let current = status.lock().unwrap().position;
                    if (current - target).abs() > 1.5 {
                        if let Err(e) = s.try_seek(Duration::from_secs_f64(target)) {
                            status.lock().unwrap().error = Some(format!("调整播放进度失败：{e}"));
                            continue;
                        }
                    }
                    if playing && !s.empty() {
                        s.play();
                    } else {
                        s.pause();
                    }
                    let mut st = status.lock().unwrap();
                    st.position = if (current - target).abs() > 1.5 {
                        target
                    } else {
                        current
                    };
                    st.playing = playing && !s.empty();
                    st.command_version = command_version;
                    st.ended = false;
                }
            }
            Ok(AudioCmd::Seek(pos)) => {
                if let Some(s) = sink.as_ref() {
                    let duration = status.lock().unwrap().duration;
                    let target = pos.clamp(0.0, duration.max(0.0));
                    if s.try_seek(Duration::from_secs_f64(target)).is_ok() {
                        let mut st = status.lock().unwrap();
                        st.position = target;
                        st.ended = false;
                    }
                }
            }
            Ok(AudioCmd::SetVolume(v)) => {
                volume = v.clamp(0.0, 1.0);
                if let Some(s) = sink.as_ref() {
                    s.set_volume(volume);
                }
            }
            Ok(AudioCmd::Stop) => {
                if let Some(s) = sink.take() {
                    s.stop();
                }
                loaded = false;
                let mut st = status.lock().unwrap();
                st.playing = false;
                st.position = 0.0;
                st.ended = false;
            }
            Err(std::sync::mpsc::RecvTimeoutError::Timeout) => {}
            Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => break,
        }

        if let Some(s) = sink.as_ref() {
            let mut st = status.lock().unwrap();
            if st.playing {
                st.position = s.get_pos().as_secs_f64();
            }
            if loaded && st.playing && s.empty() {
                // 播放自然结束：只上报一次，由界面消费
                loaded = false;
                st.playing = false;
                st.ended = true;
                if st.duration > 0.0 {
                    st.position = st.duration;
                }
            }
        }
    }
}
