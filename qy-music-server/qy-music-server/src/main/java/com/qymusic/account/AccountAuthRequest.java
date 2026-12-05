package com.qymusic.account;

import lombok.Data;

/** 账号注册 / 登录请求 */
@Data
public class AccountAuthRequest {
    private String email;
    private String password;
}
