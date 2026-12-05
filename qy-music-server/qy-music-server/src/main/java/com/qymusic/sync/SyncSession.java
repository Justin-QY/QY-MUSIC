package com.qymusic.sync;

import lombok.Data;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 服务端内存中的同步会话。
 */
@Data
public class SyncSession {
    private String id;
    private String code;
    /** 归属账号；账号登录后的会话按账号复用 */
    private Long userId;
    private String ownerDeviceId;
    private String activeDeviceId;
    private long createdAt;
    private long lastAccess;

    private final Map<String, SyncDevice> devices = new ConcurrentHashMap<>();
    private final SyncState state = new SyncState();
    private final java.util.List<SyncTrack> queue = new java.util.concurrent.CopyOnWriteArrayList<>();

    public SyncDevice device(String deviceId) {
        return deviceId == null ? null : devices.get(deviceId);
    }

    public Map<String, SyncDevice> devices() {
        return new LinkedHashMap<>(devices);
    }
}
