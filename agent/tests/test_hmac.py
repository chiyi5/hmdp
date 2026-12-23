from __future__ import annotations

import time

import pytest

from app.security.hmac import HmacError, HmacVerifier, sign

SECRET = "unit-test-secret"


def headers_for(secret: str, method: str, path: str, body: bytes, nonce: str = "abcdef0123456789"):
    timestamp = int(time.time())
    signature = sign(secret, method, path, timestamp, nonce, body)
    return {
        "x-internal-timestamp": str(timestamp),
        "x-internal-nonce": nonce,
        "x-internal-signature": signature,
    }


def test_valid_signature_passes():
    body = b'{"message":"hi"}'
    verifier = HmacVerifier(SECRET)
    verifier.verify("POST", "/v1/chat/stream", body, headers_for(SECRET, "POST", "/v1/chat/stream", body))


def test_missing_signature_rejected():
    verifier = HmacVerifier(SECRET)
    with pytest.raises(HmacError) as exc:
        verifier.verify("POST", "/v1/chat/stream", b"{}", {})
    assert exc.value.code == "INVALID_ARGUMENT"


def test_wrong_signature_rejected():
    body = b"{}"
    headers = headers_for("other-secret", "POST", "/v1/chat/stream", body)
    with pytest.raises(HmacError) as exc:
        HmacVerifier(SECRET).verify("POST", "/v1/chat/stream", body, headers)
    assert exc.value.code == "UNAUTHORIZED"


def test_old_timestamp_rejected():
    body = b"{}"
    timestamp = int(time.time()) - 1000
    headers = {
        "x-internal-timestamp": str(timestamp),
        "x-internal-nonce": "nonce-old-0001",
        "x-internal-signature": sign(SECRET, "POST", "/v1/chat/stream", timestamp, "nonce-old-0001", body),
    }
    with pytest.raises(HmacError) as exc:
        HmacVerifier(SECRET, max_skew_seconds=300).verify("POST", "/v1/chat/stream", body, headers)
    assert exc.value.code == "UNAUTHORIZED"


def test_nonce_replay_rejected():
    body = b"{}"
    headers = headers_for(SECRET, "POST", "/v1/chat/stream", body, nonce="replay-nonce-0001")
    verifier = HmacVerifier(SECRET)
    verifier.verify("POST", "/v1/chat/stream", body, headers)
    with pytest.raises(HmacError) as exc:
        verifier.verify("POST", "/v1/chat/stream", body, headers)
    assert "重放" in exc.value.message


def test_missing_secret_fails_closed():
    with pytest.raises(HmacError) as exc:
        HmacVerifier("").verify("POST", "/x", b"{}", {})
    assert exc.value.code == "INTERNAL_AUTH_NOT_CONFIGURED"
    assert exc.value.http_status == 503
