const crypto = require("node:crypto");
const path = require("node:path");
const {
  app,
  BrowserWindow,
  Menu,
  Tray,
  ipcMain,
  nativeImage,
  safeStorage,
  screen,
} = require("electron");
const { marked } = require("marked");
const { AppStore } = require("./store");
const { MoteWsClient } = require("./wsClient");
const { captureActiveWindow } = require("./screenReader");

marked.setOptions({ breaks: true, gfm: true });

let store;
let wsClient;
let mainWindow = null;
let orbWindow = null;
let quickWindow = null;
let tray = null;
let isQuitting = false;

let remoteConversations = [];
let diagnosticsText = "";
let logs = [];
let agentStatus = { state: "idle", detail: "" };
let unread = false;
let lastForegroundApp = null;
let lastSentScreenId = "";
let screenTimer = null;
let dragOrigin = null;

function addLog(message) {
  const entry = { timestamp: new Date().toISOString(), message: String(message).slice(0, 500) };
  logs = [...logs.slice(-49), entry];
  broadcastState();
}

function renderMarkdownSafe(text) {
  // Basic HTML escape before marked? marked allows raw HTML unless sanitized;
  // strip raw HTML tags first so untrusted model/web text cannot inject scripts.
  const escaped = String(text || "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;");
  return marked.parse(escaped);
}

function buildRendererState() {
  const cfg = store.getSettings();
  const activeId = cfg.activeConversationId || "default";
  const messages = store.getMessages(activeId).map((m) => ({
    ...m,
    html: m.fromUser ? null : renderMarkdownSafe(m.text),
  }));

  const localConvsMap = new Map();
  for (const m of store.getAllMessages()) {
    const cid = m.conversationId || "default";
    if (!localConvsMap.has(cid)) {
      localConvsMap.set(cid, {
        id: cid,
        title: m.fromUser ? m.text.slice(0, 36) : cid === "briefings" ? "Briefings" : "Mote Chat",
        preview: m.text.slice(0, 72),
        lastAt: m.timestamp,
        count: 0,
      });
    }
    const entry = localConvsMap.get(cid);
    entry.count += 1;
    entry.preview = m.text.slice(0, 72);
    entry.lastAt = m.timestamp;
    if (m.fromUser && entry.title === "Mote Chat") {
      entry.title = m.text.slice(0, 36);
    }
  }
  for (const rc of remoteConversations) {
    if (!localConvsMap.has(rc.conversation_id)) {
      localConvsMap.set(rc.conversation_id, {
        id: rc.conversation_id,
        title:
          rc.conversation_id === "briefings"
            ? "Briefings"
            : (rc.preview || "Conversation").slice(0, 36),
        preview: rc.preview || "",
        lastAt: rc.last_at || "",
        count: rc.message_count || 0,
        remote: true,
      });
    }
  }
  const conversations = Array.from(localConvsMap.values()).sort((a, b) =>
    String(b.lastAt).localeCompare(String(a.lastAt)),
  );

  const orbVisualState =
    agentStatus.state && agentStatus.state !== "idle"
      ? "busy"
      : unread && !(quickWindow && quickWindow.isVisible())
        ? "attention"
        : "idle";

  return {
    deviceId: cfg.deviceId,
    serverUrl: cfg.serverUrl,
    hasToken: Boolean(cfg.authToken),
    screenContextEnabled: cfg.screenContextEnabled,
    uiActionsAllowed: false,
    orbEnabled: cfg.orbEnabled,
    orbDockSide: cfg.orbDockSide,
    activeConversationId: activeId,
    connection: wsClient.status,
    agentStatus,
    orbVisualState,
    unread,
    foregroundApp: lastForegroundApp,
    messages,
    conversations,
    diagnostics: diagnosticsText,
    logs,
    appVersion: app.getVersion(),
  };
}

function broadcastState() {
  const payload = buildRendererState();
  for (const win of [mainWindow, orbWindow, quickWindow]) {
    if (win && !win.isDestroyed()) {
      win.webContents.send("mote:state", payload);
    }
  }
}

