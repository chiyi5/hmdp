package com.hmdp.internal.api;

import com.hmdp.internal.auth.DelegationTokenService;
import com.hmdp.internal.auth.InternalPrincipal;
import com.hmdp.internal.dto.ListResult;
import com.hmdp.internal.dto.ShopSummary;
import com.hmdp.internal.read.InternalAgentReadService;
import com.hmdp.internal.write.AgentIdempotencyService;
import com.hmdp.internal.write.VoucherClaimService;
import com.hmdp.service.IVoucherOrderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Collections;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class InternalAgentControllerContractTest {

    @Mock
    private InternalAgentReadService readService;
    @Mock
    private VoucherClaimService claimService;
    @Mock
    private AgentIdempotencyService idempotencyService;
    @Mock
    private IVoucherOrderService voucherOrderService;

    @InjectMocks
    private InternalAgentController controller;

    private MockMvc mvc;
    private final InternalPrincipal principal = new InternalPrincipal(1L, "s-1",
            Collections.singletonList(DelegationTokenService.SCOPE_WRITE), "jti-1");

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(controller, "idempotencyKeyResolver", new IdempotencyKeyResolver());
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new InternalApiExceptionAdvice(), new InternalCodeHeaderAdvice())
                .build();
    }

    @Test
    void searchReturnsStableEnvelopeAndCodeHeader() throws Exception {
        ShopSummary summary = new ShopSummary();
        summary.setShopId(12L);
        summary.setName("蜀香园");
        when(readService.searchShops(any(), any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(ListResult.of(Collections.singletonList(summary), 1));

        mvc.perform(get("/internal/agent/shops/search")
                        .requestAttr(InternalPrincipal.ATTR, principal))
                .andExpect(status().isOk())
                .andExpect(header().string(InternalCodeHeaderAdvice.HEADER, "OK"))
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.items[0].shopId").value(12))
                .andExpect(jsonPath("$.data.total").value(1));
    }

    @Test
    void invalidPageReturns400WithDocumentedCode() throws Exception {
        mvc.perform(get("/internal/agent/shops/search")
                        .param("page", "0")
                        .requestAttr(InternalPrincipal.ATTR, principal))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
    }

    @Test
    void missingOrderReturns404() throws Exception {
        when(readService.orderResult(eq("r-404"), anyLong()))
                .thenThrow(new InternalApiException(InternalErrorCode.ORDER_NOT_FOUND, "未找到该秒杀请求"));

        mvc.perform(get("/internal/agent/orders/result/r-404")
                        .requestAttr(InternalPrincipal.ATTR, principal))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"));
    }

    @Test
    void writeWithoutIdempotencyKeyReturns400() throws Exception {
        mvc.perform(post("/internal/agent/vouchers/10/claim")
                        .requestAttr(InternalPrincipal.ATTR, principal))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"));
    }

    @Test
    void idempotentReplayReturnsSameStatusAndCode() throws Exception {
        when(idempotencyService.find(eq("claim_voucher"), eq(1L), eq("act-123456")))
                .thenReturn(java.util.Optional.of(new AgentIdempotencyService.StoredResponse(
                        200, "OK", "success", Collections.singletonMap("voucherId", 10))));

        mvc.perform(post("/internal/agent/vouchers/10/claim")
                        .header(IdempotencyKeyResolver.HEADER, "act-123456")
                        .requestAttr(InternalPrincipal.ATTR, principal))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.voucherId").value(10));
    }

    @Test
    void writeBoundPrincipalRejectsMismatchedToolVoucherOrActionId() throws Exception {
        InternalPrincipal bound = new InternalPrincipal(
                1L, "s-1",
                Collections.singletonList(DelegationTokenService.SCOPE_WRITE),
                "jti-bound", "act-10", "claim_voucher", 10L);

        // 1) 试图换券（确认的是 10 号券，却去领 99 号券）-> 403 FORBIDDEN
        mvc.perform(post("/internal/agent/vouchers/99/claim")
                        .header(IdempotencyKeyResolver.HEADER, "act-10")
                        .requestAttr(InternalPrincipal.ATTR, bound))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // 2) 试图换工具（确认的是普通领券，却去调秒杀接口）-> 403 FORBIDDEN
        mvc.perform(post("/internal/agent/seckill/10")
                        .header(IdempotencyKeyResolver.HEADER, "act-10")
                        .requestAttr(InternalPrincipal.ATTR, bound))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        // 3) 试图换幂等键绕过单次执行 -> 403 FORBIDDEN
        mvc.perform(post("/internal/agent/vouchers/10/claim")
                        .header(IdempotencyKeyResolver.HEADER, "act-forged")
                        .requestAttr(InternalPrincipal.ATTR, bound))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }
}
