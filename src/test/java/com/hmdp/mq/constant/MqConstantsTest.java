package com.hmdp.mq.constant;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 与设计文档 3.2 主题规划表逐项对齐。 */
class MqConstantsTest {

    @Test
    void topicsMatchDesign() {
        assertEquals("hmdp-seckill-order", MqConstants.Topics.SECKILL_ORDER);
        assertEquals("hmdp-order-timeout", MqConstants.Topics.ORDER_TIMEOUT);
        assertEquals("hmdp-user-behavior", MqConstants.Topics.USER_BEHAVIOR);
        assertEquals("hmdp-content-change", MqConstants.Topics.CONTENT_CHANGE);
        assertEquals("hmdp-agent-audit", MqConstants.Topics.AGENT_AUDIT);
        assertEquals("%DLQ%hmdp-order-consumer", MqConstants.Topics.dlq("hmdp-order-consumer"));
    }

    @Test
    void consumerGroupsMatchDesign() {
        assertEquals("hmdp-order-consumer", MqConstants.Groups.ORDER);
        assertEquals("hmdp-timeout-consumer", MqConstants.Groups.TIMEOUT);
        assertEquals("hmdp-profile-consumer", MqConstants.Groups.PROFILE);
        assertEquals("hmdp-index-consumer", MqConstants.Groups.INDEX);
        assertEquals("hmdp-audit-consumer", MqConstants.Groups.AUDIT);
        assertEquals(5, MqConstants.Groups.ALL.size());
    }

    @Test
    void tagsFollowUpperSnakeCase() {
        for (String tag : new String[]{
                MqConstants.Tags.CREATE, MqConstants.Tags.CHECK,
                MqConstants.Tags.VIEW, MqConstants.Tags.LIKE, MqConstants.Tags.FAVORITE,
                MqConstants.Tags.CLAIM, MqConstants.Tags.ORDER,
                MqConstants.Tags.SHOP_CHANGED, MqConstants.Tags.BLOG_CHANGED,
                MqConstants.Tags.COMMENT_CHANGED, MqConstants.Tags.TOOL_CALL, MqConstants.Tags.CHAT}) {
            assertTrue(tag.matches("[A-Z_]+"), "Tag 必须是大写下划线：" + tag);
        }
    }
}
