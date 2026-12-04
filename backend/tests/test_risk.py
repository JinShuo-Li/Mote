from datetime import UTC, datetime, timedelta

from mote_agent.protocol import ActionSpec, ForegroundApp, NodeCenter, ScreenContext, UINode
from mote_agent.risk import (
    RiskLevel,
    approval_expires_at,
    assess_action,
    display_action,
    is_approval_expired,
)


def _screen(app_name: str = "微信", package: str = "com.tencent.mm") -> ScreenContext:
    return ScreenContext(
        app=ForegroundApp(package=package, name=app_name),
        nodes=[
            UINode(
                id="n-send",
                text="发送",
                clickable=True,
                center=NodeCenter(x=975, y=2250),
            ),
            UINode(
                id="n-settings",
                text="设置",
                clickable=True,
                center=NodeCenter(x=100, y=100),
            ),
        ],
    )


def _screen_with_password() -> ScreenContext:
    screen = _screen("支付宝", "com.eg.android.AlipayGphone")
    screen.nodes.append(
        UINode(
            id="n-password",
            text="请输入支付密码",
            editable=True,
            focused=True,
            center=NodeCenter(x=540, y=1200),
        )
    )
    return screen


def test_send_tap_requires_approval():
    action = ActionSpec(type="tap", x=975, y=2250, target_text="发送")
    result = assess_action(action, _screen(), "给张三发消息")
    assert result.level is RiskLevel.HIGH
    assert result.requires_approval


def test_payment_tap_requires_approval():
    action = ActionSpec(type="tap", x=540, y=1200, target_text="确认付款")
    result = assess_action(action, _screen("支付宝", "com.eg.android.AlipayGphone"))
    assert result.level is RiskLevel.HIGH
    assert "payment" in result.categories


def test_normal_tap_is_low():
    action = ActionSpec(type="tap", x=100, y=100, target_text="设置")
    assert assess_action(action, _screen()).level is RiskLevel.LOW


def test_opening_alipay_is_not_blocked():
    action = ActionSpec(type="open_app", package="com.eg.android.AlipayGphone", app_name="支付宝")
    screen = _screen("支付宝", "com.eg.android.AlipayGphone")
    assert assess_action(action, screen).level is RiskLevel.LOW


def test_password_input_is_high_and_masked():
    action = ActionSpec(type="input_text", text="123456", target_text="支付密码")
    screen = _screen_with_password()
    result = assess_action(action, screen)
    assert result.level is RiskLevel.HIGH
    assert display_action(action, screen)["text"] == "••••••"


def test_generic_confirm_with_sensitive_intent():
    action = ActionSpec(type="tap", x=1, y=1, target_text="确定")
    result = assess_action(action, _screen(), "帮我转账 100 元")
    assert result.level is RiskLevel.HIGH


def test_plain_input_text_is_low():
    action = ActionSpec(type="input_text", text="我晚点到", target_text="输入框")
    assert assess_action(action, _screen()).level is RiskLevel.LOW


def test_input_text_with_submit_requires_approval():
    action = ActionSpec(type="input_text", text="我晚点到", submit=True)
    result = assess_action(action, _screen())
    assert result.level is RiskLevel.HIGH
    assert "send" in result.categories


def test_search_submit_is_low():
    screen = _screen()
    screen.nodes.append(
        UINode(
            id="n-search",
            text="搜索",
            editable=True,
            focused=True,
            center=NodeCenter(x=540, y=100),
        )
    )
    action = ActionSpec(type="input_text", text="杭州天气", submit=True)
    assert assess_action(action, screen).level is RiskLevel.LOW


def test_confirm_tap_in_payment_app_is_high_without_user_text():
    screen = _screen("支付宝", "com.eg.android.AlipayGphone")
    action = ActionSpec(type="tap", x=540, y=1200, target_text="确定")
    result = assess_action(action, screen, "看看余额")
    assert result.level is RiskLevel.HIGH
    assert "payment" in result.categories


def test_amount_input_in_payment_app_is_high():
    screen = _screen("支付宝", "com.eg.android.AlipayGphone")
    action = ActionSpec(type="input_text", text="88.00", target_text="金额")
    result = assess_action(action, screen)
    assert result.level is RiskLevel.HIGH
    assert "payment" in result.categories


def test_bounds_containment_beats_centre_distance():
    screen = ScreenContext(
        app=ForegroundApp(package="com.tencent.mm", name="微信"),
        nodes=[
            UINode(
                id="n-settings",
                text="设置",
                clickable=True,
                bounds=None,
                center=NodeCenter(x=100, y=100),
            ),
            UINode(
                id="n-send",
                text="发送",
                clickable=True,
                bounds={"left": 0, "top": 200, "right": 1100, "bottom": 2400},
                center=NodeCenter(x=550, y=1300),
            ),
        ],
    )
    # Far from both centres, but inside the large "发送" button.
    action = ActionSpec(type="tap", x=1000, y=2300)
    result = assess_action(action, screen)
    assert result.level is RiskLevel.HIGH
    assert "send" in result.categories


def test_approval_expiry_helpers():
    now = datetime(2026, 1, 1, tzinfo=UTC)
    expires = approval_expires_at(60, now=now)
    assert expires == now + timedelta(seconds=60)
    assert not is_approval_expired(expires, now=now + timedelta(seconds=59))
    assert is_approval_expired(expires, now=expires)
