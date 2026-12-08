package com.qymusic.controller;

import com.qymusic.account.AccountAuthRequest;
import com.qymusic.account.AccountAuthVO;
import com.qymusic.account.AccountInfoVO;
import com.qymusic.account.AccountService;
import com.qymusic.account.ChangePasswordRequest;
import com.qymusic.account.CredentialRequest;
import com.qymusic.account.CredentialVO;
import com.qymusic.account.DeleteAccountRequest;
import com.qymusic.account.RegisterRequest;
import com.qymusic.account.ResetPasswordRequest;
import com.qymusic.account.SendCodeRequest;
import com.qymusic.annotation.RateLimit;
import com.qymusic.annotation.RequireLogin;
import com.qymusic.context.BaseContext;
import com.qymusic.enums.RateLimitType;
import com.qymusic.result.Result;
import com.qymusic.sync.SyncService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestHeader;
import com.qymusic.account.AccountSessionService;
import com.qymusic.account.BackupService;

import java.util.List;

/**
 * QY 账号与平台登录态云同步。
 *
 * <p>这个接口不参与客户端 Sign 校验，改用 Authorization 头里的 JWT。
 * 注册不验证邮箱；平台登录态加密存储，只在本人已登录时返回。</p>
 */
@Slf4j
@RestController
@RequestMapping("/account")
@Tag(name = "账号")
public class AccountController {

    @Resource
    private AccountService accountService;

    @Resource
    private SyncService syncService;
    @Resource private AccountSessionService sessions;
    @Resource private BackupService backups;

    @GetMapping("/devices") @RequireLogin
    public Result<List<AccountSessionService.Device>> devices(@RequestHeader("Authorization") String token) {
        return Result.success(sessions.list(BaseContext.getCurrentId(), token));
    }

    @PostMapping("/devices/{id}/revoke") @RequireLogin
    public Result<String> revoke(@PathVariable String id) {
        Long account = BaseContext.getCurrentId();
        String device = sessions.revoke(account, id);
        syncService.removeLoginDevice(account, device);
        return Result.success("ok");
    }

    @GetMapping("/backup") @RequireLogin
    public Result<BackupService.Snapshot> backup(jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        return Result.success(backups.get(BaseContext.getCurrentId(), true));
    }

    @GetMapping("/backup/info") @RequireLogin
    public Result<BackupService.Snapshot> backupInfo() { return Result.success(backups.get(BaseContext.getCurrentId(), false)); }

    @PostMapping("/backup") @RequireLogin
    @RateLimit(time=60, count=6, limitType=RateLimitType.IP, message="备份过于频繁，请稍后重试")
    public Result<BackupService.Snapshot> backup(@RequestBody BackupService.Upload upload) {
        return Result.success(backups.put(BaseContext.getCurrentId(), upload));
    }

    @PostMapping("/backup/delete") @RequireLogin
    public Result<String> deleteBackup() { backups.delete(BaseContext.getCurrentId()); return Result.success("ok"); }

    @RateLimit(time = 3600, count = 5, limitType = RateLimitType.IP, message = "注册过于频繁，请稍后再试")
    @PostMapping("/register")
    @Operation(summary = "邮箱注册（必须邮箱验证码）")
    public Result<AccountAuthVO> register(@RequestBody RegisterRequest request) {
        return Result.success(accountService.register(request.getEmail(), request.getPassword(), request.getCode()));
    }

    @RateLimit(time = 60, count = 3, limitType = RateLimitType.IP, message = "验证码发送过于频繁，请稍后再试")
    @PostMapping("/send-code")
    @Operation(summary = "发送邮箱验证码（register=注册，reset=找回密码，delete=注销）")
    public Result<String> sendCode(@RequestBody SendCodeRequest request) {
        accountService.sendCode(request.getEmail(), request.getPurpose());
        return Result.success("ok");
    }

    @RateLimit(time = 60, count = 5, limitType = RateLimitType.IP, message = "操作过于频繁，请稍后再试")
    @PostMapping("/reset-password")
    @Operation(summary = "找回密码（邮箱 + 验证码 + 新密码）")
    public Result<String> resetPassword(@RequestBody ResetPasswordRequest request) {
        accountService.resetPassword(request.getEmail(), request.getCode(), request.getNewPassword());
        return Result.success("ok");
    }

    @RateLimit(time = 60, count = 10, limitType = RateLimitType.IP, message = "登录过于频繁，请稍后再试")
    @PostMapping("/login")
    @Operation(summary = "邮箱登录")
    public Result<AccountAuthVO> login(@RequestBody AccountAuthRequest request) {
        return Result.success(accountService.login(request.getEmail(), request.getPassword()));
    }

    @GetMapping("/info")
    @RequireLogin
    @Operation(summary = "当前账号信息")
    public Result<AccountInfoVO> info() {
        return Result.success(accountService.info(BaseContext.getCurrentId()));
    }

    @PostMapping("/password")
    @RequireLogin
    @Operation(summary = "修改密码")
    public Result<String> changePassword(@RequestBody ChangePasswordRequest request) {
        accountService.changePassword(BaseContext.getCurrentId(),
                request.getOldPassword(), request.getNewPassword());
        syncService.removeUserSessions(BaseContext.getCurrentId());
        return Result.success("ok");
    }

    @PostMapping("/logout")
    @RequireLogin
    @Operation(summary = "退出当前登录会话")
    public Result<String> logout(@RequestHeader("Authorization") String token) {
        Long account = BaseContext.getCurrentId();
        String device = sessions.revoke(account, AccountSessionService.digest(token));
        syncService.removeLoginDevice(account, device);
        return Result.success("ok");
    }

    @PostMapping("/delete")
    @RequireLogin
    @Operation(summary = "注销账号（密码 + 邮箱验证码 + 协议确认）")
    public Result<String> delete(@RequestBody DeleteAccountRequest request) {
        Long id = BaseContext.getCurrentId();
        accountService.deleteAccount(
                id,
                request.getPassword(),
                request.getCode(),
                request.isAcceptedTerms(),
                request.isAcceptedDisclaimer());
        syncService.removeUserSessions(id);
        return Result.success("ok");
    }

    @GetMapping("/credentials")
    @RequireLogin
    @Operation(summary = "拉取云端平台登录态")
    public Result<List<CredentialVO>> credentials(jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        return Result.success(accountService.credentials(BaseContext.getCurrentId()));
    }

    @PostMapping("/credentials/{platform}")
    @RequireLogin
    @Operation(summary = "上传平台登录态（wy / qq / kg）")
    public Result<CredentialVO> putCredential(@PathVariable String platform,
                                              @RequestBody CredentialRequest request) {
        return Result.success(accountService.putCredential(BaseContext.getCurrentId(), platform, request));
    }

    @PostMapping("/credentials/{platform}/delete")
    @RequireLogin
    @Operation(summary = "删除云端平台登录态")
    public Result<String> deleteCredential(@PathVariable String platform) {
        accountService.deleteCredential(BaseContext.getCurrentId(), platform);
        return Result.success("ok");
    }
}
