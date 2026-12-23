package com.hmdp.internal.api;

import com.hmdp.internal.auth.DelegationTokenService;
import com.hmdp.internal.auth.InternalPrincipal;
import com.hmdp.internal.auth.RequireScope;
import com.hmdp.internal.dto.ListResult;
import com.hmdp.internal.dto.ProfileResponse;
import com.hmdp.internal.dto.ProfileUpdateRequest;
import com.hmdp.internal.dto.ShopDetail;
import com.hmdp.internal.dto.ShopSummary;
import com.hmdp.internal.dto.VoucherSummary;
import com.hmdp.internal.dto.WriteResult;
import com.hmdp.internal.read.InternalAgentReadService;
import com.hmdp.internal.write.AgentIdempotencyService;
import com.hmdp.internal.write.VoucherClaimService;
import com.hmdp.mq.support.TraceContext;
import com.hmdp.profile.UserPreferenceService;
import com.hmdp.seckill.SeckillResultVO;
import com.hmdp.seckill.SeckillSubmitResult;
import com.hmdp.service.IVoucherOrderService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import javax.annotation.Resource;
import javax.servlet.http.HttpServletRequest;
import javax.validation.Valid;
import java.util.function.Supplier;

/**
 * 内部工具 API（M3-03/04/06）。
 *
 * 所有接口：
 * - 身份只来自委托令牌（InternalAuthFilter），userId 参数只用于一致性校验，不参与查询；
 * - scope 由 @RequireScope + ScopeAuthInterceptor 强制；
 * - 写接口必须带 Idempotency-Key，同一 key 返回同一结果；
 * - 每次调用由 AgentAuditInterceptor 落审计表。
 */
@Slf4j
@RestController
@RequestMapping("/internal/agent")
public class InternalAgentController {

    private static final int MAX_KEYWORD_LENGTH = 50;
    private static final String ACTION_ID_ATTR = "hmdp.audit.actionId";

    @Resource
    private InternalAgentReadService readService;

    @Resource
    private VoucherClaimService voucherClaimService;

    @Resource
    private AgentIdempotencyService idempotencyService;

    @Resource
    private IVoucherOrderService voucherOrderService;

    @Resource
    private IdempotencyKeyResolver idempotencyKeyResolver;

    @Resource
    private UserPreferenceService userPreferenceService;

