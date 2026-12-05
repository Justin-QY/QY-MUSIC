package com.qymusic.sync;

import lombok.Data;

/**
 * 同步会话里的设备（内部使用，token 不对外返回）。
 */
@Data
public class SyncDevice {
    private String id;
    private String name;
    private String platform;
    private String token;
    private long lastSeen;
    private boolean active;
}
