package com.qymusic.sync;

import lombok.Data;

/**
 * 跨设备同步用的歌曲信息。
 *
 * <p>只同步元信息和 ID，播放地址由各设备自己向服务端解析。
 * 不直接传播放 URL，避免 URL 的 IP / 时效限制导致另一台设备放不了。</p>
 */
@Data
public class SyncTrack {
    private Long id;
    private String source;
    private String sourceId;
    private String name;
    private String artist;
    private String album;
    private Long duration;
    private String pic;
    private Long albumId;
    private Long artistId;
    private Boolean hasMv;
    private String mvId;
}
