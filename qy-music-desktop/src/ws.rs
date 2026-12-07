//! 设备同步的 WebSocket 客户端（最小实现，阻塞 I/O，跑在独立线程里）。
//!
//! 只做长连接需要的那部分：握手、文本帧收发、Ping / Pong、关闭帧。
//! 用 native-tls（系统证书），不额外引入异步 TLS 依赖。

use std::io::{ErrorKind, Read, Write};
use std::net::TcpStream;
use std::time::Duration;

use native_tls::TlsStream;
use rand::RngCore;
use sha1::{Digest, Sha1};

const WS_HOST: &str = "api.qyder.com";

pub enum Incoming {
    /// 一条完整的文本消息
    Text(String),
    /// 这一小段时间里没有数据（用来定时发 Ping）
    Idle,
    Alive,
    /// 对方关闭了连接
    Closed,
}

pub struct WsConn {
    stream: TlsStream<TcpStream>,
    buf: Vec<u8>,
    fragments: Vec<u8>,
    fragmented: bool,
}

impl WsConn {
    /// 建立长连接：TLS + WebSocket 握手
    pub fn connect(path: &str, headers: &[(String, String)]) -> Result<WsConn, String> {
        let tcp = TcpStream::connect((WS_HOST, 443)).map_err(|e| format!("连接失败：{e}"))?;
        tcp.set_nodelay(true).ok();
        // 读取超时要在 TLS 握手之前设在 TCP 上，之后拿不到底层流了
        tcp.set_read_timeout(Some(Duration::from_secs(10))).ok();
        tcp.set_write_timeout(Some(Duration::from_secs(10))).ok();
        let connector = native_tls::TlsConnector::builder()
            .build()
            .map_err(|e| format!("TLS 初始化失败：{e}"))?;
        let mut stream = connector
            .connect(WS_HOST, tcp)
            .map_err(|e| format!("TLS 握手失败：{e}"))?;

        // 握手请求
        let mut key_bytes = [0u8; 16];
        rand::thread_rng().fill_bytes(&mut key_bytes);
        let key = base64(&key_bytes);
        let mut request = format!(
            "GET {path} HTTP/1.1\r\nHost: {WS_HOST}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\
             Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n"
        );
        for (name, value) in headers {
            if name.contains(['\r', '\n']) || value.contains(['\r', '\n']) {
                return Err("无效请求头".into());
            }
            request.push_str(&format!("{name}: {value}\r\n"));
        }
        request.push_str("\r\n");
        stream
            .write_all(request.as_bytes())
            .map_err(|e| format!("发送握手失败：{e}"))?;

        // 读响应头
        let mut buf = Vec::new();
        let mut byte = [0u8; 1];
        loop {
            let n = stream
                .read(&mut byte)
                .map_err(|e| format!("读取握手失败：{e}"))?;
            if n == 0 {
                return Err("握手被中断".to_string());
            }
            buf.push(byte[0]);
            if buf.ends_with(b"\r\n\r\n") {
                break;
            }
            if buf.len() > 16 * 1024 {
                return Err("握手响应异常".to_string());
            }
        }
        let head = String::from_utf8_lossy(&buf).to_string();
        if !head.starts_with("HTTP/1.1 101") {
            let status = head.lines().next().unwrap_or("").to_string();
            return Err(format!("握手被拒绝：{status}"));
        }
        let accept = head
            .lines()
            .filter_map(|line| line.split_once(':'))
            .find(|(name, _)| name.eq_ignore_ascii_case("Sec-WebSocket-Accept"))
            .map(|(_, value)| value.trim());
        let expected = base64(&Sha1::digest(
            format!("{key}258EAFA5-E914-47DA-95CA-C5AB0DC85B11").as_bytes(),
        ));
        if accept != Some(expected.as_str()) {
            return Err("长连接握手校验失败".into());
        }
        stream
            .get_ref()
            .set_read_timeout(Some(Duration::from_millis(500)))
            .ok();
        Ok(WsConn {
            stream,
            buf: Vec::new(),
            fragments: Vec::new(),
            fragmented: false,
        })
    }

