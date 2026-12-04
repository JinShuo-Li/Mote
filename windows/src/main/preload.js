const { contextBridge, ipcRenderer } = require("electron");

contextBridge.exposeInMainWorld("moteApi", {
  getState: () => ipcRenderer.invoke("mote:get-state"),
  saveConfig: (payload) => ipcRenderer.invoke("mote:save-config", payload),
  connect: () => ipcRenderer.invoke("mote:connect"),
  disconnect: () => ipcRenderer.invoke("mote:disconnect"),
  sendMessage: (text) => ipcRenderer.invoke("mote:send-message", text),
  cancelTask: () => ipcRenderer.invoke("mote:cancel-task"),
  setScreenContext: (enabled) => ipcRenderer.invoke("mote:set-screen-context", enabled),
  setThinkingEffort: (effort) => ipcRenderer.invoke("mote:set-thinking-effort", effort),
  setOrbEnabled: (enabled) => ipcRenderer.invoke("mote:set-orb-enabled", enabled),
  newChat: () => ipcRenderer.invoke("mote:new-chat"),
  selectConversation: (id) => ipcRenderer.invoke("mote:select-conversation", id),
  syncConversations: () => ipcRenderer.invoke("mote:sync-conversations"),
  deleteConversation: (id) => ipcRenderer.invoke("mote:delete-conversation", id),
  clearHistory: () => ipcRenderer.invoke("mote:clear-history"),
  refreshDiagnostics: () => ipcRenderer.invoke("mote:refresh-diagnostics"),
  openMainWindow: () => ipcRenderer.invoke("mote:open-main"),
  toggleQuickPanel: () => ipcRenderer.invoke("mote:toggle-quick"),
  closeQuickPanel: () => ipcRenderer.invoke("mote:close-quick"),
  orbDragStart: () => ipcRenderer.send("mote:orb-drag-start"),
  orbDragMove: (dx, dy) => ipcRenderer.send("mote:orb-drag-move", { dx, dy }),
  orbDragEnd: () => ipcRenderer.send("mote:orb-drag-end"),
  orbHover: (hovering) => ipcRenderer.send("mote:orb-hover", hovering),
  onStateUpdate: (cb) => {
    const handler = (_event, state) => cb(state);
    ipcRenderer.on("mote:state", handler);
    return () => ipcRenderer.removeListener("mote:state", handler);
  },
});
