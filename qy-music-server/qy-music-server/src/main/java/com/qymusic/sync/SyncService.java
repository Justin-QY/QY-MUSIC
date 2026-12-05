package com.qymusic.sync;

import com.qymusic.account.AccountService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 跨设备播放会话。
 *
 * <p>MVP 使用 HTTP 轮询：服务端只保存“播什么、进度、谁在出声”，
 * 客户端每秒拉一次状态；出声设备每 2 秒上报一次真实进度。
 * 这样不需要 WebSocket / Redis，也不会碰音频推流。</p>
 *
 * <p>会话只存在内存里，服务重启后会失效；客户端重新创建即可。</p>
 */
@Slf4j
@Service
public class SyncService {

    private static final long SESSION_TTL_MS = 12 * 60 * 60 * 1000L;

    private final Map<String, SyncSession> sessions = new ConcurrentHashMap<>();
    private final Map<String, String> codeIndex = new ConcurrentHashMap<>();
    private final Map<Long, SyncSession> sessionsByUser = new ConcurrentHashMap<>();

    @jakarta.annotation.Resource
    private AccountService accountService;

    // ------------------------------------------------------------------ 会话

    /**
     * 账号登录后接入同步会话：同一账号的设备自动进入同一个会话，不再需要配对码。
     */
    public synchronized SyncSnapshot attach(Long userId, SyncRequest req) {
        cleanup();
        if (userId == null) {
            throw new IllegalArgumentException("请先登录账号");
        }
        if (!accountService.exists(userId)) {
            throw new IllegalArgumentException("账号不存在或已注销");
        }
        long now = System.currentTimeMillis();
        SyncSession session = sessionsByUser.get(userId);
        if (session == null) {
            session = new SyncSession();
            String sessionId = UUID.randomUUID().toString().replace("-", "");
            session.setId(sessionId);
            session.setCode("");
            session.setUserId(userId);
            session.setCreatedAt(now);
            session.setLastAccess(now);

            SyncState state = session.getState();
            state.setSessionId(sessionId);
            state.setCode("");
            state.setVersion(1);
            state.setCommandVersion(0);
            state.setQueueVersion(0);
            state.setQueueSize(0);
            state.setPlaying(false);
            state.setPositionMs(0);
            state.setUpdatedAt(now);
            state.setIndex(0);

            sessions.put(sessionId, session);
            sessionsByUser.put(userId, session);
        }

        String deviceId = text(req.getDeviceId()) ? req.getDeviceId().trim() : randomId();
        SyncDevice device = session.getDevices().get(deviceId);
        if (device == null) {
            device = newDevice(deviceId, req);
            session.getDevices().put(deviceId, device);
        } else {
            // 同一设备重新接入：换新 token，旧连接下一轮会因为令牌失效自行退出
            device.setName(deviceName(req));
            device.setPlatform(platform(req));
            device.setToken(randomToken());
            device.setLastSeen(now);
        }
        if (session.getActiveDeviceId() == null) {
            session.setActiveDeviceId(deviceId);
            session.getState().setActiveDeviceId(deviceId);
            session.getState().setCommandVersion(session.getState().getCommandVersion() + 1);
            session.getState().setVersion(session.getState().getVersion() + 1);
        }
        session.setLastAccess(now);

        SyncSnapshot snapshot = snapshot(session);
        snapshot.setDeviceId(deviceId);
        snapshot.setToken(device.getToken());
        log.info("设备接入同步 user={} device={} platform={}", userId, deviceId, device.getPlatform());
        return snapshot;
    }

    /** 账号注销时清掉它的同步会话 */
    public synchronized void removeUserSessions(Long userId) {
        if (userId == null) {
            return;
        }
        SyncSession session = sessionsByUser.remove(userId);
        if (session != null) {
            sessions.remove(session.getId());
            codeIndex.remove(session.getCode());
        }
    }

