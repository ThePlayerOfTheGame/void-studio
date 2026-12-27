// Roblox Studio's tools for Pi, which has no MCP client of its own. assistants.sh copies this to Pi's extensions.
// Talks to studio-mcp.py, the same server the other assistants use.
import { spawn } from "node:child_process";
import { createInterface } from "node:readline";

export default function (pi: any) {
  let server: any, next = 0;
  const waiting = new Map<number, { resolve: (v: any) => void; reject: (e: Error) => void }>();

  const stop = () => {
    server?.stdin.end();
    server = undefined;
  };
  const request = (method: string, params: any = {}) =>
    new Promise<any>((resolve, reject) => {
      if (!server) return reject(new Error("The connection to Roblox Studio has ended"));
      const id = ++next;
      waiting.set(id, { resolve, reject });
      server.stdin.write(JSON.stringify({ jsonrpc: "2.0", id, method, params }) + "\n");
    });
  const start = () => {
    const child = spawn("python3", ["/opt/studio-droid/scripts/studio-mcp.py"], { stdio: ["pipe", "pipe", "ignore"] });
    server = child;
    const ended = () => {
      if (server === child) server = undefined;
      for (const w of waiting.values()) w.reject(new Error("The connection to Roblox Studio has ended"));
      waiting.clear();
    };
    child.on("error", ended);
    child.on("exit", ended);
    child.stdin.on("error", () => {});
    createInterface({ input: child.stdout }).on("line", (line) => {
      const reply = JSON.parse(line), w = waiting.get(reply.id);
      if (!w) return;
      waiting.delete(reply.id);
      if (reply.error) w.reject(new Error(reply.error.message));
      else w.resolve(reply.result);
    });
  };

  pi.on("session_start", async () => {
    stop();
    start();
    try {
      await request("initialize", { protocolVersion: "2025-06-18", capabilities: {}, clientInfo: { name: "pi", version: "1" } });
      for (const tool of (await request("tools/list")).tools)
        pi.registerTool({
          name: "roblox_studio_" + tool.name,
          label: "Studio: " + tool.name,
          description: tool.description || tool.name,
          parameters: tool.inputSchema,
          async execute(_id: string, params: any) {
            if (!server) start();
            const result = await request("tools/call", { name: tool.name, arguments: params });
            const content = (result.content || []).filter((c: any) => c.type === "text" || c.type === "image");
            if (result.isError) throw new Error(content.map((c: any) => c.text || "").join("\n") || "Studio tool failed");
            return { content, details: undefined };
          },
        });
    } catch {
      // Pi works without Studio.
    }
  });
  pi.on("session_shutdown", stop);
}
