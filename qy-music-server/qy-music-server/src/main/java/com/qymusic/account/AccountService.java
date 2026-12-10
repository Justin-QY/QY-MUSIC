package com.qymusic.account;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qymusic.constant.JwtClaimsConstant;
import com.qymusic.exception.BusinessException;
import com.qymusic.properties.JwtProperties;
import com.qymusic.utils.JwtUtil;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * QY 账号（邮箱 + 密码）与平台登录态云同步。
 *
 * <p>注册不验证邮箱；密码用 PBKDF2 存储，旧的无盐 MD5 会在登录时自动升级。
 * 平台 Cookie 用 AES-GCM 加密后落库，接口只在已登录且属于本人时返回明文。</p>
 */
@Slf4j
@Service
public class AccountService {

    private static final Pattern EMAIL = Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");
    private static final Set<String> PLATFORMS = Set.of("wy", "qq", "kg", "qs");

    @Resource
    private JdbcTemplate jdbcTemplate;

    @Resource
    private CredentialCipher credentialCipher;

    @Resource
    private JwtProperties jwtProperties;

    @Resource
    private VerificationCodeService verificationCodeService;

    @Resource
    private MailService mailService;
    @Resource private AccountSessionService sessions;

    private final ObjectMapper mapper = new ObjectMapper();

    // ------------------------------------------------------------------ 账号

    /**
     * 发送邮箱验证码。
     *
     * @param purpose register=注册，reset=找回密码，delete=注销
     */
    public void sendCode(String email, String purpose) {
        String normalized = normalizeEmail(email);
        String p = normalizePurpose(purpose);
        boolean exists = findByEmail(normalized) != null;
        if ("register".equals(p) && exists) {
            throw new BusinessException("该邮箱已注册，请直接登录");
        }
        if ("reset".equals(p) && !exists) {
            throw new BusinessException("该邮箱还没有注册");
        }
        if ("delete".equals(p) && !exists) {
            throw new BusinessException("该邮箱还没有注册");
        }
        String code = verificationCodeService.issue(normalized, p);
        mailService.sendVerificationCode(normalized, code, p);
    }

    /** 注册：必须带邮箱验证码 */
    public AccountAuthVO register(String email, String password, String code) {
        String normalized = normalizeEmail(email);
        validatePassword(password);
        // 先验验证码再查重，避免通过注册接口探测邮箱是否已注册
        verificationCodeService.verify(normalized, "register", code);
        if (findByEmail(normalized) != null) {
            throw new BusinessException("该邮箱已注册");
        }
        jdbcTemplate.update(
                "INSERT INTO account(email, password_hash, status, email_verified) VALUES (?,?,1,1)",
                normalized, PasswordHasher.hash(password));
        Long id = jdbcTemplate.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        log.info("账号注册成功 id={} email={}", id, normalized);
        return issue(id, normalized);
    }

    /** 找回密码：邮箱 + 验证码 + 新密码；验证通过说明邮箱归本人所有 */
    public void resetPassword(String email, String code, String newPassword) {
        String normalized = normalizeEmail(email);
        validatePassword(newPassword);
        AccountRow row = findByEmail(normalized);
        if (row == null) {
            throw new BusinessException("该邮箱还没有注册");
        }
        verificationCodeService.verify(normalized, "reset", code);
        jdbcTemplate.update("UPDATE account SET password_hash=?, email_verified=1 WHERE id=?",
                PasswordHasher.hash(newPassword), row.id);
        log.info("账号密码已重置 id={}", row.id);
        sessions.revokeAll(row.id);
    }

    public AccountAuthVO login(String email, String password) {
        String normalized = normalizeEmail(email);
        AccountRow row = findByEmail(normalized);
        if (row == null || !PasswordHasher.verify(password, row.passwordHash)) {
            throw new BusinessException("邮箱或密码错误");
        }
        if (row.status != 1) {
            throw new BusinessException("账号已被禁用");
        }
        if (PasswordHasher.isLegacy(row.passwordHash)) {
            // 旧的无盐 MD5：登录成功后顺手升级
            jdbcTemplate.update("UPDATE account SET password_hash=? WHERE id=?",
                    PasswordHasher.hash(password), row.id);
        }
        jdbcTemplate.update("UPDATE account SET last_login_at=CURRENT_TIMESTAMP WHERE id=?", row.id);
        return issue(row.id, normalized);
    }

