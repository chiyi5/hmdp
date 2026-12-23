from fastapi.testclient import TestClient

from app.main import app
from app.observability.logging import resolve_trace_id

client = TestClient(app)


def test_health_returns_dependency_status():
    resp = client.get("/health")
    assert resp.status_code == 200
    body = resp.json()
    assert body["service"] == "hmdp-agent"
    assert body["checkpoint"] == "memory"
    assert body["llmMode"] == "mock"
    java = body["dependencies"]["java"]
    assert java in {"up", "down", "unknown"} or java.startswith("http_")


def test_trace_id_is_passed_through():
    resp = client.get("/health", headers={"X-Trace-Id": "trace-m0-0001"})
    assert resp.headers["X-Trace-Id"] == "trace-m0-0001"


def test_illegal_trace_id_is_regenerated():
    resp = client.get("/health", headers={"X-Trace-Id": "short"})
    trace_id = resp.headers["X-Trace-Id"]
    assert len(trace_id) == 32
    assert all(c in "0123456789abcdef" for c in trace_id)


def test_resolve_trace_id_rejects_unsafe_values():
    assert resolve_trace_id("abcDEF123-_.x") == "abcDEF123-_.x"
    assert len(resolve_trace_id(None)) == 32
    assert len(resolve_trace_id("x" * 65)) == 32


def test_internal_health_reports_dependencies():
    resp = client.get("/internal/health")
    assert resp.status_code == 200
    body = resp.json()
    assert body["status"] in {"ok", "degraded"}
    assert "java" in body and "qdrant" in body
