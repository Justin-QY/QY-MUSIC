package com.qymusic.controller;

import com.qymusic.annotation.RequireLogin;
import com.qymusic.constant.JwtClaimsConstant;
import com.qymusic.properties.JwtProperties;
import com.qymusic.result.Result;
import com.qymusic.sync.SyncQueue;
import com.qymusic.sync.SyncRequest;
import com.qymusic.sync.SyncService;
import com.qymusic.sync.SyncSnapshot;
import com.qymusic.utils.JwtUtil;
import io.jsonwebtoken.Claims;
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
 * 跨设备播放同步。
 *
 * <p>这个接口不参与客户端 Sign 校验。设备身份用每个设备自己的 X-Sync-Token；
 * 新版客户端还会带上账号登录凭证（Authorization），服务端据此核对「这个同步会话属于当前登录的账号」，
 * 防止换账号后还拿着上一个账号的会话去控制别人的设备。</p>
 */
@Slf4j
@RestController
@RequestMapping("/sync")
@Tag(name = "跨设备同步")
public class SyncController {

    @Resource
    private SyncService syncService;

    @Resource
    private JwtProperties jwtProperties;
    @Resource private com.qymusic.account.AccountSessionService accountSessions;

    @PostMapping("/attach")
    @RequireLogin
    @Operation(summary = "账号登录后接入同步会话")
    public Result<SyncSnapshot> attach(@RequestBody SyncRequest request, @RequestHeader("Authorization") String authorization) {
        accountSessions.identify(com.qymusic.context.BaseContext.getCurrentId(), authorization,
                request.getDeviceId(), request.getDeviceName(), request.getPlatform());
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
            @RequestHeader(value = "X-Sync-Token", required = false) String token,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return call(() -> {
            requireOwner(sessionId, authorization);
            return syncService.state(sessionId, deviceId, token);
        });
    }

    @GetMapping("/queue")
    @Operation(summary = "拉取会话队列")
    public Result<SyncQueue> queue(
            @RequestParam String sessionId,
            @RequestParam String deviceId,
            @RequestHeader(value = "X-Sync-Token", required = false) String token,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return call(() -> {
            requireOwner(sessionId, authorization);
            return syncService.queue(sessionId, deviceId, token);
        });
    }

    @PostMapping("/command")
    @Operation(summary = "发送播放控制命令")
    public Result<SyncSnapshot> command(
            @RequestHeader(value = "X-Sync-Token", required = false) String token,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody SyncRequest request) {
        return call(() -> {
            requireOwner(request.getSessionId(), authorization);
            return syncService.command(request.getSessionId(), request.getDeviceId(), token, request);
        });
    }

    @PostMapping("/report")
    @Operation(summary = "出声设备上报真实进度")
    public Result<SyncSnapshot> report(
            @RequestHeader(value = "X-Sync-Token", required = false) String token,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody SyncRequest request) {
        return call(() -> {
            requireOwner(request.getSessionId(), authorization);
            return syncService.report(request.getSessionId(), request.getDeviceId(), token, request);
        });
    }

    @PostMapping("/select")
    @Operation(summary = "切换出声设备")
    public Result<SyncSnapshot> select(
            @RequestHeader(value = "X-Sync-Token", required = false) String token,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody SyncRequest request) {
        if (request.getType() == null) {
            request.setType("select");
        }
        return call(() -> {
            requireOwner(request.getSessionId(), authorization);
            return syncService.command(request.getSessionId(), request.getDeviceId(), token, request);
        });
    }

    @PostMapping("/leave")
    @Operation(summary = "离开同步会话")
    public Result<String> leave(
            @RequestHeader(value = "X-Sync-Token", required = false) String token,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestBody SyncRequest request) {
        return call(() -> {
            requireOwner(request.getSessionId(), authorization);
            syncService.leave(request.getSessionId(), request.getDeviceId(), token);
            return "ok";
        });
    }

    /**
     * 核对同步会话的归属：带了账号凭证就必须和会话所属账号一致。
     *
     * <p>没带凭证的请求来自旧版客户端，暂时放行（旧客户端没有账号功能，只可能持有自己的配对码会话）。</p>
     */
    private void requireOwner(String sessionId, String authorization) {
        Long accountId = accountId(authorization);
        syncService.requireOwner(sessionId, accountId);
    }

    /**
     * 从 Authorization: Bearer xxx 里解析账号 id。
     *
     * @return 没带凭证返回 null；带了但无效 / 过期则抛异常
     */
    Long accountId(String authorization) {
        if (authorization == null || authorization.isBlank()) {
            return null;
        }
        String token = authorization.trim();
        if (token.regionMatches(true, 0, "Bearer ", 0, 7)) {
            token = token.substring(7).trim();
        }
        if (token.isEmpty()) {
            return null;
        }
        try {
            Claims claims = JwtUtil.parseJWT(jwtProperties.getUserSecretKey(), token);
            Object userId = claims == null ? null : claims.get(JwtClaimsConstant.USER_ID);
            if (userId == null) {
                throw new IllegalArgumentException("登录令牌已失效，请重新登录账号");
            }
            Long account = Long.valueOf(userId.toString());
            accountSessions.authorize(account, token, claims);
            return account;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("登录令牌已失效，请重新登录账号");
        }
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
