package com.qymusic.account;

import lombok.Data;

/** 平台登录态（网易云 / QQ / 酷狗） */
@Data
public class CredentialVO {
    private String platform;
    private String cookie;
    private String uid;
    private String nickname;
    private String avatar;
    private Long version;
    private Long updatedAt;
}
