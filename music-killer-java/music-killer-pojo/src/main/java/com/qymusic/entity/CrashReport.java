package com.qymusic.entity;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 客户端崩溃反馈。
 *
 * <p>只保存崩溃堆栈和设备/版本信息，不保存账号 Cookie、播放记录等个人数据。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Schema(description = "崩溃反馈")
public class CrashReport {

    @Schema(description = "唯一id")
    private Long id;

    @Schema(description = "客户端版本名，例如 1.0.42")
    private String versionName;

    @Schema(description = "客户端版本号，例如 87")
    private String versionCode;

    @Schema(description = "Android SDK 版本，例如 37")
    private String sdk;

    @Schema(description = "机型与系统信息")
    private String systemInfo;

    @Schema(description = "崩溃日志正文")
    private String content;

    @Schema(description = "客户端生成的一次性标识")
    private String clientId;

    @Schema(description = "提交方 IP")
    private String ip;
}
