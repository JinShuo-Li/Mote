import { createServer, type IncomingMessage, type ServerResponse } from "node:http";
import process from "node:process";

import { runAgent } from "./agent.js";
import type { RunRequest } from "./types.js";

const HOST = process.env.PI_ENGINE_HOST || "127.0.0.1";
const PORT = Number(process.env.PI_ENGINE_PORT || 8788);
const TOKEN = process.env.PI_ENGINE_TOKEN || "";
const MAX_BODY = 512 * 1024;
const MAX_CONCURRENCY = Number(process.env.PI_ENGINE_MAX_CONCURRENCY || 4);
const DEFAULT_TIMEOUT_MS = Number(process.env.PI_ENGINE_TIMEOUT_MS || 120_000);

if (!TOKEN) {
  console.error("PI_ENGINE_TOKEN is required");
  process.exit(1);
}
if (!process.env.OPENCODE_API_KEY) {
  console.warn("OPENCODE_API_KEY is empty; model calls will fail");
}

let activeRuns = 0;
let startedAt = Date.now();

function sendJson(response: ServerResponse, status: number, payload: unknown): void {
  const body = JSON.stringify(payload);
  response.writeHead(status, {
    "Content-Type": "application/json; charset=utf-8",
    "Content-Length": Buffer.byteLength(body),
  });
  response.end(body);
}

async function readJson(request: IncomingMessage): Promise<unknown> {
  const chunks: Buffer[] = [];
  let size = 0;
  for await (const chunk of request) {
    const buffer = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
    size += buffer.length;
    if (size > MAX_BODY) throw new Error("request body too large");
    chunks.push(buffer);
  }
  const text = Buffer.concat(chunks).toString("utf8");
  return text ? JSON.parse(text) : {};
}

function authorized(request: IncomingMessage): boolean {
  const header = request.headers.authorization || "";
  return header === `Bearer ${TOKEN}`;
}

function validateRunRequest(value: unknown): RunRequest {
  const request = value as Partial<RunRequest>;
  if (!request || typeof request !== "object") throw new Error("body must be an object");
  for (const key of [
    "request_id",
    "device_id",
    "turn_id",
    "model",
    "system_prompt",
    "user_text",
    "bridge_url",
    "bridge_token",
  ] as const) {
    if (typeof request[key] !== "string" || !request[key]) {
      throw new Error(`missing string field: ${key}`);
    }
  }
  if (request.mode !== "fast" && request.mode !== "reasoning") {
    throw new Error("mode must be fast or reasoning");
  }
  if (request.status_url !== undefined && typeof request.status_url !== "string") {
    throw new Error("status_url must be a string");
  }
  const policy = request.policy;
  if (!policy || typeof policy !== "object") throw new Error("policy is required");
  if (typeof policy.mobile_ui !== "boolean" || typeof policy.read_only !== "boolean") {
    throw new Error("policy flags must be boolean");
  }
  if (policy.origin !== "user_interactive" && policy.origin !== "scheduled_routine") {
    throw new Error("invalid policy.origin");
  }
  if (!Array.isArray(request.tools)) throw new Error("tools must be an array");
  for (const tool of request.tools) {
    if (
      !tool ||
      typeof tool.name !== "string" ||
      !tool.name ||
      typeof tool.description !== "string" ||
      typeof tool.parameters !== "object"
    ) {
      throw new Error("each tool needs name, description and parameters");
    }
  }
  return request as RunRequest;
}

const server = createServer(async (request, response) => {
  try {
    if (request.method === "GET" && request.url === "/health") {
      sendJson(response, 200, {
        status: "ok",
        engine: "pi-agent-core",
        node: process.version,
        uptime_s: Math.round((Date.now() - startedAt) / 1000),
        active_runs: activeRuns,
      });
      return;
    }

    if (!authorized(request)) {
      sendJson(response, 401, { ok: false, error: "unauthorized" });
      return;
    }

    if (request.method === "GET" && request.url === "/v1/ping") {
      sendJson(response, 200, { ok: true, engine: "pi-agent-core" });
      return;
    }

    if (request.method === "POST" && request.url === "/v1/run") {
      if (activeRuns >= MAX_CONCURRENCY) {
        sendJson(response, 429, { ok: false, error: "engine busy" });
        return;
      }
      const body = await readJson(request);
      const runRequest = validateRunRequest(body);
      runRequest.timeout_ms = runRequest.timeout_ms || DEFAULT_TIMEOUT_MS;
      activeRuns += 1;
      try {
        const result = await runAgent(runRequest);
        sendJson(response, 200, { ok: true, result });
      } finally {
        activeRuns -= 1;
      }
      return;
    }

    sendJson(response, 404, { ok: false, error: "not found" });
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error);
    console.error("pi-engine request failed:", message);
    sendJson(response, 500, { ok: false, error: message });
  }
});

server.listen(PORT, HOST, () => {
  startedAt = Date.now();
  console.log(`mote-agent pi engine listening on http://${HOST}:${PORT}`);
});

function shutdown(signal: string): void {
  console.log(`pi engine shutting down (${signal})`);
  server.close(() => process.exit(0));
  setTimeout(() => process.exit(1), 5000).unref();
}

process.on("SIGTERM", () => shutdown("SIGTERM"));
process.on("SIGINT", () => shutdown("SIGINT"));
