package com.qymusic.account;

import lombok.Data;

/** 注销账号：密码 + 邮箱验证码 + 协议确认 */
@Data
public class DeleteAccountRequest {
    private String password;
    private String code;
    private boolean acceptedTerms;
    private boolean acceptedDisclaimer;
}
