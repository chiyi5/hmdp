package com.hmdp.internal.audit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ToolNameResolverTest {

    private final ToolNameResolver resolver = new ToolNameResolver();

    @Test
    void mapsPathsToStableToolNames() {
        assertEquals("search_shops", resolver.resolve("/internal/agent/shops/search", "GET"));
        assertEquals("get_shop_detail", resolver.resolve("/internal/agent/shops/12", "GET"));
        assertEquals("list_vouchers", resolver.resolve("/internal/agent/vouchers", "GET"));
        assertEquals("claim_voucher", resolver.resolve("/internal/agent/vouchers/9/claim", "POST"));
        assertEquals("seckill_voucher", resolver.resolve("/internal/agent/seckill/9", "POST"));
        assertEquals("get_order_result", resolver.resolve("/internal/agent/orders/result/r-1", "GET"));
        assertEquals("get_profile", resolver.resolve("/internal/agent/profile", "GET"));
        assertEquals("update_preference", resolver.resolve("/internal/agent/profile", "PUT"));
        assertEquals("unknown", resolver.resolve("/internal/agent/unknown", "GET"));
    }
}
