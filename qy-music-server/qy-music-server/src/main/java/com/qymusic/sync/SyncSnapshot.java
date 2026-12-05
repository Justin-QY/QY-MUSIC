package com.qymusic.sync;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 会话快照：状态 + 设备列表 + 服务器时间。
 */
@Data
public class SyncSnapshot {
    private SyncState state;
    private List<SyncDeviceView> devices = new ArrayList<>();
    private long serverTime;

    /** 仅 create / join 返回：当前设备 id 和同步 token */
    private String deviceId;
    private String token;
}
