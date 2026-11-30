package com.qymusic.controller;

import com.qymusic.annotation.RateLimit;
import com.qymusic.dto.CrashReportDTO;
import com.qymusic.entity.CrashReport;
import com.qymusic.enums.RateLimitType;
import com.qymusic.mapper.CrashReportMapper;
import com.qymusic.result.Result;
import com.qymusic.utils.IPUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 意见反馈。
 *
 * <p>目前只有崩溃日志反馈：崩溃页的「反馈」按钮把日志 POST 到这里入库。</p>
 *
 * <p>安全措施：</p>
 * <ul>
 *   <li>走 {@code ApiAuthFilter}，必须携带 10 秒内的 Timestamp 与正确 Sign；</li>
 *   <li>按 IP 限流，防止被刷；</li>
 *   <li>所有字段截断到固定长度，日志正文最多 32KB；</li>
 *   <li>文件名/表字段全部由服务端生成，不把客户端内容拼进 SQL 或日志路径。</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/feedback")
@Tag(name = "意见反馈")
public class FeedbackController {

    /** 日志正文上限，与客户端截断长度一致 */
    private static final int MAX_CONTENT_LENGTH = 32 * 1024;

    @Resource
    private CrashReportMapper crashReportMapper;

    @PostMapping(value = "/crash", consumes = MediaType.APPLICATION_JSON_VALUE)
    @RateLimit(time = 60, count = 3, limitType = RateLimitType.IP, message = "反馈提交过于频繁，请稍后再试")
    @Operation(summary = "提交崩溃日志")
    public Result<Void> crash(@RequestBody CrashReportDTO dto, HttpServletRequest request) {
        if (dto == null || !StringUtils.hasText(dto.getContent())) {
            return Result.error("日志内容为空");
        }

        String content = dto.getContent();
        if (content.length() > MAX_CONTENT_LENGTH) {
            content = content.substring(0, MAX_CONTENT_LENGTH);
        }

        CrashReport report = CrashReport.builder()
                .versionName(limit(dto.getVersionName(), 32))
                .versionCode(limit(dto.getVersionCode(), 32))
                .sdk(limit(dto.getSdk(), 16))
                .systemInfo(limit(dto.getSystem(), 128))
                .content(content)
                .clientId(limit(dto.getClientId(), 64))
                .ip(limit(IPUtils.getIpAddress(request), 64))
                .build();

        crashReportMapper.insert(report);
        // 只记录元信息，不把客户端日志原文写进服务端日志
        log.info("收到崩溃反馈: version={}({}), sdk={}, ip={}, length={}",
                report.getVersionName(), report.getVersionCode(), report.getSdk(),
                report.getIp(), content.length());
        return Result.success();
    }

    /** 去掉换行后截断，避免超长字段撑爆列宽 */
    private static String limit(String value, int maxLength) {
        if (value == null) {
            return null;
        }
        String text = value.replaceAll("[\\r\\n\\t]", " ").trim();
        return text.length() > maxLength ? text.substring(0, maxLength) : text;
    }
}
