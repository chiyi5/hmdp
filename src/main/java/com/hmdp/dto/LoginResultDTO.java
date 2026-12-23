package com.hmdp.dto;

import lombok.Data;

@Data
public class LoginResultDTO {
    private String accessToken;
    private String refreshToken;
    private Long userId;
    private String nickName;
    private String icon;
    private String deviceId;
}
