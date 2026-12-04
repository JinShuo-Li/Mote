const EventEmitter = require("node:events");
const WebSocket = require("ws");
const {
  MAX_MESSAGE_BYTES,
  PROTOCOL_VERSION,
  buildHello,
  buildUnsupportedActionResult,
  buildUserMessage,
  encodeFrame,
  normalizeServerUrl,
  wsToHttpBase,
} = require("./protocol");

const INITIAL_RECONNECT_MS = 1000;
const MAX_RECONNECT_MS = 30000;

class MoteWsClient extends EventEmitter {
  constructor({ getSettings, saveSeqState, appVersion }) {
    super();
    this.getSettings = getSettings;
    this.saveSeqState = saveSeqState;
    this.appVersion = appVersion;

    this.ws = null;
    this.generation = 0;
    this.manuallyStopped = true;
    this.reconnectAttempts = 0;
    this.reconnectTimer = null;
    this.heartbeatTimer = null;
    this.heartbeatIntervalMs = 25000;
    this.status = { state: "disconnected", detail: "Disconnected", retryAttempt: 0 };
  }

  setStatus(state, detail, retryAttempt = 0) {
    this.status = { state, detail, retryAttempt };
    this.emit("status", this.status);
  }

  connect() {
    const cfg = this.getSettings();
    let normalizedUrl;
    try {
      normalizedUrl = normalizeServerUrl(cfg.serverUrl);
    } catch (err) {
      this.setStatus("error", err.message);
      this.emit("log", `Invalid connection config: ${err.message}`);
      return;
    }

    this.manuallyStopped = false;
    const ticket = ++this.generation;
    this._clearTimers();
    if (this.ws) {
      try {
        this.ws.close(1000, "reconfigured");
      } catch {
        // ignore
      }
      this.ws = null;
    }
    this.reconnectAttempts = 0;
    this._open(ticket, normalizedUrl, cfg.authToken || "");
  }

  disconnect() {
    this.manuallyStopped = true;
    this.generation++;
    this._clearTimers();
    if (this.ws) {
      try {
        this.ws.close(1000, "user disconnected");
      } catch {
        // ignore
      }
      this.ws = null;
    }
    this.setStatus("disconnected", "Disconnected", 0);
  }

