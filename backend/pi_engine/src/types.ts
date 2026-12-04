export type AgentOrigin = "user_interactive" | "scheduled_routine";

export interface RunPolicy {
  mobile_ui: boolean;
  read_only: boolean;
  web: boolean;
  origin: AgentOrigin;
}

/** Tool definition owned by the Python shell (name + JSON schema). */
export interface ToolDefinition {
  name: string;
  description: string;
  parameters: Record<string, unknown>;
}

export interface RunRequest {
  request_id: string;
  device_id: string;
  turn_id: string;
  conversation_id?: string;
  mode: "fast" | "reasoning";
  model: string;
  thinking_level?: string;
  system_prompt: string;
  user_text: string;
  tools: ToolDefinition[];
  policy: RunPolicy;
  bridge_url: string;
  bridge_token: string;
  status_url?: string;
  delta_url?: string;
  reply_to?: string;
  timeout_ms?: number;
}

export interface RunResult {
  request_id: string;
  text: string;
  model: string;
  mode: string;
  tool_calls: number;
}
