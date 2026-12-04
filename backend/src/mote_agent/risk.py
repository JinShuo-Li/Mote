"""High-risk operation classifier.

Anything classified as ``high`` must go through an ``approval_request`` before
the corresponding action is sent to the device. Payment / messaging / deletion
/ privacy / system changes are always high risk.
"""

from __future__ import annotations

import math
import re
from collections.abc import Sequence
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from enum import StrEnum

from mote_agent.protocol import ActionSpec, ScreenContext, UINode


class RiskLevel(StrEnum):
    LOW = "low"
    MEDIUM = "medium"
    HIGH = "high"


PAYMENT_KEYWORDS = (
    "支付",
    "付款",
    "转账",
    "红包",
    "充值",
    "提现",
    "下单",
    "购买",
    "确认订单",
    "免密",
    "扫码付",
    "付款码",
    "收款",
    "还款",
    "贷款",
    "投资",
    "买入",
    "卖出",
    "结账",
    "结算",
    "余额",
    "银行卡",
)

SEND_KEYWORDS = (
    "发送",
    "发消息",
    "发给",
    "发布",
    "发朋友圈",
    "评论",
    "回复",
    "拨号",
    "呼叫",
    "打电话",
    "短信",
    "邮件",
    "分享",
    "转发",
)

DELETE_KEYWORDS = (
    "删除",
    "清空",
    "卸载",
    "注销",
    "退出登录",
    "解绑",
    "取消订单",
    "撤销",
    "格式化",
    "恢复出厂",
    "销毁",
)

PRIVACY_KEYWORDS = (
    "验证码",
    "密码",
    "通讯录",
    "相册",
    "位置",
    "定位",
    "录音",
    "摄像头",
    "权限",
    "身份证",
    "人脸",
    "指纹",
    "授权",
)

SYSTEM_KEYWORDS = (
    "安装",
    "更新系统",
    "系统设置",
    "无障碍",
    "设备管理员",
    "开发者选项",
    "root",
)

GENERIC_CONFIRM_WORDS = (
    "确定",
    "确认",
    "是",
    "好的",
    "继续",
    "完成",
    "提交",
    "同意",
    "允许",
    "下一步",
    "立即",
    "去支付",
)

PAYMENT_APPS = (
    "支付宝",
    "云闪付",
    "银行",
    "paypal",
    "alipay",
    "unionpay",
    "wallet",
    "招商银行",
    "工商银行",
    "建设银行",
    "农业银行",
    "中国银行",
)

SECRET_FIELD_HINTS = (
    "密码",
    "password",
    "passwd",
    "验证码",
    "otp",
    "pin",
    "金额",
    "amount",
    "收款人",
    "账号",
    "卡号",
    "身份证",
)

_CATEGORY_RULES: tuple[tuple[str, tuple[str, ...], str], ...] = (
    (
        "payment",
        PAYMENT_KEYWORDS + ("pay", "transfer", "checkout", "purchase", "withdraw"),
        "Confirm Payment / Financial Action",
    ),
    (
        "delete",
        DELETE_KEYWORDS + ("delete", "remove", "uninstall", "clear", "erase", "logout", "sign out"),
        "Confirm Deletion / Destructive Action",
    ),
    (
        "send",
        SEND_KEYWORDS + ("send", "post", "publish", "reply", "submit", "call", "email"),
        "Confirm Send / Publish Action",
    ),
    (
        "privacy",
        PRIVACY_KEYWORDS
        + ("password", "otp", "verification code", "contacts", "location", "camera", "permission"),
        "Confirm Privacy / Permission Action",
    ),
    (
        "system",
        SYSTEM_KEYWORDS + ("install", "system settings", "accessibility", "device admin"),
        "Confirm System Change",
    ),
)


