"""Wire-protocol models shared by the WebSocket gateway and the agent runtime.

The authoritative documentation lives in ``protocol/schema.md`` at the repo root.
"""

from __future__ import annotations

import json
import uuid
from datetime import UTC, datetime
from typing import Any, Literal

from pydantic import BaseModel, ConfigDict, Field, model_validator

PROTOCOL_VERSION = 1
MAX_NODE_TEXT = 200

ActionType = Literal["tap", "swipe", "input_text", "back", "home", "open_app"]
ApprovalExpiryReason = Literal["timeout", "superseded"]

CLIENT_MESSAGE_TYPES = {
    "hello",
    "user_message",
    "cancel",
    "ui_tree",
    "action_result",
    "approval_response",
    "client_ack",
    "ping",
    "pong",
}


class ProtocolError(ValueError):
    """Raised when an inbound frame cannot be parsed."""

    def __init__(self, message: str, code: str = "BAD_MESSAGE") -> None:
        super().__init__(message)
        self.code = code


def utc_now() -> str:
    return datetime.now(UTC).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def new_message_id(prefix: str = "s") -> str:
    return f"{prefix}-{uuid.uuid4().hex[:12]}"


def build_transient(msg_type: str, data: dict[str, Any]) -> dict[str, Any]:
    return {
        "v": PROTOCOL_VERSION,
        "type": msg_type,
        "id": new_message_id("s"),
        "ts": utc_now(),
        "data": data,
    }


def build_persistent(msg_type: str, data: dict[str, Any], seq: int) -> dict[str, Any]:
    frame = build_transient(msg_type, data)
    frame["seq"] = seq
    return frame


def parse_client_message(raw: str | bytes, max_bytes: int = 262_144) -> Envelope:
    if isinstance(raw, bytes):
        size = len(raw)
        try:
            raw = raw.decode("utf-8")
        except UnicodeDecodeError as exc:
            raise ProtocolError("Message is not valid UTF-8") from exc
    else:
        size = len(raw.encode("utf-8"))

    if size > max_bytes:
        raise ProtocolError(f"Message too large: {size} > {max_bytes}")
    try:
        payload = json.loads(raw)
    except json.JSONDecodeError as exc:
        raise ProtocolError("Message is not valid JSON") from exc
    if not isinstance(payload, dict):
        raise ProtocolError("Message must be a JSON object")

    try:
        envelope = Envelope.model_validate(payload)
    except Exception as exc:  # pydantic ValidationError
        raise ProtocolError(f"Invalid message envelope: {exc}") from exc

    if envelope.v != PROTOCOL_VERSION:
        raise ProtocolError(f"Unsupported protocol version: {envelope.v}")
    if envelope.type not in CLIENT_MESSAGE_TYPES:
        raise ProtocolError(f"Unknown client message type: {envelope.type}")
    return envelope


class Envelope(BaseModel):
    model_config = ConfigDict(extra="allow")

    v: int = PROTOCOL_VERSION
    type: str
    id: str = Field(min_length=1, max_length=128)
    ts: str | None = None
    seq: int | None = None
    data: dict[str, Any] = Field(default_factory=dict)


class ForegroundApp(BaseModel):
    model_config = ConfigDict(extra="ignore")

    package: str = ""
    name: str = ""


class ScreenSize(BaseModel):
    model_config = ConfigDict(extra="ignore")

    width: int = Field(gt=0)
    height: int = Field(gt=0)
    rotation: int = 0


class NodeBounds(BaseModel):
    model_config = ConfigDict(extra="ignore")

    left: int
    top: int
    right: int
    bottom: int


class NodeCenter(BaseModel):
    model_config = ConfigDict(extra="ignore")

    x: int
    y: int


class UINode(BaseModel):
    model_config = ConfigDict(extra="ignore", populate_by_name=True)

    id: str = Field(min_length=1, max_length=128)
    text: str = ""
    desc: str = ""
    class_name: str = Field(default="", alias="class")
    clickable: bool = False
    enabled: bool = True
    editable: bool = False
    focused: bool = False
    password: bool = False
    bounds: NodeBounds | None = None
    center: NodeCenter

    def short(self) -> str:
        return (self.text or self.desc or self.class_name)[:MAX_NODE_TEXT]


class ScreenContext(BaseModel):
    model_config = ConfigDict(extra="ignore")

    screen_id: str = ""
    captured_at: str = ""
    app: ForegroundApp = Field(default_factory=ForegroundApp)
    screen: ScreenSize | None = None
    nodes: list[UINode] = Field(default_factory=list)
    truncated: bool = False
    node_count: int | None = None
    secure_window: bool = False


