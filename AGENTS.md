# AGENTS.md

## 1. Project Overview & Environment Split
This repository (`do-agent`) is a monorepo for a personal always-on mobile AI agent ("Dot"), split across two development environments and one production node:
- **`backend/`**: Python (FastAPI + DeepSeek via OpenCode Go + SQLite + APScheduler). Developed in **WSL (`~/work/dot-agent`)** and deployed to **Raspberry Pi 5 (ARM64, 4GB RAM)**.
- **`android/`**: Kotlin Android client (Floating Overlay Dot + AccessibilityService UI parser/executor + WebSocket client). Developed natively on **Windows (`C:\Users\lijs\Desktop\work\dot-agent`)**.
- **`protocol/`**: Shared JSON/WebSocket message schemas and action definitions. Single source of truth for cross-platform communication.

## 2. Mandatory Git Workflow (Strict Rules)
You MUST follow this exact Git lifecycle for every task to prevent divergence between WSL and Windows:

1. **Pre-Task Sync (Before modifying any files):**
   - Ensure you are on the `main` branch (`git checkout main`).
   - Fetch and integrate the latest remote changes before starting work:
```bash
git fetch origin main && git pull --rebase origin main
```

* Never start coding on a stale local working tree.

2. **Atomic Commits Only:**
* Every commit must represent **one logical, self-contained change** (e.g., adding a single schema field, implementing one endpoint, or fixing one UI gesture bug).
* Do NOT bundle unrelated changes across `backend/` and `android/` into a single commit unless updating `protocol/` requires simultaneous contract alignment.
* Use clear, concise imperative commit messages (e.g., `feat(protocol): define tap and swipe action payload`, `fix(backend): handle websocket disconnect cleanup`).


3. **Direct to `main` & Post-Task Push:**
* All commits MUST be made directly to the `main` branch. Do NOT create feature branches or leave dangling local commits.
* Immediately after verifying your changes for the current task, stage, commit, and push to `origin main`:



```bash
git add <specific-files>
git commit -m "<type>(<scope>): <description>"
git push origin main
```

* If `git push` is rejected due to remote updates, run `git pull --rebase origin main`, resolve any conflicts, re-verify, and push again.

## 3. Architectural & Cross-Platform Guardrails

* **Cross-Platform Protocol Alignment:** Whenever modifying message fields, action enums, or WebSocket events in `backend/` or `android/`, update `protocol/` in the same task so both sides stay strictly synchronized.
* **Pi 5 ARM64 & 4GB RAM Constraints (`backend/`):**
* Keep dependencies pure Python or ARM64-compatible wheels managed via `uv` (`pyproject.toml`).
* Never introduce heavy local ML/embedding models (e.g., PyTorch/sentence-transformers) into `backend/`; keep memory footprint minimal and offload reasoning to remote DeepSeek APIs.


* **Security:** Never commit API keys, Tailscale auth keys, or `.env` files. Ensure `.gitignore` excludes secrets, local SQLite databases (`*.db`), Python `.venv/`, and Android `build/` artifacts.

## 4. Development Status Documentation (Mandatory)

* **`STATUS.md` is the canonical human-readable snapshot of current development status.** It records implemented features, completed verification, deployment state, known limitations, and next milestones.
* Before finishing any task, review `STATUS.md`. Whenever a task changes user-visible features, protocol behavior, security posture, test/verification results, or deployment state, update `STATUS.md` in the same task with accurate, dated information.
* Clearly distinguish **implemented**, **verified**, **deployed**, and **planned** work. Never describe planned capabilities as completed, and never use this document as a substitute for `protocol/schema.md` or backend configuration references.
* Keep the document free of API keys, authentication tokens, `.env` contents, persistent device IDs, and other secrets or personal information.

## 5. Local Android Debugging (Recommended First)

* **Prefer the local `dot_phone` AVD for Android development and debugging.** Use the local emulator before deploying to the Raspberry Pi or testing on a physical phone unless the task specifically requires hardware-only behavior. Do not deploy every UI change to the Pi just to test it.
* Use the WSL backend for the fastest local loop. From the emulator, connect to `ws://10.0.2.2:<port>/ws` (`8000` for the local development preset, `8787` for the backend default). WSL mirrored networking or localhost forwarding must allow the Windows host to reach the WSL listener.
* Build, install, and inspect the app entirely from Windows CLI; no IDE is required:

```powershell
Start-Process 'C:\Android\Sdk\emulator\emulator.exe' -ArgumentList '-avd','dot_phone','-gpu','host'
& 'C:\Android\Sdk\platform-tools\adb.exe' wait-for-device
cd android
.\gradlew.bat testDebugUnitTest assembleDebug
& 'C:\Android\Sdk\platform-tools\adb.exe' install -r '.\app\build\outputs\apk\debug\app-debug.apk'
& 'C:\Android\Sdk\platform-tools\adb.exe' shell am start -n 'com.dotagent.dot/.ui.MainActivity'
```

* Use `adb logcat`, the in-app redacted debug log, screenshots, and protocol tests for diagnosis. Keep production security settings unchanged during local debugging: never enable AccessibilityService, broaden permissions, or disable authentication merely to make a test pass.
* Shut down the emulator when it is no longer needed. The AVD, APK, SDK, and local debugging state must remain outside Git.