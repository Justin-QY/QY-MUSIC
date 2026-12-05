package com.qymusic.sync;

import com.qymusic.account.AccountService;
import com.qymusic.controller.SyncController;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.ServerEndpointConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SyncServiceTest {
    private SyncService service;
    private SyncPushService push;
    private SyncSnapshot phone;
    private SyncSnapshot desktop;

    @BeforeEach void setup() {
        service = new SyncService();
        push = mock(SyncPushService.class);
        AccountService accounts = mock(AccountService.class);
        when(accounts.exists(1L)).thenReturn(true);
        when(accounts.exists(2L)).thenReturn(true);
        ReflectionTestUtils.setField(service, "accountService", accounts);
        ReflectionTestUtils.setField(service, "pushService", push);
        phone = service.attach(1L, device("phone"));
        desktop = service.attach(1L, device("desktop"));
    }

    private SyncRequest device(String id) {
        SyncRequest request = new SyncRequest(); request.setDeviceId(id); request.setDeviceName(id); return request;
    }
    private SyncTrack track(long id) {
        SyncTrack value = new SyncTrack(); value.setId(id); value.setName("歌曲" + id); value.setSource("wy"); return value;
    }
    private SyncSnapshot report(SyncRequest request) {
        return service.report(phone.getState().getSessionId(), "phone", phone.getToken(), request);
    }
    private SyncSnapshot command(String type, SyncRequest request) {
        request.setType(type);
        return service.command(desktop.getState().getSessionId(), "desktop", desktop.getToken(), request);
    }

    @Test void sameAccountSharesSessionOtherAccountIsSeparate() {
        assertEquals(phone.getState().getSessionId(), desktop.getState().getSessionId());
        SyncSnapshot other = service.attach(2L, device("other"));
        assertNotEquals(phone.getState().getSessionId(), other.getState().getSessionId());
        assertThrows(IllegalStateException.class, () -> service.requireOwner(phone.getState().getSessionId(), 2L));
        assertThrows(IllegalStateException.class, () -> service.requireOwner(phone.getState().getSessionId(), null));
        assertThrows(IllegalStateException.class, () -> service.authorizeSocket(phone.getState().getSessionId(), "phone", phone.getToken(), null));
    }

    @Test void firstReportKeepsIndexWhenQueueGrowsAndContainsMetadata() {
        SyncRequest request = new SyncRequest();
        request.setQueue(List.of(track(11), track(22), track(33))); request.setIndex(2);
        request.setPlaying(true); request.setPositionMs(12345L);
        SyncSnapshot result = report(request);
        assertEquals(2, result.getState().getIndex());
        assertEquals("歌曲33", result.getState().getTrack().getName());
        SyncRequest next = new SyncRequest(); next.setIndex(1);
        assertEquals("歌曲22", report(next).getState().getTrack().getName());
    }

    @Test void corruptQueueRejectedWithoutModifyingExistingPlayback() {
        SyncRequest valid = new SyncRequest(); valid.setQueue(List.of(track(1))); valid.setPlaying(true); report(valid);
        SyncRequest invalid = new SyncRequest(); invalid.setQueue(Arrays.asList(null, null)); invalid.setPlaying(false);
        assertThrows(IllegalArgumentException.class, () -> report(invalid));
        SyncSnapshot state = service.state(phone.getState().getSessionId(), "phone", phone.getToken());
        assertTrue(state.getState().isPlaying()); assertEquals("歌曲1", state.getState().getTrack().getName());
    }

    @Test void remoteSelectionAndOutputTransferKeepSharedQueueAndProgress() {
        SyncRequest queue = new SyncRequest(); queue.setQueue(List.of(track(1), track(2))); queue.setIndex(1);
        queue.setPositionMs(35000L); queue.setPlaying(true);
        SyncSnapshot playing = command("setQueue", queue);
        assertEquals("phone", playing.getState().getActiveDeviceId());
        SyncRequest select = new SyncRequest(); select.setTargetDeviceId("desktop");
        SyncSnapshot transferred = command("select", select);
        assertEquals("desktop", transferred.getState().getActiveDeviceId());
        assertEquals("歌曲2", transferred.getState().getTrack().getName());
        assertTrue(transferred.getState().getPositionMs() >= 35000L);
        assertTrue(transferred.getState().isPlaying());
    }

    @Test void staleReportCannotUndoPauseAndNextWraps() {
        SyncRequest queue = new SyncRequest(); queue.setQueue(List.of(track(1), track(2))); queue.setIndex(1); report(queue);
        long oldVersion = phone.getState().getCommandVersion();
        SyncSnapshot paused = command("pause", new SyncRequest());
        SyncRequest late = new SyncRequest(); late.setPlaying(true); late.setAppliedCommandVersion(oldVersion);
        assertFalse(report(late).getState().isPlaying());
        assertEquals(paused.getState().getCommandVersion(), report(late).getState().getCommandVersion());
        assertEquals(0, command("next", new SyncRequest()).getState().getIndex());
    }

    @Test void tokenRotationAndLogoutDisconnectOldSocket() {
        service.attach(1L, device("phone"));
        verify(push).disconnectDevice(phone.getState().getSessionId(), "phone");
        assertThrows(IllegalArgumentException.class, () -> service.state(phone.getState().getSessionId(), "phone", phone.getToken()));
        service.leave(desktop.getState().getSessionId(), "desktop", desktop.getToken());
        verify(push).disconnectDevice(desktop.getState().getSessionId(), "desktop");
    }

    @Test void leaveRequiresAccountEvenWithValidDeviceToken() {
        SyncController controller = new SyncController(); ReflectionTestUtils.setField(controller, "syncService", service);
        SyncRequest leave = device("phone"); leave.setSessionId(phone.getState().getSessionId());
        assertNotEquals(200, controller.leave(phone.getToken(), null, leave).getCode());
        assertEquals(2, service.state(phone.getState().getSessionId(), "phone", phone.getToken()).getDevices().size());
    }

    @Test void handshakeAcceptsLowercaseHeaderAndNeverReusesPreviousIdentity() {
        SyncWebSocket.Handshake configurator = new SyncWebSocket.Handshake();
        ServerEndpointConfig config = ServerEndpointConfig.Builder.create(SyncWebSocket.class, "/sync/ws").build();
        HandshakeRequest request = mock(HandshakeRequest.class);
        when(request.getHeaders()).thenReturn(Map.of("authorization", List.of("Bearer first")));
        configurator.modifyHandshake(config, request, null);
        assertEquals("Bearer first", config.getUserProperties().get("sync.authorization"));
        when(request.getHeaders()).thenReturn(Map.of());
        configurator.modifyHandshake(config, request, null);
        assertEquals("", config.getUserProperties().get("sync.authorization"));
    }
}