    public synchronized SyncSnapshot create(SyncRequest req) {
        cleanup();
        SyncSession session = new SyncSession();
        String sessionId = UUID.randomUUID().toString().replace("-", "");
        String code = uniqueCode();
        long now = System.currentTimeMillis();

        session.setId(sessionId);
        session.setCode(code);
        session.setCreatedAt(now);
        session.setLastAccess(now);

        SyncState state = session.getState();
        state.setSessionId(sessionId);
        state.setCode(code);
        state.setVersion(1);
        state.setCommandVersion(0);
        state.setQueueVersion(0);
        state.setQueueSize(0);
        state.setPlaying(false);
        state.setPositionMs(0);
        state.setUpdatedAt(now);
        state.setIndex(0);

        String deviceId = text(req.getDeviceId()) ? req.getDeviceId().trim() : randomId();
        SyncDevice device = newDevice(deviceId, req);
        device.setActive(true);
        session.getDevices().put(deviceId, device);
        session.setOwnerDeviceId(deviceId);
        session.setActiveDeviceId(deviceId);
        state.setActiveDeviceId(deviceId);

        sessions.put(sessionId, session);
        codeIndex.put(code, sessionId);

        SyncSnapshot snapshot = snapshot(session);
        snapshot.setDeviceId(deviceId);
        snapshot.setToken(device.getToken());
        log.info("同步会话已创建 session={} code={} device={}", sessionId, code, deviceId);
        return snapshot;
    }

    public synchronized SyncSnapshot join(SyncRequest req) {
        cleanup();
        String code = req.getCode() == null ? "" : req.getCode().trim();
        if (code.isEmpty()) {
            throw new IllegalArgumentException("请输入配对码");
        }
        String sessionId = codeIndex.get(code);
        SyncSession session = sessionId == null ? null : sessions.get(sessionId);
        if (session == null) {
            throw new IllegalArgumentException("配对码不存在或已过期");
        }

        String deviceId = text(req.getDeviceId()) ? req.getDeviceId().trim() : randomId();
        SyncDevice device = session.getDevices().get(deviceId);
        if (device == null) {
            device = newDevice(deviceId, req);
            session.getDevices().put(deviceId, device);
        } else {
            // 同一设备重新加入：换一个新 token，旧连接的轮询会 401 后自行停止
            device.setName(deviceName(req));
            device.setPlatform(platform(req));
            device.setToken(randomToken());
            device.setLastSeen(System.currentTimeMillis());
        }
        session.setLastAccess(System.currentTimeMillis());
        if (session.getActiveDeviceId() == null) {
            session.setActiveDeviceId(deviceId);
            session.getState().setActiveDeviceId(deviceId);
            session.getState().setCommandVersion(session.getState().getCommandVersion() + 1);
            session.getState().setVersion(session.getState().getVersion() + 1);
        }

        SyncSnapshot snapshot = snapshot(session);
        snapshot.setDeviceId(deviceId);
        snapshot.setToken(device.getToken());
        log.info("设备加入同步 session={} device={} platform={}", sessionId, deviceId, device.getPlatform());
        return snapshot;
    }

    public synchronized SyncSnapshot state(String sessionId, String deviceId, String token) {
        SyncSession session = auth(sessionId, deviceId, token);
        session.setLastAccess(System.currentTimeMillis());
        return snapshot(session);
    }

    public synchronized SyncQueue queue(String sessionId, String deviceId, String token) {
        SyncSession session = auth(sessionId, deviceId, token);
        SyncQueue q = new SyncQueue();
        q.setVersion(session.getState().getQueueVersion());
        q.setIndex(session.getState().getIndex());
        q.setQueue(new ArrayList<>(session.getQueue()));
        return q;
    }

    public synchronized SyncSnapshot command(String sessionId, String deviceId, String token, SyncRequest req) {
        SyncSession session = auth(sessionId, deviceId, token);
        SyncState state = session.getState();
        String type = req.getType() == null ? "" : req.getType();
        long now = System.currentTimeMillis();

        switch (type) {
            case "play":
                state.setPlaying(true);
                break;
            case "pause":
                state.setPlaying(false);
                break;
            case "toggle":
                state.setPlaying(!state.isPlaying());
                break;
            case "seek":
                state.setPositionMs(Math.max(0L, req.getPositionMs() == null ? 0L : req.getPositionMs()));
                state.setUpdatedAt(now);
                break;
            case "next":
                step(session, 1);
                break;
            case "prev":
                step(session, -1);
                break;
            case "playIndex": {
                List<SyncTrack> queue = session.getQueue();
                if (queue.isEmpty()) {
                    throw new IllegalStateException("队列为空");
                }
                int index = clamp(req.getIndex() == null ? 0 : req.getIndex(), 0, queue.size() - 1);
                state.setIndex(index);
                state.setTrack(queue.get(index));
                state.setPositionMs(0L);
                state.setPlaying(true);
                break;
            }
            case "setQueue": {
                if (req.getQueue() == null) {
                    throw new IllegalArgumentException("队列不能为空");
                }
                setQueue(session, req.getQueue(), req.getIndex(), req.getPositionMs(),
                        req.getPlaying() == null ? state.isPlaying() : req.getPlaying());
                break;
            }
            case "select":
                selectOutput(session, req.getTargetDeviceId());
                break;
            default:
                throw new IllegalArgumentException("不支持的命令: " + type);
        }

        state.setUpdatedAt(now);
        state.setVersion(state.getVersion() + 1);
        state.setCommandVersion(state.getCommandVersion() + 1);
        session.setLastAccess(now);
        return snapshot(session);
    }

