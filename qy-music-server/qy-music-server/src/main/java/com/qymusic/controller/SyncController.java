package com.qymusic.controller;

import com.qymusic.annotation.RequireLogin;
import com.qymusic.result.Result;
import com.qymusic.sync.SyncQueue;
import com.qymusic.sync.SyncRequest;
import com.qymusic.sync.SyncService;
import com.qymusic.sync.SyncSnapshot;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.function.Supplier;

/**
 * 跨设备播放同步（MVP：HTTP 轮询）。
 *
 * <p>这个接口不参与客户端的 Sign 校验，改用每个设备自己的 X-Sync-Token。
 * 创建/加入用 6 位配对码，之后所有请求都带 token。</p>
 */
@Slf4j
@RestController
@RequestMapping("/sync")
@Tag(name = "跨设备同步")
public class SyncController {

    @Resource
    private SyncService syncService;

    @PostMapping("/attach")
    @RequireLogin
    @Operation(summary = "账号登录后接入同步会话")
    public Result<SyncSnapshot> attach(@RequestBody SyncRequest request) {
        return call(() -> syncService.attach(com.qymusic.context.BaseContext.getCurrentId(), request));
    }

    @PostMapping("/create")
    @Operation(summary = "配对码会话（已废弃）")
    public Result<SyncSnapshot> create(@RequestBody SyncRequest request) {
        return Result.error("请先登录账号后再使用设备同步");
    }

    @PostMapping("/join")
    @Operation(summary = "配对码加入（已废弃）")
    public Result<SyncSnapshot> join(@RequestBody SyncRequest request) {
        return Result.error("请先登录账号后再使用设备同步");
    }

    @GetMapping("/state")
    @Operation(summary = "拉取会话状态")
    public Result<SyncSnapshot> state(
            @RequestParam String sessionId,
            @RequestParam String deviceId,
            @RequestHeader(value = "X-Sync-Token", required = false) String token) {
        return call(() -> syncService.state(sessionId, deviceId, token));
    }

    @GetMapping("/queue")
    @Operation(summary = "拉取会话队列")
    public Result<SyncQueue> queue(
            @RequestParam String sessionId,
            @RequestParam String deviceId,
            @RequestHeader(value = "X-Sync-Token", required = false) String token) {
        return call(() -> syncService.queue(sessionId, deviceId, token));
    }

    @PostMapping("/command")
    @Operation(summary = "发送播放控制命令")
    public Result<SyncSnapshot> command(
            @RequestHeader(value = "X-Sync-Token", required = false) String token,
            @RequestBody SyncRequest request) {
        return call(() -> syncService.command(
                request.getSessionId(), request.getDeviceId(), token, request));
    }

    @PostMapping("/report")
    @Operation(summary = "出声设备上报真实进度")
    public Result<SyncSnapshot> report(
            @RequestHeader(value = "X-Sync-Token", required = false) String token,
            @RequestBody SyncRequest request) {
        return call(() -> syncService.report(
                request.getSessionId(), request.getDeviceId(), token, request));
    }

    @PostMapping("/select")
    @Operation(summary = "切换出声设备")
    public Result<SyncSnapshot> select(
            @RequestHeader(value = "X-Sync-Token", required = false) String token,
            @RequestBody SyncRequest request) {
        if (request.getType() == null) {
            request.setType("select");
        }
        return call(() -> syncService.command(
                request.getSessionId(), request.getDeviceId(), token, request));
    }

    @PostMapping("/leave")
    @Operation(summary = "离开同步会话")
    public Result<String> leave(
            @RequestHeader(value = "X-Sync-Token", required = false) String token,
            @RequestBody SyncRequest request) {
        return call(() -> {
            syncService.leave(request.getSessionId(), request.getDeviceId(), token);
            return "ok";
        });
    }

    private <T> Result<T> call(Supplier<T> supplier) {
        try {
            return Result.success(supplier.get());
        } catch (IllegalArgumentException | IllegalStateException e) {
            return Result.error(e.getMessage());
        } catch (Exception e) {
            log.warn("同步接口异常: {}", e.getMessage(), e);
            return Result.error("同步服务异常，请稍后重试");
        }
    }
}