function createTrayIcon() {
  // 16x16 clean Google-blue & white Mote spark PNG via SVG data URL
  const svg = `<svg xmlns="http://www.w3.org/2000/svg" width="32" height="32" viewBox="0 0 32 32">
    <defs>
      <linearGradient id="g" x1="0" y1="0" x2="1" y2="1">
        <stop offset="0%" stop-color="#4285F4"/>
        <stop offset="50%" stop-color="#1A73E8"/>
        <stop offset="100%" stop-color="#34A853"/>
      </linearGradient>
    </defs>
    <circle cx="16" cy="16" r="14" fill="url(#g)"/>
    <path d="M16 7 L18.4 13.6 L25 16 L18.4 18.4 L16 25 L13.6 18.4 L7 16 L13.6 13.6 Z" fill="#FFFFFF"/>
  </svg>`;
  const img = nativeImage.createFromDataURL(
    `data:image/svg+xml;base64,${Buffer.from(svg).toString("base64")}`,
  );
  return img.resize({ width: 16, height: 16 });
}

function createMainWindow() {
  if (mainWindow && !mainWindow.isDestroyed()) {
    mainWindow.show();
    mainWindow.focus();
    unread = false;
    broadcastState();
    return;
  }
  mainWindow = new BrowserWindow({
    width: 980,
    height: 680,
    minWidth: 720,
    minHeight: 520,
    title: "Mote",
    backgroundColor: "#F8F9FA",
    autoHideMenuBar: true,
    webPreferences: {
      preload: path.join(__dirname, "preload.js"),
      contextIsolation: true,
      nodeIntegration: false,
    },
  });
  mainWindow.loadFile(path.join(__dirname, "..", "renderer", "index.html"));
  mainWindow.on("focus", () => {
    unread = false;
    broadcastState();
  });
  mainWindow.on("close", (e) => {
    if (!isQuitting && store.getSettings().orbEnabled) {
      e.preventDefault();
      mainWindow.hide();
    }
  });
  mainWindow.on("closed", () => {
    mainWindow = null;
  });
}

function orbBoundsForSaved() {
  const cfg = store.getSettings();
  const display = screen.getPrimaryDisplay();
  const area = display.workArea;
  const size = 84;
  const x = cfg.orbDockSide === "left" ? area.x + 6 : area.x + area.width - size - 6;
  const y = Math.round(area.y + area.height * cfg.orbYRatio);
  return {
    x,
    y: Math.max(area.y + 8, Math.min(area.y + area.height - size - 8, y)),
    width: size,
    height: size,
  };
}

function createOrbWindow() {
  if (!store.getSettings().orbEnabled) return;
  if (orbWindow && !orbWindow.isDestroyed()) {
    orbWindow.show();
    return;
  }
  const bounds = orbBoundsForSaved();
  orbWindow = new BrowserWindow({
    ...bounds,
    frame: false,
    transparent: true,
    alwaysOnTop: true,
    skipTaskbar: true,
    resizable: false,
    hasShadow: false,
    focusable: false,
    webPreferences: {
      preload: path.join(__dirname, "preload.js"),
      contextIsolation: true,
      nodeIntegration: false,
    },
  });
  orbWindow.setAlwaysOnTop(true, "screen-saver");
  orbWindow.setVisibleOnAllWorkspaces(true, { visibleOnFullScreen: true });
  orbWindow.loadFile(path.join(__dirname, "..", "renderer", "orb.html"));
  orbWindow.once("ready-to-show", () => {
    if (orbWindow && !orbWindow.isDestroyed()) {
      orbWindow.showInactive();
    }
  });
  orbWindow.on("closed", () => {
    orbWindow = null;
  });
}

function destroyOrbWindow() {
  if (orbWindow && !orbWindow.isDestroyed()) {
    orbWindow.close();
    orbWindow = null;
  }
  if (quickWindow && !quickWindow.isDestroyed()) {
    quickWindow.hide();
  }
}

