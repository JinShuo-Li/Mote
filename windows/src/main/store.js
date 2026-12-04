const crypto = require("node:crypto");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");

function defaultDeviceId() {
  const seed = `${os.hostname()}|${os.userInfo().username}|mote-windows`;
  const digest = crypto.createHash("sha256").update(seed).digest("hex").slice(0, 16);
  return `windows-${digest}`;
}

class AppStore {
  constructor({ userDataDir, safeStorage }) {
    this.filePath = path.join(userDataDir, "mote-state.json");
    this.safeStorage = safeStorage;
    this.data = this._load();
  }

  _defaultState() {
    return {
      deviceId: defaultDeviceId(),
      serverUrl: "",
      encryptedToken: "",
      lastReceivedSeq: 0,
      sessionId: "",
      screenContextEnabled: false,
      thinkingEffort: "low",
      orbEnabled: true,
      orbDockSide: "right",
      orbYRatio: 0.35,
      activeConversationId: "default",
      messages: [],
    };
  }

  _load() {
    const base = this._defaultState();
    try {
      if (!fs.existsSync(this.filePath)) return base;
      const raw = JSON.parse(fs.readFileSync(this.filePath, "utf8"));
      return {
        ...base,
        ...raw,
        messages: Array.isArray(raw.messages) ? raw.messages.slice(-400) : [],
      };
    } catch {
      return base;
    }
  }

  _save() {
    try {
      fs.mkdirSync(path.dirname(this.filePath), { recursive: true });
      fs.writeFileSync(this.filePath, JSON.stringify(this.data, null, 2), "utf8");
    } catch {
      // ignore disk write errors
    }
  }

  getAuthToken() {
    const enc = this.data.encryptedToken;
    if (!enc) return "";
    try {
      if (this.safeStorage && this.safeStorage.isEncryptionAvailable()) {
        return this.safeStorage.decryptString(Buffer.from(enc, "base64"));
      }
      return Buffer.from(enc, "base64").toString("utf8");
    } catch {
      return "";
    }
  }

  setAuthToken(token) {
    const clean = String(token || "").trim();
    if (!clean) {
      this.data.encryptedToken = "";
    } else if (this.safeStorage && this.safeStorage.isEncryptionAvailable()) {
      this.data.encryptedToken = this.safeStorage.encryptString(clean).toString("base64");
    } else {
      this.data.encryptedToken = Buffer.from(clean, "utf8").toString("base64");
    }
    this._save();
  }

  getSettings() {
    return {
      deviceId: this.data.deviceId,
      serverUrl: this.data.serverUrl,
      authToken: this.getAuthToken(),
      lastReceivedSeq: this.data.lastReceivedSeq || 0,
      sessionId: this.data.sessionId || "",
      screenContextEnabled: Boolean(this.data.screenContextEnabled),
      thinkingEffort: ["off", "low", "medium", "high"].includes(this.data.thinkingEffort)
        ? this.data.thinkingEffort
        : "low",
      orbEnabled: this.data.orbEnabled !== false,
      orbDockSide: this.data.orbDockSide === "left" ? "left" : "right",
      orbYRatio: typeof this.data.orbYRatio === "number" ? this.data.orbYRatio : 0.35,
      activeConversationId: this.data.activeConversationId || "default",
    };
  }

  updateConfig({ serverUrl, authToken }) {
    if (serverUrl !== undefined) this.data.serverUrl = String(serverUrl).trim();
    if (authToken !== undefined) this.setAuthToken(authToken);
    this._save();
  }

  setScreenContextEnabled(enabled) {
    this.data.screenContextEnabled = Boolean(enabled);
    this._save();
  }

  setThinkingEffort(effort) {
    if (["off", "low", "medium", "high"].includes(effort)) {
      this.data.thinkingEffort = effort;
      this._save();
    }
  }

  setOrbEnabled(enabled) {
    this.data.orbEnabled = Boolean(enabled);
    this._save();
  }

  setOrbPosition(dockSide, yRatio) {
    this.data.orbDockSide = dockSide === "left" ? "left" : "right";
    this.data.orbYRatio = Math.max(0.05, Math.min(0.9, Number(yRatio) || 0.35));
    this._save();
  }

  saveSeqState({ lastReceivedSeq, sessionId }) {
    this.data.lastReceivedSeq = Math.max(0, Number(lastReceivedSeq) || 0);
    if (sessionId !== undefined) this.data.sessionId = String(sessionId || "");
    this._save();
  }

  setActiveConversation(conversationId) {
    this.data.activeConversationId = String(conversationId || "default").slice(0, 128);
    this._save();
  }

  addMessage(msg) {
    if (this.data.messages.some((m) => m.id === msg.id)) return;
    this.data.messages.push(msg);
    if (this.data.messages.length > 400) {
      this.data.messages = this.data.messages.slice(-400);
    }
    this._save();
  }

  mergeMessages(conversationId, incoming) {
    const byId = new Map(this.data.messages.map((m) => [m.id, m]));
    for (const item of incoming) {
      byId.set(item.id, { ...item, conversationId });
    }
    this.data.messages = Array.from(byId.values())
      .sort((a, b) => String(a.timestamp).localeCompare(String(b.timestamp)))
      .slice(-400);
    this._save();
  }

  clearMessages() {
    this.data.messages = [];
    this.data.activeConversationId = `conv-${crypto.randomUUID().slice(0, 8)}`;
    this._save();
  }

  deleteConversation(conversationId) {
    this.data.messages = this.data.messages.filter((m) => m.conversationId !== conversationId);
    if (this.data.activeConversationId === conversationId) {
      this.data.activeConversationId = `conv-${crypto.randomUUID().slice(0, 8)}`;
    }
    this._save();
  }

  getMessages(conversationId) {
    const id = conversationId || this.data.activeConversationId || "default";
    return this.data.messages.filter((m) => m.conversationId === id);
  }

  getAllMessages() {
    return this.data.messages;
  }
}

module.exports = { AppStore, defaultDeviceId };
