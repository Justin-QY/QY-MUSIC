package com.qymusic.account;

import lombok.Data;

/** 上传平台登录态 */
@Data
public class CredentialRequest {
    private String cookie;
    private String uid;
    private String nickname;
    private String avatar;
}
