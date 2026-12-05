package com.qymusic.account;

import com.qymusic.exception.BusinessException;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;

/**
 * 邮箱验证码：存 Redis，10 分钟有效，60 秒内同一邮箱只能发一次。
 *
 * <p>验证码一次性使用，错误 5 次后作废，避免暴力猜。</p>
 */
@Slf4j
@Service
public class VerificationCodeService {

    private static final Duration TTL = Duration.ofMinutes(10);
    private static final Duration COOLDOWN = Duration.ofSeconds(60);
    private static final int MAX_ATTEMPTS = 5;

    private static final SecureRandom RANDOM = new SecureRandom();

    @Resource
    private StringRedisTemplate redis;

    /** 生成并保存验证码，返回明文验证码给发信用 */
    public String issue(String email, String purpose) {
        String cooldownKey = "account:code:cooldown:" + purpose + ":" + email;
        if (Boolean.TRUE.equals(redis.hasKey(cooldownKey))) {
            throw new BusinessException("验证码发送太频繁，请 60 秒后再试");
        }
        String code = String.format("%06d", RANDOM.nextInt(1_000_000));
        redis.opsForValue().set(key(email, purpose), code + ":0", TTL);
        redis.opsForValue().set(cooldownKey, "1", COOLDOWN);
        return code;
    }

    /** 校验验证码，通过后立即作废 */
    public void verify(String email, String purpose, String code) {
        if (code == null || code.trim().isEmpty()) {
            throw new BusinessException("请输入邮箱验证码");
        }
        String cacheKey = key(email, purpose);
        String raw = redis.opsForValue().get(cacheKey);
        if (raw == null || raw.isBlank()) {
            throw new BusinessException("验证码已过期，请重新获取");
        }
        String[] parts = raw.split(":");
        String expected = parts[0];
        int attempts = 0;
        if (parts.length > 1) {
            try {
                attempts = Integer.parseInt(parts[1]);
            } catch (NumberFormatException ignored) {
                attempts = 0;
            }
        }
        if (attempts >= MAX_ATTEMPTS) {
            redis.delete(cacheKey);
            throw new BusinessException("验证码错误次数过多，请重新获取");
        }
        if (!expected.equals(code.trim())) {
            redis.opsForValue().set(cacheKey, expected + ":" + (attempts + 1), TTL);
            throw new BusinessException("验证码不正确");
        }
        redis.delete(cacheKey);
    }

    private String key(String email, String purpose) {
        return "account:code:" + purpose + ":" + email;
    }
}