    /**
     * 出声设备上报真实进度。只更新 position/playing/track/queue，不增加 commandVersion，
     * 避免设备刚上报完又被自己的状态 seek 一次。
     */
    public synchronized SyncSnapshot report(String sessionId, String deviceId, String token, SyncRequest req) {
        SyncSession session = auth(sessionId, deviceId, token);
        SyncState state = session.getState();
        long now = System.currentTimeMillis();
        if (!deviceId.equals(session.getActiveDeviceId())) {
            // 不是当前出声设备，忽略进度；客户端看到 activeDeviceId 后会停止上报
            return snapshot(session);
        }

        if (req.getPositionMs() != null) {
            state.setPositionMs(Math.max(0L, req.getPositionMs()));
        }
        if (req.getPlaying() != null) {
            state.setPlaying(req.getPlaying());
        }
        if (req.getIndex() != null) {
            state.setIndex(clamp(req.getIndex(), 0, Math.max(0, session.getQueue().size() - 1)));
        }
        if (req.getTrack() != null) {
            state.setTrack(req.getTrack());
        }

        if (req.getQueue() != null) {
            List<SyncTrack> queue = new ArrayList<>(req.getQueue());
            session.getQueue().clear();
            session.getQueue().addAll(queue);
            state.setQueueSize(queue.size());
            state.setQueueVersion(state.getQueueVersion() + 1);
            if (state.getIndex() >= 0 && state.getIndex() < queue.size()) {
                state.setTrack(queue.get(state.getIndex()));
            }
        }

        state.setUpdatedAt(now);
        state.setVersion(state.getVersion() + 1);
        session.setLastAccess(now);
        return snapshot(session);
    }

    public synchronized void leave(String sessionId, String deviceId, String token) {
        SyncSession session = auth(sessionId, deviceId, token);
        session.getDevices().remove(deviceId);
        if (deviceId.equals(session.getActiveDeviceId())) {
            String next = session.getDevices().keySet().stream().findFirst().orElse(null);
            session.setActiveDeviceId(next);
            session.getState().setActiveDeviceId(next);
            session.getState().setVersion(session.getState().getVersion() + 1);
            session.getState().setCommandVersion(session.getState().getCommandVersion() + 1);
        }
        if (session.getDevices().isEmpty()) {
            sessions.remove(sessionId);
            codeIndex.remove(session.getCode());
            if (session.getUserId() != null) {
                sessionsByUser.remove(session.getUserId());
            }
        }
    }

    // ------------------------------------------------------------------ 内部

    private void step(SyncSession session, int delta) {
        SyncState state = session.getState();
        List<SyncTrack> queue = session.getQueue();
        if (queue.isEmpty()) {
            throw new IllegalStateException("队列为空");
        }
        int index = clamp(state.getIndex() + delta, 0, queue.size() - 1);
        state.setIndex(index);
        state.setTrack(queue.get(index));
        state.setPositionMs(0L);
        state.setPlaying(true);
    }

