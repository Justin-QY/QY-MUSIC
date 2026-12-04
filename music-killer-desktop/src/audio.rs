use std::fs::File;
use std::io::BufReader;
use std::path::PathBuf;
use std::sync::mpsc::{channel, Receiver, Sender};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use rodio::{Decoder, OutputStream, Sink};

pub enum AudioCmd {
    Load { path: PathBuf, duration: f64 },
    SetPaused(bool),
    Seek(f64),
    SetVolume(f32),
    Stop,
}

#[derive(Default)]
pub struct AudioStatus {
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
    let stream = OutputStream::try_default();
    let (_stream, handle) = match stream {
        Ok(v) => v,
        Err(e) => {
            status.lock().unwrap().error = Some(format!("音频设备初始化失败：{e}"));
            return;
        }
    };

    let mut sink: Option<Sink> = None;
    let mut volume: f32 = 0.8;
    let mut loaded = false;

    loop {
        match rx.recv_timeout(Duration::from_millis(100)) {
            Ok(AudioCmd::Load { path, duration }) => {
                if let Some(old) = sink.take() {
                    old.stop();
                }
                let new_sink = match Sink::try_new(&handle) {
                    Ok(s) => s,
                    Err(e) => {
                        status.lock().unwrap().error = Some(format!("播放器初始化失败：{e}"));
                        continue;
                    }
                };
                new_sink.set_volume(volume);
                let file = match File::open(&path) {
                    Ok(f) => f,
                    Err(e) => {
                        status.lock().unwrap().error = Some(format!("打开音频失败：{e}"));
                        continue;
                    }
                };
                let decoder = match Decoder::new(BufReader::new(file)) {
                    Ok(d) => d,
                    Err(e) => {
                        status.lock().unwrap().error = Some(format!("解码音频失败：{e}"));
                        continue;
                    }
                };
                new_sink.append(decoder);
                new_sink.play();
                sink = Some(new_sink);
                loaded = true;
                let mut st = status.lock().unwrap();
                st.position = 0.0;
                st.duration = duration;
                st.playing = true;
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
