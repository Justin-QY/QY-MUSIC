package com.qymusic.mapper;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 启动时确保崩溃反馈表存在。
 *
 * <p>线上数据库不是每次发版都重新初始化，用 CREATE TABLE IF NOT EXISTS 避免
 * 新版本上线后第一次反馈直接报「表不存在」。</p>
 */
@Slf4j
@Component
public class CrashReportSchema {

    @Resource
    private JdbcTemplate jdbcTemplate;

    @PostConstruct
    public void ensureTable() {
        try {
            jdbcTemplate.execute("""
                    CREATE TABLE IF NOT EXISTS `crash_report` (
                      `id`            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '唯一id',
                      `version_name`  VARCHAR(32)  DEFAULT NULL COMMENT '客户端版本名',
                      `version_code`  VARCHAR(32)  DEFAULT NULL COMMENT '客户端版本号',
                      `sdk`           VARCHAR(16)  DEFAULT NULL COMMENT 'Android SDK 版本',
                      `system_info`   VARCHAR(128) DEFAULT NULL COMMENT '机型与系统信息',
                      `content`       TEXT         NOT NULL COMMENT '崩溃日志正文',
                      `client_id`     VARCHAR(64)  DEFAULT NULL COMMENT '客户端一次性标识',
                      `ip`            VARCHAR(64)  DEFAULT NULL COMMENT '提交方 IP',
                      `create_time`   DATETIME     DEFAULT CURRENT_TIMESTAMP COMMENT '提交时间',
                      PRIMARY KEY (`id`),
                      KEY `idx_create_time` (`create_time`)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='崩溃反馈'
                    """);
        } catch (Exception e) {
            // 数据库暂时不可用不应该拖垮服务启动；反馈接口失败只影响单个请求
            log.warn("初始化 crash_report 表失败: {}", e.getMessage());
        }
    }
}
