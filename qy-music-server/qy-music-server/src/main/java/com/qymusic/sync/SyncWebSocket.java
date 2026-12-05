package com.qymusic.sync;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.websocket.CloseReason;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.HandshakeResponse;
import jakarta.websocket.OnClose;
import jakarta.websocket.OnError;
import jakarta.websocket.OnMessage;
import jakarta.websocket.OnOpen;
import jakarta.websocket.Session;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.ServerEndpoint;
import jakarta.websocket.server.ServerEndpointConfig;
import lombok.extern.slf4j.Slf4j;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;

/**
 * 设备同步的长连接：{@code /sync/ws?sessionId=..&deviceId=..&token=..}。
 *
 * <p>连上后立即收到一份当前状态；之后会话里任何变化（命令、出声设备上报、切换出声设备）
 * 都会由 [SyncPushService] 主动推过来。客户端收到二进制 Ping 之外的消息都按状态 JSON 处理，
 * 也可以发任意文本消息来主动要一份最新状态。</p>
 */
@Slf4j
@ServerEndpoint(value = "/sync/ws", configurator = SyncWebSocket.Handshake.class)
public class SyncWebSocket {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String KEY_SESSION = "sync.sessionId";
    private static final String KEY_DEVICE = "sync.deviceId";
    private static final String KEY_AUTHORIZATION = "sync.authorization";
    private static final String KEY_TOKEN = "sync.token";

    /**
     * 把握手请求里的 Authorization 头存进 userProperties。
     *
     * <p>这是标准 WebSocket 规范提供的读取握手头的方式；直接从 EndpointConfig 里是拿不到请求头的。</p>
     */
    public static class Handshake extends ServerEndpointConfig.Configurator {
        @Override
        public void modifyHandshake(ServerEndpointConfig config, HandshakeRequest request,
                                    HandshakeResponse response) {
            // HTTP 头名不区分大小写；每次覆盖，缺省值不能沿用上次握手的凭证。
            String authorization = request.getHeaders().entrySet().stream()
                    .filter(entry -> "Authorization".equalsIgnoreCase(entry.getKey()))
                    .map(Map.Entry::getValue).filter(values -> values != null && !values.isEmpty())
                    .map(values -> values.get(0)).findFirst().orElse("");
            config.getUserProperties().put(KEY_AUTHORIZATION, authorization);
        }
    }

    private static volatile SyncService syncService;
    private static volatile SyncPushService pushService;

    /** 由 Spring 容器在启动时调用，把需要的 bean 交给端点 */
    public static void init(SyncService service, SyncPushService push) {
        syncService = service;
        pushService = push;
    }

    @OnOpen
    public void onOpen(Session session, EndpointConfig config) {
        Map<String, List<String>> params = session.getRequestParameterMap();
        String sessionId = first(params, "sessionId");
        String deviceId = first(params, "deviceId");
        String token = first(params, "token");
        SyncService service = syncService;
        SyncPushService push = pushService;
        if (service == null || push == null) {
            close(session, CloseReason.CloseCodes.VIOLATED_POLICY, "service not ready");
            return;
        }
        SyncSnapshot snapshot;
        try {
            Object authHeader = config.getUserProperties().get(KEY_AUTHORIZATION);
            snapshot = service.authorizeSocket(sessionId, deviceId, token,
                    authHeader == null ? null : authHeader.toString());
        } catch (Exception e) {
            log.info("拒绝同步长连接 session={} device={}：{}", sessionId, deviceId, e.getMessage());
            close(session, CloseReason.CloseCodes.VIOLATED_POLICY, "unauthorized");
            return;
        }
        session.getUserProperties().put(KEY_SESSION, sessionId);
        session.getUserProperties().put(KEY_DEVICE, deviceId);
        session.getUserProperties().put(KEY_TOKEN, token);
        session.getUserProperties().put(KEY_AUTHORIZATION,
                config.getUserProperties().getOrDefault(KEY_AUTHORIZATION, ""));
        push.register(sessionId, deviceId, session);
        try {
            // 先给一份当前状态，客户端不用再等第一次轮询
            session.getBasicRemote().sendText(MAPPER.writeValueAsString(snapshot));
        } catch (Exception e) {
            log.debug("发送初始同步状态失败: {}", e.getMessage());
        }
        log.info("同步长连接接入 session={} device={}", sessionId, deviceId);
    }

    @OnMessage
    public void onText(String message, Session session) {
        // 客户端发来的任何文本都当作「再给我一份最新状态」
        SyncService service = syncService;
        String sessionId = property(session, KEY_SESSION);
        String deviceId = property(session, KEY_DEVICE);
        if (service == null || sessionId == null || deviceId == null) {
            return;
        }
        try {
            service.pushNow(sessionId, deviceId, property(session, KEY_TOKEN), property(session, KEY_AUTHORIZATION));
        } catch (Exception e) {
            close(session, CloseReason.CloseCodes.VIOLATED_POLICY, "unauthorized");
            log.debug("响应同步状态请求失败: {}", e.getMessage());
        }
    }

    @OnMessage
    public void onPong(jakarta.websocket.PongMessage ignored, Session session) {
        try {
            syncService.authorizeSocket(property(session, KEY_SESSION), property(session, KEY_DEVICE),
                    property(session, KEY_TOKEN), property(session, KEY_AUTHORIZATION));
        } catch (Exception error) {
            close(session, CloseReason.CloseCodes.VIOLATED_POLICY, "unauthorized");
        }
    }

    @OnClose
    public void onClose(Session session, CloseReason reason) {
        unregister(session);
    }

    @OnError
    public void onError(Session session, Throwable error) {
        log.debug("同步长连接异常: {}", error.getMessage());
        unregister(session);
    }

    private void unregister(Session session) {
        SyncPushService push = pushService;
        String sessionId = property(session, KEY_SESSION);
        String deviceId = property(session, KEY_DEVICE);
        if (push != null && sessionId != null && deviceId != null) {
            push.unregister(sessionId, deviceId, session);
        }
    }

    private static void close(Session session, CloseReason.CloseCode code, String reason) {
        try {
            session.close(new CloseReason(code, reason));
        } catch (Exception ignored) {
            // 连接已经断了
        }
    }

    private static String first(Map<String, List<String>> params, String key) {
        List<String> values = params == null ? null : params.get(key);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private static String property(Session session, String key) {
        Object value = session.getUserProperties().get(key);
        return value == null ? null : value.toString();
    }
}
