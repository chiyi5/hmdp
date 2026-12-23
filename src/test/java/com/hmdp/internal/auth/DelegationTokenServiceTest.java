package com.hmdp.internal.auth;

import com.hmdp.utils.JwtUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DelegationTokenServiceTest {

    private DelegationTokenService service;
    private StringRedisTemplate redis;

    @BeforeEach
    void setUp() throws Exception {
        redis = mock(StringRedisTemplate.class);
        when(redis.hasKey(anyString())).thenReturn(false);
        service = newService(generateKeyPair(), "hmdp-java", "hmdp-agent-tools", 300L);
    }

    @Test
    void issuedTokenCarriesUserSessionAndScopes() {
        DelegationTokenService.IssuedToken issued = service.issue(1024L, "s-1",
                Arrays.asList(DelegationTokenService.SCOPE_READ, DelegationTokenService.SCOPE_WRITE));

        DelegationTokenClaims claims = service.verify(issued.getToken());
        assertEquals(1024L, claims.getUserId());
        assertEquals("s-1", claims.getSessionId());
        assertTrue(claims.getScopes().contains(DelegationTokenService.SCOPE_READ));
        assertTrue(claims.getScopes().contains(DelegationTokenService.SCOPE_WRITE));
        assertNotNull(claims.getJti());
        assertTrue(claims.getExpiresAt().toEpochMilli() > System.currentTimeMillis());
    }

    @Test
    void expiredTokenIsRejected() throws Exception {
        DelegationTokenService shortLived = newService(generateKeyPair(), "hmdp-java", "hmdp-agent-tools", -1L);
        String token = shortLived.issue(1L, "s", Arrays.asList(DelegationTokenService.SCOPE_READ)).getToken();

        DelegationTokenException error = assertThrows(DelegationTokenException.class,
                () -> shortLived.verify(token));
        assertEquals(DelegationTokenException.Reason.EXPIRED, error.getReason());
    }

    @Test
    void wrongAudienceOrIssuerIsRejected() throws Exception {
        KeyPair pair = generateKeyPair();
        DelegationTokenService wrongAud = newService(pair, "hmdp-java", "someone-else", 300L);
        String audToken = wrongAud.issue(1L, "s", Arrays.asList(DelegationTokenService.SCOPE_READ)).getToken();
        DelegationTokenService sameKeyRightAud = newService(pair, "hmdp-java", "hmdp-agent-tools", 300L);
        assertEquals(DelegationTokenException.Reason.WRONG_AUDIENCE,
                assertThrows(DelegationTokenException.class, () -> sameKeyRightAud.verify(audToken)).getReason());

        DelegationTokenService wrongIss = newService(pair, "other-issuer", "hmdp-agent-tools", 300L);
        String issToken = wrongIss.issue(1L, "s", Arrays.asList(DelegationTokenService.SCOPE_READ)).getToken();
        assertEquals(DelegationTokenException.Reason.WRONG_ISSUER,
                assertThrows(DelegationTokenException.class, () -> sameKeyRightAud.verify(issToken)).getReason());
    }

    @Test
    void tamperedSignatureIsRejected() {
        String token = service.issue(1L, "s", Arrays.asList(DelegationTokenService.SCOPE_READ)).getToken();
        String tampered = token.substring(0, token.length() - 2) + (token.endsWith("aa") ? "bb" : "aa");

        DelegationTokenException error = assertThrows(DelegationTokenException.class,
                () -> service.verify(tampered));
        assertEquals(DelegationTokenException.Reason.INVALID_SIGNATURE, error.getReason());
    }

    @Test
    void revokedJtiIsRejected() {
        when(redis.hasKey(anyString())).thenReturn(true);
        String token = service.issue(7L, "s", Arrays.asList(DelegationTokenService.SCOPE_READ)).getToken();

        DelegationTokenException error = assertThrows(DelegationTokenException.class,
                () -> service.verify(token));
        assertEquals(DelegationTokenException.Reason.REVOKED, error.getReason());
    }

    @Test
    void cannotBeUsedAsUserAccessToken() throws Exception {
        String token = service.issue(1L, "s", Arrays.asList(DelegationTokenService.SCOPE_READ)).getToken();

        JwtUtil userJwt = new JwtUtil();
        ReflectionTestUtils.setField(userJwt, "jwtKeyPair", generateKeyPair());
        assertNull(userJwt.parse(token));
    }

    @Test
    void writeBoundTokenCarriesAndVerifiesActionToolAndTargetClaims() {
        DelegationTokenService.IssuedToken issued = service.issueWriteBound(
                1024L, "s-1",
                Arrays.asList(DelegationTokenService.SCOPE_READ, DelegationTokenService.SCOPE_WRITE),
                "act-abc123", "claim_voucher", 10L);

        DelegationTokenClaims claims = service.verify(issued.getToken());
        assertEquals("act-abc123", claims.getBoundActionId());
        assertEquals("claim_voucher", claims.getBoundTool());
        assertEquals(10L, claims.getBoundTargetId());
    }

    private DelegationTokenService newService(KeyPair keyPair, String issuer, String audience, long ttl)
            throws Exception {
        DelegationTokenService instance = new DelegationTokenService();
        ReflectionTestUtils.setField(instance, "keyPair", keyPair);
        ReflectionTestUtils.setField(instance, "issuer", issuer);
        ReflectionTestUtils.setField(instance, "audience", audience);
        ReflectionTestUtils.setField(instance, "ttlSeconds", ttl);
        ReflectionTestUtils.setField(instance, "blacklistPrefix", "agent:test:blacklist:");
        ReflectionTestUtils.setField(instance, "stringRedisTemplate", redis);
        return instance;
    }

    private KeyPair generateKeyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }
}
