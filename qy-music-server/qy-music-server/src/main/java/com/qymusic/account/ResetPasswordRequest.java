package com.qymusic.account;

import lombok.Data;

/** 找回密码：邮箱 + 验证码 + 新密码 */
@Data
public class ResetPasswordRequest {
    private String email;
    private String code;
    private String newPassword;
}
