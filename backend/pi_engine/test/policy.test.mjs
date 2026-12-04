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

const MANIFEST = [
  {
    name: "reply",
    description: "Send final reply to user",
    parameters: { type: "object", properties: { text: { type: "string" } }, required: ["text"] },
  },
  {
    name: "search_memory",
    description: "Search memory",
    parameters: { type: "object", properties: { query: { type: "string" } }, required: ["query"] },
  },
  {
    name: "remember",
    description: "Remember preference",
    parameters: { type: "object", properties: {} },
  },
  {
    name: "tap",
    description: "Tap",
    parameters: { type: "object", properties: {} },
  },
];

test("tools are built from the Python manifest", () => {
  const tools = buildTools(MANIFEST, bridge, () => {});
  assert.deepEqual(
    tools.map((tool) => tool.name),
    ["reply", "search_memory", "remember", "tap"],
  );
  assert.equal(tools[0].description, "Send final reply to user");
});

test("reply terminates and reports the text", async () => {
  let replied = "";
  const reply = buildTools(MANIFEST, bridge, (text) => {
    replied = text;
  })[0];
  const result = await reply.execute("call-1", { text: "Hello" });
  assert.equal(replied, "Hello");
  assert.equal(result.terminate, true);
});

test("allowedToolNames applies defense in depth", () => {
  const tools = buildTools(MANIFEST, bridge, () => {});
  const routine = allowedToolNames(
    { mobile_ui: true, read_only: true, origin: "scheduled_routine" },
    tools,
  );
  assert.equal(routine.has("tap"), false);
  assert.equal(routine.has("remember"), false);
  assert.equal(routine.has("reply"), true);

  const relaxed = allowedToolNames(
    { mobile_ui: true, read_only: false, origin: "scheduled_routine" },
    tools,
  );
  assert.equal(relaxed.has("tap"), false);
  assert.equal(relaxed.has("remember"), true);
});
