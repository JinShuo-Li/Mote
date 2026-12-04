# Mote Agent Development Status

> Last verified: 2026-12-04
> This document records implemented, verified, and deployed capabilities alongside known limitations. [`protocol/schema.md`](protocol/schema.md) remains the single source of truth for wire protocol fields; planned work is never listed as completed.

## 1. Current Milestone

**Rebranded from Dot to Mote, switched all user-facing language, prompts, and UI to English, and added the Google Material 3 Windows desktop client (`windows/`) with screen reading and an always-on floating orb (while strictly disallowing mouse/keyboard automation on Windows).**

Current architecture:

```text
Android Client (Mote overlay + AccessibilityService)
Windows Desktop Client (Google Material 3 + Floating Orb + Read-Only UIA Screen Reader)
  → Tailscale private WebSocket (Authorization: Bearer <token>)
  → Raspberry Pi 5 FastAPI + Pi/Python Agent Engine
  → DeepSeek (OpenCode Go)
  → Optional: Pi-side SearXNG / Bing RSS / Web Fetch
  → Replies, status, approvals, proactive briefings, and /history HTTP endpoints
```

## 2. Implemented Features

### Protocol & Backend (`mote_agent`)

- **Rebrand & English localization**: Package renamed from `dot_agent` to `mote_agent`; environment prefix changed from `DOT_*` to `MOTE_*`; HTTP device header changed from `X-Dot-Device` to `X-Mote-Device`; systemd unit renamed to `mote-agent.service`. All system prompts, tool descriptions, status labels, error messages, and approval prompts are in English.
- **Multi-platform handshake**: `hello.platform` accepts `"android"` and `"windows"`. Server respects `capabilities.screen_context` and `capabilities.ui_actions`; when `ui_actions` is `false` (always on Windows), UI automation tools are withheld from the system prompt and blocked in execution.
- FastAPI WebSocket `/ws` with Bearer token auth (`MOTE_DEVICE_TOKENS` or `MOTE_AUTH_TOKEN`), single-device replacement (`4001`), rate limiting, and 256 KB frame limit.
- Conversation isolation (`conversation_id`), background history compaction, persistent `seq` + outbox replay, `cancel {reason:"user_stop"}`, risk classification, and optional approval workflow (`MOTE_ACTION_APPROVAL_ENABLED=false` by default).
- Pi Agent Engine (`backend/pi_engine`) with dual-model routing (`deepseek-v4.1-flash` / `deepseek-v4-pro`), network-error classification (`LLMNetworkError`), SQLite/FTS5 memory, APScheduler proactive briefings, and Pi-side SSRF-guarded `web_search` / `web_fetch`.
- Authenticated HTTP endpoints: `/status`, `/history/conversations`, `/history`, `/history/export`, `DELETE /history`, plus unauthenticated `/health`.

### Android Client (`android/`)

- **Rebrand & English localization**: Application ID and package renamed from `com.dotagent.dot` to `com.moteagent.mote`, Gradle root project renamed to `Mote`, and all UI strings, notifications, overlay controls, logs, and accessibility descriptions localized to English.
- Jetpack Compose Material 3 shell (Chat / Settings tabs, History drawer, WeChat-style composer, Markdown + LaTeX rendering, speech-to-text via `RecognizerIntent`).
- AES-256-GCM Keystore encryption for token and transcript, stable `ANDROID_ID`-derived device ID, auto-reconnect on startup and network change, quiet hours with snooze, docked floating orb + panel, and optional `AccessibilityService` screen context & action feedback.

### Windows Desktop Client (`windows/`)

- **Google Material Design 3 GUI**: Electron desktop app with left navigation rail (`+ New chat`, conversation list synced from `/history/conversations`, Settings & Diagnostics), Markdown message cards, and DPAPI (`safeStorage`) encrypted token storage.
- **Elegant Floating Orb**: Frameless, transparent, always-on-top frosted-glass orb with magnetic screen-edge snapping, rotating Google-spectrum aura while thinking, coral-red unread indicator, and a rounded floating quick-chat popover.
- **Read-Only Screen Context**: Optional Windows UI Automation (`System.Windows.Automation`) reader (`ui_tree`) for the active foreground window, skipping Mote's own windows, redacting password fields (`IsPassword`) and sensitive processes (`secure_window: true`), and deduplicating via `screen_id` SHA-256 hash.
- **Strict No-Input-Control Boundary**: `capabilities.ui_actions` is hardcoded to `false`; no mouse/keyboard simulation exists, and any server `action` frame is answered with `action_result { status: "unsupported" }`.

## 3. Completed Verification

- **Backend**: **91 pytest tests passed**, `ruff format` and `ruff check` passed (2026-12-04, WSL Python 3.12).
- **Pi Engine**: `npm test` (`tsc` build + 3 Node tests) passed (2026-12-04).
- **Android**: `.\gradlew.bat testDebugUnitTest assembleDebug` succeeded (2026-12-04).
- **Windows**: `npm test` (5 Node unit tests covering `platform=windows`, `ui_actions=false`, `unsupported` action handling, URL validation, and `screen_id` hashing) and `node --check` on all main-process modules passed (2026-12-04).
- **Prior Pi & AVD E2E verification (2026-12-03)**: Verified Tailscale WebSocket handshake, SQLite migration, systemd hardening, Bing RSS fallback search, and signed 0.3.1 release APK on Pixel 7 / Android 35 AVD.

## 4. Deployment State & Notes

- **Pi backend re-deployment needed for `MOTE_*` / `mote-agent`**: The Raspberry Pi 5 currently runs the previous `do-agent.service` with `DOT_*` environment variables. After pulling this update, update `.env` on the Pi from `DOT_*` to `MOTE_*` and run `./scripts/deploy.sh` to switch to `mote-agent.service`.
- **Windows client**: Run `cd windows && npm start` to launch the desktop GUI and floating orb; not yet packaged into an installer (`.exe`).
- **Known limitations**: Same as prior baseline (no token-level streaming yet; Pi engine does not report token usage in `/status`; Pi IPv4 path to `opencode.ai` requires `MOTE_PI_ENGINE_NODE_OPTIONS=--dns-result-order=ipv6first`; real-device Android long-lived background testing still pending).
