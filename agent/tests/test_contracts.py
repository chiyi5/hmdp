"""M7-03 契约测试（Python 侧）：
读取共享 docs/contracts/*.schema.json，校验：
1. FastAPI OpenAPI 契约覆盖核心端点与请求体字段；
2. ChatService 实际产出的全部 SSE 事件（meta/tool_start/tool_end/card/sources/need_confirm/delta/done/error）
   均通过 sse-events.schema.json 校验；
3. Python 发送给 Java 与接收自 Java 的 JSON 均符合 internal-api.schema.json；
4. 字段缺失、字段漂移、MQ 版本不兼容时契约校验必须失败并给出明确错误。
"""

from __future__ import annotations

import json
from pathlib import Path

import jsonschema
import pytest
from fastapi.testclient import TestClient

from app.api.schemas import ChatRequest, ResumeRequest
from app.clients.llm import MockProvider
from app.config import Settings
from app.main import create_app
from app.rag.context import build_context
from app.services.chat_service import ChatService
from tests.fakes import FakeJavaClient


class _StubRagService:
    class _Retriever:
        last_mode = "hybrid"

    retriever = _Retriever()

    async def retrieve_for_chat(self, question: str, slots=None):
        docs = [
            {
                "id": "doc-1",
                "score": 0.9,
                "source": "qdrant",
                "payload": {
                    "doc_type": "blog",
                    "source_id": 1,
                    "title": "蜀香园探店",
                    "text": "招牌菜是毛肚",
                },
            }
        ]
        context, sources = build_context(docs)
        return docs, context, sources

    async def aclose(self) -> None:
        return None

CONTRACTS_DIR = Path(__file__).resolve().parents[2] / "docs" / "contracts"


def _load_schema(name: str) -> dict:
    path = CONTRACTS_DIR / name
    assert path.exists(), f"缺少共享契约文件：{path}"
    return json.loads(path.read_text(encoding="utf-8"))


def _validate_def(schema: dict, def_name: str, instance: dict) -> None:
    sub = dict(schema["definitions"][def_name])
    sub["$schema"] = schema.get("$schema", "http://json-schema.org/draft-07/schema#")
    jsonschema.validate(instance=instance, schema=sub)


def test_openapi_and_request_schemas_match_shared_contract() -> None:
    schema = _load_schema("internal-api.schema.json")
    settings = Settings(llm_mode="mock", agent_internal_token="contract-secret", rag_enabled=False)
    app = create_app(settings=settings, chat_service=ChatService(settings, MockProvider(), FakeJavaClient()))
    client = TestClient(app)
    openapi = client.get("/openapi.json").json()

    paths = openapi["paths"]
    for required_path in ("/v1/chat/stream", "/v1/chat/resume", "/health", "/metrics"):
        assert required_path in paths, f"OpenAPI 缺少契约端点：{required_path}"

    chat_payload = ChatRequest(
        userId=1001,
        sessionId="s-contract-1",
        message="附近推荐火锅",
        traceId="tr-contract-01",
        delegationToken="delegation-token-123456",
    ).model_dump()
    _validate_def(schema, "AgentPythonChatRequest", chat_payload)

    resume_payload = ResumeRequest(
        userId=1001,
        sessionId="s-contract-1",
        actionId="act-contract-1",
        approved=True,
        confirmedAt="2026-12-20T10:00:00Z",
        traceId="tr-contract-01",
        delegationToken="delegation-token-123456",
    ).model_dump()
    _validate_def(schema, "AgentPythonResumeRequest", resume_payload)

    # 字段缺失/改名必须触发 ValidationError
    drifted = dict(chat_payload)
    drifted.pop("delegationToken")
    drifted["delegation_token"] = "wrong-case"
    with pytest.raises(jsonschema.ValidationError):
        _validate_def(schema, "AgentPythonChatRequest", drifted)


def test_mq_envelope_schema_rejects_incompatible_version() -> None:
    schema = _load_schema("mq-envelope.schema.json")
    valid_envelope = {
        "eventId": "01JABCDEFGHJKMNPQRSTVWXYZ1",
        "eventType": "SECKILL_ORDER_REQUESTED",
        "version": 1,
        "occurredAt": "2026-12-20T10:00:00+08:00",
        "producer": "hmdp-order-service",
        "traceId": "tr-mq-01",
        "userId": 1001,
        "payload": {"requestId": "req-1", "userId": 1001, "voucherId": 10},
    }
    jsonschema.validate(instance=valid_envelope, schema=schema)
    _validate_def(schema, "SeckillOrderRequestedEvent", valid_envelope["payload"])

    incompatible = dict(valid_envelope, version=2)
    with pytest.raises(jsonschema.ValidationError, match="1 was expected"):
        jsonschema.validate(instance=incompatible, schema=schema)


async def test_sse_stream_events_conform_to_shared_schema() -> None:
    sse_schema = _load_schema("sse-events.schema.json")
    settings = Settings(llm_mode="mock", rag_enabled=True, fast_path_enabled=True)
    java = FakeJavaClient()
    rag = _StubRagService()
    svc = ChatService(settings, MockProvider(), java, rag=rag)

    # 1) 工具推荐流（覆盖 meta / tool_start / tool_end / card / delta / done）
    rec_events = []
    async for ev in svc.stream(
        user_id=1001,
        session_id="s-sse-1",
        message="附近推荐一家火锅店",
        trace_id="tr-sse-001",
        delegation_token="tok-1234567890",
    ):
        rec_events.append(ev)

    seen_types = {ev.event for ev in rec_events}
    assert {"meta", "tool_start", "tool_end", "card", "delta", "done"}.issubset(seen_types)
    for ev in rec_events:
        def_name = "python_meta" if ev.event == "meta" else ev.event
        _validate_def(sse_schema, def_name, ev.data)

    # 2) RAG 知识流（覆盖 sources）
    rag_events = []
    async for ev in svc.stream(
        user_id=1001,
        session_id="s-sse-2",
        message="蜀香园的招牌菜是什么？",
        trace_id="tr-sse-002",
        delegation_token="tok-1234567890",
    ):
        rag_events.append(ev)
    assert any(ev.event == "sources" for ev in rag_events)
    for ev in rag_events:
        def_name = "python_meta" if ev.event == "meta" else ev.event
        _validate_def(sse_schema, def_name, ev.data)

    # 3) 写操作确认流（覆盖 need_confirm 与 error）
    write_events = []
    async for ev in svc.stream(
        user_id=1001,
        session_id="s-sse-3",
        message="帮我领券 10",
        trace_id="tr-sse-003",
        delegation_token="tok-1234567890",
    ):
        write_events.append(ev)
    assert any(ev.event == "need_confirm" for ev in write_events)
    for ev in write_events:
        def_name = "python_meta" if ev.event == "meta" else ev.event
        _validate_def(sse_schema, def_name, ev.data)

    # 4) 过期 actionId 恢复 -> error 事件契约
    err_events = []
    async for ev in svc.resume(
        user_id=1001,
        session_id="s-sse-3",
        action_id="act-wrong",
        approved=True,
        trace_id="tr-sse-004",
        delegation_token="tok-1234567890",
    ):
        err_events.append(ev)
    assert any(ev.event == "error" for ev in err_events)
    for ev in err_events:
        def_name = "python_meta" if ev.event == "meta" else ev.event
        _validate_def(sse_schema, def_name, ev.data)
