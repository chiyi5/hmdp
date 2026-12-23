package com.hmdp.utils;

import cn.hutool.core.util.IdUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.jwt.JWT;
import cn.hutool.jwt.signers.JWTSignerUtil;
import lombok.Data;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.security.KeyPair;
import java.util.Date;

/**
 * 基于 hutool JWT 的 RS256 非对称签名封装。
 * Access Token：15 分钟；Refresh Token：7 天。
 */
@Component
public class JwtUtil {

    public static final String CLAIM_USER_ID = "userId";
    public static final String CLAIM_TYPE = "type";
    public static final String CLAIM_JTI = "jti";
    public static final String CLAIM_DEVICE = "deviceId";
    public static final String CLAIM_NICKNAME = "nickName";
    public static final String CLAIM_ICON = "icon";

    public static final String TYPE_ACCESS = "access";
    public static final String TYPE_REFRESH = "refresh";

    /** Access Token 有效期：15 分钟 */
    public static final long ACCESS_TTL_SECONDS = 15 * 60L;
    /** Refresh Token 有效期：7 天 */
    public static final long REFRESH_TTL_SECONDS = 7 * 24 * 3600L;

    @Resource
    private KeyPair jwtKeyPair;

    public String createAccessToken(Long userId, String deviceId, String nickName, String icon) {
        return create(userId, deviceId, nickName, icon, TYPE_ACCESS, ACCESS_TTL_SECONDS);
    }

    public String createRefreshToken(Long userId, String deviceId, String nickName, String icon) {
        return create(userId, deviceId, nickName, icon, TYPE_REFRESH, REFRESH_TTL_SECONDS);
    }

    private String create(Long userId, String deviceId, String nickName, String icon, String type, long ttlSeconds) {
        Date now = new Date();
        Date expire = new Date(now.getTime() + ttlSeconds * 1000);
        return JWT.create()
                .setPayload(CLAIM_USER_ID, String.valueOf(userId))
                .setPayload(CLAIM_TYPE, type)
                .setPayload(CLAIM_DEVICE, deviceId)
                .setPayload(CLAIM_NICKNAME, nickName == null ? "" : nickName)
                .setPayload(CLAIM_ICON, icon == null ? "" : icon)
                .setJWTId(IdUtil.fastSimpleUUID())
                .setIssuedAt(now)
                .setExpiresAt(expire)
                .sign(JWTSignerUtil.rs256(jwtKeyPair.getPrivate()));
    }

    /**
     * 解析并校验 token（签名 + 过期）。
     * @return 校验通过返回 Claims，否则返回 null。
     */
    public Claims parse(String token) {
        if (StrUtil.isBlank(token)) {
            return null;
        }
        try {
            JWT jwt = JWT.of(token).setSigner(JWTSignerUtil.rs256(jwtKeyPair.getPublic()));
            if (!jwt.verify()) {
                return null;
            }
            Object expObj = jwt.getPayload("exp");
            if (expObj != null) {
                long exp = expObj instanceof Number
                        ? ((Number) expObj).longValue()
                        : Long.parseLong(expObj.toString());
                if (exp * 1000 < System.currentTimeMillis()) {
                    // 过期
                    return null;
                }
            }
            Claims claims = new Claims();
            claims.setUserId(Long.valueOf(jwt.getPayload(CLAIM_USER_ID).toString()));
            claims.setType((String) jwt.getPayload(CLAIM_TYPE));
            claims.setJti((String) jwt.getPayload(CLAIM_JTI));
            claims.setDeviceId((String) jwt.getPayload(CLAIM_DEVICE));
            claims.setNickName((String) jwt.getPayload(CLAIM_NICKNAME));
            claims.setIcon((String) jwt.getPayload(CLAIM_ICON));
            return claims;
        } catch (Exception e) {
            return null;
        }
    }

    public boolean isAccess(Claims claims) {
        return claims != null && TYPE_ACCESS.equals(claims.getType());
    }

    public boolean isRefresh(Claims claims) {
        return claims != null && TYPE_REFRESH.equals(claims.getType());
    }

    @Data
    public static class Claims {
        private Long userId;
        private String type;
        private String jti;
        private String deviceId;
        private String nickName;
        private String icon;
    }
}