function positionQuickWindow() {
  if (!quickWindow || quickWindow.isDestroyed() || !orbWindow || orbWindow.isDestroyed()) return;
  const orb = orbWindow.getBounds();
  const display = screen.getDisplayNearestPoint({ x: orb.x, y: orb.y });
  const area = display.workArea;
  const w = 410;
  const h = 540;
  const dockLeft = orb.x + orb.width / 2 < area.x + area.width / 2;
  let x = dockLeft ? orb.x + orb.width + 10 : orb.x - w - 10;
  x = Math.max(area.x + 12, Math.min(area.x + area.width - w - 12, x));
  let y = orb.y - 80;
  y = Math.max(area.y + 12, Math.min(area.y + area.height - h - 12, y));
  quickWindow.setBounds({ x, y, width: w, height: h });
}

function toggleQuickWindow() {
  if (quickWindow && !quickWindow.isDestroyed() && quickWindow.isVisible()) {
    quickWindow.hide();
    broadcastState();
    return;
  }
  if (!quickWindow || quickWindow.isDestroyed()) {
    quickWindow = new BrowserWindow({
      width: 410,
      height: 540,
      frame: false,
      transparent: true,
      alwaysOnTop: true,
      skipTaskbar: true,
      resizable: false,
      hasShadow: false,
      show: false,
      webPreferences: {
        preload: path.join(__dirname, "preload.js"),
        contextIsolation: true,
        nodeIntegration: false,
      },
    });
    quickWindow.setAlwaysOnTop(true, "screen-saver");
    quickWindow.loadFile(path.join(__dirname, "..", "renderer", "quick.html"));
    quickWindow.on("blur", () => {
      if (quickWindow && !quickWindow.isDestroyed() && quickWindow.isVisible()) {
        quickWindow.hide();
        broadcastState();
      }
    });
    quickWindow.on("closed", () => {
      quickWindow = null;
    });
    quickWindow.once("ready-to-show", () => {
      positionQuickWindow();
      quickWindow.show();
      quickWindow.focus();
      unread = false;
      broadcastState();
    });
    return;
  }
  positionQuickWindow();
  quickWindow.show();
  quickWindow.focus();
  unread = false;
  broadcastState();
}

async function pollScreenOnce({ force = false } = {}) {
  const cfg = store.getSettings();
  if (!cfg.screenContextEnabled || wsClient.status.state !== "ready") return;
  const snapshot = await captureActiveWindow({ skipOwnWindow: true });
  if (!snapshot || snapshot.skippedOwn) return;
  lastForegroundApp = snapshot.foregroundApp;
  if (force || snapshot.tree.screen_id !== lastSentScreenId) {
    lastSentScreenId = snapshot.tree.screen_id;
    wsClient.sendUiTree(snapshot.tree);
  }
}

function startScreenLoop() {
  stopScreenLoop();
  if (!store.getSettings().screenContextEnabled) return;
  pollScreenOnce({ force: true });
  screenTimer = setInterval(() => {
    pollScreenOnce({ force: false });
  }, 2200);
}

function stopScreenLoop() {
  if (screenTimer) {
    clearInterval(screenTimer);
    screenTimer = null;
  }
}

