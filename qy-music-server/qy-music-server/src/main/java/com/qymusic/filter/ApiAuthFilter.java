package com.qymusic.filter;

import jakarta.servlet.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.DigestUtils;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Api 认证
 */
@Slf4j
@Component
public class ApiAuthFilter implements Filter {

    @Value("${api.auth.salt}")
    private String SALT;

    /** 允许使用的最低客户端版本号（versionCode），0 表示不限制 */
    @Value("${app.min-version-code:0}")
    private long minVersionCode;

    @Value("${spring.profiles.active}")
    private String profile;

    @Override
    public void doFilter(ServletRequest servletRequest, ServletResponse servletResponse, FilterChain filterChain) throws IOException, ServletException {

        if ("dev".equals(profile)) {
            filterChain.doFilter(servletRequest, servletResponse);
            return;
        }

        HttpServletRequest request = (HttpServletRequest) servletRequest;
        HttpServletResponse  response = (HttpServletResponse) servletResponse;

        // 应用更新接口不需要签名：浏览器也能直接下载安装包
        // 跨设备同步接口改用每台设备自己的 X-Sync-Token，不再套客户端 Sign
        String uri = request.getRequestURI();
        if (uri != null && (uri.startsWith("/app/") || uri.equals("/app")
                || uri.startsWith("/sync") || uri.startsWith("/account"))) {
            filterChain.doFilter(servletRequest, servletResponse);
            return;
        }

        String sign = request.getHeader("Sign");
        String timestamp = request.getHeader("Timestamp");
        String version = request.getHeader("Version");
        if (!StringUtils.hasText(sign) || !StringUtils.hasText(timestamp) || !StringUtils.hasText(version)) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "缺少请求认证信息");
            return;
        }

        long timestampLong;
        try {
            timestampLong = Long.parseLong(timestamp);
        } catch (NumberFormatException exception) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "请求时间戳无效");
            return;
        }
        long now = System.currentTimeMillis();
        if (timestampLong <= 0 || timestampLong > now + 10_000L || now - timestampLong > 10_000L) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "请求时间戳已过期");
            return;
        }
        String currentSign = DigestUtils.md5DigestAsHex(
                (SALT + timestamp + version).getBytes(StandardCharsets.UTF_8)
        );

        if (!currentSign.equalsIgnoreCase(sign)) {
            writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "请求签名无效");
            return;
        }

        // 强制更新：低于最低版本的客户端不再提供任何业务数据
        long clientVersion;
        try {
            clientVersion = Long.parseLong(version);
        } catch (Exception e) {
            clientVersion = 0;
        }
        if (minVersionCode > 0 && clientVersion < minVersionCode) {
            response.setStatus(HttpServletResponse.SC_OK);
            response.setContentType("application/json;charset=utf-8");
            response.getWriter().write("{\"code\":426,\"msg\":\"当前版本过低，请更新到最新版本后使用\",\"data\":null}");
            return;
        }

        filterChain.doFilter(servletRequest, servletResponse);
    }

    private void writeError(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=utf-8");
        response.getWriter().write(
                "{\"code\":" + status + ",\"msg\":\"" + message + "\",\"data\":null}"
        );
    }
}
