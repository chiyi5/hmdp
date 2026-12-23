package com.hmdp.internal.audit;

import org.springframework.stereotype.Component;

/** 内部路径到工具名的稳定映射，供审计与后续指标使用。 */
@Component
public class ToolNameResolver {

    public String resolve(String path, String method) {
        if (path == null) {
            return "unknown";
        }
        if (path.startsWith("/internal/agent/shops/search")) {
            return "search_shops";
        }
        if (path.startsWith("/internal/agent/shops/")) {
            return "get_shop_detail";
        }
        if (path.startsWith("/internal/agent/vouchers/") && path.endsWith("/claim")) {
            return "claim_voucher";
        }
        if (path.startsWith("/internal/agent/vouchers")) {
            return "list_vouchers";
        }
        if (path.startsWith("/internal/agent/seckill/")) {
            return "seckill_voucher";
        }
        if (path.startsWith("/internal/agent/orders/result/")) {
            return "get_order_result";
        }
        if (path.startsWith("/internal/agent/profile")) {
            return "PUT".equalsIgnoreCase(method) ? "update_preference" : "get_profile";
        }
        if (path.startsWith("/internal/agent/rag/docs/status")) {
            return "rag_status";
        }
        if (path.startsWith("/internal/agent/rag/docs/")) {
            return "get_rag_doc";
        }
        if (path.startsWith("/internal/agent/rag/docs")) {
            return "list_rag_docs";
        }
        if (path.startsWith("/internal/agent/rag/status")) {
            return "rag_status_list";
        }
        return "unknown";
    }
}
