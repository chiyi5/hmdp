"""pytest 全局配置：在导入 app 之前固定离线模式与测试令牌。"""

from __future__ import annotations

import os

os.environ.setdefault("LLM_MODE", "mock")
os.environ.setdefault("AGENT_INTERNAL_TOKEN", "test-internal-token")
os.environ.setdefault("CHECKPOINT_BACKEND", "memory")
os.environ.setdefault("LOG_LEVEL", "WARNING")
