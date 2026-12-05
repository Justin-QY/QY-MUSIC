package com.qymusic.account;

import lombok.Data;

/** 邮箱注册请求（必须带邮箱验证码） */
@Data
public class RegisterRequest {
    private String email;
    private String password;
    private String code;
}
