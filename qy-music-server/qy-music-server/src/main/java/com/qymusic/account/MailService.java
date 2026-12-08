package com.qymusic.account;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qymusic.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 邮件发送（Resend）。
 *
 * <p>只用 Resend 的发信接口：POST https://api.resend.com/emails。
 * API Key 通过环境变量 RESEND_API_KEY 注入，不写进仓库。</p>
 */
@Slf4j
@Service
public class MailService {

    private static final String RESEND_URL = "https://api.resend.com/emails";

    @Value("${app.mail.resend-key:}")
    private String apiKey;

    @Value("${app.mail.from:QY MUSIC <no-reply@qyder.com>}")
    private String from;

    private final ObjectMapper mapper = new ObjectMapper();

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    /** 是否已配置发信密钥 */
    public boolean enabled() {
        return apiKey != null && !apiKey.isBlank();
    }

    /**
     * 发送邮箱验证码。
     *
     * @param purpose register=注册验证码，reset=找回密码验证码，delete=注销账号验证码
     */
    public void sendVerificationCode(String email, String code, String purpose) {
        if (!enabled()) {
            throw new BusinessException("邮件服务未配置，请联系管理员");
        }
        boolean register = "register".equals(purpose);
        boolean delete = "delete".equals(purpose);
        String subject = register
                ? "QY MUSIC 注册验证码"
                : delete ? "QY MUSIC 注销账号验证码" : "QY MUSIC 找回密码验证码";
        String action = register
                ? "注册 QY MUSIC 账号"
                : delete ? "注销 QY MUSIC 账号" : "重置 QY MUSIC 账号密码";
        String html = """
                <div style="font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;max-width:520px;margin:0 auto;padding:24px;color:#1f1f1f">
                  <h2 style="margin:0 0 12px">%s</h2>
                  <p style="margin:0 0 16px;color:#555">你正在%s，验证码为：</p>
                  <div style="font-size:32px;font-weight:700;letter-spacing:6px;padding:12px 16px;background:#f5f5f7;border-radius:10px;text-align:center">%s</div>
                  <p style="margin:16px 0 0;color:#888;font-size:13px">验证码 10 分钟内有效，请勿告诉他人。如果这不是你本人的操作，忽略这封邮件即可。</p>
                </div>
                """.formatted(subject, action, code);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("from", from);
        body.put("to", List.of(email));
        body.put("subject", subject);
        body.put("html", html);

        String json;
        try {
            json = mapper.writeValueAsString(body);
        } catch (Exception e) {
            throw new BusinessException("邮件内容序列化失败");
        }

        HttpRequest request = HttpRequest.newBuilder(URI.create(RESEND_URL))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();

        try {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                // 不打印密钥，只打印状态码和截断后的响应，方便排查域名未验证等问题
                String text = response.body() == null ? "" : response.body();
                log.warn("发送验证码邮件失败 status={} body={}", response.statusCode(),
                        text.length() > 300 ? text.substring(0, 300) : text);
                throw new BusinessException("验证码邮件发送失败，请稍后再试");
            }
            log.info("验证码邮件已发送 email={} purpose={}", email, purpose);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("发送验证码邮件异常 email={} : {}", email, e.getMessage());
            throw new BusinessException("验证码邮件发送失败，请稍后再试");
        }
    }
}
