package com.hmdp.internal.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.util.ContentCachingRequestWrapper;

import javax.servlet.ServletInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuditArgsSummarizerTest {

    private final AuditArgsSummarizer summarizer = new AuditArgsSummarizer();

    public AuditArgsSummarizerTest() {
        ReflectionTestUtils.setField(summarizer, "objectMapper", new ObjectMapper());
    }

    @Test
    void masksSensitiveQueryParams() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/internal/agent/profile");
        request.setQueryString("token=secret-value&keyword=火锅");
        String summary = summarizer.summarize(request);

        assertTrue(summary.contains("token=***"));
        assertTrue(summary.contains("keyword=火锅"));
        assertFalse(summary.contains("secret-value"));
    }

    @Test
    void masksSensitiveBodyFieldsAndTruncates() throws IOException {
        MockHttpServletRequest original = new MockHttpServletRequest("POST", "/internal/agent/vouchers/1/claim");
        original.setContentType("application/json");
        original.setContent("{\"phone\":\"13800000000\",\"userId\":1,\"note\":\"hello\"}".getBytes("UTF-8"));
        ContentCachingRequestWrapper wrapper = new ContentCachingRequestWrapper(original);
        // 模拟控制器读取请求体，触发缓存
        ServletInputStream input = wrapper.getInputStream();
        byte[] buffer = new byte[256];
        while (input.read(buffer) != -1) {
            // drain
        }

        String summary = summarizer.summarize(wrapper);
        assertTrue(summary.contains("\"phone\":\"***\""));
        assertTrue(summary.contains("\"userId\":1"));
        assertFalse(summary.contains("13800000000"));
    }

    @Test
    void capsLength() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/internal/agent/shops/search");
        StringBuilder query = new StringBuilder("keyword=");
        for (int i = 0; i < 600; i++) {
            query.append('a');
        }
        request.setQueryString(query.toString());
        String summary = summarizer.summarize(request);
        // 数据库列是 VARCHAR(512)，多一个字符整条审计都会写入失败
        assertEquals(512, summary.length());
        assertTrue(summary.endsWith("..."));
    }
}
