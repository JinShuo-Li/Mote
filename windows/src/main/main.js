const crypto = require("node:crypto");
const path = require("node:path");
const {
  app,
  BrowserWindow,
  Menu,
  Notification,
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
let streamingDraft = null;
let unread = false;
let lastForegroundApp = null;
let lastSentScreenId = "";
let screenTimer = null;
let dragOrigin = null;
let lastQuickShownAt = 0;

function circleShape(diameter) {
  const r = diameter / 2;
  const rects = [];
  for (let y = 0; y < diameter; y++) {
    const dy = y + 0.5 - r;
    const dx = Math.sqrt(Math.max(0, r * r - dy * dy));
    const left = Math.max(0, Math.floor(r - dx));
    const right = Math.min(diameter, Math.ceil(r + dx));
    if (right > left) {
      rects.push({ x: left, y, width: right - left, height: 1 });
    }
  }
  return rects;
}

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
    thinkingEffort: cfg.thinkingEffort || "low",
    uiActionsAllowed: false,
    orbEnabled: cfg.orbEnabled,
    orbDockSide: cfg.orbDockSide,
    activeConversationId: activeId,
    connection: wsClient.status,
    agentStatus,
    streamingDraft:
      streamingDraft && streamingDraft.conversationId === activeId ? streamingDraft : null,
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
  const size = 16;
  const buf = Buffer.alloc(size * size * 4);
  const cx = 7.5;
  const cy = 7.5;
  for (let y = 0; y < size; y++) {
    for (let x = 0; x < size; x++) {
      const dx = x - cx;
      const dy = y - cy;
      const dist = Math.hypot(dx, dy);
      const idx = (y * size + x) * 4;
      if (dist <= 6.8) {
        // 4-point spark inside circle
        const ax = Math.abs(dx);
        const ay = Math.abs(dy);
        const inSpark = (ax + ay < 4.5 && (ax < 1.3 || ay < 1.3)) || (ax < 1.1 && ay < 1.1);
        if (inSpark) {
          buf[idx] = 255;
          buf[idx + 1] = 255;
          buf[idx + 2] = 255;
          buf[idx + 3] = 255;
        } else {
          // BGRA on Windows
          const t = (x + y) / (2 * size);
          buf[idx] = Math.round(232 - t * 149); // B
          buf[idx + 1] = Math.round(115 + t * 53); // G
          buf[idx + 2] = Math.round(26 + t * 26); // R
          buf[idx + 3] = 255;
        }
      }
    }
  }
  return nativeImage.createFromBitmap(buf, { width: size, height: size });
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
  const size = 56;
  const x = cfg.orbDockSide === "left" ? area.x : area.x + area.width - size;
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
    orbWindow.showInactive();
    return;
  }
  const bounds = orbBoundsForSaved();
  orbWindow = new BrowserWindow({
    ...bounds,
    frame: false,
    transparent: true,
    backgroundColor: "#00000000",
    alwaysOnTop: true,
    skipTaskbar: true,
    resizable: false,
    maximizable: false,
    minimizable: false,
    hasShadow: false,
    focusable: false,
    show: false,
    webPreferences: {
      preload: path.join(__dirname, "preload.js"),
      contextIsolation: true,
      nodeIntegration: false,
    },
  });
  orbWindow.setMenuBarVisibility(false);
  orbWindow.setAlwaysOnTop(true, "screen-saver");
  orbWindow.setVisibleOnAllWorkspaces(true, { visibleOnFullScreen: true });
  orbWindow.setShape(circleShape(56));
  orbWindow.loadFile(path.join(__dirname, "..", "renderer", "orb.html"));
  orbWindow.once("ready-to-show", () => {
    if (orbWindow && !orbWindow.isDestroyed()) {
      orbWindow.setShape(circleShape(56));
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
      backgroundColor: "#00000000",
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
    quickWindow.setMenuBarVisibility(false);
    quickWindow.setAlwaysOnTop(true, "screen-saver");
    quickWindow.loadFile(path.join(__dirname, "..", "renderer", "quick.html"));
    quickWindow.on("blur", () => {
      if (Date.now() - lastQuickShownAt < 300) return;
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
      lastQuickShownAt = Date.now();
      quickWindow.show();
      quickWindow.focus();
      unread = false;
      broadcastState();
    });
    return;
  }
  positionQuickWindow();
  lastQuickShownAt = Date.now();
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
      thinkingEffort: cfg.thinkingEffort,
    });
    if (!sent) {
      addLog("Send failed: WebSocket is not connected.");
      throw new Error("Not connected to backend.");
    }
    streamingDraft = null;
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
    streamingDraft = null;
    agentStatus = { state: "idle", detail: "" };
    addLog(ok ? "Sent request to stop current task." : "Stop failed: not connected.");
    broadcastState();
    return ok;
  });

  ipcMain.handle("mote:set-thinking-effort", (_e, effort) => {
    store.setThinkingEffort(effort);
    broadcastState();
    return buildRendererState();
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

  ipcMain.handle("mote:delete-conversation", async (_e, conversationId) => {
    store.deleteConversation(conversationId);
    remoteConversations = remoteConversations.filter((c) => c.conversation_id !== conversationId);
    try {
      await wsClient.httpRequest(`/history?conversation_id=${encodeURIComponent(conversationId)}`, {
        method: "DELETE",
      });
      addLog(`Deleted conversation ${conversationId}.`);
    } catch (err) {
      addLog(`Deleted local conversation; server delete failed: ${err.message}`);
    }
    broadcastState();
    return buildRendererState();
  });

  ipcMain.handle("mote:clear-history", async () => {
    store.clearMessages();
    remoteConversations = [];
    streamingDraft = null;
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
    const targetX = dockLeft ? area.x : area.x + area.width - b.width;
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
  wsClient.on("agent_reply_delta", (data) => {
    const convId = data.conversation_id || "default";
    const prevText =
      !data.reset && streamingDraft && streamingDraft.conversationId === convId
        ? streamingDraft.text
        : "";
    const nextText = prevText + String(data.delta || "");
    streamingDraft = {
      conversationId: convId,
      replyTo: data.reply_to || null,
      text: nextText,
      html: renderMarkdownSafe(nextText),
    };
    broadcastState();
  });
  wsClient.on("agent_reply", (data) => {
    const convId = data.conversation_id || "default";
    streamingDraft = null;
    agentStatus = { state: "idle", detail: "" };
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
    if (!quickVisible && !mainFocused) {
      unread = true;
      if (Notification.isSupported()) {
        const n = new Notification({
          title: "Mote",
          body: String(data.text || "").slice(0, 140),
        });
        n.on("click", () => createMainWindow());
        n.show();
      }
    }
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
    if (Notification.isSupported()) {
      const n = new Notification({
        title: data.title || "Mote Briefing",
        body: String(data.text || "").slice(0, 140),
      });
      n.on("click", () => createMainWindow());
      n.show();
    }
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