    private void setQueue(SyncSession session, List<SyncTrack> queue, Integer index, Long positionMs, boolean playing) {
        SyncState state = session.getState();
        List<SyncTrack> copy = new ArrayList<>(queue);
        session.getQueue().clear();
        session.getQueue().addAll(copy);
        state.setQueueSize(copy.size());
        state.setQueueVersion(state.getQueueVersion() + 1);
        if (copy.isEmpty()) {
            state.setIndex(0);
            state.setTrack(null);
            state.setPositionMs(0L);
            state.setPlaying(false);
            return;
        }
        int i = clamp(index == null ? state.getIndex() : index, 0, copy.size() - 1);
        state.setIndex(i);
        state.setTrack(copy.get(i));
        state.setPositionMs(positionMs == null ? 0L : Math.max(0L, positionMs));
        state.setPlaying(playing);
    }

    private void selectOutput(SyncSession session, String targetDeviceId) {
        if (!text(targetDeviceId) || session.getDevices().get(targetDeviceId) == null) {
            throw new IllegalArgumentException("目标设备不存在");
        }
        session.setActiveDeviceId(targetDeviceId);
        session.getState().setActiveDeviceId(targetDeviceId);
        session.getState().setUpdatedAt(System.currentTimeMillis());
    }

    private SyncSession auth(String sessionId, String deviceId, String token) {
        SyncSession session = sessionId == null ? null : sessions.get(sessionId);
        if (session == null) {
            throw new IllegalArgumentException("会话不存在或已过期");
        }
        SyncDevice device = session.device(deviceId);
        if (device == null || token == null || !token.equals(device.getToken())) {
            throw new IllegalArgumentException("设备未登录或令牌失效");
        }
        device.setLastSeen(System.currentTimeMillis());
        session.setLastAccess(System.currentTimeMillis());
        return session;
    }

    private SyncDevice newDevice(String id, SyncRequest req) {
        SyncDevice device = new SyncDevice();
        device.setId(id);
        device.setName(deviceName(req));
        device.setPlatform(platform(req));
        device.setToken(randomToken());
        device.setLastSeen(System.currentTimeMillis());
        return device;
    }

    private String deviceName(SyncRequest req) {
        return text(req.getDeviceName()) ? req.getDeviceName().trim() : "未命名设备";
    }

    private String platform(SyncRequest req) {
        return text(req.getPlatform()) ? req.getPlatform().trim() : "unknown";
    }

    private SyncSnapshot snapshot(SyncSession session) {
        SyncState source = session.getState();
        SyncState state = new SyncState();
        state.setSessionId(source.getSessionId());
        state.setCode(source.getCode());
        state.setActiveDeviceId(source.getActiveDeviceId());
        state.setVersion(source.getVersion());
        state.setCommandVersion(source.getCommandVersion());
        state.setQueueVersion(source.getQueueVersion());
        state.setQueueSize(source.getQueueSize());
        state.setPlaying(source.isPlaying());
        state.setPositionMs(source.getPositionMs());
        state.setUpdatedAt(source.getUpdatedAt());
        state.setIndex(source.getIndex());
        state.setTrack(source.getTrack());

        SyncSnapshot snapshot = new SyncSnapshot();
        snapshot.setState(state);
        snapshot.setServerTime(System.currentTimeMillis());
        List<SyncDeviceView> devices = new ArrayList<>();
        for (SyncDevice device : session.getDevices().values()) {
            SyncDeviceView view = new SyncDeviceView();
            view.setId(device.getId());
            view.setName(device.getName());
            view.setPlatform(device.getPlatform());
            view.setActive(device.getId().equals(session.getActiveDeviceId()));
            view.setLastSeen(device.getLastSeen());
            devices.add(view);
        }
        snapshot.setDevices(devices);
        return snapshot;
    }

    private String uniqueCode() {
        for (int i = 0; i < 100; i++) {
            String code = String.format("%06d", (int) (Math.random() * 1_000_000));
            if (!codeIndex.containsKey(code)) {
                return code;
            }
        }
        throw new IllegalStateException("配对码已满，请稍后再试");
    }

    private void cleanup() {
        long cutoff = System.currentTimeMillis() - SESSION_TTL_MS;
        sessions.values().removeIf(session -> {
            boolean expired = session.getLastAccess() < cutoff;
            if (expired) {
                codeIndex.remove(session.getCode());
                if (session.getUserId() != null) {
                    sessionsByUser.remove(session.getUserId());
                }
            }
            return expired;
        });
    }

    private static String randomId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static String randomToken() {
        return UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
    }

    private static boolean text(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private static int clamp(int value, int min, int max) {
        if (max < min) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }
}
