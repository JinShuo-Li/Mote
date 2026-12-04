import type { AgentTool } from "@earendil-works/pi-agent-core";

import type { RunPolicy, ToolDefinition } from "./types.js";

/** Tools that never execute on the phone; kept for defense-in-depth filtering. */
export const UI_TOOLS = new Set([
  "tap_node",
  "tap",
  "swipe",
  "input_text",
  "back",
  "home",
  "open_app",
]);
export const SIDE_EFFECT_TOOLS = new Set(["remember", "schedule_task", "cancel_task"]);

export interface BridgeContext {
  url: string;
  token: string;
  deviceId: string;
  turnId: string;
  origin: RunPolicy["origin"];
  userText: string;
  timeoutMs: number;
  statusUrl?: string;
  deltaUrl?: string;
  replyTo?: string;
  conversationId?: string;
}

export class PiBridge {
  constructor(private readonly context: BridgeContext) {}

  /** Best-effort streaming text delta forwarded to the client. */
  async delta(text: string, reset = false): Promise<void> {
    if (!this.context.deltaUrl || !text) return;
    try {
      await fetch(this.context.deltaUrl, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-Pi-Engine-Token": this.context.token,
        },
        body: JSON.stringify({
          device_id: this.context.deviceId,
          turn_id: this.context.turnId,
          conversation_id: this.context.conversationId || "default",
          reply_to: this.context.replyTo || null,
          delta: text,
          reset,
        }),
        signal: AbortSignal.timeout(3000),
      });
    } catch {
      // Streaming is best-effort; final agent_reply is still persisted and delivered.
    }
  }

  /** Best-effort progress ping shown as `agent_status` on the phone. */
  async status(tool: string): Promise<void> {
    if (!this.context.statusUrl) return;
    try {
      await fetch(this.context.statusUrl, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-Pi-Engine-Token": this.context.token,
        },
        body: JSON.stringify({
          device_id: this.context.deviceId,
          turn_id: this.context.turnId,
          tool,
        }),
        signal: AbortSignal.timeout(3000),
      });
    } catch {
      // Progress is cosmetic; never fail a run because a ping was dropped.
    }
  }

  async call(tool: string, args: Record<string, unknown>): Promise<unknown> {
    const response = await fetch(this.context.url, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Pi-Engine-Token": this.context.token,
      },
      body: JSON.stringify({
        device_id: this.context.deviceId,
        turn_id: this.context.turnId,
        origin: this.context.origin,
        tool,
        arguments: args,
        user_text: this.context.userText,
      }),
      signal: AbortSignal.timeout(this.context.timeoutMs),
    });

    const text = await response.text();
    let payload: unknown;
    try {
      payload = text ? JSON.parse(text) : {};
    } catch {
      throw new Error(`bridge returned non-JSON (${response.status}): ${text.slice(0, 300)}`);
    }

    if (!response.ok) {
      throw new Error(`bridge HTTP ${response.status}: ${JSON.stringify(payload).slice(0, 300)}`);
    }
    const record = payload as { ok?: boolean; result?: unknown; error?: string };
    if (!record.ok) {
      throw new Error(record.error || "bridge rejected tool call");
    }
    return record.result;
  }
}

type ToolParameters = Record<string, unknown>;

function labelFor(name: string): string {
  return name
    .split("_")
    .map((part) => part.charAt(0).toUpperCase() + part.slice(1))
    .join(" ");
}

function bridgeTool(
  bridge: PiBridge,
  definition: ToolDefinition,
): AgentTool<any> {
  return {
    name: definition.name,
    label: labelFor(definition.name),
    description: definition.description,
    parameters: definition.parameters as ToolParameters,
    executionMode: "sequential",
    async execute(_id: string, params: unknown) {
      const result = await bridge.call(
        definition.name,
        (params ?? {}) as Record<string, unknown>,
      );
      return {
        content: [
          {
            type: "text" as const,
            text: JSON.stringify(result, null, 0),
          },
        ],
        details: { tool: definition.name },
      };
    },
  };
}

/**
 * Build the tool loadout from the schema Python sent with the run request.
 *
 * Python remains the single source of truth for names, descriptions and JSON
 * schemas; the Node engine only maps them onto the Pi tool interface and talks
 * back through the bridge. Python still re-checks policy and risk per call.
 */
export function buildTools(
  definitions: ToolDefinition[],
  bridge: PiBridge,
  onReply: (text: string) => void,
): AgentTool<any>[] {
  return definitions.map((definition) => {
    if (definition.name !== "reply") return bridgeTool(bridge, definition);
    return {
      name: "reply",
      label: "Reply",
      description: definition.description,
      parameters: definition.parameters as ToolParameters,
      executionMode: "sequential",
      async execute(_id: string, params: unknown) {
        const text = String((params as { text?: unknown })?.text ?? "").trim();
        if (!text) throw new Error("reply.text must not be empty");
        onReply(text);
        return {
          content: [{ type: "text" as const, text: "reply sent" }],
          details: {},
          terminate: true,
        };
      },
    };
  });
}

export function allowedToolNames(policy: RunPolicy, tools: AgentTool<any>[]): Set<string> {
  const names = new Set(tools.map((tool) => tool.name));
  // Defense in depth: never allow a phone action from a routine, even if a
  // future change accidentally adds it to the tool list.
  if (policy.origin === "scheduled_routine") {
    for (const name of UI_TOOLS) names.delete(name);
  }
  if (policy.read_only) {
    for (const name of SIDE_EFFECT_TOOLS) names.delete(name);
  }
  return names;
}