    public AccountInfoVO info(Long id) {
        AccountRow row = requireRow(id);
        AccountInfoVO vo = new AccountInfoVO();
        vo.setId(row.id);
        vo.setEmail(row.email);
        vo.setCreatedAt(row.createdAt);
        return vo;
    }

    public void changePassword(Long id, String oldPassword, String newPassword) {
        AccountRow row = requireRow(id);
        if (!PasswordHasher.verify(oldPassword, row.passwordHash)) {
            throw new BusinessException("原密码不正确");
        }
        validatePassword(newPassword);
        jdbcTemplate.update("UPDATE account SET password_hash=? WHERE id=?",
                PasswordHasher.hash(newPassword), id);
        sessions.revokeAll(id);
    }

    @Transactional
    public void deleteAccount(
            Long id,
            String password,
            String code,
            boolean acceptedTerms,
            boolean acceptedDisclaimer) {
        AccountRow row = requireRow(id);
        if (!acceptedTerms || !acceptedDisclaimer) {
            throw new BusinessException("请先同意用户协议、隐私政策和免责声明");
        }
        if (!PasswordHasher.verify(password, row.passwordHash)) {
            throw new BusinessException("密码不正确");
        }
        verificationCodeService.verify(row.email, "delete", code);
        jdbcTemplate.update("DELETE FROM cloud_credential WHERE account_id=?", id);
        jdbcTemplate.update("DELETE FROM account_backup WHERE account_id=?", id);
        jdbcTemplate.update("DELETE FROM account_session WHERE account_id=?", id);
        jdbcTemplate.update("DELETE FROM account WHERE id=?", id);
        log.info("账号已注销 id={}", id);
    }

    public boolean exists(Long id) {
        if (id == null) {
            return false;
        }
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(1) FROM account WHERE id=?", Integer.class, id);
        return count != null && count > 0;
    }

    public void requireExists(Long id) {
        if (!exists(id)) {
            throw new BusinessException("账号不存在或已注销");
        }
    }

    // ------------------------------------------------------------------ 平台登录态

    public List<CredentialVO> credentials(Long id) {
        requireExists(id);
        List<CredentialVO> list = new ArrayList<>();
        jdbcTemplate.query(
                "SELECT platform, payload, version, updated_at FROM cloud_credential WHERE account_id=?",
                (rs, i) -> {
                    CredentialVO vo = new CredentialVO();
                    vo.setPlatform(rs.getString("platform"));
                    vo.setVersion(rs.getLong("version"));
                    java.sql.Timestamp ts = rs.getTimestamp("updated_at");
                    vo.setUpdatedAt(ts == null ? null : ts.getTime());
                    try {
                        JsonNode node = mapper.readTree(credentialCipher.decrypt(rs.getString("payload")));
                        vo.setCookie(text(node, "cookie"));
                        vo.setUid(text(node, "uid"));
                        vo.setNickname(text(node, "nickname"));
                        vo.setAvatar(text(node, "avatar"));
                    } catch (Exception e) {
                        log.warn("解析平台登录态失败 platform={} : {}", vo.getPlatform(), e.getMessage());
                    }
                    list.add(vo);
                    return null;
                }, id);
        return list;
    }

