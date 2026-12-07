package com.qymusic.sync;

import com.qymusic.account.AccountService;
import com.qymusic.account.AccountSessionService;
import com.qymusic.properties.JwtProperties;
import com.qymusic.utils.JwtUtil;
import jakarta.websocket.server.ServerContainer;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.apache.tomcat.websocket.server.WsSci;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SyncWebSocketTest {
    static class Listener implements WebSocket.Listener {
        final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
        final CompletableFuture<Void> pong = new CompletableFuture<>();
        final StringBuilder text = new StringBuilder();
        public void onOpen(WebSocket ws) { ws.request(1); }
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            text.append(data);
            if (last) { messages.add(text.toString()); text.setLength(0); }
            ws.request(1); return null;
        }
        public CompletionStage<?> onPong(WebSocket ws, ByteBuffer data) {
            pong.complete(null); ws.request(1); return null;
        }
        public CompletionStage<?> onPing(WebSocket ws, ByteBuffer data) {
            ws.request(1); return ws.sendPong(data);
        }
        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            closed.complete(code); return null;
        }
        public void onError(WebSocket ws, Throwable error) { closed.completeExceptionally(error); }
    }

    @Test void realTomcatHandshakePushHeartbeatAndAccountIsolation() throws Exception {
        Tomcat tomcat = new Tomcat();
        java.nio.file.Path dir = Files.createTempDirectory("qymusic-ws-test");
        tomcat.setBaseDir(dir.toString()); tomcat.setPort(0); tomcat.getConnector();
        Context context = tomcat.addContext("", dir.toString());
        Tomcat.addServlet(context, "default", new org.apache.catalina.servlets.DefaultServlet());
        context.addServletMappingDecoded("/", "default");
        context.addServletContainerInitializer(new WsSci(), Set.of());
        SyncPushService push = new SyncPushService();
        SyncService service = new SyncService();
        AccountService accounts = mock(AccountService.class);
        AccountSessionService accountSessions = mock(AccountSessionService.class);
        when(accounts.exists(1L)).thenReturn(true);
        JwtProperties properties = new JwtProperties();
        properties.setUserSecretKey("isolated-test-key-never-used-in-production");
        ReflectionTestUtils.setField(service, "accountService", accounts);
        ReflectionTestUtils.setField(service, "pushService", push);
        ReflectionTestUtils.setField(service, "jwtProperties", properties);
        ReflectionTestUtils.setField(service, "accountSessions", accountSessions);
        SyncWebSocket.init(service, push);
        WebSocket valid = null;
        try {
            tomcat.start();
            ((ServerContainer) context.getServletContext().getAttribute("jakarta.websocket.server.ServerContainer"))
                    .addEndpoint(SyncWebSocket.class);
            SyncRequest device = new SyncRequest(); device.setDeviceId("test-phone");
            SyncSnapshot attached = service.attach(1L, device);
            String url = "ws://localhost:" + tomcat.getConnector().getLocalPort() + "/sync/ws?sessionId="
                    + attached.getState().getSessionId() + "&deviceId=test-phone&token=" + attached.getToken();
            String a = JwtUtil.createJWT(properties.getUserSecretKey(), 60000,
                    new java.util.HashMap<>(Map.of("userId", 1L, "sid", "test-session-a")));
            String b = JwtUtil.createJWT(properties.getUserSecretKey(), 60000,
                    new java.util.HashMap<>(Map.of("userId", 2L, "sid", "test-session-b")));
            HttpClient client = HttpClient.newHttpClient();
            Listener listener = new Listener();
            valid = client.newWebSocketBuilder().header("authorization", "Bearer " + a)
                    .buildAsync(URI.create(url), listener).get(10, TimeUnit.SECONDS);
            assertNotNull(listener.messages.poll(5, TimeUnit.SECONDS));
            valid.sendPing(ByteBuffer.wrap(new byte[]{1})).get(5, TimeUnit.SECONDS);
            listener.pong.get(5, TimeUnit.SECONDS);
            // 客户端回 Pong 不得被错误绑定为二进制消息而引起断开。
            valid.sendPong(ByteBuffer.allocate(0)).get(5, TimeUnit.SECONDS);
            SyncRequest req = new SyncRequest(); req.setType("pause");
            service.command(attached.getState().getSessionId(), "test-phone", attached.getToken(), req);
            assertNotNull(listener.messages.poll(5, TimeUnit.SECONDS));
            assertFalse(listener.closed.isDone());

            for (String account : new String[]{b, ""}) {
                Listener denied = new Listener();
                WebSocket.Builder builder = client.newWebSocketBuilder();
                if (!account.isEmpty()) builder.header("Authorization", "Bearer " + account);
                WebSocket socket = builder.buildAsync(URI.create(url), denied).get(10, TimeUnit.SECONDS);
                assertEquals(1008, denied.closed.get(5, TimeUnit.SECONDS));
                assertTrue(denied.messages.isEmpty()); socket.abort();
            }
            service.leave(attached.getState().getSessionId(), "test-phone", attached.getToken());
            assertEquals(1000, listener.closed.get(5, TimeUnit.SECONDS));
        } finally {
            if (valid != null) valid.abort();
            push.stop(); tomcat.stop(); tomcat.destroy();
        }
    }
}
