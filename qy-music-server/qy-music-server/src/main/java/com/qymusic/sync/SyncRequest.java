package com.qymusic.sync;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 同步接口的统一请求体。
 */
@Data
public class SyncRequest {
    private String sessionId;
    private String deviceId;
    private String deviceName;
    private String platform;
    private String code;

    /** 命令类型：play/pause/toggle/seek/next/prev/playIndex/setQueue/select */
    private String type;
    private Long positionMs;
    private Integer index;
    private Boolean playing;
    /** 出声设备已执行的命令版本，防止命令执行前的旧上报覆盖暂停/切歌。 */
    private Long appliedCommandVersion;
    private String targetDeviceId;

    private SyncTrack track;
    private List<SyncTrack> queue;
}
