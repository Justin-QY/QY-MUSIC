package com.qymusic.sync;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.websocket.Session;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 设备同步的 WebSocket 推送。
 *
 * <p>原来每台设备每秒轮询一次，命令到达出声设备最慢要等 1 秒。
 * 现在设备连上 {@code /sync/ws} 后，会话状态一变就立即推送，命令基本零延迟；
 * 没连上的设备仍然可以用 HTTP 轮询。</p>
 *
 * <p>所有发送都排在同一个单线程上，避免同一连接上并发写。</p>
 */
@Slf4j
@Service
public class SyncPushService {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** sessionId -> (deviceId -> 连接) */
    private final Map<String, Map<String, Session>> clients = new ConcurrentHashMap<>();

    private final ExecutorService sender = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "sync-ws-sender");
        thread.setDaemon(true);
        return thread;
    });

    private final ScheduledExecutorService pinger = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "sync-ws-ping");
        thread.setDaemon(true);
        return thread;
    });

    @PostConstruct
    public void start() {
        // 经过 Cloudflare / Nginx 的长连接需要定期保活
        pinger.scheduleAtFixedRate(this::pingAll, 30, 30, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void stop() {
        pinger.shutdownNow();
        sender.shutdownNow();
        for (Map<String, Session> devices : clients.values()) {
            for (Session session : devices.values()) {
                closeQuietly(session);
            }
        }
        clients.clear();
    }

    public void register(String sessionId, String deviceId, Session session) {
        Session previous = clients.computeIfAbsent(sessionId, key -> new ConcurrentHashMap<>())
                .put(deviceId, session);
        if (previous != null && previous != session) closeQuietly(previous);
        log.info("同步长连接已建立 session={} device={}", sessionId, deviceId);
    }

    public void disconnectDevice(String sessionId, String deviceId) {
        Map<String, Session> devices = clients.get(sessionId);
        if (devices == null) return;
        Session session = devices.remove(deviceId);
        if (session != null) closeQuietly(session);
    }

    public void disconnectSession(String sessionId) {
        Map<String, Session> devices = clients.remove(sessionId);
        if (devices != null) devices.values().forEach(this::closeQuietly);
    }

    public void unregister(String sessionId, String deviceId, Session session) {
        Map<String, Session> devices = clients.get(sessionId);
        if (devices == null) {
            return;
        }
        // 同一设备重连后旧连接才断开时，不要误删新连接
        devices.remove(deviceId, session);
        if (devices.isEmpty()) {
            clients.remove(sessionId, devices);
        }
    }

    public boolean hasClients(String sessionId) {
        Map<String, Session> devices = clients.get(sessionId);
        return devices != null && !devices.isEmpty();
    }

    public Set<String> connectedDevices(String sessionId) {
        Map<String, Session> devices = clients.get(sessionId);
        return devices == null ? Set.of() : Set.copyOf(devices.keySet());
    }

    /**
     * 把每个设备各自的状态 JSON 发出去。
     *
     * @param jsonByDevice deviceId -> 状态 JSON，在调用线程里生成，避免读到改了一半的会话
     */
    public void push(String sessionId, Map<String, String> jsonByDevice) {
        Map<String, Session> devices = clients.get(sessionId);
        if (devices == null) {
            return;
        }
        for (Map.Entry<String, String> entry : jsonByDevice.entrySet()) {
            Session session = devices.get(entry.getKey());
            if (session == null || !session.isOpen()) {
                continue;
            }
            String json = entry.getValue();
            sender.execute(() -> sendText(session, json));
        }
    }

    private void sendText(Session session, String json) {
        try {
            if (session.isOpen()) {
                session.getBasicRemote().sendText(json);
            }
        } catch (Exception e) {
            log.debug("推送同步状态失败: {}", e.getMessage());
            closeQuietly(session);
        }
    }

    private void pingAll() {
        for (Map<String, Session> devices : clients.values()) {
            for (Session session : devices.values()) {
                sender.execute(() -> {
                    try {
                        if (session.isOpen()) {
                            session.getBasicRemote().sendPing(ByteBuffer.allocate(0));
                        }
                    } catch (Exception e) {
                        closeQuietly(session);
                    }
                });
            }
        }
    }

    private void closeQuietly(Session session) {
        try {
            if (session.isOpen()) {
                session.close();
            }
        } catch (Exception ignored) {
            // 连接已经断了
        }
    }
}
