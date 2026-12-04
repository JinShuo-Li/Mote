import test from "node:test";
import assert from "node:assert/strict";
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const {
  buildHello,
  buildUnsupportedActionResult,
  buildUserMessage,
  computeScreenId,
  normalizeServerUrl,
  wsToHttpBase,
} = require("../src/main/protocol.js");

test("hello always identifies platform=windows with ui_actions=false", () => {
  const hello = buildHello({
    deviceId: "windows-abc123",
    appVersion: "0.1.0",
    lastReceivedSeq: 12,
    screenContextEnabled: true,
    conversationId: "conv-1",
  });
  assert.equal(hello.platform, "windows");
  assert.equal(hello.capabilities.screen_context, true);
  assert.equal(hello.capabilities.ui_actions, false);
  assert.equal(hello.last_received_seq, 12);
});

test("unsupported action result always reports unsupported", () => {
  const res = buildUnsupportedActionResult("act-99");
  assert.equal(res.action_id, "act-99");
  assert.equal(res.status, "unsupported");
  assert.equal(res.screen_changed, false);
});

test("normalizeServerUrl enforces ws/wss and rejects query tokens", () => {
  assert.equal(normalizeServerUrl("ws://100.64.0.1:8787"), "ws://100.64.0.1:8787/ws");
  assert.equal(normalizeServerUrl("wss://pi.tail.ts.net/ws"), "wss://pi.tail.ts.net/ws");
  assert.equal(wsToHttpBase("wss://pi.tail.ts.net/ws"), "https://pi.tail.ts.net");
  assert.throws(() => normalizeServerUrl("http://127.0.0.1:8787/ws"));
  assert.throws(() => normalizeServerUrl("ws://127.0.0.1:8787/ws?token=abc"));
  assert.throws(() => normalizeServerUrl("ws://user:pass@127.0.0.1:8787/ws"));
});

test("computeScreenId is stable for identical snapshots and changes on edit", () => {
  const app = { package: "notepad", name: "Untitled - Notepad" };
  const nodes = [{ id: "n-1", text: "Hello", desc: "", focused: true }];
  const id1 = computeScreenId(app, nodes);
  const id2 = computeScreenId(app, nodes);
  const id3 = computeScreenId(app, [{ id: "n-1", text: "Hello!", desc: "", focused: true }]);
  assert.match(id1, /^scr-[0-9a-f]{16}$/);
  assert.equal(id1, id2);
  assert.notEqual(id1, id3);
});

test("buildUserMessage trims text and validates length", () => {
  const msg = buildUserMessage({ text: "  Hi Mote  ", conversationId: "c1" });
  assert.equal(msg.text, "Hi Mote");
  assert.equal(msg.input_mode, "text");
  assert.equal(msg.conversation_id, "c1");
  assert.throws(() => buildUserMessage({ text: "   " }));
});
