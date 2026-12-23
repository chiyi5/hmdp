package com.hmdp.mq.event.payload;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/** Agent 工具调用审计事件（M3-07 / M6-09）；落库是事实来源，事件用于异步观测与写审计归档。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AgentAuditEvent {

    private String traceId;
    private Long userId;
    private String sessionId;
    private String tool;
    private String httpMethod;
    private String path;
    private String argsSummary;
    private String resultCode;
    private Integer httpStatus;
    private Integer latencyMs;
    private String actionId;
    private LocalDateTime confirmedAt;
    private Boolean writeOp;
    private Boolean approved;
    private String summary;

    /** 兼容 M3 构造器。 */
    public AgentAuditEvent(String traceId, Long userId, String sessionId, String tool,
                           String httpMethod, String path, String argsSummary,
                           String resultCode, Integer httpStatus, Integer latencyMs, String actionId) {
        this(traceId, userId, sessionId, tool, httpMethod, path, argsSummary,
                resultCode, httpStatus, latencyMs, actionId, null, Boolean.FALSE, null, null);
    }
}
