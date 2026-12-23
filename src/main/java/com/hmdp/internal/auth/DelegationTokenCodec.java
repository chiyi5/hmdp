package com.hmdp.internal.auth;

import cn.hutool.jwt.JWT;
import cn.hutool.jwt.signers.JWTSignerUtil;

import java.security.KeyPair;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 委托令牌的纯签发逻辑（M3-01）。
 *
 * 与 Spring 解耦，供 DelegationTokenService 与离线工具 DelegationTokenCli 共用，
 * 避免“测试脚本签的令牌和服务端校验的 claims 不一致”。
 */
public final class DelegationTokenCodec {

    public static final String SCOPE_READ = "tools:read";
    public static final String SCOPE_WRITE = "tools:write";
    public static final String SCOPE_PROFILE = "tools:profile";
    /** 服务级 scope：索引任务回写 tb_rag_document，不授予普通用户会话令牌。 */
    public static final String SCOPE_RAG = "rag:sync";
    public static final Set<String> ALLOWED_SCOPES = java.util.Collections.unmodifiableSet(
            new LinkedHashSet<>(java.util.Arrays.asList(
                    SCOPE_READ, SCOPE_WRITE, SCOPE_PROFILE, SCOPE_RAG)));

    private static final String CLAIM_SCOPE = "scope";
    private static final String CLAIM_SID = "sid";
    private static final String CLAIM_TYP = "typ";
    public static final String CLAIM_ACT = "act";
    public static final String CLAIM_WTOOL = "wtool";
    public static final String CLAIM_WTGT = "wtgt";
    private static final String TYPE_DELEGATION = "delegation";

    private DelegationTokenCodec() {
    }

    public static String createToken(KeyPair keyPair, String issuer, String audience, long ttlSeconds,
                                     Long userId, String sessionId, Collection<String> scopes, String jti) {
        return createToken(keyPair, issuer, audience, ttlSeconds, userId, sessionId, scopes, jti, null, null, null);
    }

    public static String createToken(KeyPair keyPair, String issuer, String audience, long ttlSeconds,
                                     Long userId, String sessionId, Collection<String> scopes, String jti,
                                     String boundActionId, String boundTool, Long boundTargetId) {
        if (userId == null) {
            throw new IllegalArgumentException("userId 不能为空");
        }
        Instant now = Instant.now();
        JWT jwt = JWT.create()
                .setPayload("iss", issuer)
                .setPayload("aud", audience)
                .setPayload("sub", String.valueOf(userId))
                .setPayload("sid", sessionId == null ? "" : sessionId)
                .setPayload(CLAIM_SCOPE, normalizeScopes(scopes))
                .setPayload(CLAIM_TYP, TYPE_DELEGATION)
                .setJWTId(jti)
                .setIssuedAt(Date.from(now))
                .setExpiresAt(Date.from(now.plusSeconds(ttlSeconds)));
        if (boundActionId != null && !boundActionId.trim().isEmpty()) {
            jwt.setPayload(CLAIM_ACT, boundActionId.trim());
        }
        if (boundTool != null && !boundTool.trim().isEmpty()) {
            jwt.setPayload(CLAIM_WTOOL, boundTool.trim());
        }
        if (boundTargetId != null && boundTargetId > 0) {
            jwt.setPayload(CLAIM_WTGT, boundTargetId);
        }
        return jwt.sign(JWTSignerUtil.rs256(keyPair.getPrivate()));
    }

    public static List<String> normalizeScopes(Collection<String> scopes) {
        Set<String> result = new LinkedHashSet<>();
        if (scopes != null) {
            for (String scope : scopes) {
                if (scope != null && ALLOWED_SCOPES.contains(scope)) {
                    result.add(scope);
                }
            }
        }
        if (result.isEmpty()) {
            result.add(SCOPE_READ);
        }
        return new ArrayList<>(result);
    }
}