function setupIpc() {
  ipcMain.handle("mote:get-state", () => buildRendererState());

  ipcMain.handle("mote:save-config", (_e, { serverUrl, authToken }) => {
    const existing = store.getSettings();
    const tokenToSave = authToken === "__KEEP__" ? existing.authToken : authToken;
    store.updateConfig({ serverUrl, authToken: tokenToSave });
    addLog("Connection config saved (token encrypted with OS storage).");
    wsClient.connect();
    broadcastState();
    return buildRendererState();
  });

  ipcMain.handle("mote:connect", () => {
    wsClient.connect();
    return buildRendererState();
  });

  ipcMain.handle("mote:disconnect", () => {
    wsClient.disconnect();
    return buildRendererState();
  });

  ipcMain.handle("mote:send-message", async (_e, text) => {
    const cfg = store.getSettings();
    if (cfg.screenContextEnabled) {
      await pollScreenOnce({ force: false });
    }
    const sent = wsClient.sendUserMessage(text, {
      conversationId: cfg.activeConversationId,
      foregroundApp: lastForegroundApp,
    });
    if (!sent) {
      addLog("Send failed: WebSocket is not connected.");
      throw new Error("Not connected to backend.");
    }
    store.addMessage({
      id: sent.client_msg_id,
      text: sent.text,
      fromUser: true,
      timestamp: new Date().toISOString(),
      detail: "",
      conversationId: cfg.activeConversationId,
    });
    broadcastState();
    return true;
  });

  ipcMain.handle("mote:cancel-task", () => {
    const ok = wsClient.sendCancel();
    addLog(ok ? "Sent request to stop current task." : "Stop failed: not connected.");
    return ok;
  });

  ipcMain.handle("mote:set-screen-context", (_e, enabled) => {
    store.setScreenContextEnabled(enabled);
    lastSentScreenId = "";
    if (enabled) {
      startScreenLoop();
      addLog("Screen reading enabled (mouse/keyboard control remains permanently disabled).");
    } else {
      stopScreenLoop();
      addLog("Screen reading disabled.");
    }
    if (wsClient.status.state !== "disconnected") {
      wsClient.connect();
    }
    broadcastState();
    return buildRendererState();
  });

  ipcMain.handle("mote:set-orb-enabled", (_e, enabled) => {
    store.setOrbEnabled(enabled);
    if (enabled) {
      createOrbWindow();
    } else {
      destroyOrbWindow();
    }
    broadcastState();
    return buildRendererState();
  });

  ipcMain.handle("mote:new-chat", () => {
    const nextId = `conv-${crypto.randomUUID().slice(0, 8)}`;
    store.setActiveConversation(nextId);
    broadcastState();
    return buildRendererState();
  });

  ipcMain.handle("mote:select-conversation", async (_e, conversationId) => {
    store.setActiveConversation(conversationId);
    if (store.getMessages(conversationId).length === 0) {
      try {
        const res = await wsClient.httpRequest(
          `/history?conversation_id=${encodeURIComponent(conversationId)}&limit=200`,
        );
        const mapped = (res.messages || []).map((m) => ({
          id: `srv-${m.id}`,
          text: m.text,
          fromUser: m.role === "user",
          timestamp: m.at || new Date().toISOString(),
          detail: m.mode || "",
          conversationId,
        }));
        store.mergeMessages(conversationId, mapped);
      } catch (err) {
        addLog(`Failed to load conversation: ${err.message}`);
      }
    }
    broadcastState();
    return buildRendererState();
  });

  ipcMain.handle("mote:sync-conversations", async () => {
    try {
      const res = await wsClient.httpRequest("/history/conversations?limit=50");
      remoteConversations = res.conversations || [];
    } catch (err) {
      addLog(`Failed to sync history list: ${err.message}`);
    }
    broadcastState();
    return buildRendererState();
  });

  ipcMain.handle("mote:clear-history", async () => {
    store.clearMessages();
    remoteConversations = [];
    try {
      await wsClient.httpRequest("/history", { method: "DELETE" });
      addLog("Cleared local and server history.");
    } catch (err) {
      addLog(`Local history cleared; server delete failed: ${err.message}`);
    }
    broadcastState();
    return buildRendererState();
  });

  ipcMain.handle("mote:refresh-diagnostics", async () => {
    try {
      const data = await wsClient.httpRequest("/status");
      diagnosticsText = JSON.stringify(data, null, 2);
    } catch (err) {
      diagnosticsText = `Failed to fetch /status: ${err.message}`;
    }
    broadcastState();
    return buildRendererState();
  });

  ipcMain.handle("mote:open-main", () => {
    if (quickWindow && !quickWindow.isDestroyed()) quickWindow.hide();
    createMainWindow();
  });

  ipcMain.handle("mote:toggle-quick", () => toggleQuickWindow());
  ipcMain.handle("mote:close-quick", () => {
    if (quickWindow && !quickWindow.isDestroyed()) quickWindow.hide();
    broadcastState();
  });

  ipcMain.on("mote:orb-drag-start", () => {
    if (!orbWindow || orbWindow.isDestroyed()) return;
    const b = orbWindow.getBounds();
    dragOrigin = { x: b.x, y: b.y };
  });

  ipcMain.on("mote:orb-drag-move", (_e, { dx, dy }) => {
    if (!orbWindow || orbWindow.isDestroyed() || !dragOrigin) return;
    orbWindow.setPosition(Math.round(dragOrigin.x + dx), Math.round(dragOrigin.y + dy));
  });

  ipcMain.on("mote:orb-drag-end", () => {
    dragOrigin = null;
    if (!orbWindow || orbWindow.isDestroyed()) return;
    const b = orbWindow.getBounds();
    const display = screen.getDisplayNearestPoint({ x: b.x + b.width / 2, y: b.y + b.height / 2 });
    const area = display.workArea;
    const dockLeft = b.x + b.width / 2 < area.x + area.width / 2;
    const targetX = dockLeft ? area.x + 6 : area.x + area.width - b.width - 6;
    const targetY = Math.max(area.y + 8, Math.min(area.y + area.height - b.height - 8, b.y));
    orbWindow.setPosition(targetX, targetY);
    const yRatio = (targetY - area.y) / Math.max(1, area.height);
    store.setOrbPosition(dockLeft ? "left" : "right", yRatio);
    broadcastState();
  });

  ipcMain.on("mote:orb-hover", () => {
    // reserved for future hover effects
  });
}

