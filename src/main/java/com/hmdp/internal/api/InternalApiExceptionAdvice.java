package com.hmdp.internal.api;

import com.hmdp.mq.support.TraceContext;
import com.hmdp.seckill.SeckillAccessDeniedException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import javax.validation.ConstraintViolationException;
import java.util.stream.Collectors;

/**
 * 内部工具 API 异常映射（M3-03 / M5-02）。
 *
 * 作用于所有内部工具控制器，避免 `INVALID_ARGUMENT` 落到全局异常处理变成 500。
 */
@Slf4j
@Order(Ordered.HIGHEST_PRECEDENCE)
@RestControllerAdvice(assignableTypes = {InternalAgentController.class, InternalRagController.class})
public class InternalApiExceptionAdvice {

    @ExceptionHandler(InternalApiException.class)
    public ResponseEntity<InternalApiResponse<Void>> handleApi(InternalApiException e) {
        return build(e.getCode(), e.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<InternalApiResponse<Void>> handleValidation(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .map(this::fieldMessage)
                .collect(Collectors.joining("; "));
        return build(InternalErrorCode.INVALID_ARGUMENT, message.isEmpty() ? "参数校验失败" : message);
    }

    @ExceptionHandler(BindException.class)
    public ResponseEntity<InternalApiResponse<Void>> handleBind(BindException e) {
        String message = e.getFieldErrors().stream()
                .map(this::fieldMessage)
                .collect(Collectors.joining("; "));
        return build(InternalErrorCode.INVALID_ARGUMENT, message.isEmpty() ? "参数校验失败" : message);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<InternalApiResponse<Void>> handleConstraint(ConstraintViolationException e) {
        return build(InternalErrorCode.INVALID_ARGUMENT, e.getMessage());
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<InternalApiResponse<Void>> handleMissingParam(MissingServletRequestParameterException e) {
        return build(InternalErrorCode.INVALID_ARGUMENT, "缺少必需参数：" + e.getParameterName());
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<InternalApiResponse<Void>> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        return build(InternalErrorCode.INVALID_ARGUMENT, "参数类型错误：" + e.getName());
    }

    @ExceptionHandler(SeckillAccessDeniedException.class)
    public ResponseEntity<InternalApiResponse<Void>> handleSeckillDenied(SeckillAccessDeniedException e) {
        return build(InternalErrorCode.FORBIDDEN, "无权访问该订单");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<InternalApiResponse<Void>> handleIllegalArgument(IllegalArgumentException e) {
        return build(InternalErrorCode.INVALID_ARGUMENT, e.getMessage());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<InternalApiResponse<Void>> handleOther(Exception e) {
        log.error("内部工具接口异常 traceId={}", TraceContext.currentTraceId(), e);
        return build(InternalErrorCode.INTERNAL_ERROR, "内部服务异常");
    }

    private String fieldMessage(FieldError error) {
        return error.getField() + ": " + error.getDefaultMessage();
    }

    private ResponseEntity<InternalApiResponse<Void>> build(InternalErrorCode code, String message) {
        return ResponseEntity.status(code.getHttpStatus()).body(
                InternalApiResponse.error(code, message, TraceContext.currentTraceId()));
    }
}
