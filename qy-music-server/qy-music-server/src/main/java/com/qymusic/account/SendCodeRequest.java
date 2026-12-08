package com.qymusic.account;

import lombok.Data;

/** 发送邮箱验证码请求 */
@Data
public class SendCodeRequest {
    private String email;
    /** register=注册，reset=找回密码，delete=注销 */
    private String purpose;
}
