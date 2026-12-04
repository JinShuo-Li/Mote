from functools import lru_cache
from pathlib import Path
from typing import Literal

from pydantic import Field, field_validator
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    """Runtime configuration loaded from environment / .env."""

    model_config = SettingsConfigDict(
        env_file=".env",
        env_prefix="MOTE_",
        extra="ignore",
        case_sensitive=False,
    )

    app_name: str = "mote-agent"
    app_version: str = "0.1.0"
    host: str = "0.0.0.0"
    port: int = 8787
    ws_path: str = "/ws"
    auth_token: str = ""
    # Optional ``{"android-abc": "<token>"}`` map. When present it takes
    # precedence over the shared token and binds the WebSocket / HTTP identity
    # to the token, so removing an entry revokes that device.
    device_tokens: dict[str, str] = Field(
        default_factory=dict, validation_alias="MOTE_DEVICE_TOKENS"
    )
    db_path: Path = Path("data/mote_agent.db")
    history_retention_days: int = Field(default=0, ge=0, le=3650)
    log_level: str = "INFO"

    opencode_api_base: str = Field(
        default="https://opencode.ai/zen/go/v1",
        validation_alias="OPENCODE_API_BASE",
    )
    opencode_api_key: str = Field(default="", validation_alias="OPENCODE_API_KEY")
    fast_model: str = Field(
        default="deepseek-v4.1-flash",
        validation_alias="DEEPSEEK_FAST_MODEL",
    )
    reasoning_model: str = Field(
        default="deepseek-v4.1-flash",
        validation_alias="DEEPSEEK_REASONING_MODEL",
    )

    # Security posture (v1): mobile UI automation is off by default and
    # scheduled routines are read-only unless explicitly relaxed.
    enable_mobile_ui_control: bool = False
    screen_context_enabled: bool = False
    approval_timeout_seconds: int = Field(default=60, ge=1, le=3600)
    # Owner preference: UI automation should not stop for a human on every
    # sensitive tap. The stop button remains available. Set to true to restore
    # the original "high-risk actions always ask" policy.
    action_approval_enabled: bool = False
    scheduler_read_only: bool = True

    # Read-only web tools. SearXNG is expected to be self-hosted; the proxy is
    # configured here on the Pi and never on the Android client.
    web_enabled: bool = False
    search_provider: Literal["none", "searxng", "bing_rss"] = "searxng"
    # When SearXNG is unreachable or returns nothing (engine drift, captcha),
    # fall back to Bing's public RSS endpoint. It needs no key and is a single
    # fixed host, so it does not widen the SSRF surface.
    search_fallback: Literal["none", "bing_rss"] = "bing_rss"
    search_base_url: str = "http://127.0.0.1:8888"
    bing_base_url: str = "https://cn.bing.com"
    web_proxy: str = ""
    web_timeout_s: float = 12.0
    web_max_bytes: int = Field(default=1_048_576, ge=1024, le=16_777_216)
    web_max_chars: int = Field(default=8_000, ge=500, le=20_000)
    web_max_results: int = Field(default=5, ge=1, le=10)
    web_cache_ttl_s: int = Field(default=900, ge=0, le=86_400)
    web_allow_private: bool = False

    llm_timeout_s: float = 60.0
    llm_max_tokens: int = 2048
    fast_reasoning_effort: str = "low"
    reasoning_effort: str = "high"
    max_react_steps: int = 6
    max_actions_per_run: int = 8

    # Agent engine: "python" keeps the legacy in-process loop; "pi" delegates
    # the loop to the Node/Pi engine while Python keeps the shell; "auto" uses
    # Pi when its build output exists and falls back to the Python loop.
    agent_engine: Literal["python", "pi", "auto"] = "auto"
    pi_engine_url: str = "http://127.0.0.1:8788"
    pi_engine_autostart: bool = True
    pi_engine_dir: Path = Path("pi_engine")
    pi_engine_node: str = "node"
    # Extra NODE_OPTIONS for the Pi engine child process. On networks where the
    # model host's IPv4 path is blackholed but IPv6 works, set
    # ``--dns-result-order=ipv6first``.
    pi_engine_node_options: str = ""
    pi_engine_token: str = ""
    pi_engine_startup_timeout_s: float = 30.0
    pi_engine_request_timeout_s: float = 150.0
    pi_bridge_url: str = "http://127.0.0.1:8787/internal/pi/tool"

    heartbeat_interval_s: float = 25.0
    heartbeat_timeout_s: float = 70.0
    outbox_limit: int = 50
    ws_max_message_bytes: int = 262_144
    ui_max_nodes: int = 160

    scheduler_timezone: str = "Asia/Shanghai"
    proactive_max_chars: int = 500

    @field_validator("ws_path")
    @classmethod
    def _normalize_ws_path(cls, value: str) -> str:
        return value if value.startswith("/") else f"/{value}"

    @property
    def auth_required(self) -> bool:
        return bool(self.auth_token)


@lru_cache
def get_settings() -> Settings:
    return Settings()
