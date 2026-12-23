package com.hmdp.internal.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScopeAuthInterceptorTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ScopeAuthInterceptor interceptor = new ScopeAuthInterceptor(objectMapper);

    static class DemoController {
        @RequireScope(DelegationTokenService.SCOPE_WRITE)
        public void write() {
        }

        public void unannotated() {
        }
    }

    @Test
    void allowsWhenScopePresent() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        InternalPrincipal principal = new InternalPrincipal(1L, "s",
                Collections.singletonList(DelegationTokenService.SCOPE_WRITE), "jti");
        principal.store(request);
        HandlerMethod handler = handler("write");

        assertTrue(interceptor.preHandle(request, new MockHttpServletResponse(), handler));
    }

    @Test
    void rejectsWhenScopeMissing() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        InternalPrincipal principal = new InternalPrincipal(1L, "s",
                Collections.singletonList(DelegationTokenService.SCOPE_READ), "jti");
        principal.store(request);
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(interceptor.preHandle(request, response, handler("write")));
        assertEquals(403, response.getStatus());
        JsonNode body = objectMapper.readTree(response.getContentAsString());
        assertEquals("TOOL_UNAUTHORIZED", body.get("code").asText());
        assertEquals("SCOPE_INSUFFICIENT", response.getHeader("X-Internal-Deny"));
    }

    @Test
    void rejectsUnannotatedHandlerFailClosed() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        InternalPrincipal principal = new InternalPrincipal(1L, "s",
                Collections.singletonList(DelegationTokenService.SCOPE_READ), "jti");
        principal.store(request);
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(interceptor.preHandle(request, response, handler("unannotated")));
        assertEquals("SCOPE_MISSING", response.getHeader("X-Internal-Deny"));
    }

    private HandlerMethod handler(String name) throws NoSuchMethodException {
        return new HandlerMethod(new DemoController(), DemoController.class.getMethod(name));
    }
}
