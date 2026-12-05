package com.qymusic.account;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 启动时确保账号相关表存在。
 *
 * <p>线上库不会每次发版重新初始化，所以用 CREATE TABLE IF NOT EXISTS 兜底，
 * 避免新版本上线后第一次注册直接报「表不存在」。</p>
 */
@Slf4j
@Component
public class AccountSchema {

    @Resource
    private JdbcTemplate jdbcTemplate;

    @PostConstruct
    public void ensureTables() {
        try {
            jdbcTemplate.execute("""
                    CREATE TABLE IF NOT EXISTS `account` (
                      `id`            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '账号 id',
                      `email`         VARCHAR(64)  NOT NULL COMMENT '登录邮箱（小写）',
                      `password_hash` VARCHAR(255) NOT NULL COMMENT 'PBKDF2 密码哈希',
                      `status`        TINYINT      NOT NULL DEFAULT 1 COMMENT '1=正常 0=禁用',
                      `created_at`    DATETIME     DEFAULT CURRENT_TIMESTAMP COMMENT '注册时间',
                      `last_login_at` DATETIME     DEFAULT NULL COMMENT '最近登录时间',
                      PRIMARY KEY (`id`),
                      UNIQUE KEY `uk_email` (`email`)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='QY 账号'
                    """);
        } catch (Exception e) {
            log.warn("初始化 account 表失败: {}", e.getMessage());
        }

        try {
            jdbcTemplate.execute("""
                    CREATE TABLE IF NOT EXISTS `cloud_credential` (
                      `id`         BIGINT      NOT NULL AUTO_INCREMENT,
                      `account_id` BIGINT      NOT NULL COMMENT '账号 id',
                      `platform`   VARCHAR(16) NOT NULL COMMENT 'wy / qq / kg',
                      `payload`    TEXT        NOT NULL COMMENT 'AES-GCM 加密后的平台登录态',
                      `version`    BIGINT      NOT NULL DEFAULT 1 COMMENT '每次更新自增',
                      `updated_at` DATETIME    DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                      PRIMARY KEY (`id`),
                      UNIQUE KEY `uk_account_platform` (`account_id`, `platform`)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='平台登录态（加密）'
                    """);
        } catch (Exception e) {
            log.warn("初始化 cloud_credential 表失败: {}", e.getMessage());
        }
    }
}
