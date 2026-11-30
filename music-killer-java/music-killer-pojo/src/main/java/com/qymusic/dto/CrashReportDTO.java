package com.qymusic.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * 崩溃反馈请求体（客户端 CrashActivity 的「反馈」按钮）。
 */
@Data
@Schema(description = "崩溃反馈请求")
public class CrashReportDTO {

    @Schema(description = "客户端版本名")
    private String versionName;

    @Schema(description = "客户端版本号")
    private String versionCode;

    @Schema(description = "Android SDK 版本")
    private String sdk;

    @Schema(description = "机型与系统信息")
    private String system;

    @Schema(description = "崩溃日志正文，服务端会截断到 32KB")
    private String content;

    @Schema(description = "客户端生成的一次性标识")
    private String clientId;
}
