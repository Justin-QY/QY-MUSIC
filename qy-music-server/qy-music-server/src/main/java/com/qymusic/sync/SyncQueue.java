package com.qymusic.sync;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 会话队列快照。单独接口拉取，避免每秒轮询都带上整份歌单。
 */
@Data
public class SyncQueue {
    private long version;
    private int index;
    private List<SyncTrack> queue = new ArrayList<>();
}
