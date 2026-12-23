package com.hmdp.internal.auth;

import cn.hutool.jwt.JWT;
import cn.hutool.jwt.signers.JWTSignerUtil;
import com.hmdp.mq.event.Ulid;
import lombok.Getter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.security.KeyPair;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 委托令牌服务（M3-01）。
 *
 * claims：iss=hmdp-java、aud=hmdp-agent-tools、sub=userId、sid、scope、jti、5 分钟。
 * 与用户 access token 使用独立密钥；用户令牌校验器无法用它，反之亦然。
 */
@Service
public class DelegationTokenService {

    public static final String SCOPE_READ = DelegationTokenCodec.SCOPE_READ;
    public static final String SCOPE_WRITE = DelegationTokenCodec.SCOPE_WRITE;
    public static final String SCOPE_PROFILE = DelegationTokenCodec.SCOPE_PROFILE;
    public static final String SCOPE_RAG = DelegationTokenCodec.SCOPE_RAG;
    public static final Set<String> ALLOWED_SCOPES = DelegationTokenCodec.ALLOWED_SCOPES;

    private static final String CLAIM_SCOPE = "scope";
    private static final String CLAIM_SID = "sid";
    private static final String CLAIM_TYP = "typ";
    private static final String TYPE_DELEGATION = "delegation";

    @Resource(name = "agentDelegationKeyPair")
    private KeyPair keyPair;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Value("${hmdp.agent.delegation.issuer:hmdp-java}")
    private String issuer;

    @Value("${hmdp.agent.delegation.audience:hmdp-agent-tools}")
    private String audience;

    @Value("${hmdp.agent.delegation.ttl-seconds:300}")
    private long ttlSeconds;

    @Value("${hmdp.agent.delegation.blacklist-prefix:agent:delegation:blacklist:}")
    private String blacklistPrefix;

    /** 签发委托令牌；调用方传入可用 scope，服务端再与白名单求交集。 */
    public IssuedToken issue(Long userId, String sessionId, Collection<String> scopes) {
        return issueWriteBound(userId, sessionId, scopes, null, null, null);
    }

    /**
     * 签发交易绑定写令牌（Transaction-Bound Delegation Token）：
     * 在 resume 阶段将用户人工确认的 (actionId, tool, targetId) 写入 RSA 签名声明，
     * 密码学层面阻止被间接提示注入劫持的 Agent 换工具、换券或伪造第二个幂等键。
     */
    public IssuedToken issueWriteBound(Long userId, String sessionId, Collection<String> scopes,
                                       String boundActionId, String boundTool, Long boundTargetId) {
        if (userId == null) {
            throw new IllegalArgumentException("userId 不能为空");
        }
        List<String> granted = DelegationTokenCodec.normalizeScopes(scopes);
        Instant now = Instant.now();
        String jti = Ulid.next();
        String token = DelegationTokenCodec.createToken(
                keyPair, issuer, audience, ttlSeconds, userId, sessionId, granted, jti,
                boundActionId, boundTool, boundTargetId);
        return new IssuedToken(token, jti, userId, sessionId, granted, now.plusSeconds(ttlSeconds));
    }

    /** 校验签名、iss、aud、exp、typ 与 jti 黑名单。 */
    public DelegationTokenClaims verify(String token) {
        if (token == null || token.trim().isEmpty()) {
            throw new DelegationTokenException(DelegationTokenException.Reason.MISSING, "缺少委托令牌");
        }
        JWT jwt;
        try {
            jwt = JWT.of(token.trim());
        } catch (Exception e) {
            throw new DelegationTokenException(DelegationTokenException.Reason.MALFORMED, "委托令牌格式错误", e);
        }
        try {
            jwt.setSigner(JWTSignerUtil.rs256(keyPair.getPublic()));
            if (!jwt.verify()) {
                throw new DelegationTokenException(
                        DelegationTokenException.Reason.INVALID_SIGNATURE, "委托令牌签名无效");
            }
        } catch (DelegationTokenException e) {
            throw e;
        } catch (Exception e) {
            throw new DelegationTokenException(
                    DelegationTokenException.Reason.MALFORMED, "委托令牌解析失败", e);
        }

        if (!issuer.equals(asString(jwt.getPayload("iss")))) {
            throw new DelegationTokenException(
                    DelegationTokenException.Reason.WRONG_ISSUER, "委托令牌签发方不匹配");
        }
        if (!TYPE_DELEGATION.equals(asString(jwt.getPayload(CLAIM_TYP)))) {
            throw new DelegationTokenException(
                    DelegationTokenException.Reason.WRONG_AUDIENCE, "该令牌不是委托令牌");
        }
        if (!audienceMatches(jwt.getPayload("aud"))) {
            throw new DelegationTokenException(
                    DelegationTokenException.Reason.WRONG_AUDIENCE, "委托令牌受众不匹配");
        }

        long exp = asMillis(jwt.getPayload("exp"));
        if (exp <= 0 || exp < System.currentTimeMillis()) {
            throw new DelegationTokenException(DelegationTokenException.Reason.EXPIRED, "委托令牌已过期");
        }
        String sub = asString(jwt.getPayload("sub"));
        if (sub == null || sub.isEmpty()) {
            throw new DelegationTokenException(
                    DelegationTokenException.Reason.MISSING_SUBJECT, "委托令牌缺少 sub");
        }
        Long userId;
        try {
            userId = Long.valueOf(sub);
        } catch (NumberFormatException e) {
            throw new DelegationTokenException(
                    DelegationTokenException.Reason.MISSING_SUBJECT, "委托令牌 sub 不是合法用户 ID", e);
        }
        String jti = asString(jwt.getPayload("jti"));
        if (jti != null && isRevoked(jti)) {
            throw new DelegationTokenException(
                    DelegationTokenException.Reason.REVOKED, "委托令牌已撤销");
        }
        List<String> scopes = asStringList(jwt.getPayload(CLAIM_SCOPE));
        String sid = asString(jwt.getPayload(CLAIM_SID));
        String boundAct = asNonBlank(jwt.getPayload(DelegationTokenCodec.CLAIM_ACT));
        String boundTool = asNonBlank(jwt.getPayload(DelegationTokenCodec.CLAIM_WTOOL));
        Long boundTarget = asPositiveLong(jwt.getPayload(DelegationTokenCodec.CLAIM_WTGT));
        return new DelegationTokenClaims(userId, sid, scopes, jti, Instant.ofEpochMilli(exp),
                boundAct, boundTool, boundTarget);
    }

