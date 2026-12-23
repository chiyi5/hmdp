package com.hmdp.agent.bff;

import lombok.AllArgsConstructor;
import lombok.Data;

/** Python SSE 事件的最小映射：event / data / id。 */
@Data
@AllArgsConstructor
public class AgentStreamEvent {

    private String event;
    private String data;
    private String id;

    public boolean isTerminal() {
        return "done".equals(event) || "error".equals(event);
    }
}
