"""环境变量与模型配置。

约定：
- 密钥只从环境变量 / 本地 .env 读取，日志中不打印；
- Java 与 Python 共用 `%USERPROFILE%\\.hmdp\\hmdp.env`（start-hmdp.ps1 注入）；
- `llm_mode=real` 时启动校验 DeepSeek Key，缺失直接给出可读错误；mock 模式不要求 Key；
- Checkpointer 支持 `memory`（单进程默认）与 `redis`（基于标准 Redis 的多 Worker / 多实例共享状态）。
"""

from __future__ import annotations

from functools import lru_cache
from typing import Literal

from pydantic import model_validator
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        extra="ignore",
        case_sensitive=False,
    )

    app_name: str = "hmdp-agent"
    env: str = "local"
    host: str = "127.0.0.1"
    port: int = 8090
    log_level: str = "INFO"

    # Java 内部工具 API
    java_base_url: str = "http://127.0.0.1:8081"
    agent_internal_token: str = ""
    internal_max_skew_seconds: int = 300
    nonce_cache_ttl_seconds: int = 600
    hmac_nonce_redis_url: str = ""
    java_connect_timeout_ms: int = 300
    java_read_timeout_ms: int = 1500
    java_max_retries: int = 1
    java_max_connections: int = 100
    java_max_keepalive_connections: int = 40

    # 向量库（M5 使用 / M7-07 ef 调优）
    qdrant_url: str = "http://127.0.0.1:6333"
    qdrant_collection: str = "hmdp_knowledge_current"
    # remote=真实 Qdrant；local=进程内模式（沙箱/单测），两者用同一套客户端接口
    qdrant_mode: Literal["remote", "local"] = "remote"
    qdrant_local_path: str = ".rag-qdrant"
    qdrant_collection_base: str = "hmdp_knowledge_v3_1024"
    qdrant_timeout_seconds: float = 3.0
    qdrant_hnsw_ef: int = 64

    # RAG 索引与检索
    rag_enabled: bool = True
    # auto：有 DASHSCOPE_API_KEY 走真实 embedding，否则降级为确定性哈希向量
    embedding_mode: Literal["auto", "real", "mock"] = "auto"
    embedding_dimensions: int = 1024
    embedding_batch_size: int = 10
    embedding_concurrency: int = 4
    embedding_timeout_seconds: float = 10.0
    embedding_max_retries: int = 4
    embedding_cache_dir: str = ".rag-cache"
    embedding_cache_redis_url: str = ""
    embedding_cache_ttl_seconds: int = 30 * 24 * 3600
    # auto：有 Key 走 qwen3-rerank，否则按 RRF 顺序截断
    rerank_mode: Literal["auto", "real", "mock"] = "auto"
    rerank_timeout_ms: int = 500
    rag_dense_limit: int = 40
    rag_sparse_limit: int = 40
    rag_fusion_limit: int = 20
    rag_top_k: int = 6
    # 重排后的最低相关度；低于阈值按“没查到”处理，避免越界问题硬答。
    # 不同重排模型的分数不可比，留空则用当前重排器自带的默认值（见 rag/rerank.py）
    rag_min_relevance: float | None = None
    rag_chunk_max_chars: int = 1200
    rag_context_doc_max_tokens: int = 800
    rag_keyword_fallback_path: str = ".rag-cache/keyword-index.json"
    rag_sync_max_docs: int = 200
    bm25_rebalance_every: int = 50
    trace_sample_rate: float = 1.0

    # 模型
    llm_mode: Literal["real", "mock"] = "real"
    # 高频意图/规划走规则快路径，LLM 只处理长尾；关闭后退回全模型路由（延迟更高）
    fast_path_enabled: bool = True
    deepseek_api_key: str = ""
    deepseek_base_url: str = "https://api.deepseek.com"
    # deepseek-chat 已于 2026-07-24 停用
    deepseek_model: str = "deepseek-flash"
    # 新模型默认开启思考模式；意图识别和规划要求 3-4 秒内返回，默认关闭
    deepseek_thinking: bool = False
    llm_timeout_seconds: float = 15.0
    llm_max_retries: int = 1
    dashscope_api_key: str = ""
    # 新加坡地域改为 https://dashscope-intl.aliyuncs.com（key 与地域绑定，不能混用）
    dashscope_base_url: str = "https://dashscope.aliyuncs.com"
    embedding_model: str = "text-embedding-v3"
    # gte-rerank 已于 2026-05-30 下线
    rerank_model: str = "qwen3-rerank"

    # 图预算（与设计文档 4.4.3 一致）
    graph_max_steps: int = 8
    graph_max_tool_calls: int = 6
    graph_max_llm_calls: int = 4
    graph_max_wall_seconds: float = 20.0
    graph_max_tokens: int = 16_000

    # 输入/输出防护
    chat_max_chars: int = 2000
    output_max_chars: int = 2000
    tool_timeout_seconds: float = 1.5

    # Checkpointer：默认 MemorySaver（零外部依赖）；多 Worker / 多实例部署切 redis（兼容标准 Redis 6379/6380）
    checkpoint_backend: Literal["memory", "redis"] = "memory"
    checkpoint_redis_url: str = "redis://127.0.0.1:6379/0"
    checkpoint_key_prefix: str = "agent:ckpt"
    checkpoint_ttl_seconds: int = 86400

    @model_validator(mode="after")
    def _validate(self) -> Settings:
        if self.llm_mode == "real" and not self.deepseek_api_key.strip():
            raise ValueError(
                "LLM_MODE=real 但 DEEPSEEK_API_KEY 为空："
                "请在 %USERPROFILE%\\.hmdp\\hmdp.env 填写 Key，或设置 LLM_MODE=mock 跑离线链路"
            )
        if self.checkpoint_backend == "redis" and not self.checkpoint_redis_url.strip():
            raise ValueError("CHECKPOINT_BACKEND=redis 但 CHECKPOINT_REDIS_URL 为空")
        return self


@lru_cache
def get_settings() -> Settings:
    return Settings()


def reset_settings_cache() -> None:
    """测试用：修改环境变量后重新加载配置。"""
    get_settings.cache_clear()
