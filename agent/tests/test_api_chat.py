from __future__ import annotations

import json
import time

from fastapi.testclient import TestClient

from app.config import Settings
from app.domain import AgentEvent
from app.main import create_app
from app.security.hmac import sign

SECRET = "api-test-secret"
PATH = "/v1/chat/stream"


class FakeChatService:
    def __init__(self) -> None:
        self.calls: list[dict] = []

    async def stream(self, **kwargs):
        self.calls.append(kwargs)
        yield AgentEvent(
            event="meta", data={"traceId": kwargs["trace_id"], "sessionId": kwargs["session_id"]}
        )
        yield AgentEvent(event="delta", data={"text": "你好"})
        yield AgentEvent(event="done", data={"messageId": "m-1", "usage": {"input": 1, "output": 1}})

    async def resume(self, **kwargs):
        self.calls.append({"resume": True, **kwargs})
        yield AgentEvent(
            event="meta", data={"traceId": kwargs["trace_id"], "sessionId": kwargs["session_id"]}
        )
        yield AgentEvent(event="delta", data={"text": "已恢复执行"})
        yield AgentEvent(event="done", data={"messageId": "m-2", "usage": {"input": 1, "output": 1}})

    async def delete_checkpoint(self, user_id: int, session_id: str) -> bool:
        self.calls.append({"delete_checkpoint": True, "user_id": user_id, "session_id": session_id})
        return True

    async def aclose(self) -> None:
        return None


def make_app():
    settings = Settings(llm_mode="mock", agent_internal_token=SECRET)
    service = FakeChatService()
    return create_app(settings=settings, chat_service=service), service


def signed_headers(body: bytes, nonce: str = "api-nonce-0001", secret: str = SECRET) -> dict[str, str]:
    timestamp = int(time.time())
    return {
        "X-Internal-Timestamp": str(timestamp),
        "X-Internal-Nonce": nonce,
        "X-Internal-Signature": sign(secret, "POST", PATH, timestamp, nonce, body),
        "Content-Type": "application/json",
    }


def payload(**overrides) -> dict:
    body = {
        "userId": 1,
        "sessionId": "s-1",
        "message": "附近有什么火锅",
        "delegationToken": "delegation-token",
    }
    body.update(overrides)
    return body


def test_stream_requires_valid_signature():
    app, _ = make_app()
    body = json.dumps(payload()).encode()
    with TestClient(app) as client:
        missing = client.post(PATH, content=body, headers={"Content-Type": "application/json"})
        assert missing.status_code == 401
        assert missing.json()["code"] == "INVALID_ARGUMENT"

        wrong = client.post(PATH, content=body, headers=signed_headers(body, secret="wrong"))
        assert wrong.status_code == 401


def test_stream_returns_sse_events():
    app, service = make_app()
    body = json.dumps(payload()).encode()
    with TestClient(app) as client:
        response = client.post(PATH, content=body, headers=signed_headers(body, nonce="api-nonce-0002"))
    assert response.status_code == 200
    text = response.text
    assert "event: meta" in text
    assert "event: delta" in text
    assert "event: done" in text
    assert service.calls[0]["session_id"] == "s-1"


def test_nonce_replay_is_rejected():
    app, _ = make_app()
    body = json.dumps(payload()).encode()
    headers = signed_headers(body, nonce="api-nonce-replay")
    with TestClient(app) as client:
        first = client.post(PATH, content=body, headers=headers)
        second = client.post(PATH, content=body, headers=headers)
    assert first.status_code == 200
    assert second.status_code == 401
    assert "重放" in second.json()["message"]


def test_invalid_payload_returns_400():
    app, _ = make_app()
    body = json.dumps({"userId": 1}).encode()
    with TestClient(app) as client:
        response = client.post(PATH, content=body, headers=signed_headers(body, nonce="api-nonce-bad"))
    assert response.status_code == 400
    assert response.json()["code"] == "INVALID_ARGUMENT"


def test_resume_streams_sse_events():
    app, service = make_app()
    body = json.dumps(
        {
            "userId": 1,
            "sessionId": "s-1",
            "actionId": "act-1",
            "approved": True,
            "confirmedAt": "2026-12-16T10:00:00Z",
            "delegationToken": "delegation-token",
        }
    ).encode()
    timestamp = int(time.time())
    headers = {
        "X-Internal-Timestamp": str(timestamp),
        "X-Internal-Nonce": "api-nonce-resume",
        "X-Internal-Signature": sign(SECRET, "POST", "/v1/chat/resume", timestamp, "api-nonce-resume", body),
        "Content-Type": "application/json",
    }
    with TestClient(app) as client:
        response = client.post("/v1/chat/resume", content=body, headers=headers)
    assert response.status_code == 200
    assert "event: meta" in response.text
    assert "event: delta" in response.text
    assert "event: done" in response.text
    assert service.calls[0]["action_id"] == "act-1"
    assert service.calls[0]["approved"] is True


def test_delete_session_checkpoint_endpoint():
    app, service = make_app()
    path = "/internal/sessions/1/s-del/checkpoint"
    timestamp = int(time.time())
    headers = {
        "X-Internal-Timestamp": str(timestamp),
        "X-Internal-Nonce": "api-nonce-del-cp",
        "X-Internal-Signature": sign(SECRET, "DELETE", path, timestamp, "api-nonce-del-cp", b""),
    }
    with TestClient(app) as client:
        response = client.delete(path, headers=headers)
    assert response.status_code == 200
    assert response.json()["data"]["cleared"] is True
    assert service.calls[0]["delete_checkpoint"] is True