def approval_expires_at(timeout_seconds: int, *, now: datetime | None = None) -> datetime:
    """Return the absolute expiry time for an approval card."""
    if timeout_seconds <= 0:
        raise ValueError("approval timeout must be positive")
    return (now or datetime.now(UTC)) + timedelta(seconds=timeout_seconds)


def is_approval_expired(expires_at: datetime, *, now: datetime | None = None) -> bool:
    return (now or datetime.now(UTC)) >= expires_at


@dataclass(frozen=True, slots=True)
class RiskAssessment:
    level: RiskLevel
    title: str
    reason: str
    categories: tuple[str, ...] = ()

    @property
    def requires_approval(self) -> bool:
        return self.level is RiskLevel.HIGH


def _match_categories(text: str) -> list[tuple[str, str]]:
    lowered = text.lower()
    hits: list[tuple[str, str]] = []
    for name, keywords, title in _CATEGORY_RULES:
        if any(keyword.lower() in lowered for keyword in keywords):
            hits.append((name, title))
    return hits


def _node_for_action(action: ActionSpec, screen: ScreenContext | None) -> UINode | None:
    if screen is None:
        return None
    if action.node_id:
        for node in screen.nodes:
            if node.id == action.node_id:
                return node
    if action.x is None or action.y is None:
        return None
    # Prefer the smallest node whose bounds actually contain the tap. A plain
    # nearest-centre lookup can pick a neighbouring button in dense toolbars.
    containing = [
        node
        for node in screen.nodes
        if node.bounds is not None
        and node.bounds.left <= action.x <= node.bounds.right
        and node.bounds.top <= action.y <= node.bounds.bottom
    ]
    if containing:
        return min(containing, key=_node_area)
    best: tuple[float, UINode] | None = None
    for node in screen.nodes:
        distance = math.hypot(node.center.x - action.x, node.center.y - action.y)
        if distance <= 80 and (best is None or distance < best[0]):
            best = (distance, node)
    return best[1] if best else None


def _node_area(node: UINode) -> int:
    if node.bounds is None:
        return 1 << 30
    return max(1, (node.bounds.right - node.bounds.left) * (node.bounds.bottom - node.bounds.top))


def _target_text(action: ActionSpec, screen: ScreenContext | None) -> str:
    parts: list[str] = []
    if action.target_text:
        parts.append(action.target_text)
    node = _node_for_action(action, screen)
    if node is not None:
        parts.extend(part for part in (node.text, node.desc) if part)
    return " ".join(parts)


def _contains_confirm_word(text: str) -> bool:
    lowered = text.strip().lower()
    for word in GENERIC_CONFIRM_WORDS:
        if word == "是":
            if lowered == word:
                return True
        elif word in lowered:
            return True
    return False


def _focused_hint(screen: ScreenContext | None) -> str:
    if screen is None:
        return ""
    parts: list[str] = []
    for node in screen.nodes:
        if node.focused or node.editable:
            parts.extend(part for part in (node.text, node.desc) if part)
    return " ".join(parts)


def _is_payment_app(screen: ScreenContext | None) -> bool:
    if screen is None:
        return False
    app = f"{screen.app.name} {screen.app.package}".lower()
    return any(hint.lower() in app for hint in PAYMENT_APPS)


def is_secret_input(action: ActionSpec, screen: ScreenContext | None) -> bool:
    if action.type != "input_text":
        return False
    hint = _focused_hint(screen).lower()
    return any(word.lower() in hint for word in SECRET_FIELD_HINTS)


_MONEY_RE = re.compile(r"^\d{1,9}(?:\.\d{1,2})?$")