    fn fill(&mut self, need: usize) -> Result<bool, String> {
        while self.buf.len() < need {
            let mut tmp = [0u8; 4096];
            match self.stream.read(&mut tmp) {
                Ok(0) => return Err("连接已断开".to_string()),
                Ok(n) => self.buf.extend_from_slice(&tmp[..n]),
                Err(e) if matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut) => {
                    return Ok(true)
                }
                Err(e) => return Err(format!("读取失败：{e}")),
            }
        }
        Ok(true)
    }

    /// 等下一条消息；半秒没有数据就返回 Idle
    pub fn recv(&mut self) -> Result<Incoming, String> {
        loop {
            // 帧头
            let _ = self.fill(2)?;
            if self.buf.len() < 2 {
                return Ok(Incoming::Idle);
            }
            let b0 = self.buf[0];
            let b1 = self.buf[1];
            let opcode = b0 & 0x0f;
            let masked = b1 & 0x80 != 0;
            let len7 = (b1 & 0x7f) as u64;
            let mut offset = 2usize;
            let mut len = len7;
            if len7 == 126 {
                let _ = self.fill(4)?;
                if self.buf.len() < 4 {
                    return Ok(Incoming::Idle);
                }
                len = u16::from_be_bytes([self.buf[2], self.buf[3]]) as u64;
                offset = 4;
            } else if len7 == 127 {
                let _ = self.fill(10)?;
                if self.buf.len() < 10 {
                    return Ok(Incoming::Idle);
                }
                let mut bytes = [0u8; 8];
                bytes.copy_from_slice(&self.buf[2..10]);
                len = u64::from_be_bytes(bytes);
                offset = 10;
            }
            let mut mask = [0u8; 4];
            if masked {
                let _ = self.fill(offset + 4)?;
                if self.buf.len() < offset + 4 {
                    return Ok(Incoming::Idle);
                }
                mask.copy_from_slice(&self.buf[offset..offset + 4]);
                offset += 4;
            }
            if len > 4 * 1024 * 1024 {
                return Err("消息过大".to_string());
            }
            let total = offset + len as usize;
            let _ = self.fill(total)?;
            if self.buf.len() < total {
                return Ok(Incoming::Idle);
            }
            let mut payload: Vec<u8> = self.buf[offset..total].to_vec();
            self.buf.drain(..total);
            if masked {
                for (i, byte) in payload.iter_mut().enumerate() {
                    *byte ^= mask[i % 4];
                }
            }

            let finished = b0 & 0x80 != 0;
            if b0 & 0x70 != 0 || masked {
                return Err("无效长连接数据帧".into());
            }
            match opcode {
                0x1 => {
                    if self.fragmented {
                        return Err("消息分片顺序错误".into());
                    }
                    if finished {
                        return String::from_utf8(payload)
                            .map(Incoming::Text)
                            .map_err(|_| "文本编码无效".into());
                    }
                    self.fragments = payload;
                    self.fragmented = true;
                }
                0x0 => {
                    if !self.fragmented || self.fragments.len() + payload.len() > 4 * 1024 * 1024 {
                        return Err("消息分片无效".into());
                    }
                    self.fragments.extend_from_slice(&payload);
                    if finished {
                        self.fragmented = false;
                        return String::from_utf8(std::mem::take(&mut self.fragments))
                            .map(Incoming::Text)
                            .map_err(|_| "文本编码无效".into());
                    }
                }
                0x8 => return Ok(Incoming::Closed),
                0x9 => {
                    // Ping -> Pong
                    self.write_frame(0xA, &payload)?;
                    return Ok(Incoming::Alive);
                }
                0xA => return Ok(Incoming::Alive),
                _ => {}
            }
        }
    }

    pub fn send_text(&mut self, text: &str) -> Result<(), String> {
        self.write_frame(0x1, text.as_bytes())
    }

    pub fn send_ping(&mut self) -> Result<(), String> {
        self.write_frame(0x9, &[])
    }

    pub fn close(&mut self) {
        let _ = self.write_frame(0x8, &[]);
    }

    /// 客户端发出的帧必须掩码
    fn write_frame(&mut self, opcode: u8, payload: &[u8]) -> Result<(), String> {
        let mut header = vec![0x80 | opcode];
        let len = payload.len();
        if len < 126 {
            header.push(0x80 | len as u8);
        } else if len <= 0xffff {
            header.push(0x80 | 126);
            header.extend_from_slice(&(len as u16).to_be_bytes());
        } else {
            header.push(0x80 | 127);
            header.extend_from_slice(&(len as u64).to_be_bytes());
        }
        let mut mask = [0u8; 4];
        rand::thread_rng().fill_bytes(&mut mask);
        header.extend_from_slice(&mask);
        let mut masked = Vec::with_capacity(len);
        for (i, byte) in payload.iter().enumerate() {
            masked.push(byte ^ mask[i % 4]);
        }
        self.stream
            .write_all(&header)
            .and_then(|_| self.stream.write_all(&masked))
            .map_err(|e| format!("发送失败：{e}"))
    }
}

fn base64(bytes: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::new();
    for chunk in bytes.chunks(3) {
        let b = [
            chunk[0],
            *chunk.get(1).unwrap_or(&0),
            *chunk.get(2).unwrap_or(&0),
        ];
        let n = ((b[0] as u32) << 16) | ((b[1] as u32) << 8) | b[2] as u32;
        out.push(TABLE[(n >> 18) as usize & 63] as char);
        out.push(TABLE[(n >> 12) as usize & 63] as char);
        out.push(if chunk.len() > 1 {
            TABLE[(n >> 6) as usize & 63] as char
        } else {
            '='
        });
        out.push(if chunk.len() > 2 {
            TABLE[n as usize & 63] as char
        } else {
            '='
        });
    }
    out
}
