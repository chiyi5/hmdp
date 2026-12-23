package com.hmdp.agent.bff;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InternalHmacSignerTest {

    @Test
    void signerProducesStableHeaders() {
        Map<String, String> headers = InternalHmacSigner.sign("secret", "POST",
                "/v1/chat/stream", "{\"message\":\"hi\"}");
        assertTrue(headers.get(InternalHmacSigner.HEADER_TIMESTAMP).matches("\\d{10}"));
        assertTrue(headers.get(InternalHmacSigner.HEADER_NONCE).matches("[0-9a-f]{32}"));
        assertEquals(64, headers.get(InternalHmacSigner.HEADER_SIGNATURE).length());
    }

    @Test
    void signatureDependsOnBodyAndNonce() {
        String first = InternalHmacSigner.signature("secret", "POST", "/v1/chat/stream", 100, "n", "a");
        String second = InternalHmacSigner.signature("secret", "POST", "/v1/chat/stream", 100, "n", "b");
        String third = InternalHmacSigner.signature("secret", "POST", "/v1/chat/stream", 100, "m", "a");

        assertNotEquals(first, second);
        assertNotEquals(first, third);
        assertEquals(first, InternalHmacSigner.signature("secret", "POST", "/v1/chat/stream", 100, "n", "a"));
    }

    @Test
    void emptySecretIsRejectedBeforeCallingPython() {
        assertThrows(AgentCallException.class, () -> InternalHmacSigner.sign("", "POST", "/x", "{}"));
    }

    @Test
    void sha256MatchesKnownVector() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                InternalHmacSigner.sha256Hex("abc"));
    }
}
