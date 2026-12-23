package com.hmdp.mq.event;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UlidTest {

    @Test
    void generatesUniqueTimeOrderedIds() {
        Set<String> ids = new HashSet<>();
        String previous = Ulid.next();
        for (int i = 0; i < 10000; i++) {
            String current = Ulid.next();
            assertTrue(current.length() == 26, "ULID 长度必须是 26：" + current);
            assertTrue(current.matches("[0-9A-HJKMNP-TV-Z]{26}"), "非法字符：" + current);
            assertTrue(current.compareTo(previous) >= 0, "同一毫秒内应保持递增");
            ids.add(current);
            previous = current;
        }
        assertEquals(10000, ids.size(), "10000 次生成不应重复");
    }

    @Test
    void encodesCurrentTimestamp() {
        long before = System.currentTimeMillis();
        String ulid = Ulid.next();
        long after = System.currentTimeMillis();
        long parsed = Ulid.timestamp(ulid);
        assertTrue(parsed >= before - 1 && parsed <= after + 1,
                "解析时间戳应在生成窗口内：" + parsed);
    }

    @Test
    void differentMillisecondsProduceDifferentPrefixes() throws Exception {
        String first = Ulid.next();
        Thread.sleep(5);
        String second = Ulid.next();
        assertNotEquals(first.substring(0, 10), second.substring(0, 10));
    }
}
