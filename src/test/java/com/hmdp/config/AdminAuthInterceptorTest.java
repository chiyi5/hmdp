package com.hmdp.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdminAuthInterceptorTest {

    private AdminAuthInterceptor interceptorWithToken(String token) {
        AdminAuthInterceptor interceptor = new AdminAuthInterceptor();
        ReflectionTestUtils.setField(interceptor, "adminToken", token);
        return interceptor;
    }

    @Test
    void rejectsWhenTokenNotConfigured() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        boolean allowed = interceptorWithToken("").preHandle(
                new MockHttpServletRequest(), response, new Object());
        assertFalse(allowed);
        assertEquals(403, response.getStatus());
    }

    @Test
    void rejectsWrongToken() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Admin-Token", "wrong");
        MockHttpServletResponse response = new MockHttpServletResponse();
        boolean allowed = interceptorWithToken("secret-token").preHandle(request, response, new Object());
        assertFalse(allowed);
        assertEquals(401, response.getStatus());
    }

    @Test
    void allowsCorrectToken() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Admin-Token", "secret-token");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertTrue(interceptorWithToken("secret-token").preHandle(request, response, new Object()));
    }
}