def assess_action(
    action: ActionSpec,
    screen: ScreenContext | None = None,
    user_text: str = "",
    *,
    recent: Sequence[str] | None = None,
) -> RiskAssessment:
    if action.type in ("back", "home", "open_app"):
        return RiskAssessment(RiskLevel.LOW, "Routine Action", "System navigation / open app")

    target = _target_text(action, screen)
    hits = _match_categories(target)

    if action.type == "input_text":
        hint = _focused_hint(screen)
        hint_hits = _match_categories(hint)
        if hint_hits:
            hits.extend(hint_hits)
        if is_secret_input(action, screen):
            return RiskAssessment(
                RiskLevel.HIGH,
                "Confirm Sensitive Input",
                f"Focused field '{hint[:40]}' may contain sensitive data and requires confirmation",
                ("privacy",),
            )
        # Typing an OTP-looking code (4-8 digits) into an unlabeled field is
        # still worth flagging when the screen is a payment/login flow.
        value = (action.text or "").strip()
        if (
            value.isdigit()
            and 4 <= len(value) <= 8
            and (
                _is_payment_app(screen)
                or any(
                    w in hint.lower()
                    for w in ("登录", "验证", "绑定", "login", "verify", "code", "otp")
                )
            )
        ):
            return RiskAssessment(
                RiskLevel.HIGH,
                "Confirm Verification Code Input",
                "Detected suspected verification code or PIN entry",
                ("privacy",),
            )
        search_hint = any(word in hint.lower() for word in ("搜索", "search", "查找", "find"))
        # Typing a plain amount inside a payment app is the first half of a
        # transfer; treat it as high risk even when the field label is generic.
        if (
            _is_payment_app(screen)
            and _MONEY_RE.match(value)
            and not search_hint
            and float(value) >= 1
        ):
            return RiskAssessment(
                RiskLevel.HIGH,
                "Confirm Amount Input",
                "Inside a financial app; entered value may be a payment amount or account",
                ("payment",),
            )
        if action.submit and not search_hint:
            return RiskAssessment(
                RiskLevel.HIGH,
                "Confirm Submit / Send Action",
                "Submitting input may immediately send a message or submit a form",
                ("send",),
            )

    if hits:
        primary = hits[0]
        names = tuple(dict.fromkeys(name for name, _ in hits))
        return RiskAssessment(
            RiskLevel.HIGH,
            primary[1],
            f"Target action involves: {', '.join(title for _, title in hits[:2])}",
            names,
        )

    # In a payment app, a confirmation tap is high risk on its own: the user
    # instruction ("check my balance") rarely contains payment keywords, so the
    # old text-only rule let a "确认支付" button through.
    if action.type == "tap" and _is_payment_app(screen) and _contains_confirm_word(target):
        typed = bool(recent) and "input_text" in (recent or ())
        return RiskAssessment(
            RiskLevel.HIGH,
            "Confirm Financial Action",
            "Inside a financial app and about to tap a confirmation button"
            + (" (text entered this turn)" if typed else ""),
            ("payment",),
        )

    # Generic confirmation buttons ("确定"/"下一步") become risky when the user's
    # instruction itself is about payment / sending / deleting.
    lowered_target = target.lower()
    if action.type == "tap" and _contains_confirm_word(lowered_target):
        user_hits = _match_categories(user_text)
        if user_hits:
            name, title = user_hits[0]
            return RiskAssessment(
                RiskLevel.HIGH,
                title,
                "User instruction involves a sensitive action and is about to tap "
                f"'{action.target_text or 'Confirm'}'",
                (name,),
            )

    # Unknown coordinates in a payment app during a sensitive instruction get a
    # medium warning but do not block navigation.
    if action.type in ("tap", "swipe") and _is_payment_app(screen) and _match_categories(user_text):
        return RiskAssessment(
            RiskLevel.MEDIUM,
            "Financial App Action",
            "Inside a financial app; action has been logged",
            tuple(name for name, _ in _match_categories(user_text)),
        )

    return RiskAssessment(RiskLevel.LOW, "Routine Action", "No sensitive action detected")


def display_action(action: ActionSpec, screen: ScreenContext | None = None) -> dict:
    """Action payload safe to show in the approval dialog / logs."""
    payload = action.to_wire()
    if is_secret_input(action, screen):
        payload["text"] = "••••••"
    return payload
