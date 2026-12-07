package com.qymusic.account;

import io.jsonwebtoken.Claims;
import jakarta.annotation.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import com.qymusic.exception.BusinessException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

/** 持久化登录会话；只存 token 摘要，撤销后所有 HTTP/WS 入口均拒绝。 */
@Service
public class AccountSessionService {
    @Resource private JdbcTemplate jdbc;
    public record Device(String id, String deviceId, String name, String platform, long createdAt, long lastSeen, boolean current) {}

    public void create(Long account, String token, long expiresAt) {
        jdbc.update("INSERT INTO account_session(id,account_id,expires_at) VALUES(?,?,?)", digest(token), account, expiresAt);
    }

    public void authorize(Long account, String token, Claims claims) {
        String id = digest(token);
        // 无 sid 的旧令牌需要重新登录，避免密码重置后未登记旧令牌重新激活。
        if (!claims.containsKey("sid")) throw new BusinessException("请重新登录以启用设备管理");
        Integer count = jdbc.queryForObject("""
            SELECT COUNT(*) FROM account_session s JOIN account a ON a.id=s.account_id
            WHERE s.id=? AND s.account_id=? AND s.revoked=0 AND s.expires_at>? AND a.status=1
            """, Integer.class, id, account, System.currentTimeMillis());
        if (count == null || count != 1) throw new BusinessException("登录已失效或已被退出，请重新登录");
        jdbc.update("UPDATE account_session SET last_seen=CURRENT_TIMESTAMP WHERE id=? AND last_seen<DATE_SUB(NOW(), INTERVAL 1 MINUTE)", id);
    }

    public void identify(Long account, String token, String device, String name, String platform) {
        if (device == null || device.isBlank()) return;
        jdbc.update("UPDATE account_session SET device_id=?,device_name=?,platform=? WHERE id=? AND account_id=? AND revoked=0",
                clean(device, 100), clean(name, 100), clean(platform, 24), digest(token), account);
    }

    public List<Device> list(Long account, String token) {
        String current = digest(token);
        return jdbc.query("SELECT * FROM account_session WHERE account_id=? AND revoked=0 AND expires_at>? ORDER BY last_seen DESC LIMIT 100",
            (r, n) -> new Device(r.getString("id"), r.getString("device_id"), r.getString("device_name"), r.getString("platform"),
                r.getTimestamp("created_at").getTime(), r.getTimestamp("last_seen").getTime(), current.equals(r.getString("id"))),
            account, System.currentTimeMillis());
    }

    public String revoke(Long account, String id) {
        var devices = jdbc.query("SELECT device_id FROM account_session WHERE account_id=? AND id=?", (r,n) -> r.getString(1), account, id);
        if (devices.isEmpty()) throw new BusinessException("登录设备不存在");
        jdbc.update("UPDATE account_session SET revoked=1 WHERE account_id=? AND id=?", account, id);
        return devices.get(0);
    }
    public void revokeAll(Long account) { jdbc.update("UPDATE account_session SET revoked=1 WHERE account_id=?", account); }
    public void logout(Long account, String token) { revoke(account, digest(token)); }
    public static String raw(String value) {
        return value != null && value.regionMatches(true,0,"Bearer ",0,7) ? value.substring(7).trim() : value;
    }
    public static String digest(String token) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw(token).getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new BusinessException("登录凭据无效"); }
    }
    private String clean(String value, int max) { return value == null ? "" : value.replaceAll("[\\p{Cntrl}]", "").substring(0, Math.min(value.replaceAll("[\\p{Cntrl}]", "").length(), max)); }
}
