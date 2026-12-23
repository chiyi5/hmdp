package com.hmdp.mq.constant;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * MQ 命名规范与常量（与设计文档 3.1 / 3.2 保持一致）。
 *
 * Topic  : hmdp-<领域>-<用途>
 * Tag    : 大写下划线，表示事件动作
 * Group  : hmdp-<领域>-consumer
 * Key    : 能唯一定位业务实体
 */
public final class MqConstants {

    private MqConstants() {
    }

    /** 主题 */
    public static final class Topics {
        public static final String SECKILL_ORDER = "hmdp-seckill-order";
        public static final String ORDER_TIMEOUT = "hmdp-order-timeout";
        public static final String USER_BEHAVIOR = "hmdp-user-behavior";
        public static final String CONTENT_CHANGE = "hmdp-content-change";
        public static final String AGENT_AUDIT = "hmdp-agent-audit";

        private Topics() {
        }

        public static String dlq(String consumerGroup) {
            return "%DLQ%" + consumerGroup;
        }
    }

    /** 事件动作 */
    public static final class Tags {
        public static final String CREATE = "CREATE";
        public static final String CHECK = "CHECK";

        public static final String VIEW = "VIEW";
        public static final String LIKE = "LIKE";
        public static final String FAVORITE = "FAVORITE";
        public static final String CLAIM = "CLAIM";
        public static final String ORDER = "ORDER";

        public static final String SHOP_CHANGED = "SHOP_CHANGED";
        public static final String BLOG_CHANGED = "BLOG_CHANGED";
        public static final String COMMENT_CHANGED = "COMMENT_CHANGED";

        public static final String TOOL_CALL = "TOOL_CALL";
        public static final String CHAT = "CHAT";

        private Tags() {
        }
    }

    /** 消费组 */
    public static final class Groups {
        public static final String ORDER = "hmdp-order-consumer";
        public static final String TIMEOUT = "hmdp-timeout-consumer";
        public static final String PROFILE = "hmdp-profile-consumer";
        public static final String INDEX = "hmdp-index-consumer";
        public static final String AUDIT = "hmdp-audit-consumer";

        public static final List<String> ALL = Collections.unmodifiableList(Arrays.asList(
                ORDER, TIMEOUT, PROFILE, INDEX, AUDIT));

        private Groups() {
        }
    }

    /** 消息用户属性 / 日志字段 */
    public static final class Headers {
        public static final String TRACE_ID = "traceId";
        public static final String EVENT_ID = "eventId";
        public static final String EVENT_TYPE = "eventType";
        public static final String EVENT_VERSION = "version";

        private Headers() {
        }
    }

    /** 超过该次数进入死信（与设计文档 3.3.5 一致） */
    public static final int MAX_RECONSUME_TIMES = 16;

    /** 死信主题前缀 */
    public static final String DLQ_PREFIX = "%DLQ%";
}
