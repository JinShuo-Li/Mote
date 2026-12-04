import { Agent, type ThinkingLevel } from "@earendil-works/pi-agent-core";
import { createModels } from "@earendil-works/pi-ai";
import { opencodeGoProvider } from "@earendil-works/pi-ai/providers/opencode-go";

import { PiBridge, allowedToolNames, buildTools } from "./tools.js";
import type { RunRequest, RunResult } from "./types.js";

export const MODELS = createModels();
MODELS.setProvider(opencodeGoProvider());

const THINKING_LEVELS = new Set([
  "off",
  "minimal",
  "low",
  "medium",
  "high",
  "xhigh",
  "max",
]);

function normalizeThinkingLevel(value: string | undefined): ThinkingLevel {
  if (value && THINKING_LEVELS.has(value)) return value as ThinkingLevel;
  return "low";
}

function extractAssistantText(message: unknown): string {
  const record = message as { role?: string; content?: unknown };
  if (record.role !== "assistant" || !Array.isArray(record.content)) return "";
  return record.content
    .filter(
      (part): part is { type: "text"; text: string } =>
        typeof part === "object" &&
        part !== null &&
        (part as { type?: unknown }).type === "text" &&
        typeof (part as { text?: unknown }).text === "string",
    )
    .map((part) => part.text)
    .join("")
    .trim();
}

export async function runAgent(request: RunRequest): Promise<RunResult> {
  const model = MODELS.getModel("opencode-go", request.model);
  if (!model) {
    throw new Error(`unknown OpenCode Go model: ${request.model}`);
  }

  const bridge = new PiBridge({
    url: request.bridge_url,
    token: request.bridge_token,
    deviceId: request.device_id,
    turnId: request.turn_id,
    origin: request.policy.origin,
    userText: request.user_text,
    timeoutMs: request.timeout_ms ?? 120_000,
    statusUrl: request.status_url,
    deltaUrl: request.delta_url,
    replyTo: request.reply_to,
    conversationId: request.conversation_id,
  });

  let replyText = "";
  let lastAssistantText = "";
  let toolCalls = 0;
  const tools = buildTools(request.tools ?? [], bridge, (text) => {
    replyText = text;
  });
  const allowed = allowedToolNames(request.policy, tools);

  const agent = new Agent({
    initialState: {
      systemPrompt: request.system_prompt,
      model,
      thinkingLevel: normalizeThinkingLevel(request.thinking_level),
      tools,
    },
    streamFn: MODELS.streamSimple.bind(MODELS),
    sessionId: request.request_id,
    identity: {
      attribution: {
        name: "mote-agent",
        url: "https://github.com/JinShuo-Li/Mote",
      },
    },
    toolExecution: "sequential",
    beforeToolCall: async ({ toolCall }) => {
      if (!allowed.has(toolCall.name)) {
        return {
          block: true,
          reason: `tool ${toolCall.name} is disabled by the server security policy`,
          terminate: true,
        };
      }
      return undefined;
    },
  });

  agent.subscribe((event: any) => {
    if (event.type === "message_update") {
      const ame = event.assistantMessageEvent;
      if (ame?.type === "text_delta" && typeof ame.delta === "string" && ame.delta) {
        void bridge.delta(ame.delta);
      }
    } else if (event.type === "message_end") {
      const text = extractAssistantText(event.message);
      if (text) lastAssistantText = text;
    } else if (event.type === "tool_execution_start") {
      toolCalls += 1;
      const name =
        (event as { toolName?: string; tool_call?: { name?: string } }).toolName ??
        (event as { tool_call?: { name?: string } }).tool_call?.name ??
        "";
      if (name) void bridge.status(name);
    }
  });

  let timedOut = false;
  const timeout = setTimeout(() => {
    timedOut = true;
    agent.abort();
  }, request.timeout_ms ?? 120_000);

  try {
    await agent.prompt(request.user_text);
  } finally {
    clearTimeout(timeout);
  }

  if (timedOut) {
    throw new Error("Pi agent run timed out");
  }
  const errorMessage = agent.state.errorMessage;
  if (errorMessage) {
    throw new Error(`Pi agent error: ${errorMessage}`);
  }

  const text = (replyText || lastAssistantText || "").trim();
  return {
    request_id: request.request_id,
    text,
    model: request.model,
    mode: request.mode,
    tool_calls: toolCalls,
  };
}
