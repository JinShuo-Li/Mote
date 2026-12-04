"""Token authentication shared by the WebSocket gateway and HTTP endpoints.

Two modes exist:

* ``MOTE_DEVICE_TOKENS`` maps a device id to its own token. The token *is* the
  identity: removing the entry revokes that device, and a client can never
  claim another device id.
* ``MOTE_AUTH_TOKEN`` is the legacy shared token. It authenticates the request
  but carries no device identity, so callers must name the device explicitly.
"""

from __future__ import annotations

import secrets

from mote_agent.config import Settings


def auth_required(settings: Settings) -> bool:
    return bool(settings.device_tokens or settings.auth_token)


def device_for_token(settings: Settings, token: str) -> str | None:
    """Return the bound device id, ``""`` for the shared token, or None.

    ``None`` always means "rejected"; an empty string means "authenticated but
    the device must be supplied by the caller".
    """

    if not token:
        return None
    if settings.device_tokens:
        for device_id, expected in settings.device_tokens.items():
            if expected and secrets.compare_digest(token, expected):
                return device_id
        return None
    if settings.auth_token:
        if secrets.compare_digest(token, settings.auth_token):
            return ""
        return None
    return ""  # authentication disabled


def bearer_token(header: str) -> str:
    value = header.strip()
    if not value.lower().startswith("bearer "):
        return ""
    return value[7:].strip()