app.whenReady().then(() => {
  store = new AppStore({ userDataDir: app.getPath("userData"), safeStorage });
  wsClient = new MoteWsClient({
    getSettings: () => store.getSettings(),
    saveSeqState: (seqState) => store.saveSeqState(seqState),
    appVersion: app.getVersion(),
  });

  wsClient.on("status", () => {
    if (wsClient.status.state === "ready") {
      lastSentScreenId = "";
      startScreenLoop();
    } else {
      stopScreenLoop();
    }
    broadcastState();
  });
  wsClient.on("log", (msg) => addLog(msg));
  wsClient.on("agent_status", (status) => {
    agentStatus = status;
    broadcastState();
  });
  wsClient.on("agent_reply", (data) => {
    const convId = data.conversation_id || "default";
    store.addMessage({
      id: data.message_id,
      text: data.text,
      fromUser: false,
      timestamp: new Date().toISOString(),
      detail: `${data.mode || "fast"} · ${data.finish_reason || "stop"}`,
      conversationId: convId,
    });
    const quickVisible = quickWindow && !quickWindow.isDestroyed() && quickWindow.isVisible();
    const mainFocused = mainWindow && !mainWindow.isDestroyed() && mainWindow.isFocused();
    if (!quickVisible && !mainFocused) unread = true;
    broadcastState();
  });
  wsClient.on("proactive_push", (data) => {
    const convId = data.conversation_id || "briefings";
    store.addMessage({
      id: data.message_id,
      text: data.text,
      fromUser: false,
      timestamp: new Date().toISOString(),
      detail: data.title || data.kind || "Briefing",
      conversationId: convId,
    });
    unread = true;
    broadcastState();
  });

  setupIpc();

  tray = new Tray(createTrayIcon());
  tray.setToolTip("Mote Assistant");
  tray.setContextMenu(
    Menu.buildFromTemplate([
      { label: "Open Mote", click: () => createMainWindow() },
      { label: "Toggle Quick Panel", click: () => toggleQuickWindow() },
      { type: "separator" },
      {
        label: "Quit Mote",
        click: () => {
          isQuitting = true;
          app.quit();
        },
      },
    ]),
  );
  tray.on("click", () => createMainWindow());

  createMainWindow();
  createOrbWindow();

  const cfg = store.getSettings();
  if (cfg.serverUrl && cfg.authToken) {
    wsClient.connect();
  }
});

app.on("before-quit", () => {
  isQuitting = true;
  stopScreenLoop();
  if (wsClient) wsClient.disconnect();
});