    @GetMapping("/shops/search")
    @RequireScope(DelegationTokenService.SCOPE_READ)
    public ResponseEntity<InternalApiResponse<ListResult<ShopSummary>>> searchShops(
            @RequestParam(value = "keyword", required = false) String keyword,
            @RequestParam(value = "typeId", required = false) Long typeId,
            @RequestParam(value = "x", required = false) Double x,
            @RequestParam(value = "y", required = false) Double y,
            @RequestParam(value = "maxAvgPrice", required = false) Long maxAvgPrice,
            @RequestParam(value = "sortBy", required = false) String sortBy,
            @RequestParam(value = "page", defaultValue = "1") int page) {
        validateKeyword(keyword);
        validatePage(page);
        if (maxAvgPrice != null && (maxAvgPrice < 0 || maxAvgPrice > 1_000_000)) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, "maxAvgPrice 不合法");
        }
        validateCoordinate(x, -180, 180, "x");
        validateCoordinate(y, -90, 90, "y");
        if ((x == null) != (y == null)) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, "x 与 y 必须同时提供");
        }
        if (sortBy != null && !sortBy.isEmpty()
                && !"score".equalsIgnoreCase(sortBy) && !"price".equalsIgnoreCase(sortBy)) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT,
                    "sortBy 只支持 score 或 price");
        }
        ListResult<ShopSummary> result = readService.searchShops(
                keyword, typeId, x, y, maxAvgPrice, sortBy, page);
        return ok(result);
    }

    @GetMapping("/shops/{id}")
    @RequireScope(DelegationTokenService.SCOPE_READ)
    public ResponseEntity<InternalApiResponse<ShopDetail>> shopDetail(@PathVariable("id") Long id) {
        if (id == null || id <= 0) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, "店铺 ID 不合法");
        }
        return ok(readService.shopDetail(id));
    }

    @GetMapping("/vouchers")
    @RequireScope(DelegationTokenService.SCOPE_READ)
    public ResponseEntity<InternalApiResponse<ListResult<VoucherSummary>>> listVouchers(
            @RequestParam(value = "shopId", required = false) Long shopId,
            @RequestParam(value = "voucherId", required = false) Long voucherId,
            @RequestParam(value = "limit", defaultValue = "5") int limit) {
        if (limit < 1 || limit > 20) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, "limit 必须在 1-20 之间");
        }
        return ok(readService.listVouchers(shopId, voucherId, limit));
    }

    @GetMapping("/orders/result/{requestId}")
    @RequireScope(DelegationTokenService.SCOPE_READ)
    public ResponseEntity<InternalApiResponse<SeckillResultVO>> orderResult(
            @PathVariable("requestId") String requestId,
            HttpServletRequest request) {
        InternalPrincipal principal = requirePrincipal(request);
        return ok(readService.orderResult(requestId, principal.getUserId()));
    }

    @GetMapping("/profile")
    @RequireScope(DelegationTokenService.SCOPE_READ)
    public ResponseEntity<InternalApiResponse<ProfileResponse>> profile(
            @RequestParam(value = "limit", defaultValue = "8") int limit,
            HttpServletRequest request) {
        if (limit < 1 || limit > 20) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, "limit 必须在 1-20 之间");
        }
        InternalPrincipal principal = requirePrincipal(request);
        return ok(readService.profile(principal.getUserId(), limit));
    }

    @PutMapping("/profile")
    @RequireScope(DelegationTokenService.SCOPE_PROFILE)
    public ResponseEntity<InternalApiResponse<?>> updateProfile(
            @Valid @RequestBody ProfileUpdateRequest body,
            @RequestHeader(value = IdempotencyKeyResolver.HEADER, required = false) String idempotencyKey,
            HttpServletRequest request) {
        InternalPrincipal principal = requirePrincipal(request);
        return executeIdempotent("update_preference", principal, idempotencyKey, request, () -> {
            ProfileResponse updated = userPreferenceService.updateExplicit(
                    principal.getUserId(), body.getTags(), body.getEvidence());
            return ResponseEntity.ok(InternalApiResponse.ok(updated, TraceContext.currentTraceId()));
        });
    }

    @PostMapping("/vouchers/{id}/claim")
    @RequireScope(DelegationTokenService.SCOPE_WRITE)
    public ResponseEntity<InternalApiResponse<?>> claim(
            @PathVariable("id") Long voucherId,
            @RequestHeader(value = IdempotencyKeyResolver.HEADER, required = false) String idempotencyKey,
            HttpServletRequest request) {
        if (voucherId == null || voucherId <= 0) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, "券 ID 不合法");
        }
        InternalPrincipal principal = requirePrincipal(request);
        verifyWriteBinding(principal, "claim_voucher", voucherId, idempotencyKey);
        return executeIdempotent("claim_voucher", principal, idempotencyKey, request, () -> {
            WriteResult result = voucherClaimService.claim(principal.getUserId(), voucherId);
            InternalApiResponse<?> body = InternalApiResponse.ok(result, TraceContext.currentTraceId());
            return ResponseEntity.ok(body);
        });
    }

    @PostMapping("/seckill/{id}")
    @RequireScope(DelegationTokenService.SCOPE_WRITE)
    public ResponseEntity<InternalApiResponse<?>> seckill(
            @PathVariable("id") Long voucherId,
            @RequestHeader(value = IdempotencyKeyResolver.HEADER, required = false) String idempotencyKey,
            HttpServletRequest request) {
        if (voucherId == null || voucherId <= 0) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, "券 ID 不合法");
        }
        InternalPrincipal principal = requirePrincipal(request);
        verifyWriteBinding(principal, "seckill_voucher", voucherId, idempotencyKey);
        return executeIdempotent("seckill_voucher", principal, idempotencyKey, request, () -> {
            // 内部调用的限流维度是“用户”，避免本机回环地址把所有用户算成同一个 IP
            SeckillSubmitResult result = voucherOrderService.seckillVoucher(
                    voucherId, "agent-user-" + principal.getUserId(), principal.getUserId());
            return mapSeckill(result);
        });
    }

    /**
     * 校验交易绑定写令牌（Transaction-Bound Token）：
     * 若委托令牌绑定了用户确认的 (actionId, tool, targetId)，则本次调用必须严格匹配，防止越权换工具或换券。
     */
    private void verifyWriteBinding(InternalPrincipal principal, String tool,
                                    Long targetId, String rawIdempotencyKey) {
        if (!principal.isWriteBound()) {
            return;
        }
        if (principal.getBoundTool() != null && !principal.getBoundTool().equals(tool)) {
            throw new InternalApiException(InternalErrorCode.FORBIDDEN,
                    "委托令牌仅授权执行 " + principal.getBoundTool() + "，拒绝调用 " + tool);
        }
        if (principal.getBoundTargetId() != null && !principal.getBoundTargetId().equals(targetId)) {
            throw new InternalApiException(InternalErrorCode.FORBIDDEN,
                    "委托令牌绑定的目标券 ID 与请求不一致");
        }
        if (principal.getBoundActionId() != null) {
            String key = rawIdempotencyKey == null ? "" : rawIdempotencyKey.trim();
            if (!principal.getBoundActionId().equals(key)) {
                throw new InternalApiException(InternalErrorCode.FORBIDDEN,
                        "写请求幂等键与已确认的 actionId 不匹配");
            }
        }
    }

    private ResponseEntity<InternalApiResponse<?>> mapSeckill(SeckillSubmitResult result) {
        if (result.isAccepted()) {
            WriteResult data = WriteResult.seckill(
                    result.getRequestId(), result.getStatus(), result.getStatusText());
            InternalApiResponse<?> body = InternalApiResponse.ok(data, TraceContext.currentTraceId());
            return ResponseEntity.status(202).body(body);
        }
        InternalErrorCode code;
        int status = result.getHttpStatus();
        if (status == 401) {
            code = InternalErrorCode.UNAUTHORIZED;
        } else if (status == 404) {
            code = InternalErrorCode.VOUCHER_NOT_FOUND;
        } else if (status == 429) {
            code = InternalErrorCode.RATE_LIMITED;
        } else if (status == 503) {
            code = InternalErrorCode.SECKILL_QUEUE_FULL;
        } else {
            code = classifyBusinessRejection(result.getMessage());
        }
        InternalApiResponse<?> body = InternalApiResponse.business(
                code.name(), result.getMessage(), null, TraceContext.currentTraceId());
        return ResponseEntity.status(code.getHttpStatus()).body(body);
    }

    private InternalErrorCode classifyBusinessRejection(String message) {
        if (message == null) {
            return InternalErrorCode.BUSINESS_REJECTED;
        }
        if (message.contains("库存不足")) {
            return InternalErrorCode.SECKILL_SOLD_OUT;
        }
        if (message.contains("重复")) {
            return InternalErrorCode.SECKILL_DUPLICATE;
        }
        return InternalErrorCode.BUSINESS_REJECTED;
    }

    /**
     * 幂等包装：先查已有结果 → 抢占执行权 → 执行 → 保存响应。
     * 5xx 视为可重试，释放锁；业务 4xx/200 结果保存，重复调用原样返回。
     */
    private ResponseEntity<InternalApiResponse<?>> executeIdempotent(
            String tool, InternalPrincipal principal, String rawKey, HttpServletRequest request,
            Supplier<ResponseEntity<InternalApiResponse<?>>> action) {
        String key = idempotencyKeyResolver.require(rawKey);
        request.setAttribute(ACTION_ID_ATTR, key);

        java.util.Optional<AgentIdempotencyService.StoredResponse> existing =
                idempotencyService.find(tool, principal.getUserId(), key);
        if (existing.isPresent()) {
            return replay(existing.get());
        }
        if (!idempotencyService.lock(tool, principal.getUserId(), key)) {
            java.util.Optional<AgentIdempotencyService.StoredResponse> raced =
                    idempotencyService.find(tool, principal.getUserId(), key);
            if (raced.isPresent()) {
                return replay(raced.get());
            }
            throw new InternalApiException(InternalErrorCode.ACTION_CONFLICT,
                    "同一幂等键的请求正在处理中");
        }

        try {
            ResponseEntity<InternalApiResponse<?>> response = action.get();
            store(tool, principal.getUserId(), key, response);
            return response;
        } catch (InternalApiException e) {
            if (e.getCode().getHttpStatus() >= 500) {
                idempotencyService.release(tool, principal.getUserId(), key);
            } else {
                store(tool, principal.getUserId(), key, ResponseEntity
                        .status(e.getCode().getHttpStatus())
                        .body(InternalApiResponse.error(e.getCode(), e.getMessage(), null)));
            }
            throw e;
        } catch (RuntimeException e) {
            idempotencyService.release(tool, principal.getUserId(), key);
            throw e;
        }
    }

    private void store(String tool, Long userId, String key,
                       ResponseEntity<InternalApiResponse<?>> response) {
        InternalApiResponse<?> body = response.getBody();
        AgentIdempotencyService.StoredResponse stored = new AgentIdempotencyService.StoredResponse(
                response.getStatusCodeValue(),
                body == null ? InternalErrorCode.INTERNAL_ERROR.name() : body.getCode(),
                body == null ? "empty response" : body.getMessage(),
                body == null ? null : body.getData());
        idempotencyService.complete(tool, userId, key, stored);
    }

    private ResponseEntity<InternalApiResponse<?>> replay(AgentIdempotencyService.StoredResponse stored) {
        InternalApiResponse<?> body = new InternalApiResponse<>(
                stored.getCode(), stored.getMessage(), stored.getData(), TraceContext.currentTraceId());
        return ResponseEntity.status(stored.getHttpStatus()).body(body);
    }

    private InternalPrincipal requirePrincipal(HttpServletRequest request) {
        InternalPrincipal principal = InternalPrincipal.from(request);
        if (principal == null) {
            throw new InternalApiException(InternalErrorCode.UNAUTHORIZED, "缺少内部身份");
        }
        return principal;
    }

    private ResponseEntity<InternalApiResponse<ListResult<ShopSummary>>> ok(ListResult<ShopSummary> data) {
        return ResponseEntity.ok(InternalApiResponse.ok(data, TraceContext.currentTraceId()));
    }

    private <T> ResponseEntity<InternalApiResponse<T>> ok(T data) {
        return ResponseEntity.ok(InternalApiResponse.ok(data, TraceContext.currentTraceId()));
    }

    private void validateKeyword(String keyword) {
        if (keyword != null && keyword.length() > MAX_KEYWORD_LENGTH) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT,
                    "keyword 最长 " + MAX_KEYWORD_LENGTH + " 个字符");
        }
    }

    private void validatePage(int page) {
        if (page < 1 || page > 1000) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, "page 必须在 1-1000 之间");
        }
    }

    private void validateCoordinate(Double value, double min, double max, String name) {
        if (value != null && (value < min || value > max)) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, name + " 超出合法范围");
        }
    }
}
