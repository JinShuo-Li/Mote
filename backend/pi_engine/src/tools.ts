import type { AgentTool } from "@earendil-works/pi-agent-core";

import type { AgentOrigin, RunPolicy } from "./types.js";

/** Local tools that never execute on the phone. */
export const READ_ONLY_TOOLS = new Set([
  "reply",
  "search_memory",
  "list_tasks",
  "web_search",
  "web_fetch",
]);
export const SIDE_EFFECT_TOOLS = new Set(["remember", "schedule_task", "cancel_task"]);
export const UI_TOOLS = new Set([
  "tap_node",
  "tap",
  "swipe",
  "input_text",
  "back",
  "home",
  "open_app",
]);

export interface BridgeContext {
  url: string;
  token: string;
  deviceId: string;
  turnId: string;
  origin: AgentOrigin;
  userText: string;
  timeoutMs: number;
}

export class PiBridge {
  constructor(private readonly context: BridgeContext) {}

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

function makeTool(
  name: string,
  label: string,
  description: string,
  parameters: ToolParameters,
  execute: AgentTool<any>["execute"],
): AgentTool<any> {
  return {
    name,
    label,
    description,
    parameters,
    executionMode: "sequential",
    execute,
  };
}

function bridgeTool(
  bridge: PiBridge,
  name: string,
  label: string,
  description: string,
  parameters: ToolParameters,
): AgentTool<any> {
  return makeTool(name, label, description, parameters, async (_id, params) => {
    const result = await bridge.call(name, params as Record<string, unknown>);
    return {
      content: [
        {
          type: "text" as const,
          text: JSON.stringify(result, null, 0),
        },
      ],
      details: { tool: name },
    };
  });
}

const objectSchema = (
  properties: Record<string, unknown>,
  required: string[] = [],
): ToolParameters => ({
  type: "object",
  properties,
  required,
  additionalProperties: false,
});

/**
 * Build the tool loadout allowed by the policy. Python enforces the same
 * policy again at the bridge endpoint, so this is the first of two gates.
 */
export function buildTools(
  policy: RunPolicy,
  bridge: PiBridge,
  onReply: (text: string) => void,
): AgentTool<any>[] {
  const origin = policy.origin;
  const tools: AgentTool<any>[] = [
    makeTool(
      "reply",
      "Reply",
      "向用户发送最终文本回复并结束本轮任务。",
      objectSchema({ text: { type: "string", description: "给用户的简洁中文回复" } }, [
        "text",
      ]),
      async (_id, params) => {
        const text = String((params as { text?: unknown }).text ?? "").trim();
        if (!text) throw new Error("reply.text must not be empty");
        onReply(text);
        return {
          content: [{ type: "text" as const, text: "reply sent" }],
          details: {},
          terminate: true,
        };
      },
    ),
    bridgeTool(
      bridge,
      "search_memory",
      "Search Memory",
      "搜索历史对话和用户偏好，找回之前提过的信息。",
      objectSchema({ query: { type: "string", description: "搜索关键词" } }, ["query"]),
    ),
    bridgeTool(
      bridge,
      "list_tasks",
      "List Tasks",
      "列出当前设备的所有定时任务及其下次运行时间。",
      objectSchema({}),
    ),
  ];

  if (policy.web) {
    tools.push(
      bridgeTool(
        bridge,
        "web_search",
        "Web Search",
        "搜索公开网页。适合查询新闻、天气、汇率、实时信息；返回标题、链接和摘要。",
        objectSchema(
          {
            query: { type: "string", description: "搜索关键词" },
            max_results: { type: "integer", description: "结果数量，默认 5，最多 10" },
          },
          ["query"],
        ),
      ),
      bridgeTool(
        bridge,
        "web_fetch",
        "Web Fetch",
        "抓取一个公开网页并提取正文。只允许本轮用户消息或搜索结果中的链接。",
        objectSchema(
          {
            url: { type: "string", description: "完整 http/https 链接" },
            max_chars: { type: "integer", description: "正文最大字符数，默认 8000" },
          },
          ["url"],
        ),
      ),
    );
  }

  if (!policy.read_only) {
    tools.push(
      bridgeTool(
        bridge,
        "remember",
        "Remember",
        "保存用户的长期偏好或事实。",
        objectSchema(
          {
            key: { type: "string", description: "简短键名" },
            value: { type: "string", description: "值" },
          },
          ["key", "value"],
        ),
      ),
      bridgeTool(
        bridge,
        "schedule_task",
        "Schedule Task",
        "创建后台定时任务，触发后通过 proactive_push 推送简报。cron 为 5 段式。",
        objectSchema(
          {
            name: { type: "string" },
            cron: { type: "string", description: "分 时 日 月 周" },
            prompt: { type: "string" },
            timezone: { type: "string" },
          },
          ["name", "cron", "prompt"],
        ),
      ),
      bridgeTool(
        bridge,
        "cancel_task",
        "Cancel Task",
        "按 task_id 取消一个定时任务。",
        objectSchema({ task_id: { type: "string" } }, ["task_id"]),
      ),
    );
  }

  if (policy.mobile_ui && origin === "user_interactive" && !policy.read_only) {
    tools.push(
      bridgeTool(
        bridge,
        "tap_node",
        "Tap Node",
        "按最新 ui_tree 的 node_id 精确点击节点。优先使用本工具，坐标由服务端解析。",
        objectSchema({ node_id: { type: "string", description: "目标节点 id，例如 n-17" } }, [
          "node_id",
        ]),
      ),
      bridgeTool(
        bridge,
        "tap",
        "Tap",
        "点击屏幕坐标，坐标必须来自最新 ui_tree 节点的 center。",
        objectSchema(
          {
            x: { type: "integer" },
            y: { type: "integer" },
            target_text: { type: "string" },
            node_id: { type: "string" },
          },
          ["x", "y"],
        ),
      ),
      bridgeTool(
        bridge,
        "swipe",
        "Swipe",
        "从起点滑动到终点。",
        objectSchema(
          {
            start_x: { type: "integer" },
            start_y: { type: "integer" },
            end_x: { type: "integer" },
            end_y: { type: "integer" },
            duration_ms: { type: "integer" },
          },
          ["start_x", "start_y", "end_x", "end_y"],
        ),
      ),
      bridgeTool(
        bridge,
        "input_text",
        "Input Text",
        "向当前焦点输入框输入文本。",
        objectSchema(
          {
            text: { type: "string" },
            submit: { type: "boolean" },
          },
          ["text"],
        ),
      ),
      bridgeTool(
        bridge,
        "back",
        "Back",
        "执行系统返回。",
        objectSchema({}),
      ),
      bridgeTool(
        bridge,
        "home",
        "Home",
        "回到手机桌面。",
        objectSchema({}),
      ),
      bridgeTool(
        bridge,
        "open_app",
        "Open App",
        "按包名或应用名打开应用。",
        objectSchema({ package: { type: "string" }, app_name: { type: "string" } }),
      ),
    );
  }

  return tools;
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
