package com.hmdp.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;

/**
 * 待确认写操作注册与一次性核销（M6-07）。
 *
 * 不变量：
 * 1. actionId 绑定 userId + sessionId，跨用户/跨会话一律 403；
 * 2. TTL 默认 120 秒，过期后一律 410 ACTION_EXPIRED；
 * 3. 单次有效：消费时通过 SETNX agent:confirm:used:{actionId} 抢占，重复确认一律 409 ACTION_CONFLICT；
 * 4. Redis 不可用时 fail-closed（503），绝不放行未校验的写操作恢复。
 */
@Slf4j
@Service
public class PendingActionService {

    private static final String PENDING_PREFIX = "agent:confirm:";
    private static final String USED_PREFIX = "agent:confirm:used:";
    private static final long USED_TTL_HOURS = 24L;

    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private ObjectMapper objectMapper;

    @Value("${agent.confirm-ttl-seconds:120}")
    private long defaultTtlSeconds = 120L;

    public void register(String actionId, Long userId, String sessionId,
                         String tool, String summary, Integer expiresInSeconds) {
        register(actionId, userId, sessionId, tool, null, summary, expiresInSeconds);
    }

    public void register(String actionId, Long userId, String sessionId,
                         String tool, Long targetId, String summary, Integer expiresInSeconds) {
        if (actionId == null || actionId.trim().isEmpty() || userId == null || sessionId == null) {
            return;
        }
        long ttl = expiresInSeconds != null && expiresInSeconds > 0
                ? Math.min(expiresInSeconds, 300) : defaultTtlSeconds;
        PendingAction action = new PendingAction(
                actionId.trim(), userId, sessionId, tool, targetId, summary, LocalDateTime.now());
        try {
            String json = objectMapper.writeValueAsString(action);
            stringRedisTemplate.opsForValue().set(PENDING_PREFIX + action.getActionId(), json, ttl, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.error("注册待确认操作失败 actionId={} userId={}", actionId, userId, e);
            throw new AgentUnavailableException("写操作确认态存储不可用，请稍后重试");
        }
    }

    /**
     * 校验归属并一次性消费 actionId；返回原待确认记录（附带 confirmedAt）。
     */
    public PendingAction consume(String rawActionId, Long userId, String sessionId) {
        if (rawActionId == null || rawActionId.trim().isEmpty()) {
            throw new IllegalArgumentException("actionId 不能为空");
        }
        String actionId = rawActionId.trim();
        String pendingKey = PENDING_PREFIX + actionId;
        String usedKey = USED_PREFIX + actionId;
        try {
            Boolean alreadyUsed = stringRedisTemplate.hasKey(usedKey);
            if (Boolean.TRUE.equals(alreadyUsed)) {
                throw AgentActionException.conflict();
            }
            String json = stringRedisTemplate.opsForValue().get(pendingKey);
            if (json == null || json.isEmpty()) {
                throw AgentActionException.expired();
            }
            PendingAction action = objectMapper.readValue(json, PendingAction.class);
            if (!userId.equals(action.getUserId()) || !sessionId.equals(action.getSessionId())) {
                throw AgentActionException.forbidden();
            }
            Boolean claimed = stringRedisTemplate.opsForValue()
                    .setIfAbsent(usedKey, userId + ":" + sessionId, USED_TTL_HOURS, TimeUnit.HOURS);
            if (!Boolean.TRUE.equals(claimed)) {
                throw AgentActionException.conflict();
            }
            stringRedisTemplate.delete(pendingKey);
            return action;
        } catch (AgentActionException e) {
            throw e;
        } catch (Exception e) {
            log.error("校验待确认操作失败（fail-closed）actionId={} userId={}", actionId, userId, e);
            throw new AgentUnavailableException("确认态存储不可用，已拒绝执行写操作");
        }
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PendingAction {
        private String actionId;
        private Long userId;
        private String sessionId;
        private String tool;
        private Long targetId;
        private String summary;
        private LocalDateTime createdAt;

        public PendingAction(String actionId, Long userId, String sessionId,
                             String tool, String summary, LocalDateTime createdAt) {
            this(actionId, userId, sessionId, tool, null, summary, createdAt);
        }
    }
}
