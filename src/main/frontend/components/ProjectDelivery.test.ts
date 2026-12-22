// @vitest-environment jsdom
/** @author xiesong @date 2026-11-18 @description 统一导入、脚本仓库和版本制品交互回归 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { mount, flushPromises } from "@vue/test-utils";
import ProjectDelivery from "./ProjectDelivery.vue";
import type { Config, Artifact } from "../types";
import { deploymentQueue } from "../deploymentQueue";
import { auth } from "../api";
const { api, confirmAction, notify, refreshSession } = vi.hoisted(() => ({
  api: vi.fn(),
  refreshSession: vi.fn(),
  confirmAction: vi.fn(),
  notify: vi.fn(),
}));
vi.mock("../api", () => ({
  api,
  auth: { enabled: true, authenticated: true, mustChangePassword: false, csrfToken: "test-csrf", fullCapabilities: true },
  refreshSession,
  bytes: (n: number) => `${n} B`,
  errorText: (e: unknown) => (e instanceof Error ? e.message : String(e)),
  json: (method: string, data: unknown) => ({
    method,
    body: JSON.stringify(data),
  }),
}));
vi.mock("../ui", () => ({ confirmAction, notify }));
const project = {
  id: 1,
  code: "demo",
  name: "演示项目",
  deployType: "BACKEND",
} as Config;
const artifacts = [
  { id: 10, configId: 1, name: "demo.jar", size: 123 },
  { id: 11, configId: 2, name: "other.jar", size: 3 },
] as Artifact[];
const schemaBinding = {
  id: "5211234567890123456",
  connectionId: "db",
  connectionName: "测试库",
  endpoint: "localhost:3306",
  database: "",
  schema: "demo",
  targetKey: "test-key",
  total: 1,
  completed: 0,
};
const bindingPage = { items: [schemaBinding], pages: 1, total: 1 };
let wrappers: ReturnType<typeof mount>[] = [];
const render = (mode: "import" | "scripts" | "releases", initialFile?: File) => {
  const w = mount(ProjectDelivery, {
    props: { mode, project, artifacts, initialFile },
    global: {
      stubs: {
        RouterLink: true,
        Modal: {
          template:
            '<section><header><slot name="header-actions"/></header><slot/><footer><slot name="footer"/></footer></section>',
        },
      },
    },
  });
  wrappers.push(w);
  return w;
};
const button = (w: ReturnType<typeof mount>, text: string) =>
  w.findAll("button").find((b) => b.text().includes(text))!;
class ReleaseUpload {
  upload = { onprogress: (_event: ProgressEvent) => {}, onload: () => {} };
  status = 200;
  response: unknown;
  onload = () => {};
  onerror = () => {};
  open = vi.fn();
  setRequestHeader = vi.fn();
  send = vi.fn((_form: FormData) => {});
  abort = vi.fn();
}
const releasePreview = {
  ticket: "review",
  code: "demo",
  name: "演示项目",
  configId: null,
  releaseVersion: "1.0.0",
  deployPath: "/new/python/sources",
  workingDirectory: "/new/python/scripts",
  workspacePathChanges: [{ field: "/workingDirectory", label: "命令工作目录", from: "/old/python/scripts", to: "/new/python/scripts" }],
  parameters: [],
  scripts: [],
};
async function startZipReview(w: ReturnType<typeof mount>) {
  const upload = new ReleaseUpload();
  vi.stubGlobal("XMLHttpRequest", vi.fn(function () { return upload; }));
  await button(w, "发布版本").trigger("click");
  await w.find(".delivery-drop").trigger("drop", {
    dataTransfer: { files: [new File(["zip"], "release.zip")] },
  });
  await button(w, "上传并检查").trigger("click");
  return upload;
}
async function finishUpload(upload: ReleaseUpload, preview: object) {
  upload.response = { code: 0, data: preview };
  upload.onload();
  await flushPromises();
}
beforeEach(() => {
  api.mockReset();
  refreshSession.mockReset().mockResolvedValue(undefined);
  Object.assign(auth, { authenticated: true, csrfToken: "test-csrf" });
  notify.mockReset();
  confirmAction.mockReset();
  confirmAction.mockResolvedValue(true);
});
afterEach(() => {
  wrappers.forEach((w) => w.unmount());
  wrappers = [];
  deploymentQueue.exports = [];
  deploymentQueue.tasks = [];
  deploymentQueue.open = false;
  sessionStorage.clear();
  vi.useRealTimers();
  vi.unstubAllGlobals();
});
describe("服务交付弹窗", () => {
  it("pastes JSON into the same uploader and imports without starting or executing", async () => {
    api.mockResolvedValue({
      code: "demo",
      updated: false,
      addedArtifacts: 0,
      addedScripts: 0,
    });
    const w = render("import");
    const event = new Event("paste", { bubbles: true, cancelable: true });
    Object.defineProperty(event, "clipboardData", {
      value: { files: [], getData: () => '{"format":"shipyard-project"}' },
    });
    document.dispatchEvent(event);
    await flushPromises();
    expect(w.get('[aria-pressed="true"]').text()).toContain("创建项目");
    expect(w.text()).toContain("project.json");
    await button(w, "从 JSON 创建项目").trigger("click");
    await flushPromises();
    expect(api).toHaveBeenCalledOnce();
    expect(api.mock.calls[0]![0]).toBe("/projects/import/config");
    expect((api.mock.calls[0]![1].body as FormData).get("file")).toBeInstanceOf(
      File,
    );
    expect(w.emitted("changed")).toHaveLength(1);
    expect(notify).toHaveBeenCalledWith("已从 JSON 创建项目 demo");
  });
  it("shows real ZIP upload progress and reviews first-release paths before writing", async () => {
    api.mockResolvedValue({ configId: 1, code: "demo", addedArtifacts: 1, addedScripts: 0 });
    const w = render("import");
    const upload = await startZipReview(w);
    expect(upload.open).toHaveBeenCalledWith("POST", "/api/v2/projects/import/previews");
    expect(upload.setRequestHeader).toHaveBeenCalledWith("X-CSRF-Token", "test-csrf");
    upload.upload.onprogress(new ProgressEvent("progress", { loaded: 42, total: 100, lengthComputable: true }));
    await flushPromises();
    expect(w.get("progress").attributes("value")).toBe("42");
    upload.upload.onload();
    await flushPromises();
    expect(w.text()).toContain("正在校验版本包");
    await finishUpload(upload, releasePreview);
    expect(w.get('[aria-current="step"]').text()).toContain("工作目录确认");
    expect(w.text()).toContain("/old/python/scripts");
    expect(w.text()).toContain("/new/python/scripts");
    expect(api).not.toHaveBeenCalled();
    await button(w, "确认并继续").trigger("click");
    expect(w.get('[aria-current="step"]').text()).toContain("服务参数确认");
    await button(w, "确认并继续").trigger("click");
    expect(w.get('[aria-current="step"]').text()).toContain("执行脚本确认");
    await button(w, "确认发布").trigger("click");
    await flushPromises();
    expect(w.text()).toContain("版本已登记");
    expect(w.emitted("changed")).toHaveLength(1);
    expect(api).toHaveBeenCalledExactlyOnceWith("/projects/import/previews/review/confirm", expect.objectContaining({ method: "POST" }));
    await button(w, "完成").trigger("click");
    expect(w.emitted("close")).toHaveLength(1);
    expect(api).toHaveBeenCalledOnce();
  });
  it("accepts ZIP drag and drop without writing until the user requests a review", async () => {
    const w = render("import");
    await button(w, "发布版本").trigger("click");
    const zip = new File(["zip"], "release.zip", { type: "application/zip" });
    await w
      .find(".delivery-drop")
      .trigger("drop", { dataTransfer: { files: [zip] } });
    expect(button(w, "上传并检查").exists()).toBe(true);
    expect(api).not.toHaveBeenCalled();
  });
  it("highlights new items and publishes before executing only the scripts confirmed for a saved data source", async () => {
    const sha256 = "a".repeat(64);
    api.mockImplementation(async (path: string) => {
      if (path === "/databases") return [{ id: "prod", name: "预配置连接", type: "MYSQL", host: "db", port: 3306, database: "test" }];
      if (path.includes("/schemas?")) return { schemas: ["app"], defaultSchema: "app" };
      if (path.endsWith("/confirm")) return {
        configId: 1, code: "demo", addedArtifacts: 1, addedScripts: 1,
        scriptIds: { "02-add.sql": "202" }, artifactIds: { "resources/0/demo.tar": 71 },
      };
      if (path.endsWith("/sql-executions")) return { id: "batch", state: "SUCCESS", executions: [{ id: "task", scriptId: "202", state: "SUCCESS" }] };
      if (path === "/deploy/async") return { taskId: "run-after-sql", state: "PENDING" };
      return "SELECT 1;";
    });
    const w = render("import");
    const upload = await startZipReview(w);
    await finishUpload(upload, {
      ...releasePreview,
      configId: 1,
      parameters: [{ name: "API_TOKEN", label: "访问令牌", secret: true, required: true, defaultValue: "", value: null }],
      artifacts: [{ entry: "resources/0/demo.tar", name: "demo.tar", size: 28 }],
      scripts: [
        { name: "01-init.sql", sha256, added: false, changed: true },
        { name: "02-add.sql", sha256, added: true, changed: false },
      ],
    });
    expect(w.text()).not.toContain("工作目录确认");
    expect(w.text()).toContain("新增 1 项参数");
    const parameter = w.get('input[aria-label="服务值 API_TOKEN"]');
    expect(parameter.classes()).toContain("masked-input");
    await parameter.setValue("test-value");
    await button(w, "确认并继续").trigger("click");
    await flushPromises();
    expect(w.text()).toContain("2 个脚本，1 个新增");
    expect(w.text()).toContain("已修改");
    w.findComponent({ name: "DatabasePicker" }).vm.$emit("update:modelValue", "prod");
    await flushPromises();
    await w.get('input[aria-label="选择执行 02-add.sql"]').setValue(true);
    expect(button(w, "发布并运行")).toBeUndefined();
    await w.get('button[aria-label="查看 02-add.sql"]').trigger("click");
    await flushPromises();
    expect(w.get("pre").text()).toBe("SELECT 1;");
    await button(w, "登记并执行 SQL").trigger("click");
    await flushPromises();
    expect(confirmAction).toHaveBeenCalledWith("批量执行 SQL", expect.stringContaining("预配置连接"), "确认执行");
    const writes = api.mock.calls.filter(([, options]) => options?.method === "POST");
    expect(writes.map(([path]) => path)).toEqual(["/projects/import/previews/review/confirm", "/configs/1/sql-executions"]);
    expect(JSON.parse(writes[0]![1].body)).toEqual({ parameterValues: { API_TOKEN: "test-value" } });
    expect(JSON.parse(writes[1]![1].body)).toEqual({
      connectionId: "prod", database: "", schema: "app", scriptIds: ["202"], expectedHashes: { "202": sha256 }, confirmed: true,
    });
    expect(w.text()).toContain("执行结果 · 执行成功");
    await button(w, "运行版本").trigger("click");
    await flushPromises();
    expect(api.mock.calls.filter(([path]) => path.endsWith("/confirm"))).toHaveLength(1);
    expect(api).toHaveBeenLastCalledWith("/deploy/async", expect.objectContaining({
      body: JSON.stringify({ fileId: 71, configId: 1 }),
    }));
  });
  it("starts repeat releases with no new parameters at script confirmation and discards on close", async () => {
    api.mockResolvedValue(undefined);
    const w = render("import");
    const upload = await startZipReview(w);
    await finishUpload(upload, { ...releasePreview, configId: 1 });
    expect(w.findAll(".release-steps li")).toHaveLength(1);
    expect(w.get('[aria-current="step"]').text()).toContain("执行脚本确认");
    expect(api).not.toHaveBeenCalled();
    w.unmount();
    wrappers = [];
    expect(api).toHaveBeenCalledExactlyOnceWith("/projects/import/previews/review", { method: "DELETE" });
  });
  it("keeps the chosen publication action when an incompatible file is dropped", async () => {
    const w = render("import");
    await button(w, "发布版本").trigger("click");
    await w.find(".delivery-drop").trigger("drop", {
      dataTransfer: { files: [new File(["json"], "project.json")] },
    });
    expect(w.text()).toContain("请选择 Shipyard 版本发布 ZIP");
    expect(w.get('[aria-pressed="true"]').text()).toBe("发布版本");
    expect(button(w, "上传并检查").attributes("disabled")).toBeDefined();
    expect(api).not.toHaveBeenCalled();
  });
  it.each(["app.jar", "app.tar.gz", "app.zip", "custom-resource"])(
    "updates %s using the service ID returned by server-side matching",
    async (name) => {
      const w = render("import");
      const upload = new ReleaseUpload();
      const createUpload = vi.fn(function () { return upload; });
      vi.stubGlobal("XMLHttpRequest", createUpload);
      api.mockResolvedValueOnce({ taskId: "matched-update", state: "PENDING" });

      const file = new File(["resource"], name);
      await w.find(".delivery-drop").trigger("drop", { dataTransfer: { files: [file] } });
      expect(w.get('[aria-pressed="true"]').text()).toBe("更新服务");
      expect(w.text()).toContain(name);
      expect(createUpload).not.toHaveBeenCalled();
      await button(w, "上传并更新").trigger("click");
      expect(upload.open).toHaveBeenCalledWith("POST", "/api/v2/files");
      const form = upload.send.mock.calls[0]![0];
      expect(form.get("file")).toBe(file);
      expect(form.has("configId")).toBe(false);
      expect(api).not.toHaveBeenCalled();

      await finishUpload(upload, { id: 66, configId: 9 });
      expect(api).toHaveBeenCalledExactlyOnceWith("/deploy/async", {
        method: "POST", body: JSON.stringify({ fileId: 66, configId: 9 }),
      });
      expect(deploymentQueue.tasks[0]?.taskId).toBe("matched-update");
      expect(w.emitted("close")).toHaveLength(1);
    },
  );
  it("detects a version ZIP from both root entries and only stages it", async () => {
    const entries = ["manifest.json", "project.json"].map(name => {
      const entry = new Uint8Array(46 + name.length);
      const view = new DataView(entry.buffer);
      view.setUint32(0, 0x02014b50, true);
      view.setUint16(28, name.length, true);
      entry.set(new TextEncoder().encode(name), 46);
      return entry;
    });
    const tail = new Uint8Array(22);
    const view = new DataView(tail.buffer);
    view.setUint32(0, 0x06054b50, true);
    view.setUint32(12, entries[0]!.length + entries[1]!.length, true);
    const file = new File([...entries, tail], "renamed.zip");
    const w = render("import", file);
    await vi.waitFor(() => expect(w.get('[aria-pressed="true"]').text()).toContain("发布版本"));
    expect(w.text()).toContain("renamed.zip");
    expect(api).not.toHaveBeenCalled();
  });
  it("stages a pasted resource as an update and stops if the server cannot match it", async () => {
    const w = render("import", new File(["resource"], "unmatched.zip"));
    await flushPromises();
    const upload = new ReleaseUpload();
    vi.stubGlobal("XMLHttpRequest", vi.fn(function () { return upload; }));
    expect(w.get('[aria-pressed="true"]').text()).toBe("更新服务");
    expect(w.text()).toContain("unmatched.zip");
    expect(upload.send).not.toHaveBeenCalled();
    await button(w, "上传并更新").trigger("click");
    upload.status = 400;
    upload.response = { code: 400, message: "未匹配到可用的发布配置，上传已取消" };
    upload.onload();
    await flushPromises();
    expect(w.text()).toContain("未匹配到可用的发布配置");
    expect(api).not.toHaveBeenCalled();
    expect(w.emitted("close")).toBeUndefined();
  });
  it("uploads an independent TAR once and retries only the deployment if scheduling fails", async () => {
    const w = render("import");
    const upload = new ReleaseUpload();
    vi.stubGlobal("XMLHttpRequest", vi.fn(function () { return upload; }));
    api.mockRejectedValueOnce(new Error("队列暂不可用")).mockResolvedValueOnce({ taskId: "tar-update", state: "PENDING" });
    await w.find(".delivery-drop").trigger("drop", {
      dataTransfer: { files: [new File(["tar"], "demo.tar.gz")] },
    });
    await button(w, "上传并更新").trigger("click");
    expect(upload.open).toHaveBeenCalledWith("POST", "/api/v2/files");
    expect(upload.send.mock.calls[0]![0].has("configId")).toBe(false);
    await finishUpload(upload, { id: 65, configId: 1 });
    expect(w.text()).toContain("队列暂不可用");
    await button(w, "重新提交更新").trigger("click");
    await flushPromises();
    expect(upload.send).toHaveBeenCalledOnce();
    expect(api.mock.calls.map(([path]) => path)).toEqual(["/deploy/async", "/deploy/async"]);
    expect(JSON.parse(api.mock.calls[1]![1].body)).toEqual({ configId: 1, fileId: 65 });
    expect(deploymentQueue.tasks[0]?.taskId).toBe("tar-update");
    expect(w.emitted("close")).toHaveLength(1);
  });
  it("waits for session recovery before sending the file and queues the update once", async () => {
    const w = render("import", new File(["jar"], "demo.jar"));
    await flushPromises();
    const upload = new ReleaseUpload();
    const createUpload = vi.fn(function () { return upload; });
    vi.stubGlobal("XMLHttpRequest", createUpload);
    let finishSession!: () => void;
    refreshSession.mockImplementationOnce(() => new Promise<void>((resolve) => {
      finishSession = () => {
        auth.csrfToken = "restored-csrf";
        resolve();
      };
    }));
    api.mockResolvedValueOnce({ taskId: "restored-update", state: "PENDING" });

    await button(w, "上传并更新").trigger("click");
    expect(refreshSession).toHaveBeenCalledOnce();
    expect(createUpload).not.toHaveBeenCalled();
    expect(w.text()).toContain("正在检查登录会话");

    finishSession();
    await flushPromises();
    expect(upload.setRequestHeader).toHaveBeenCalledWith("X-CSRF-Token", "restored-csrf");
    expect(upload.send).toHaveBeenCalledOnce();
    await finishUpload(upload, { id: 70, configId: 1 });
    expect(api.mock.calls.map(([path]) => path)).toEqual(["/deploy/async"]);
  });
  it("does not send the file when session recovery requires signing in again", async () => {
    const w = render("import");
    const createUpload = vi.fn();
    vi.stubGlobal("XMLHttpRequest", createUpload);
    refreshSession.mockImplementationOnce(async () => { auth.authenticated = false; });

    await button(w, "发布版本").trigger("click");
    await w.find(".delivery-drop").trigger("drop", {
      dataTransfer: { files: [new File(["zip"], "release.zip")] },
    });
    await button(w, "上传并检查").trigger("click");
    await flushPromises();
    expect(refreshSession).toHaveBeenCalledOnce();
    expect(createUpload).not.toHaveBeenCalled();
    expect(w.text()).toContain("登录会话已失效，请重新登录后上传");
  });
  it("does not replay an upload when the browser receives no response", async () => {
    const w = render("import", new File(["jar"], "demo.jar"));
    await flushPromises();
    const upload = new ReleaseUpload();
    vi.stubGlobal("XMLHttpRequest", vi.fn(function () { return upload; }));

    await button(w, "上传并更新").trigger("click");
    await flushPromises();
    upload.onerror();
    await flushPromises();
    expect(w.text()).toContain("上传连接中断");
    expect(upload.send).toHaveBeenCalledOnce();
    expect(api).not.toHaveBeenCalled();
  });
  it("runs the selected resource of a confirmed ZIP through the deployment queue", async () => {
    const w = render("import");
    const upload = await startZipReview(w);
    const entry = "resources/1/app.tar";
    await finishUpload(upload, {
      ...releasePreview, configId: 1, deployType: "BACKEND",
      artifacts: [{ entry: "resources/0/app.tar", name: "app.tar", size: 10 }, { entry, name: "app.tar", size: 15 }],
    });
    expect(button(w, "发布并运行").attributes("disabled")).toBeDefined();
    await w.get(".release-run-target select").setValue(entry);
    api.mockResolvedValueOnce({
      configId: 1, code: "demo", artifactIds: { [entry]: 90 },
    }).mockResolvedValueOnce({ taskId: "zip-run", state: "PENDING" });
    await button(w, "发布并运行").trigger("click");
    await flushPromises();
    expect(api.mock.calls.map(([path]) => path)).toEqual(["/projects/import/previews/review/confirm", "/deploy/async"]);
    expect(JSON.parse(api.mock.calls[1]![1].body)).toEqual({ configId: 1, fileId: 90 });
    expect(deploymentQueue.tasks[0]?.taskId).toBe("zip-run");
  });
  it("lists resource packages with aligned sizes and upload times and selects duplicate names by ID", async () => {
    api.mockResolvedValue([]);
    const w = render("releases");
    await w.setProps({
      artifacts: [
        { ...artifacts[0]!, uploadTimeText: "2026-11-19 09:30:00" },
        {
          ...artifacts[0]!,
          id: 12,
          size: 456,
          uploadTimeText: "2026-11-19 10:45:00",
        },
        { ...artifacts[1]!, uploadTimeText: "2026-11-18 08:00:00" },
      ],
    });
    await flushPromises();
    const table = w.find('table[aria-label="选择版本资源包"]');
    expect(table.findAll("thead th").map((cell) => cell.text())).toEqual([
      "资源包名称",
      "大小",
      "上传时间",
    ]);
    const rows = table.findAll("tbody tr");
    expect(rows).toHaveLength(2);
    expect(rows[0]!.findAll("td").map((cell) => cell.text())).toEqual([
      "demo.jar 来源未知",
      "123 B",
      "2026-11-19 09:30:00",
    ]);
    expect(rows[1]!.findAll("td").map((cell) => cell.text())).toEqual([
      "demo.jar 来源未知",
      "456 B",
      "2026-11-19 10:45:00",
    ]);
    expect(table.text()).not.toContain("other.jar");
    expect(table.text()).not.toContain("2026-11-18 08:00:00");
    expect(
      rows[1]!.find('input[type="checkbox"]').attributes("aria-label"),
    ).toBe("demo.jar · 来源未知 · 2026-11-19 10:45:00");
    await rows[1]!.find('input[type="checkbox"]').setValue(true);
    await w.find('input[placeholder="例如 1.0.0"]').setValue("1.0.0");
    await w.find("form").trigger("submit");
    await flushPromises();
    const call = api.mock.calls.find((c) => c[1]?.method === "POST");
    expect(JSON.parse(String(call?.[1].body))).toEqual({
      version: "1.0.0",
      artifactIds: [12],
    });
  });
  it("shows a placeholder when a resource upload time is unavailable", async () => {
    api.mockResolvedValue([]);
    const w = render("releases");
    await flushPromises();
    expect(
      w.find(".release-artifact-list tbody .release-artifact-time").text(),
    ).toBe("—");
  });
  it("keeps the upload guidance instead of an empty resource table", async () => {
    api.mockResolvedValue([]);
    const w = render("releases");
    await w.setProps({ artifacts: [artifacts[1]!] });
    await flushPromises();
    expect(w.find(".release-artifact-list").exists()).toBe(false);
    expect(w.text()).toContain(
      "还没有资源包，请先到部署资源上传并关联当前服务。",
    );
  });
  it("limits release selection to this project and sends explicit resource IDs", async () => {
    api.mockResolvedValue([]);
    const w = render("releases");
    await flushPromises();
    expect(w.text()).toContain("demo.jar");
    expect(w.text()).not.toContain("other.jar");
    await w.find('input[placeholder="例如 1.0.0"]').setValue("1.0.0");
    await w.find('input[type="checkbox"]').setValue(true);
    await w.find("form").trigger("submit");
    await flushPromises();
    const call = api.mock.calls.find((c) => c[1]?.method === "POST");
    expect(call?.[0]).toBe("/configs/1/releases");
    expect(JSON.parse(String(call?.[1].body))).toEqual({
      version: "1.0.0",
      artifactIds: [10],
    });
  });
  it("shows persisted release download links", async () => {
    api.mockResolvedValue([
      {
        id: "1234567890123456789",
        version: "1.0",
        fileName: "demo-1.zip",
        size: 100,
      },
    ]);
    const w = render("releases");
    await flushPromises();
    await button(w, "制品管理").trigger("click");
    expect(w.find('[aria-label="下载 1.0"]').exists()).toBe(true);
    await w.find('[aria-label="下载 1.0"]').trigger("click");
    expect(w.find('input[value="DELTA"]').attributes("disabled")).toBeDefined();
  });
  it("shows empty SQL repository with upload available and execution disabled", async () => {
    api.mockResolvedValue([]);
    const w = render("scripts");
    await flushPromises();
    expect(w.text()).toContain("仓库暂无脚本");
    expect(button(w, "上传 SQL").attributes("disabled")).toBeUndefined();
    expect(button(w, "选择未执行脚本").attributes("disabled")).toBeDefined();
    const help = w.get('button[aria-label="SQL 仓库帮助"]');
    expect(w.find('[aria-label="SQL 仓库说明"]').exists()).toBe(false);
    await help.trigger("click");
    expect(w.find('[aria-label="SQL 仓库说明"]').exists()).toBe(true);
    await help.trigger("keydown", { key: "Escape" });
    expect(w.find('[aria-label="SQL 仓库说明"]').exists()).toBe(false);
  });
  it("refreshes persisted execution states and submits selected scripts only after confirmation", async () => {
    const rows = [
      {
        script: {
          id: "1234567890123456789",
          fileName: "001-init.sql",
          size: 3,
          sha256: "x",
        },
        state: "NOT_EXECUTED",
        executed: false,
      },
    ];
    api.mockImplementation(async (path: string, options?: RequestInit) => {
      if (path === "/databases")
        return [
          {
            id: "db",
            name: "测试库",
            type: "MYSQL",
            database: "demo",
            host: "localhost",
            port: 3306,
          },
        ];
      if (path.includes("/sql-scripts?")) return rows;
      if (path.endsWith("/sql-schema-bindings/page")) return bindingPage;
      if (path.endsWith(`/${schemaBinding.id}/executions`) && options?.method === "POST")
        return { id: "batch", state: "SUCCESS", executions: [] };
      if (path.endsWith("/sql-executions")) return [];
      throw new Error(path);
    });
    const w = render("scripts");
    await flushPromises();
    await button(w, "选择未执行脚本").trigger("click");
    await w.get('button[aria-label^="在 Schema 执行所选脚本"]').trigger("click");
    await flushPromises();
    expect(confirmAction).toHaveBeenCalledWith(
      "批量执行 SQL",
      expect.stringContaining("localhost:3306"),
      "确认执行",
    );
    const call = api.mock.calls.find((c) => c[0].endsWith(`/${schemaBinding.id}/executions`));
    expect(JSON.parse(String(call?.[1].body))).toMatchObject({
      targetKey: "test-key",
      confirmed: true,
      scriptIds: ["1234567890123456789"],
    });
  });
});

describe("SQL 仓库上传与图标操作", () => {
  const row = {
    script: { id: "sql-1", fileName: "001-init.sql", size: 9, sha256: "hash" },
    state: "NOT_EXECUTED",
    executed: false,
  };
  const uploads = () =>
    api.mock.calls.filter(([path, options]) => options?.method === "POST" && !path.endsWith("/sql-schema-bindings/page"));
  const pasted = (target: EventTarget, files: File[] = [], text = "") => {
    const event = new Event("paste", { bubbles: true, cancelable: true });
    Object.defineProperty(event, "clipboardData", {
      value: { files, getData: () => text },
    });
    target.dispatchEvent(event);
    return event;
  };
  beforeEach(() => {
    auth.fullCapabilities = true;
    api.mockImplementation(async (path: string) =>
      path.includes("/sql-scripts?") ? [row] : [],
    );
  });
  it("lists existing scripts and ignores SQL paste while the execution center is locked", async () => {
    auth.fullCapabilities = false;
    try {
      const w = render("scripts");
      await flushPromises();
      expect(w.find("table").text()).toContain("001-init.sql");
      expect(w.find(".delivery-upload-toggle").exists()).toBe(false);
      expect(w.find(".delivery-upload-panel").exists()).toBe(false);
      expect(w.find('button[aria-label="删除 001-init.sql"]').exists()).toBe(false);
      expect(pasted(document, [], "SELECT 1;").defaultPrevented).toBe(false);
      expect(pasted(document, [new File(["SELECT 1;"], "001-init.sql")]).defaultPrevented).toBe(false);
      expect(uploads()).toHaveLength(0);
    } finally {
      auth.fullCapabilities = true;
    }
  });
  it("deletes the confirmed script and clears its selection", async () => {
    let rows = [row];
    const route = "/configs/1/sql-scripts/sql-1";
    api.mockImplementation(async (path: string, options?: RequestInit) => {
      if (path === route && options?.method === "DELETE") rows = [];
      return path.includes("/sql-scripts?") ? rows : [];
    });
    const w = render("scripts");
    await flushPromises();
    await w.get('input[aria-label="选择 001-init.sql"]').setValue(true);
    const remove = w.get('button[aria-label="删除 001-init.sql"]');
    confirmAction.mockResolvedValueOnce(false);
    await remove.trigger("click");
    await flushPromises();
    expect(api).not.toHaveBeenCalledWith(route, { method: "DELETE" });
    await remove.trigger("click");
    await flushPromises();
    expect(confirmAction).toHaveBeenCalledWith("删除 SQL 脚本", expect.stringContaining("001-init.sql"), "确认删除");
    expect(api).toHaveBeenCalledWith(route, { method: "DELETE" });
    expect(w.text()).toContain("仓库暂无脚本");
    expect(w.text()).toContain("已选 0 项");
  });
  it("collapses the upload panel by default and allows toggling without uploading", async () => {
    const w = render("scripts");
    await flushPromises();
    const panel = w.find('section[aria-label="SQL 上传面板"]');
    const toggle = w.find('button[aria-label="展开 SQL 上传区"]');
    expect(toggle.attributes("aria-expanded")).toBe("false");
    expect(toggle.attributes("aria-controls")).toBe(panel.attributes("id"));
    expect(panel.isVisible()).toBe(false);
    expect(w.find("table").isVisible()).toBe(true);
    await toggle.trigger("click");
    expect(panel.attributes("style") || "").not.toContain("display: none");
    expect(toggle.attributes("aria-expanded")).toBe("true");
    await toggle.trigger("click");
    expect(panel.isVisible()).toBe(false);
    expect(uploads()).toHaveLength(0);
  });
  it("expands the collapsed upload panel when SQL text is pasted", async () => {
    const w = render("scripts");
    await flushPromises();
    expect(w.find(".delivery-upload-panel").isVisible()).toBe(false);
    pasted(document, [], "SELECT 1;");
    await flushPromises();
    expect(
      w.find(".delivery-upload-panel").attributes("style") || "",
    ).not.toContain("display: none");
    expect(w.find<HTMLTextAreaElement>("textarea").element.value).toBe(
      "SELECT 1;",
    );
    await w.find('button[aria-label="收起 SQL 上传区"]').trigger("click");
    await w.find('button[aria-label="展开 SQL 上传区"]').trigger("click");
    expect(w.find<HTMLTextAreaElement>("textarea").element.value).toBe(
      "SELECT 1;",
    );
    expect(uploads()).toHaveLength(0);
  });
  it("reveals the drop zone when a file is dragged onto the collapsed toggle", async () => {
    const w = render("scripts");
    await flushPromises();
    await w.find('button[aria-label="展开 SQL 上传区"]').trigger("dragenter");
    expect(
      w.find(".delivery-upload-panel").attributes("style") || "",
    ).not.toContain("display: none");
    expect(uploads()).toHaveLength(0);
  });
  it("keeps newest-first display but executes selected scripts in filename order", async () => {
    const rows = [
      {
        script: { id: "new", fileName: "002-new.sql", size: 9, sha256: "new" },
        state: "NOT_EXECUTED",
        executed: false,
      },
      {
        script: { id: "old", fileName: "001-old.sql", size: 9, sha256: "old" },
        state: "NOT_EXECUTED",
        executed: false,
      },
    ];
    api.mockImplementation(async (path: string, options?: RequestInit) => {
      if (path === "/databases")
        return [
          {
            id: "db",
            name: "测试库",
            type: "MYSQL",
            database: "demo",
            host: "localhost",
            port: 3306,
          },
        ];
      if (path.includes("/sql-scripts?")) return rows;
      if (path.endsWith("/sql-schema-bindings/page")) return bindingPage;
      if (options?.method === "POST")
        return { id: "batch", state: "SUCCESS", executions: [] };
      return [];
    });
    const w = render("scripts");
    await flushPromises();
    expect(w.findAll("tbody tr td code").map((c) => c.text())).toEqual([
      "002-new.sql",
      "001-old.sql",
    ]);
    await button(w, "选择未执行脚本").trigger("click");
    await w.get('button[aria-label^="在 Schema 执行所选脚本"]').trigger("click");
    await flushPromises();
    expect(JSON.parse(String(uploads()[0]![1].body)).scriptIds).toEqual([
      "old",
      "new",
    ]);
    expect(confirmAction).toHaveBeenCalledWith(
      "批量执行 SQL",
      expect.stringContaining("按文件名顺序执行"),
      "确认执行",
    );
  });
  it("uploads multiple dropped SQL files in filename order without executing", async () => {
    const w = render("scripts");
    await flushPromises();
    await w.find(".delivery-sql-drop").trigger("drop", {
      dataTransfer: {
        files: [
          new File(["select 2;"], "002.sql"),
          new File(["select 1;"], "001.sql"),
        ],
      },
    });
    await flushPromises();
    expect(
      uploads()
        .map(([, options]) => (options.body as FormData).get("file"))
        .map((file) => (file as File).name),
    ).toEqual(["001.sql", "002.sql"]);
    expect(uploads().every(([path]) => path === "/configs/1/sql-scripts")).toBe(
      true,
    );
    expect(notify).toHaveBeenCalledWith("已登记 2 个脚本，未执行 SQL");
  });
  it("uses the same uploader for file selection and resets the input", async () => {
    const w = render("scripts");
    await flushPromises();
    const input = w.find<HTMLInputElement>('input[type="file"]');
    Object.defineProperty(input.element, "files", {
      configurable: true,
      value: [new File(["select 1;"], "selected.sql")],
    });
    await input.trigger("change");
    await flushPromises();
    expect(uploads()).toHaveLength(1);
    expect(((uploads()[0]![1].body as FormData).get("file") as File).name).toBe(
      "selected.sql",
    );
    expect(input.element.value).toBe("");
  });
  it("pastes SQL files without interpreting their clipboard text", async () => {
    render("scripts");
    await flushPromises();
    expect(
      pasted(
        document,
        [new File(["select 1;"], "clipboard.sql")],
        "ignored text",
      ).defaultPrevented,
    ).toBe(true);
    await flushPromises();
    expect(uploads()).toHaveLength(1);
    expect(((uploads()[0]![1].body as FormData).get("file") as File).name).toBe(
      "clipboard.sql",
    );
  });
  it("stages pasted SQL for filename confirmation and uploads only after saving", async () => {
    const w = render("scripts");
    await flushPromises();
    const text = "-- 初始化\nSELECT '中文';";
    expect(pasted(document, [], text).defaultPrevented).toBe(true);
    await flushPromises();
    expect(uploads()).toHaveLength(0);
    expect(w.find<HTMLTextAreaElement>("textarea").element.value).toBe(text);
    await w
      .find('input[aria-label="脚本文件名"]')
      .setValue("  003-pasted.sql  ");
    await w.find('form[aria-label="保存 SQL 文本"]').trigger("submit");
    await flushPromises();
    const file = (uploads()[0]![1].body as FormData).get("file") as File;
    expect(file.name).toBe("003-pasted.sql");
    expect(
      await new Promise<string>((resolve) => {
        const reader = new FileReader();
        reader.onload = () => resolve(String(reader.result));
        reader.readAsText(file);
      }),
    ).toBe(text);
    expect(w.find("textarea").exists()).toBe(false);
  });
  it("opens an editable text form without clipboard permissions and supports cancel", async () => {
    const w = render("scripts");
    await flushPromises();
    await button(w, "粘贴 SQL 文本").trigger("click");
    expect(w.find('input[aria-label="脚本文件名"]').element).toHaveProperty(
      "value",
      expect.stringMatching(/^pasted-\d+\.sql$/),
    );
    expect(button(w, "保存到仓库").attributes("disabled")).toBeDefined();
    await button(w, "取消").trigger("click");
    expect(w.find("textarea").exists()).toBe(false);
    expect(uploads()).toHaveLength(0);
  });
  it("does not capture normal paste inside editable fields", async () => {
    const w = render("scripts");
    await flushPromises();
    await button(w, "粘贴 SQL 文本").trigger("click");
    expect(
      pasted(w.find("textarea").element, [], "SELECT 1;").defaultPrevented,
    ).toBe(false);
    expect(
      pasted(
        w.find('input[aria-label="脚本文件名"]').element,
        [],
        "changed.sql",
      ).defaultPrevented,
    ).toBe(false);
    await flushPromises();
    expect(uploads()).toHaveLength(0);
    expect(w.find<HTMLTextAreaElement>("textarea").element.value).toBe("");
  });
  it("does not capture paste from another topmost dialog", async () => {
    const w = render("scripts");
    await flushPromises();
    const dialog = document.createElement("section");
    dialog.setAttribute("role", "dialog");
    document.body.append(dialog);
    try {
      expect(pasted(document, [], "select 1;").defaultPrevented).toBe(false);
      expect(w.find("textarea").exists()).toBe(false);
    } finally {
      dialog.remove();
    }
  });
  it.each([
    ["wrong extension", new File(["x"], "unsafe.txt")],
    ["empty SQL", new File([], "empty.sql")],
    [
      "oversize SQL",
      new File([new Uint8Array(2 * 1024 * 1024 + 1)], "large.sql"),
    ],
  ])("rejects %s before sending a request", async (_reason, file) => {
    const w = render("scripts");
    await flushPromises();
    await w
      .find(".delivery-sql-drop")
      .trigger("drop", { dataTransfer: { files: [file] } });
    await flushPromises();
    expect(w.text()).toContain("仅支持非空 UTF-8 .sql 文件，每个不超过 2 MiB");
    expect(uploads()).toHaveLength(0);
  });
  it("validates pasted filenames and content before uploading", async () => {
    const w = render("scripts");
    await flushPromises();
    await button(w, "粘贴 SQL 文本").trigger("click");
    await w.find('input[aria-label="脚本文件名"]').setValue("../escape.sql");
    await w.find("textarea").setValue("select 1;");
    await w.find("form").trigger("submit");
    expect(w.text()).toContain("请输入有效的 .sql 文件名");
    await w.find('input[aria-label="脚本文件名"]').setValue("valid.sql");
    await w.find("textarea").setValue("   ");
    await w.find("form").trigger("submit");
    expect(w.text()).toContain("SQL 内容不能为空");
    expect(uploads()).toHaveLength(0);
  });
  it("preserves the draft when an upload fails and allows retry with a new name", async () => {
    api.mockImplementation(async (path: string, options?: RequestInit) => {
      if (options?.method === "POST") throw new Error("同名脚本内容不同");
      return path.includes("/sql-scripts?") ? [row] : [];
    });
    const w = render("scripts");
    await flushPromises();
    pasted(document, [], "select 1;");
    await flushPromises();
    await w.find("form").trigger("submit");
    await flushPromises();
    expect(w.text()).toContain("同名脚本内容不同");
    expect(w.find<HTMLTextAreaElement>("textarea").element.value).toBe(
      "select 1;",
    );
    expect(button(w, "保存到仓库").attributes("disabled")).toBeUndefined();
  });
  it("blocks concurrent uploads and text paste while an upload is in progress", async () => {
    let complete!: (value: unknown) => void;
    api.mockImplementation(async (path: string, options?: RequestInit) => {
      if (options?.method === "POST")
        return new Promise((resolve) => {
          complete = resolve;
        });
      return path.includes("/sql-scripts?") ? [row] : [];
    });
    const w = render("scripts");
    await flushPromises();
    const drop = () =>
      w.find(".delivery-sql-drop").trigger("drop", {
        dataTransfer: { files: [new File(["select 1;"], "busy.sql")] },
      });
    await drop();
    expect(button(w, "上传 SQL").attributes("disabled")).toBeDefined();
    expect(pasted(document, [], "select 2;").defaultPrevented).toBe(false);
    await drop();
    expect(uploads()).toHaveLength(1);
    complete({});
    await flushPromises();
    expect(button(w, "上传 SQL").attributes("disabled")).toBeUndefined();
  });
  it("blocks all upload entry points while SQL is executing", async () => {
    vi.useFakeTimers();
    api.mockImplementation(async (path: string) => {
      if (path.endsWith("/sql-executions"))
        return [{ id: "execution", batchId: "running", state: "RUNNING" }];
      if (path.endsWith("/sql-executions/running"))
        return { id: "running", state: "RUNNING", executions: [] };
      return path.includes("/sql-scripts?") ? [row] : [];
    });
    const w = render("scripts");
    await flushPromises();
    expect(button(w, "上传 SQL").attributes("disabled")).toBeDefined();
    expect(button(w, "粘贴 SQL 文本").attributes("disabled")).toBeDefined();
    await w.find(".delivery-sql-drop").trigger("drop", {
      dataTransfer: { files: [new File(["select 1;"], "busy.sql")] },
    });
    expect(
      pasted(document, [new File(["select 1;"], "clipboard.sql")])
        .defaultPrevented,
    ).toBe(false);
    expect(uploads()).toHaveLength(0);
  });
  it("keeps drag feedback stable when moving over nested controls", async () => {
    const w = render("scripts");
    await flushPromises();
    const drop = w.find(".delivery-sql-drop");
    await drop.trigger("dragenter");
    await drop.trigger("dragenter");
    await drop.trigger("dragleave");
    expect(drop.classes()).toContain("dragging");
    await drop.trigger("dragleave");
    expect(drop.classes()).not.toContain("dragging");
  });
  it("offers distinct accessible preview and download icons with the original endpoints", async () => {
    api.mockImplementation(async (path: string) => {
      if (path.endsWith("/preview"))
        return { name: "001-init.sql", content: "select 1;" };
      return path.includes("/sql-scripts?") ? [row] : [];
    });
    const w = render("scripts");
    await flushPromises();
    const preview = w.find('button[aria-label="预览 001-init.sql"]');
    expect(preview.find("svg").exists()).toBe(true);
    expect(preview.attributes("title")).toBe("预览 SQL");
    await preview.trigger("click");
    await flushPromises();
    expect(w.find(".delivery-preview").text()).toBe("select 1;");
    const download = w.find('a[aria-label="下载 001-init.sql"]');
    expect(download.find("svg").exists()).toBe(true);
    expect(download.attributes("href")).toBe(
      "/api/v2/configs/1/sql-scripts/sql-1/download",
    );
    expect(download.attributes("download")).toBe("001-init.sql");
    expect(uploads()).toHaveLength(0);
  });
  it("removes its paste listener after closing the component", async () => {
    const w = render("scripts");
    await flushPromises();
    w.unmount();
    wrappers = wrappers.filter((item) => item !== w);
    expect(
      pasted(document, [new File(["select 1;"], "closed.sql")])
        .defaultPrevented,
    ).toBe(false);
    expect(uploads()).toHaveLength(0);
  });
});

describe("依赖下载", () => {
  const versions = [
    { id: "2002", version: "2.0.0", fileName: "demo-2.zip", size: 200 },
    { id: "1001", version: "1.0.0", fileName: "demo-1.zip", size: 100 },
  ];
  async function openDownload(items = versions) {
    api.mockResolvedValueOnce(items);
    const w = render("releases");
    await flushPromises();
    await button(w, "制品管理").trigger("click");
    await w
      .findAll("button")
      .find((b) => b.attributes("aria-label") === "下载 2.0.0")!
      .trigger("click");
    return w;
  }
  it("separates creation and artifact management, with one download action per release", async () => {
    api.mockResolvedValueOnce(versions);
    const w = render("releases");
    await flushPromises();
    expect(
      w.find("#release-panel-create").attributes("style") || "",
    ).not.toContain("display: none");
    expect(w.find("#release-panel-artifacts").attributes("style")).toContain(
      "display: none",
    );
    await button(w, "制品管理").trigger("click");
    expect(w.find("#release-panel-create").attributes("style")).toContain(
      "display: none",
    );
    expect(
      w.find("#release-panel-artifacts").attributes("style") || "",
    ).not.toContain("display: none");
    expect(
      w
        .find("#release-panel-artifacts")
        .findAll("tbody button")
        .map((b) => b.attributes("aria-label")),
    ).toEqual(["下载 2.0.0", "删除 2.0.0", "下载 1.0.0", "删除 1.0.0"]);
    expect(w.find('button[form="project-release-form"]').exists()).toBe(false);
    await w.find('[role="tablist"]').trigger("keydown", { key: "Home" });
    expect(w.find("#release-tab-create").attributes("aria-selected")).toBe(
      "true",
    );
  });
  async function openArtifacts(items = versions) {
    api.mockResolvedValueOnce(items);
    const w = render("releases");
    await flushPromises();
    await button(w, "制品管理").trigger("click");
    return w;
  }
  it("uses named icon buttons for both download and deletion", async () => {
    const w = await openArtifacts();
    for (const action of ["下载 2.0.0", "删除 2.0.0"]) {
      const control = w.find(`[aria-label="${action}"]`);
      expect(control.text()).toBe("");
      expect(control.attributes("title")).toBe(action);
      expect(control.find("svg").exists()).toBe(true);
    }
  });
  it("cancels deletion without a request or list change", async () => {
    const w = await openArtifacts();
    confirmAction.mockResolvedValueOnce(false);
    await w.find('[aria-label="删除 2.0.0"]').trigger("click");
    await flushPromises();
    expect(confirmAction).toHaveBeenCalledWith(
      "删除版本制品", expect.stringContaining("demo-2.zip"), "确认删除",
    );
    expect(api).toHaveBeenCalledTimes(1);
    expect(w.findAll("#release-panel-artifacts tbody tr")).toHaveLength(2);
  });
  it("deletes only the selected release and updates incremental base choices", async () => {
    const w = await openArtifacts();
    api.mockResolvedValueOnce(undefined);
    await w.find('[aria-label="删除 1.0.0"]').trigger("click");
    await flushPromises();
    expect(api).toHaveBeenLastCalledWith("/configs/1/releases/1001", { method: "DELETE" });
    expect(w.findAll("#release-panel-artifacts tbody tr")).toHaveLength(1);
    expect(w.find('[aria-label="下载 2.0.0"]').exists()).toBe(true);
    expect(w.emitted("changed")).toHaveLength(1);
    expect(notify).toHaveBeenCalledWith("版本 1.0.0 的制品已删除");
    await w.find('[aria-label="下载 2.0.0"]').trigger("click");
    expect(w.find('input[value="DELTA"]').attributes("disabled")).toBeDefined();
    expect(w.find('option[value="1001"]').exists()).toBe(false);
  });
  it("keeps the release and allows retry after a failed deletion", async () => {
    const w = await openArtifacts();
    api.mockRejectedValueOnce(new Error("文件暂存失败，请重试"));
    await w.find('[aria-label="删除 2.0.0"]').trigger("click");
    await flushPromises();
    expect(w.text()).toContain("文件暂存失败，请重试");
    expect(w.findAll("#release-panel-artifacts tbody tr")).toHaveLength(2);
    expect(w.find('[aria-label="删除 2.0.0"]').attributes("disabled")).toBeUndefined();
    expect(w.emitted("changed")).toBeUndefined();
  });
  it("prevents duplicate operations while deleting and shows the empty state", async () => {
    const w = await openArtifacts([versions[0]!]);
    let finish!: () => void;
    api.mockImplementationOnce(() => new Promise<void>((resolve) => { finish = resolve; }));
    await w.find('[aria-label="删除 2.0.0"]').trigger("click");
    await flushPromises();
    expect(w.find('[aria-label="删除 2.0.0"]').attributes("aria-busy")).toBe("true");
    expect(w.find('[aria-label="下载 2.0.0"]').attributes("disabled")).toBeDefined();
    await w.find('[aria-label="删除 2.0.0"]').trigger("click");
    expect(api).toHaveBeenCalledTimes(2);
    finish();
    await flushPromises();
    expect(w.text()).toContain("尚未创建版本");
    expect(w.find("#release-panel-artifacts table").exists()).toBe(false);
  });
  it("requires confirmation and an explicit distinct base for incremental downloads", async () => {
    const w = await openDownload();
    expect(w.findAll('input[name="dependency-mode"]')).toHaveLength(3);
    expect(api).toHaveBeenCalledTimes(1);
    await w.find('input[value="DELTA"]').setValue(true);
    expect(button(w, "确认下载").attributes("disabled")).toBeDefined();
    expect(
      w
        .find("select")
        .findAll("option")
        .map((o) => o.attributes("value")),
    ).not.toContain("2002");
    await w.find("select").setValue("1001");
    api.mockResolvedValueOnce({
      id: "job-delta",
      state: "RUNNING",
      mode: "DELTA",
      message: "正在收集依赖",
    });
    await button(w, "确认下载").trigger("click");
    await flushPromises();
    expect(api.mock.calls[1]![0]).toBe(
      "/configs/1/releases/2002/dependency-exports",
    );
    expect(JSON.parse(api.mock.calls[1]![1].body)).toEqual({
      mode: "DELTA",
      targetPlatform: "linux/amd64",
      baseReleaseId: "1001",
    });
    expect(deploymentQueue.exports[0]).toMatchObject({
      id: "job-delta",
      configId: 1,
      version: "2.0.0",
      baseVersion: "1.0.0",
    });
    expect(w.find(".dependency-download-dialog").exists()).toBe(false);
    expect(deploymentQueue.open).toBe(true);
    await button(w, "关闭").trigger("click");
    expect(w.emitted("close")).toHaveLength(1);
    w.unmount();
    expect(deploymentQueue.exports[0]!.state).toBe("RUNNING");
  });
  it("shows X86 and ARM explicitly and submits the selected ARM target", async () => {
    const w = await openDownload();
    await w.find('input[value="FULL"]').setValue(true);
    const platform = w.get("select");
    expect(platform.findAll("option").map((option) => option.text())).toEqual(["X86", "ARM"]);
    expect((platform.element as HTMLSelectElement).value).toBe("linux/amd64");
    await platform.setValue("linux/arm64");
    api.mockResolvedValueOnce({ id: "job-arm", state: "RUNNING", mode: "FULL" });
    await button(w, "确认下载").trigger("click");
    await flushPromises();
    expect(JSON.parse(api.mock.calls[1]![1].body)).toEqual({
      mode: "FULL",
      targetPlatform: "linux/arm64",
      baseReleaseId: null,
    });
  });
  it.each(["NONE", "FULL"] as const)(
    "submits %s to the background queue without retaining a download panel",
    async (mode) => {
      const w = await openDownload();
      await w.find(`input[value="${mode}"]`).setValue(true);
      api.mockResolvedValueOnce({
        id: "job-" + mode,
        state: "SUCCESS",
        mode,
        message: "完成",
      });
      await button(w, "确认下载").trigger("click");
      await flushPromises();
      expect(deploymentQueue.exports[0]).toMatchObject({
        mode,
        state: "SUCCESS",
      });
      expect(JSON.parse(api.mock.calls[1]![1].body)).toEqual({
        mode,
        ...(mode === "FULL" ? { targetPlatform: "linux/amd64" } : {}),
        baseReleaseId: null,
      });
      expect(w.find('a[href*="dependency-exports"]').exists()).toBe(false);
      expect(w.find(".dependency-download-dialog").exists()).toBe(false);
    },
  );
  it("cancels without submitting and retains failed submissions for correction", async () => {
    const w = await openDownload();
    await button(w, "取消").trigger("click");
    expect(api).toHaveBeenCalledTimes(1);
    await w
      .findAll("button")
      .find((b) => b.attributes("aria-label") === "下载 2.0.0")!
      .trigger("click");
    api.mockRejectedValueOnce(new Error("导出队列已满"));
    await button(w, "确认下载").trigger("click");
    await flushPromises();
    expect(w.find(".dependency-download-dialog").text()).toContain(
      "导出队列已满",
    );
    expect(deploymentQueue.exports).toHaveLength(0);
  });
  it("disables incremental downloads when there is no base release", async () => {
    const w = await openDownload([versions[0]!]);
    expect(w.find('input[value="DELTA"]').attributes("disabled")).toBeDefined();
  });
});
