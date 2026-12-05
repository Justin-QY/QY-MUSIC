package com.qymusic.account;

import lombok.Data;

/** 账号基本信息 */
@Data
public class AccountInfoVO {
    private Long id;
    private String email;
    private Long createdAt;
}
