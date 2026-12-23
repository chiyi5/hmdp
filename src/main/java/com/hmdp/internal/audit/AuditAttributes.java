package com.hmdp.internal.audit;

/** 审计拦截器与异常映射之间传递结果码的 request attribute。 */
public final class AuditAttributes {

    public static final String RESULT_CODE = "hmdp.audit.resultCode";
    public static final String ACTION_ID = "hmdp.audit.actionId";

    private AuditAttributes() {
    }
}