    public CredentialVO putCredential(Long id, String platform, CredentialRequest request) {
        requireExists(id);
        String p = normalizePlatform(platform);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("cookie", nullToEmpty(request.getCookie()));
        payload.put("uid", nullToEmpty(request.getUid()));
        payload.put("nickname", nullToEmpty(request.getNickname()));
        payload.put("avatar", nullToEmpty(request.getAvatar()));
        String json;
        try {
            json = mapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new BusinessException("登录态序列化失败");
        }
        jdbcTemplate.update("""
                        INSERT INTO cloud_credential(account_id, platform, payload, version)
                        VALUES (?,?,?,1)
                        ON DUPLICATE KEY UPDATE payload=VALUES(payload), version=version+1,
                                                updated_at=CURRENT_TIMESTAMP
                        """,
                id, p, credentialCipher.encrypt(json));
        return credentials(id).stream()
                .filter(v -> p.equals(v.getPlatform()))
                .findFirst()
                .orElse(null);
    }

    public void deleteCredential(Long id, String platform) {
        requireExists(id);
        jdbcTemplate.update("DELETE FROM cloud_credential WHERE account_id=? AND platform=?",
                id, normalizePlatform(platform));
    }

    // ------------------------------------------------------------------ 内部

    private AccountAuthVO issue(Long id, String email) {
        long ttl = jwtProperties.getUserTtl().toMillis();
        Map<String, Object> claims = new HashMap<>();
        claims.put(JwtClaimsConstant.USER_ID, id);
        claims.put("sid", java.util.UUID.randomUUID().toString());
        String token = JwtUtil.createJWT(jwtProperties.getUserSecretKey(), ttl, claims);
        sessions.create(id, token, System.currentTimeMillis() + ttl);
        return new AccountAuthVO(token, System.currentTimeMillis() + ttl, email);
    }

    private AccountRow findByEmail(String email) {
        List<AccountRow> rows = jdbcTemplate.query(
                "SELECT id, email, password_hash, status, created_at FROM account WHERE email=? LIMIT 1",
                (rs, i) -> {
                    AccountRow row = new AccountRow();
                    row.id = rs.getLong("id");
                    row.email = rs.getString("email");
                    row.passwordHash = rs.getString("password_hash");
                    row.status = rs.getInt("status");
                    java.sql.Timestamp ts = rs.getTimestamp("created_at");
                    row.createdAt = ts == null ? null : ts.getTime();
                    return row;
                }, email);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private AccountRow requireRow(Long id) {
        if (id == null) {
            throw new BusinessException("请先登录");
        }
        List<AccountRow> rows = jdbcTemplate.query(
                "SELECT id, email, password_hash, status, created_at FROM account WHERE id=? LIMIT 1",
                (rs, i) -> {
                    AccountRow row = new AccountRow();
                    row.id = rs.getLong("id");
                    row.email = rs.getString("email");
                    row.passwordHash = rs.getString("password_hash");
                    row.status = rs.getInt("status");
                    java.sql.Timestamp ts = rs.getTimestamp("created_at");
                    row.createdAt = ts == null ? null : ts.getTime();
                    return row;
                }, id);
        if (rows.isEmpty()) {
            throw new BusinessException("账号不存在或已注销");
        }
        return rows.get(0);
    }

    private String normalizeEmail(String email) {
        if (email == null) {
            throw new BusinessException("请输入邮箱");
        }
        String value = email.trim().toLowerCase(Locale.ROOT);
        if (value.length() < 5 || value.length() > 64 || !EMAIL.matcher(value).matches()) {
            throw new BusinessException("邮箱格式不正确");
        }
        return value;
    }

    private void validatePassword(String password) {
        if (password == null || password.length() < 6 || password.length() > 64) {
            throw new BusinessException("密码长度需在 6~64 位");
        }
    }

    private String normalizePlatform(String platform) {
        String value = platform == null ? "" : platform.trim().toLowerCase(Locale.ROOT);
        if (!PLATFORMS.contains(value)) {
            throw new BusinessException("不支持的平台");
        }
        return value;
    }

    private String normalizePurpose(String purpose) {
        String value = purpose == null ? "" : purpose.trim().toLowerCase(Locale.ROOT);
        if (!"register".equals(value) && !"reset".equals(value) && !"delete".equals(value)) {
            throw new BusinessException("不支持的验证码类型");
        }
        return value;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? "" : value.asText("");
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static class AccountRow {
        long id;
        String email;
        String passwordHash;
        int status;
        Long createdAt;
    }
}