def normalize_screen_context(data: dict[str, Any], max_nodes: int = 160) -> ScreenContext:
    """Validate and trim a client-reported UI tree.

    We keep the payload small (Pi 5 / mobile friendly) by dropping empty,
    non-clickable nodes first and truncating long text.
    """
    original_nodes = data.get("nodes", [])
    if not isinstance(original_nodes, list):
        raise ProtocolError("ui_tree.nodes must be an array")

    cleaned: list[dict[str, Any]] = []
    for node in original_nodes:
        if not isinstance(node, dict):
            continue
        text = str(node.get("text") or "")[:MAX_NODE_TEXT]
        desc = str(node.get("desc") or "")[:MAX_NODE_TEXT]
        class_name = str(node.get("class") or "")[:MAX_NODE_TEXT]
        if not text and not desc and not node.get("clickable") and not node.get("editable"):
            continue
        item = dict(node)
        item["text"] = text
        item["desc"] = desc
        item["class"] = class_name
        cleaned.append(item)
        if len(cleaned) >= max_nodes:
            break

    payload = dict(data)
    secure = bool(data.get("secure_window"))
    if secure:
        cleaned = []
    payload["nodes"] = cleaned
    payload["truncated"] = (
        False if secure else bool(data.get("truncated")) or len(cleaned) < len(original_nodes)
    )
    payload["node_count"] = data.get("node_count") or len(original_nodes)
    try:
        return ScreenContext.model_validate(payload)
    except Exception as exc:
        raise ProtocolError(f"Invalid ui_tree: {exc}") from exc


DEFAULT_CONVERSATION_ID = "default"
BRIEFING_CONVERSATION_ID = "briefings"


def normalize_conversation_id(value: str | None) -> str:
    """Return a safe conversation key shared by every store.

    An empty value means "the device's default conversation", which keeps
    older clients working after the protocol gained ``conversation_id``.
    """

    cleaned = (value or "").strip()[:128]
    return cleaned or DEFAULT_CONVERSATION_ID


class HelloData(BaseModel):
    model_config = ConfigDict(extra="ignore")

    device_id: str = Field(min_length=1, max_length=128)
    platform: Literal["android", "windows"] = "android"
    app_version: str = ""
    last_received_seq: int = Field(default=0, ge=0)
    capabilities: dict[str, bool] = Field(default_factory=dict)
    conversation_id: str = ""


ThinkingEffort = Literal["off", "low", "medium", "high"]


class UserMessageData(BaseModel):
    model_config = ConfigDict(extra="ignore")

    text: str = Field(min_length=1, max_length=4000)
    input_mode: Literal["text", "voice"] = "text"
    client_msg_id: str = Field(min_length=1, max_length=128)
    foreground_app: ForegroundApp | None = None
    conversation_id: str = ""
    thinking_effort: ThinkingEffort | None = None


class CancelData(BaseModel):
    model_config = ConfigDict(extra="ignore")

    reason: Literal["user_stop"] = "user_stop"


class ActionResultData(BaseModel):
    model_config = ConfigDict(extra="ignore")

    action_id: str = Field(min_length=1, max_length=128)
    status: Literal["ok", "failed", "cancelled", "timeout", "unsupported"]
    error: str | None = None
    screen_changed: bool = False
    ui_tree: dict[str, Any] | None = None


class ApprovalResponseData(BaseModel):
    model_config = ConfigDict(extra="ignore")

    request_id: str = Field(min_length=1, max_length=128)
    approved: bool
    remember: bool = False


class ClientAckData(BaseModel):
    model_config = ConfigDict(extra="ignore")

    seq: int = Field(ge=0)


class ActionSpec(BaseModel):
    """A UI automation action sent to the Android accessibility executor."""

    model_config = ConfigDict(extra="ignore")

    type: ActionType
    screen_id: str | None = None
    x: int | None = None
    y: int | None = None
    target_text: str | None = None
    node_id: str | None = None
    start_x: int | None = None
    start_y: int | None = None
    end_x: int | None = None
    end_y: int | None = None
    duration_ms: int = Field(default=300, ge=0, le=10_000)
    text: str | None = None
    submit: bool = False
    package: str | None = None
    app_name: str | None = None

    @model_validator(mode="after")
    def _check_required(self) -> ActionSpec:
        if self.type == "tap" and (self.x is None or self.y is None):
            raise ValueError("tap requires x and y")
        if self.type == "swipe":
            missing = [
                name
                for name in ("start_x", "start_y", "end_x", "end_y")
                if getattr(self, name) is None
            ]
            if missing:
                raise ValueError(f"swipe missing parameters: {', '.join(missing)}")
        if self.type == "input_text" and self.text is None:
            raise ValueError("input_text requires text")
        if self.type == "open_app" and not (self.package or self.app_name):
            raise ValueError("open_app requires package or app_name")
        return self

    def to_wire(self) -> dict[str, Any]:
        payload = self.model_dump(mode="json", exclude_none=True, exclude_defaults=True)
        return payload
