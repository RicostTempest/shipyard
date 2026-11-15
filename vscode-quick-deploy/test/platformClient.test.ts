import { createServer, IncomingMessage, ServerResponse } from "node:http";
import { AddressInfo } from "node:net";
import * as path from "node:path";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { PlatformClient } from "../src/platformClient";

describe("platform client", () => {
  let server: ReturnType<typeof createServer>;
  let baseUrl: string;
  let uploadedBody = "";
  let modern = true;
  let deploymentPayload: unknown;
  let requestedPaths: string[];

  beforeEach(async () => {
    modern = true;
    requestedPaths = [];
    deploymentPayload = undefined;
    server = createServer(async (request: IncomingMessage, response: ServerResponse) => {
      const url = new URL(request.url ?? "/", "http://localhost");
      requestedPaths.push(url.pathname);
      response.setHeader("Content-Type", "application/json; charset=utf-8");
      if (url.pathname === "/api/capabilities") {
        if (!modern) {
          response.statusCode = 404;
        }
        response.end(JSON.stringify(modern ? { managementApiVersion: 2 } : { message: "not found" }));
        return;
      }
      const versioned = url.pathname.startsWith("/api/v2/");
      const apiPath = url.pathname.replace(/^\/api\/v2\//, "/api/");
      const serialize = (data: unknown): string => JSON.stringify(versioned ? { code: 0, message: "成功", data } : data);
      if (request.method === "GET" && apiPath === "/api/frontend/configs/resolve/web-prod") {
        response.end(serialize({
          id: 7,
          name: "Web",
          filePattern: "web\\.zip",
          deployPath: "/srv/web",
          deployType: "FRONTEND",
          frontendPreservePaths: ["config.js"]
        }));
        return;
      }
      if (request.method === "POST" && apiPath === "/api/test-pattern") {
        const body = versioned ? await readJson(request) : { filename: url.searchParams.get("filename") };
        response.end(serialize({ match: body.filename === "web.zip" }));
        return;
      }
      if (request.method === "POST" && apiPath === "/api/frontend/files") {
        const chunks: Buffer[] = [];
        request.on("data", (chunk: Buffer) => chunks.push(chunk));
        request.on("end", () => {
          uploadedBody = Buffer.concat(chunks).toString("utf8");
          response.statusCode = 201;
          response.end(serialize({ id: 10, name: "web.zip", size: 3, configId: 7 }));
        });
        return;
      }
      if (request.method === "POST" && apiPath === "/api/frontend/deploy/async") {
        deploymentPayload = versioned ? await readJson(request) : {
          fileId: Number(url.searchParams.get("fileId")),
          deployConfigCode: url.searchParams.get("deployConfigCode")
        };
        response.statusCode = 202;
        response.end(serialize(task(false)));
        return;
      }
      if (request.method === "GET" && url.pathname === "/api/deploy/progress/task-1") {
        response.setHeader("Content-Type", "text/event-stream");
        response.write(`event: progress\ndata: ${JSON.stringify(task(false))}\n\n`);
        response.write(`event: log\ndata: ${JSON.stringify({ taskId: "task-1", line: "switch", timestamp: 1 })}\n\n`);
        response.end(`event: progress\ndata: ${JSON.stringify(task(true))}\n\n`);
        return;
      }
      if (request.method === "GET" && apiPath === "/api/deploy/tasks/task-1") {
        response.end(serialize(task(true)));
        return;
      }
      if (apiPath === "/api/frontend/configs/resolve/invalid") {
        response.end(JSON.stringify({ code: 0 }));
        return;
      }
      if (apiPath === "/api/frontend/configs/resolve/denied") {
        response.end(JSON.stringify({ code: 400, message: "配置已停用", data: null }));
        return;
      }
      response.statusCode = 404;
      response.end(JSON.stringify({ message: "not found" }));
    });
    await new Promise<void>((resolve) => server.listen(0, "127.0.0.1", resolve));
    const address = server.address() as AddressInfo;
    baseUrl = `http://127.0.0.1:${address.port}`;
  });

  async function readJson(request: IncomingMessage): Promise<Record<string, unknown>> {
    const chunks: Buffer[] = [];
    for await (const chunk of request) {
      chunks.push(Buffer.from(chunk));
    }
    return JSON.parse(Buffer.concat(chunks).toString("utf8")) as Record<string, unknown>;
  }

  afterEach(async () => {
    await new Promise<void>((resolve, reject) => server.close((error) => error ? reject(error) : resolve()));
  });

  function task(completed: boolean) {
    return {
      taskId: "task-1",
      fileId: 10,
      configId: 7,
      fileName: "web.zip",
      state: completed ? "SUCCESS" : "RUNNING",
      progress: completed ? 100 : 40,
      message: completed ? "完成" : "发布中",
      completed,
      deploymentId: completed ? 99 : null,
      error: null
    };
  }

  it.each([true, false])("resolves, uploads and deploys with modern API %s", async (useModernApi) => {
    modern = useModernApi;
    const client = new PlatformClient({ baseUrl, timeoutMs: 5000 });
    const config = await client.getDeployConfig("web-prod");
    expect(config.deployType).toBe("FRONTEND");
    expect(await client.testArtifactName(config.filePattern, "web.zip")).toBe(true);

    const uploaded = await client.uploadArtifact(path.join(process.cwd(), "package.json"), "web.zip", "web-prod");
    expect(uploaded.configId).toBe(7);
    expect(uploadedBody).toContain("filename=\"web.zip\"");

    const initial = await client.startDeployment(uploaded.id, "web-prod");
    expect(deploymentPayload).toEqual({ fileId: 10, deployConfigCode: "web-prod" });
    expect((await client.getDeploymentTask(initial.taskId)).completed).toBe(true);
    const logs: string[] = [];
    const statuses: string[] = [];
    const finalTask = await client.followDeployment(initial.taskId, 5000, {
      onLog: (event) => logs.push(event.line),
      onStatus: (status) => statuses.push(status.state)
    });
    expect(logs).toEqual(["switch"]);
    expect(statuses).toEqual(["RUNNING", "SUCCESS"]);
    expect(finalTask.deploymentId).toBe(99);
    expect(requestedPaths.some((apiPath) => apiPath.startsWith("/api/v2/"))).toBe(useModernApi);
  });

  it("returns a structured HTTP error", async () => {
    const client = new PlatformClient({ baseUrl, timeoutMs: 5000 });
    await expect(client.getDeployConfig("404")).rejects.toThrow("HTTP 404");
  });

  it("rejects malformed envelopes and preserves business error messages", async () => {
    const client = new PlatformClient({ baseUrl, timeoutMs: 5000 });
    await expect(client.getDeployConfig("invalid")).rejects.toThrow("平台 v2 响应格式无效");
    await expect(client.getDeployConfig("denied")).rejects.toThrow("配置已停用");
  });
});