  _clearTimers() {
    if (this.reconnectTimer) {
      clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
    if (this.heartbeatTimer) {
      clearInterval(this.heartbeatTimer);
      this.heartbeatTimer = null;
    }
  }

  _isCurrent(ticket) {
    return ticket === this.generation && !this.manuallyStopped;
  }

  _open(ticket, url, token) {
    if (!this._isCurrent(ticket)) return;
    this.setStatus(
      this.reconnectAttempts === 0 ? "connecting" : "reconnecting",
      "Connecting to backend",
      this.reconnectAttempts,
    );

    const headers = {};
    if (token) headers.Authorization = `Bearer ${token}`;

    const ws = new WebSocket(url, { headers, handshakeTimeout: 10000 });
    this.ws = ws;

    ws.on("open", () => {
      if (!this._isCurrent(ticket)) {
        ws.close(1000, "stale");
        return;
      }
      this.reconnectAttempts = 0;
      this.setStatus("connected", "Connected; handshaking");
      const cfg = this.getSettings();
      const hello = buildHello({
        deviceId: cfg.deviceId,
        appVersion: this.appVersion,
        lastReceivedSeq: cfg.lastReceivedSeq || 0,
        screenContextEnabled: cfg.screenContextEnabled,
        conversationId: cfg.activeConversationId || "default",
      });
      this._sendRaw(ws, "hello", hello);
      this._startHeartbeat(ticket);
    });

    ws.on("message", (raw, isBinary) => {
      if (!this._isCurrent(ticket)) return;
      if (isBinary) {
        this.emit("log", "Ignored binary frame; only UTF-8 JSON text frames are allowed");
        return;
      }
      const text = raw.toString("utf8");
      if (Buffer.byteLength(text, "utf8") > MAX_MESSAGE_BYTES) {
        this.emit("log", "Rejected inbound message exceeding 256 KB");
        return;
      }
      this._handleMessage(text);
    });

    ws.on("close", (code, reasonBuf) => {
      this._handleLost(ticket, code, reasonBuf ? reasonBuf.toString("utf8") : "");
    });

    ws.on("error", (err) => {
      if (!this._isCurrent(ticket)) return;
      this.emit("log", `WebSocket error: ${err.message}`);
    });
  }

  _startHeartbeat(ticket) {
    if (this.heartbeatTimer) clearInterval(this.heartbeatTimer);
    this.heartbeatTimer = setInterval(() => {
      if (!this._isCurrent(ticket)) return;
      this._send("ping", { ts: Date.now() });
    }, this.heartbeatIntervalMs);
  }

  _handleLost(ticket, code, reason) {
    if (!this._isCurrent(ticket)) return;
    this.ws = null;
    this._clearTimers();
    if (this.manuallyStopped) {
      this.setStatus("disconnected", "Disconnected", 0);
      return;
    }
    if (code === 4004 || code === 4001) {
      this.manuallyStopped = true;
      this.setStatus(
        "error",
        code === 4004
          ? "Authentication failed; check your token"
          : "Replaced by a newer session on this device",
      );
      return;
    }
    const attempt = ++this.reconnectAttempts;
    const delayMs = Math.min(MAX_RECONNECT_MS, INITIAL_RECONNECT_MS * 2 ** Math.min(attempt - 1, 10));
    const clean = (reason || "Disconnected").slice(0, 120);
    this.setStatus("reconnecting", `${clean}; reconnecting in ${Math.round(delayMs / 1000)}s`, attempt);
    this.reconnectTimer = setTimeout(() => {
      if (!this._isCurrent(ticket)) return;
      const cfg = this.getSettings();
      try {
        this._open(ticket, normalizeServerUrl(cfg.serverUrl), cfg.authToken || "");
      } catch (err) {
        this.setStatus("error", err.message);
      }
    }, delayMs);
  }

  _handleMessage(raw) {
    let envelope;
    try {
      envelope = JSON.parse(raw);
    } catch {
      this.emit("log", "Malformed JSON frame from server");
      return;
    }
    if (envelope.v !== PROTOCOL_VERSION) {
      this.emit("log", `Unsupported protocol version: ${envelope.v}`);
      return;
    }
    const { type, seq, data = {} } = envelope;
    const cfg = this.getSettings();

    switch (type) {
      case "server_hello": {
        if (cfg.sessionId && cfg.sessionId !== data.session_id) {
          this.saveSeqState({ lastReceivedSeq: 0, sessionId: data.session_id });
          this.emit("log", "Server session changed; reset local sequence baseline");
        } else {
          const nextSeq = (cfg.lastReceivedSeq || 0) > (data.last_seq || 0) ? 0 : cfg.lastReceivedSeq || 0;
          this.saveSeqState({ lastReceivedSeq: nextSeq, sessionId: data.session_id });
        }
        if (data.heartbeat_interval_s) {
          this.heartbeatIntervalMs = Math.max(5000, Math.min(120000, data.heartbeat_interval_s * 1000));
        }
        this.setStatus("ready", "Connected and ready");
        this.emit("log", `Handshake OK: server ${data.server_version}, session=${data.session_id}`);
        this.emit("server_hello", data);
        break;
      }
      case "agent_reply": {
        if (this._acceptSeq(seq)) {
          this.emit("agent_reply", data);
          this.acknowledge(seq);
        }
        break;
      }
      case "agent_reply_delta": {
        this.emit("agent_reply_delta", data);
        break;
      }
      case "proactive_push": {
        if (this._acceptSeq(seq)) {
          this.emit("proactive_push", data);
          this.acknowledge(seq);
        }
        break;
      }
      case "action": {
        if (this._acceptSeq(seq)) {
          // Windows strictly disallows mouse/keyboard automation.
          this.emit("log", `Ignored unsupported UI action ${data.action?.type || ""}`);
          this._send("action_result", buildUnsupportedActionResult(data.action_id));
          this.acknowledge(seq);
        }
        break;
      }
      case "approval_request":
      case "approval_expired": {
        if (this._acceptSeq(seq)) {
          this.acknowledge(seq);
        }
        break;
      }
      case "agent_status": {
        this.emit("agent_status", data);
        break;
      }
      case "error": {
        this.emit("log", `Server ${data.code}: ${data.message}`);
        this.emit("server_error", data);
        break;
      }
      case "ping": {
        this._send("pong", { echo: data.ts });
        break;
      }
      case "pong":
        break;
      default:
        this.emit("log", `Ignored unknown message type: ${type}`);
    }
  }

  _acceptSeq(seq) {
    if (typeof seq !== "number" || seq <= 0) return false;
    const current = this.getSettings().lastReceivedSeq || 0;
    return seq > current;
  }

  acknowledge(seq) {
    const cfg = this.getSettings();
    if (seq <= (cfg.lastReceivedSeq || 0)) return false;
    this.saveSeqState({ lastReceivedSeq: seq, sessionId: cfg.sessionId });
    return this._send("client_ack", { seq });
  }

  _sendRaw(ws, type, data) {
    if (!ws || ws.readyState !== WebSocket.OPEN) return false;
    const payload = encodeFrame(type, data);
    if (Buffer.byteLength(payload, "utf8") > MAX_MESSAGE_BYTES) {
      this.emit("log", `Blocked outbound message exceeding 256 KB: ${type}`);
      return false;
    }
    ws.send(payload);
    return true;
  }

  _send(type, data) {
    return this._sendRaw(this.ws, type, data);
  }

  sendUserMessage(text, { conversationId, foregroundApp, thinkingEffort } = {}) {
    const data = buildUserMessage({ text, conversationId, foregroundApp, thinkingEffort });
    const sent = this._send("user_message", data);
    return sent ? data : null;
  }

  sendCancel() {
    return this._send("cancel", { reason: "user_stop" });
  }

  sendUiTree(tree) {
    return this._send("ui_tree", tree);
  }

  async httpRequest(path, { method = "GET" } = {}) {
    const cfg = this.getSettings();
    const base = wsToHttpBase(cfg.serverUrl);
    const headers = { "X-Mote-Device": cfg.deviceId };
    if (cfg.authToken) headers.Authorization = `Bearer ${cfg.authToken}`;
    const res = await fetch(`${base}${path}`, { method, headers });
    const text = await res.text();
    if (!res.ok) throw new Error(`HTTP ${res.status}: ${text.slice(0, 200)}`);
    return JSON.parse(text);
  }
}

module.exports = { MoteWsClient };
