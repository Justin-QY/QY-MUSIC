package com.qymusic.sync;

import lombok.Data;

/**
 * 会话的完整同步状态。
 *
 * <p>{@code version} 每次任意变化都自增；{@code commandVersion} 只在
 * 播放命令 / 切设备 / 换队列时自增。出声设备只在 commandVersion 变化时
 * 应用远程状态，避免自己上报进度时又被自己的上报 seek 一次。</p>
 */
@Data
public class SyncState {
    private String sessionId;
    private String code;
    private String activeDeviceId;
    private long version;
    private long commandVersion;
    private long queueVersion;
    private int queueSize;
    private boolean playing;
    private long positionMs;
    private long updatedAt;
    private int index;
    private SyncTrack track;
}
