import pytest

from dot_agent.config import Settings
from dot_agent.llm import AgentMode, LLMClient, LLMError, ModelRouter


@pytest.fixture
def router() -> ModelRouter:
    return ModelRouter("fast-model", "reason-model")


def test_short_screen_instruction_uses_fast(router):
    choice = router.choose("点一下发送按钮", has_ui=True)
    assert choice.mode is AgentMode.FAST
    assert choice.model == "fast-model"


def test_longer_screen_action_still_uses_fast(router):
    choice = router.choose(
        "请在当前屏幕点击搜索按钮，并确认页面上的结果文字有没有变化，然后告诉我",
        has_ui=True,
    )
    assert choice.mode is AgentMode.FAST
    assert choice.model == "fast-model"


def test_multi_step_plan_uses_reasoning(router):
    choice = router.choose(
        "帮我规划明天的行程：先查天气，然后安排上午的会议，最后提醒我带伞",
        has_ui=False,
    )
    assert choice.mode is AgentMode.REASONING
    assert choice.model == "reason-model"


def test_long_instruction_uses_reasoning(router):
    choice = router.choose("请" + "详细说明" * 30, has_ui=False)
    assert choice.mode is AgentMode.REASONING


def test_explicit_mode_wins(router):
    choice = router.choose("打开微信", explicit="reasoning", has_ui=True)
    assert choice.mode is AgentMode.REASONING


async def test_llm_requires_api_key():
    settings = Settings(_env_file=None, opencode_api_key="")
    client = LLMClient(settings)
    choice = ModelRouter(settings.fast_model, settings.reasoning_model).choose("hi")
    with pytest.raises(LLMError):
        await client.complete(choice=choice, messages=[{"role": "user", "content": "hi"}])
    await client.close()
