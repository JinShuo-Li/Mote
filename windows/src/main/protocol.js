const crypto = require("node:crypto");

const PROTOCOL_VERSION = 1;
const MAX_MESSAGE_BYTES = 262_144;

function utcNow() {
  return new Date().toISOString();
}

function newId(prefix = "c") {
  return `${prefix}-${crypto.randomUUID().replace(/-/g, "").slice(0, 12)}`;
}

function encodeFrame(type, data) {
  return JSON.stringify({
    v: PROTOCOL_VERSION,
    type,
    id: newId("c"),
    ts: utcNow(),
    data,
  });
}

function normalizeServerUrl(raw) {
  const value = String(raw || "").trim();
  if (!value) throw new Error("Server URL cannot be empty.");
  let parsed;
  try {
    parsed = new URL(value);
  } catch {
    throw new Error("Invalid WebSocket URL format.");
  }
  if (parsed.protocol !== "ws:" && parsed.protocol !== "wss:") {
    throw new Error("Only ws:// or wss:// URLs are supported.");
  }
  if (parsed.username || parsed.password) {
    throw new Error("Do not embed credentials in the URL.");
  }
  if (parsed.search) {
    throw new Error("Enter the token in its own field, not in the URL.");
  }
  if (parsed.pathname === "/" || parsed.pathname === "") {
    parsed.pathname = "/ws";
  } else if (parsed.pathname !== "/ws") {
    throw new Error("Backend WebSocket path must be /ws.");
  }
  parsed.hash = "";
  return parsed.toString();
}

function wsToHttpBase(wsUrl) {
  const normalized = normalizeServerUrl(wsUrl);
  const parsed = new URL(normalized);
  parsed.protocol = parsed.protocol === "wss:" ? "https:" : "http:";
  parsed.pathname = "/";
  parsed.search = "";
  parsed.hash = "";
  return parsed.toString().replace(/\/$/, "");
}

function buildHello({
  deviceId,
  appVersion,
  lastReceivedSeq = 0,
  screenContextEnabled = false,
  conversationId = "default",
}) {
  return {
    device_id: deviceId,
    platform: "windows",
    app_version: appVersion,
    last_received_seq: Math.max(0, Number(lastReceivedSeq) || 0),
    capabilities: {
      screen_context: Boolean(screenContextEnabled),
      // Windows client strictly disallows mouse/keyboard automation.
      ui_actions: false,
    },
    conversation_id: (conversationId || "default").slice(0, 128),
  };
}

function buildUserMessage({
  text,
  clientMsgId,
  conversationId = "default",
  foregroundApp = null,
  thinkingEffort = null,
}) {
  const clean = String(text || "").trim();
  if (!clean) throw new Error("Message cannot be empty.");
  if (clean.length > 4000) throw new Error("Message cannot exceed 4000 characters.");
  const data = {
    text: clean,
    input_mode: "text",
    client_msg_id: clientMsgId || newId("local"),
    conversation_id: (conversationId || "default").slice(0, 128),
  };
  if (["off", "low", "medium", "high"].includes(thinkingEffort)) {
    data.thinking_effort = thinkingEffort;
  }
  if (foregroundApp && (foregroundApp.package || foregroundApp.name)) {
    data.foreground_app = {
      package: String(foregroundApp.package || "").slice(0, 128),
      name: String(foregroundApp.name || "").slice(0, 128),
    };
  }
  return data;
}

function computeScreenId(app, nodes) {
  const hash = crypto.createHash("sha256");
  hash.update(String(app?.package || ""));
  hash.update("|");
  hash.update(String(app?.name || ""));
  for (const node of nodes || []) {
    hash.update("|");
    hash.update(String(node.id || ""));
    hash.update(":");
    hash.update(String(node.text || ""));
    hash.update(":");
    hash.update(String(node.desc || ""));
    hash.update(":");
    hash.update(node.focused ? "1" : "0");
  }
  return `scr-${hash.digest("hex").slice(0, 16)}`;
}

function buildUnsupportedActionResult(actionId) {
  return {
    action_id: actionId,
    status: "unsupported",
    error: "Windows client strictly disallows mouse/keyboard automation.",
    screen_changed: false,
  };
}

module.exports = {
  PROTOCOL_VERSION,
  MAX_MESSAGE_BYTES,
  utcNow,
  newId,
  encodeFrame,
  normalizeServerUrl,
  wsToHttpBase,
  buildHello,
  buildUserMessage,
  computeScreenId,
  buildUnsupportedActionResult,
};
