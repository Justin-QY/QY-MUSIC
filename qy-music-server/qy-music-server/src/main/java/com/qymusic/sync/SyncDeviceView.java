package com.qymusic.sync;

import lombok.Data;

/**
 * 对外返回的设备信息，不包含 token。
 */
@Data
public class SyncDeviceView {
    private String id;
    private String name;
    private String platform;
    private boolean active;
    private long lastSeen;
}
