package com.hmdp.config;

import com.hmdp.agent.AgentActionException;
import com.hmdp.agent.AgentForbiddenException;
import com.hmdp.agent.AgentQuotaExceededException;
import com.hmdp.agent.AgentRateLimitException;
import com.hmdp.dto.Result;
import com.hmdp.seckill.SeckillAccessDeniedException;
import com.hmdp.seckill.SeckillUnauthorizedException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@Slf4j
@RestControllerAdvice
public class WebExceptionAdvice {

    @ExceptionHandler(SeckillUnauthorizedException.class)
    public ResponseEntity<Result> handleUnauthorized(SeckillUnauthorizedException e) {
        return ResponseEntity.status(401).body(Result.fail("请先登录"));
    }

    @ExceptionHandler(SeckillAccessDeniedException.class)
    public ResponseEntity<Result> handleAccessDenied(SeckillAccessDeniedException e) {
        return ResponseEntity.status(403).body(Result.fail("无权查看该请求"));
    }

    @ExceptionHandler(AgentForbiddenException.class)
    public ResponseEntity<Result> handleAgentForbidden(AgentForbiddenException e) {
        log.warn("会话越权 userId={} sessionId={}", e.getUserId(), e.getSessionId());
        return ResponseEntity.status(403).body(Result.fail("无权访问该会话"));
    }

    @ExceptionHandler(AgentRateLimitException.class)
    public ResponseEntity<Result> handleAgentRateLimit(AgentRateLimitException e) {
        return ResponseEntity.status(429)
                .header("X-Error-Code", "RATE_LIMITED")
                .body(Result.fail(e.getMessage()));
    }

    @ExceptionHandler(AgentQuotaExceededException.class)
    public ResponseEntity<Result> handleAgentQuota(AgentQuotaExceededException e) {
        return ResponseEntity.status(429)
                .header("X-Error-Code", e.getCode())
                .body(Result.fail(e.getMessage()));
    }

    @ExceptionHandler(AgentActionException.class)
    public ResponseEntity<Result> handleAgentAction(AgentActionException e) {
        return ResponseEntity.status(e.getHttpStatus())
                .header("X-Error-Code", e.getCode())
                .body(Result.fail(e.getMessage()));
    }

    @ExceptionHandler(com.hmdp.agent.AgentUnavailableException.class)
    public ResponseEntity<Result> handleAgentUnavailable(com.hmdp.agent.AgentUnavailableException e) {
        log.warn("Agent 不可用：{}", e.getMessage());
        return ResponseEntity.status(503).body(Result.fail(e.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Result> handleValidation(MethodArgumentNotValidException e) {
        FieldError error = e.getBindingResult().getFieldError();
        String message = error == null ? "参数不合法" : error.getDefaultMessage();
        return ResponseEntity.badRequest().body(Result.fail(message));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public Result handleIllegalArgument(IllegalArgumentException e) {
        log.warn("参数错误：{}", e.getMessage());
        return Result.fail(e.getMessage());
    }

    @ExceptionHandler(RuntimeException.class)
    public Result handleRuntimeException(RuntimeException e) {
        log.error(e.toString(), e);
        return Result.fail("服务器异常");
    }
}
