import pytest
from pydantic import ValidationError

from app.clients.llm import DeepSeekProvider
from app.config import Settings


def test_real_mode_requires_api_key():
    with pytest.raises(ValidationError) as exc:
        Settings(llm_mode="real", deepseek_api_key="")
    assert "DEEPSEEK_API_KEY" in str(exc.value)


def test_mock_mode_without_key_is_allowed():
    settings = Settings(llm_mode="mock", deepseek_api_key="")
    assert settings.llm_mode == "mock"
    assert settings.checkpoint_backend == "memory"


def test_redis_checkpointer_is_explicitly_rejected():
    with pytest.raises(ValidationError) as exc:
        Settings(llm_mode="mock", checkpoint_backend="redis")
    assert "MemorySaver" in str(exc.value)


def test_deepseek_uses_current_model_without_thinking():
    settings = Settings(llm_mode="real", deepseek_api_key="k", _env_file=None)
    assert settings.deepseek_model not in {"deepseek-chat", "deepseek-reasoner"}  # 2026-07-24 已停用
    provider = DeepSeekProvider(settings)
    assert provider._llm.extra_body == {"thinking": {"type": "disabled"}}
