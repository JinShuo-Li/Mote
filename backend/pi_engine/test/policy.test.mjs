import test from "node:test";
import assert from "node:assert/strict";

import { PiBridge, allowedToolNames, buildTools } from "../dist/tools.js";

const bridge = new PiBridge({
  url: "http://127.0.0.1:1/tool",
  token: "t",
  deviceId: "dev",
  turnId: "turn",
  origin: "user_interactive",
  userText: "",
  timeoutMs: 1000,
});

function names(policy) {
  return new Set(buildTools(policy, bridge, () => {}).map((tool) => tool.name));
}

test("interactive with mobile disabled has no UI tools", () => {
  const toolNames = names({ mobile_ui: false, read_only: false, origin: "user_interactive" });
  assert.equal(toolNames.has("tap"), false);
  assert.equal(toolNames.has("open_app"), false);
  assert.equal(toolNames.has("remember"), true);
});

test("interactive with mobile enabled exposes UI tools", () => {
  const toolNames = names({ mobile_ui: true, read_only: false, origin: "user_interactive" });
  for (const name of ["tap_node", "tap", "swipe", "input_text", "back", "home", "open_app"]) {
    assert.equal(toolNames.has(name), true, name);
  }
});

test("web tools are exposed only when enabled", () => {
  const withoutWeb = names({ mobile_ui: false, read_only: false, web: false, origin: "user_interactive" });
  assert.equal(withoutWeb.has("web_search"), false);
  const withWeb = names({ mobile_ui: false, read_only: false, web: true, origin: "user_interactive" });
  assert.equal(withWeb.has("web_search"), true);
  assert.equal(withWeb.has("web_fetch"), true);
});

test("scheduled read-only routine only gets read-only tools", () => {
  const toolNames = names({ mobile_ui: true, read_only: true, origin: "scheduled_routine" });
  assert.deepEqual([...toolNames].sort(), ["list_tasks", "reply", "search_memory"]);
});

test("scheduled routine never gets UI tools even when read-only is relaxed", () => {
  const toolNames = names({ mobile_ui: true, read_only: false, origin: "scheduled_routine" });
  assert.equal(toolNames.has("tap"), false);
  assert.equal(toolNames.has("schedule_task"), true);
});

test("allowedToolNames applies defense in depth", () => {
  const policy = { mobile_ui: true, read_only: true, origin: "scheduled_routine" };
  const tools = buildTools(policy, bridge, () => {});
  const allowed = allowedToolNames(policy, tools);
  assert.equal(allowed.has("tap"), false);
  assert.equal(allowed.has("remember"), false);
  assert.equal(allowed.has("reply"), true);
});
