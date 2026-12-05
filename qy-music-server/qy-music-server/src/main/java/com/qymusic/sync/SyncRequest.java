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
    private String targetDeviceId;

    private SyncTrack track;
    private List<SyncTrack> queue;
}
