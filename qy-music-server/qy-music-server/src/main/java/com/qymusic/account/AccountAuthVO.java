package com.qymusic.account;

import lombok.AllArgsConstructor;
import lombok.Data;

/** 登录 / 注册成功后返回的凭证 */
@Data
@AllArgsConstructor
public class AccountAuthVO {
    private String token;
    private long expiresAt;
    private String email;
}
