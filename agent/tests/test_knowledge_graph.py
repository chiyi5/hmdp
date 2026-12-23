from __future__ import annotations

from app.clients.llm import MockProvider
from app.config import Settings
from app.services.chat_service import ChatService
from tests.fakes import FakeJavaClient
from tests.test_chat_service import collect


def knowledge_doc() -> dict:
    return {
        "id": "p-1",
        "score": 0.9,
        "source": "qdrant",
        "payload": {
            "doc_type": "shop",
            "source_id": 12,
            "title": "蜀香园",
            "text": "店铺：蜀香园 招牌菜是水煮鱼，毛肚很新鲜，人均 88 元。",
            "url": "/shop/12",
        },
    }


class FakeRag:
    def __init__(self, docs: list[dict]) -> None:
        self.docs = docs
        self.queries: list[tuple[str, dict]] = []
        self.closed = False

    async def retrieve_for_chat(self, question, slots):
        self.queries.append((question, slots))
        if not self.docs:
            return [], "", []
        context = "[1] 蜀香园\n店铺：蜀香园 招牌菜是水煮鱼，毛肚很新鲜，人均 88 元。"
        sources = [
            {
                "n": 1,
                "docType": "shop",
                "sourceId": 12,
                "title": "蜀香园",
                "url": "/shop/12",
                "snippet": "招牌菜是水煮鱼",
                "score": 0.9,
                "source": "qdrant",
            }
        ]
        return self.docs, context, sources

    async def aclose(self):
        self.closed = True


def settings() -> Settings:
    return Settings(
        llm_mode="mock",
        agent_internal_token="test-secret",
        graph_max_wall_seconds=3.0,
        rag_enabled=True,
    )


async def test_knowledge_question_emits_sources_and_citations():
    rag = FakeRag([knowledge_doc()])
    service = ChatService(settings(), MockProvider(), FakeJavaClient(), rag=rag)
    events = await collect(service, "这家店的招牌菜怎么样")

    assert any(event.event == "sources" for event in events)
    sources = next(event for event in events if event.event == "sources")
    assert sources.data["items"][0]["url"] == "/shop/12"

    delta_text = "".join(
        event.data.get("text", "") for event in events if event.event == "delta"
    )
    assert "[1]" in delta_text
    assert "水煮鱼" in delta_text
    assert rag.queries and rag.queries[0][0] == "这家店的招牌菜怎么样"
    assert events[-1].event == "done"


async def test_knowledge_without_documents_says_not_found():
    rag = FakeRag([])
    service = ChatService(settings(), MockProvider(), FakeJavaClient(), rag=rag)
    events = await collect(service, "这家店的评价怎么样")
    delta_text = "".join(
        event.data.get("text", "") for event in events if event.event == "delta"
    )
    assert "暂时没有查到" in delta_text
    assert "[1]" not in delta_text
    assert events[-1].event == "done"


async def test_rag_failure_degrades_without_error_event():
    class BrokenRag(FakeRag):
        async def retrieve_for_chat(self, question, slots):
            raise RuntimeError("qdrant down")

    service = ChatService(settings(), MockProvider(), FakeJavaClient(), rag=BrokenRag([]))
    events = await collect(service, "招牌菜是什么")
    assert events[-1].event == "done"
    assert not any(event.event == "error" for event in events)
