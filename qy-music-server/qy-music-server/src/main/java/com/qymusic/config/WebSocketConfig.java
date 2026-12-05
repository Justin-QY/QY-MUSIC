package com.qymusic.config;

import com.qymusic.sync.SyncPushService;
import com.qymusic.sync.SyncService;
import com.qymusic.sync.SyncWebSocket;
import jakarta.servlet.ServletContext;
import jakarta.websocket.server.ServerContainer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 注册设备同步的 WebSocket 端点（/sync/ws）。
 *
 * <p>用的是容器自带的标准 WebSocket 实现（tomcat-embed-websocket），
 * 不额外引入 spring-boot-starter-websocket。</p>
 *
 * <p>注意时机：内嵌 Tomcat 的 WebSocket 容器在应用启动过程中才就绪，
 * ServletContextInitializer 那个阶段还拿不到，所以要等应用完全启动后再注册。</p>
 */
@Slf4j
@Configuration
public class WebSocketConfig {

    private static final String SERVER_CONTAINER = "jakarta.websocket.server.ServerContainer";

    /** 把需要的 bean 交给端点（端点由容器实例化，不能直接注入） */
    @Bean
    public ServletContextInitializer syncWebSocketInitializer(SyncService syncService,
                                                              SyncPushService pushService) {
        return servletContext -> SyncWebSocket.init(syncService, pushService);
    }

    /** 应用完全启动后注册端点 */
    @Bean
    public ApplicationRunner syncWebSocketRegistrar(ApplicationContext applicationContext) {
        return args -> {
            if (!(applicationContext instanceof ServletWebServerApplicationContext webApp)) {
                log.warn("不是 Web 应用环境，设备同步将退回 HTTP 轮询");
                return;
            }
            ServletContext servletContext = webApp.getServletContext();
            Object container = servletContext.getAttribute(SERVER_CONTAINER);
            if (container instanceof ServerContainer serverContainer) {
                serverContainer.addEndpoint(SyncWebSocket.class);
                log.info("设备同步长连接端点已注册：/sync/ws");
            } else {
                log.warn("WebSocket 容器不可用，设备同步将退回 HTTP 轮询");
            }
        };
    }
}
