package com.hmdp.internal.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InternalAuthFilterTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private DelegationTokenService tokenService;
    private InternalAuthFilter filter;

    @BeforeEach
    void setUp() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.hasKey(anyString())).thenReturn(false);

        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();

        tokenService = new DelegationTokenService();
        ReflectionTestUtils.setField(tokenService, "keyPair", pair);
        ReflectionTestUtils.setField(tokenService, "issuer", "hmdp-java");
        ReflectionTestUtils.setField(tokenService, "audience", "hmdp-agent-tools");
        ReflectionTestUtils.setField(tokenService, "ttlSeconds", 300L);
        ReflectionTestUtils.setField(tokenService, "blacklistPrefix", "agent:test:blacklist:");
        ReflectionTestUtils.setField(tokenService, "stringRedisTemplate", redis);

        filter = new InternalAuthFilter(tokenService, objectMapper);
    }

    @Test
    void validTokenStoresPrincipalAndPassesThrough() throws Exception {
        String token = tokenService.issue(1024L, "s-1",
                Arrays.asList(DelegationTokenService.SCOPE_READ)).getToken();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/internal/agent/profile");
        request.addHeader("Authorization", "Bearer " + token);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chained = new AtomicBoolean(false);
        MockFilterChain chain = new MockFilterChain() {
            @Override
            public void doFilter(javax.servlet.ServletRequest req, javax.servlet.ServletResponse res) {
                chained.set(true);
            }
        };

        filter.doFilter(request, response, chain);

        assertTrue(chained.get());
        InternalPrincipal principal = InternalPrincipal.from(request);
        assertNotNull(principal);
        assertEquals(1024L, principal.getUserId());
        assertEquals("s-1", principal.getSessionId());
    }

    @Test
    void missingTokenReturns401() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/internal/agent/profile");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chained = new AtomicBoolean(false);
        MockFilterChain chain = new MockFilterChain() {
            @Override
            public void doFilter(javax.servlet.ServletRequest req, javax.servlet.ServletResponse res) {
                chained.set(true);
            }
        };

        filter.doFilter(request, response, chain);

        assertFalse(chained.get());
        assertEquals(401, response.getStatus());
        JsonNode body = objectMapper.readTree(response.getContentAsString());
        assertEquals("UNAUTHORIZED", body.get("code").asText());
        assertNotNull(body.get("traceId").asText());
        assertNull(InternalPrincipal.from(request));
    }

    @Test
    void userIdMismatchReturns403() throws Exception {
        String token = tokenService.issue(1L, "s", Arrays.asList(DelegationTokenService.SCOPE_READ)).getToken();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/internal/agent/orders/result/r-1");
        request.addHeader("Authorization", "Bearer " + token);
        request.setParameter("userId", "2");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        assertEquals(403, response.getStatus());
        JsonNode body = objectMapper.readTree(response.getContentAsString());
        assertEquals("FORBIDDEN", body.get("code").asText());
        assertEquals("USER_MISMATCH", response.getHeader("X-Internal-Deny"));
    }

    @Test
    void malformedTokenReturns401() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/internal/agent/profile");
        request.addHeader("Authorization", "Bearer not-a-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, new MockFilterChain());

        assertEquals(401, response.getStatus());
    }
}
