import json

import pytest

from dot_agent.protocol import (
    ActionResultData,
    ActionSpec,
    ProtocolError,
    normalize_screen_context,
    parse_client_message,
)


def _frame(msg_type: str, data: dict) -> str:
    return json.dumps(
        {"v": 1, "type": msg_type, "id": "c-1", "ts": "2026-12-03T00:00:00Z", "data": data}
    )


def test_parse_hello():
    env = parse_client_message(_frame("hello", {"device_id": "android-test"}))
    assert env.type == "hello"
    assert env.data["device_id"] == "android-test"


def test_parse_cancel():
    env = parse_client_message(_frame("cancel", {"reason": "user_stop"}))
    assert env.type == "cancel"


def test_reject_unknown_type():
    with pytest.raises(ProtocolError):
        parse_client_message(_frame("rm_rf", {}))


def test_reject_oversized():
    with pytest.raises(ProtocolError):
        parse_client_message(_frame("hello", {"device_id": "x"}), max_bytes=10)


def test_normalize_ui_tree_drops_empty_and_truncates():
    data = {
        "screen": {"width": 1080, "height": 2400},
        "nodes": [
            {"id": "n1", "text": "", "clickable": False, "center": {"x": 1, "y": 2}},
            {
                "id": "n2",
                "text": "发送",
                "clickable": True,
                "center": {"x": 10, "y": 20},
                "class": "Button",
            },
        ],
    }
    ctx = normalize_screen_context(data, max_nodes=10)
    assert [n.id for n in ctx.nodes] == ["n2"]
    assert ctx.nodes[0].class_name == "Button"
    assert ctx.node_count == 2


def test_action_spec_validation():
    assert ActionSpec(type="tap", x=1, y=2).to_wire() == {"type": "tap", "x": 1, "y": 2}
    with pytest.raises(ValueError):
        ActionSpec(type="tap")
    with pytest.raises(ValueError):
        ActionSpec(type="swipe", start_x=1, start_y=2, end_x=3)
    with pytest.raises(ValueError):
        ActionSpec(type="input_text")



def test_action_result_accepts_unsupported():
    result = ActionResultData(action_id="act-1", status="unsupported")
    assert result.status == "unsupported"
