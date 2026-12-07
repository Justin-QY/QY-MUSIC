package com.qymusic.account;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qymusic.exception.BusinessException;
import jakarta.annotation.Resource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;

@Service
public class BackupService {
    @Resource private JdbcTemplate jdbc;
    @Resource private CredentialCipher cipher;
    private final ObjectMapper json = new ObjectMapper();
    public record Script(String name, String content) {}
    public record Payload(int schema, List<Script> scripts, String thirdPartyKey) {}
    public record Upload(long expectedVersion, Payload payload) {}
    public record Snapshot(long version, long updatedAt, int scriptCount, boolean hasKey, Payload payload) {}

    public Snapshot get(Long account, boolean content) {
        var result = jdbc.query("SELECT payload,version,updated_at FROM account_backup WHERE account_id=?", (r,n) -> {
            try {
                Payload payload = json.readValue(cipher.decrypt(r.getString(1)), Payload.class);
                return new Snapshot(r.getLong(2), r.getTimestamp(3).getTime(), payload.scripts().size(), !payload.thirdPartyKey().isBlank(), content ? payload : null);
            } catch (Exception e) { throw new BusinessException("备份读取失败，请重新备份"); }
        }, account);
        return result.isEmpty() ? new Snapshot(0,0,0,false,null) : result.get(0);
    }

    @Transactional
    public Snapshot put(Long account, Upload upload) {
        validate(upload.payload());
        String encrypted;
        try { encrypted = cipher.encrypt(json.writeValueAsString(upload.payload())); }
        catch (Exception e) { throw new BusinessException("备份加密失败"); }
        if (upload.expectedVersion() == 0) {
            int created = jdbc.update("INSERT IGNORE INTO account_backup(account_id,payload,version) VALUES(?,?,1)", account, encrypted);
            if (created != 1) throw new BusinessException("云端已有新备份，请刷新后再备份");
        } else {
            int changed = jdbc.update("UPDATE account_backup SET payload=?,version=version+1,updated_at=CURRENT_TIMESTAMP WHERE account_id=? AND version=?",
                    encrypted, account, upload.expectedVersion());
            if (changed != 1) throw new BusinessException("云端备份已变更，请刷新后重试");
        }
        return get(account, false);
    }
    public void delete(Long account) { jdbc.update("DELETE FROM account_backup WHERE account_id=?", account); }

    public static void validate(Payload payload) {
        if (payload == null || payload.schema() != 1 || payload.scripts() == null || payload.scripts().size() > 50
                || payload.thirdPartyKey() == null || payload.thirdPartyKey().length() > 8192) throw new BusinessException("备份格式无效");
        int bytes = 0;
        var names = new HashSet<String>();
        for (Script script : payload.scripts()) {
            if (script == null || script.name() == null || !script.name().matches("[^\\\\/:*?\"<>|\\p{Cntrl}]{1,120}\\.js")
                    || script.name().startsWith(".") || !names.add(script.name().toLowerCase(java.util.Locale.ROOT)) || script.content() == null)
                throw new BusinessException("备份脚本名称无效或重复");
            int size = script.content().getBytes(StandardCharsets.UTF_8).length;
            bytes += size;
            if (size == 0 || size > 1024 * 1024 || bytes > 4 * 1024 * 1024) throw new BusinessException("脚本超出备份大小限制");
        }
    }
}