    /** 会话结束时撤销委托令牌；TTL 覆盖剩余有效期即可。 */
    public void revoke(String jti, Instant expiresAt) {
        if (jti == null || jti.isEmpty()) {
            return;
        }
        long ttl = expiresAt == null ? ttlSeconds
                : Math.max(1, expiresAt.toEpochMilli() - System.currentTimeMillis()) / 1000;
        try {
            stringRedisTemplate.opsForValue().set(blacklistPrefix + jti, "1", ttl, java.util.concurrent.TimeUnit.SECONDS);
        } catch (RuntimeException e) {
            throw new DelegationTokenException(DelegationTokenException.Reason.STORAGE_UNAVAILABLE,
                    "写入委托令牌黑名单失败", e);
        }
    }

    private boolean isRevoked(String jti) {
        try {
            return Boolean.TRUE.equals(stringRedisTemplate.hasKey(blacklistPrefix + jti));
        } catch (RuntimeException e) {
            throw new DelegationTokenException(DelegationTokenException.Reason.STORAGE_UNAVAILABLE,
                    "读取委托令牌黑名单失败", e);
        }
    }

    private boolean audienceMatches(Object aud) {
        if (aud == null) {
            return false;
        }
        if (aud instanceof CharSequence) {
            return audience.contentEquals((CharSequence) aud);
        }
        for (String item : asStringList(aud)) {
            if (audience.equals(item)) {
                return true;
            }
        }
        return false;
    }

    private String asString(Object value) {
        return value == null ? null : value.toString();
    }

    private String asNonBlank(Object value) {
        if (value == null) {
            return null;
        }
        String text = value.toString().trim();
        return text.isEmpty() ? null : text;
    }

    private Long asPositiveLong(Object value) {
        if (value == null) {
            return null;
        }
        try {
            long parsed = value instanceof Number
                    ? ((Number) value).longValue() : Long.parseLong(value.toString().trim());
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private long asMillis(Object value) {
        if (value == null) {
            return 0;
        }
        try {
            long seconds = value instanceof Number
                    ? ((Number) value).longValue() : Long.parseLong(value.toString());
            return seconds * 1000;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private List<String> asStringList(Object value) {
        List<String> result = new ArrayList<>();
        if (value == null) {
            return result;
        }
        if (value instanceof CharSequence) {
            result.add(value.toString());
            return result;
        }
        if (value instanceof Collection) {
            for (Object item : (Collection<?>) value) {
                if (item != null) {
                    result.add(item.toString());
                }
            }
            return result;
        }
        if (value instanceof Object[]) {
            for (Object item : (Object[]) value) {
                if (item != null) {
                    result.add(item.toString());
                }
            }
            return result;
        }
        // hutool 的 JSONArray 实现了 Collection；兜底按逗号拆分
        String text = value.toString().replace("[", "").replace("]", "").replace("\"", "");
        if (!text.trim().isEmpty()) {
            for (String item : text.split(",")) {
                if (!item.trim().isEmpty()) {
                    result.add(item.trim());
                }
            }
        }
        return result;
    }

    /** 签发结果；BFF 传给 Python 后仍可用 jti 撤销。 */
    @Getter
    public static class IssuedToken {
        private final String token;
        private final String jti;
        private final Long userId;
        private final String sessionId;
        private final List<String> scopes;
        private final Instant expiresAt;

        public IssuedToken(String token, String jti, Long userId, String sessionId,
                           List<String> scopes, Instant expiresAt) {
            this.token = token;
            this.jti = jti;
            this.userId = userId;
            this.sessionId = sessionId;
            this.scopes = new HashSet<>(scopes).isEmpty()
                    ? Collections.singletonList(SCOPE_READ) : new ArrayList<>(new LinkedHashSet<>(scopes));
            this.expiresAt = expiresAt;
        }
    }
}
