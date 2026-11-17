// @vitest-environment jsdom
import { beforeEach, afterEach, expect, test, vi } from "vitest";
import type { DeployConfig, WorkbenchState, Project } from "./types";

const native = vi.hoisted(() => ({ invoke: vi.fn(), listeners: new Map<string, (event: { payload: unknown }) => void>() }));
vi.mock("@tauri-apps/api/core", () => ({
  invoke: native.invoke,
  isTauri: () => true,
}));
vi.mock("@tauri-apps/api/event", () => ({
  listen: vi.fn(async (name: string, callback: (event: { payload: unknown }) => void) => {
    native.listeners.set(name, callback);
    return () => native.listeners.delete(name);
  }),
}));
vi.mock("@tauri-apps/plugin-dialog", () => ({ open: vi.fn() }));

let stored: WorkbenchState;
let sharedJobs: Record<string, any> = {};
let configs: (baseUrl: string) => Promise<DeployConfig[]>;
let saveConfig: (config: DeployConfig) => Promise<DeployConfig>;
const cloudProject = (name = "项目 A"): DeployConfig => ({
  id: 1,
  code: "web-app",
  name,
  filePattern: ".*\\.zip",
  command: "",
  deployPath: "/srv/web",
  commandExecutor: "AUTO",
  workingDirectory: "",
  deployType: "FRONTEND",
  frontendPreservePaths: ["config.js"],
});
function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((complete) => {
    resolve = complete;
  });
  return { promise, resolve };
}
function click(selector: string) {
  const button = document.querySelector<HTMLButtonElement>(selector);
  expect(button, selector).not.toBeNull();
  button!.click();
}
function submit() {
  document
    .querySelector("#editor-form")!
    .dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
}
function input(name: string, value: string) {
  const element = document.querySelector<HTMLInputElement>(`[name="${name}"]`)!;
  element.value = value;
  element.dispatchEvent(new Event("input", { bubbles: true }));
}
async function start() {
  await import("./main");
  await vi.waitFor(() =>
    expect(document.querySelector(".add-project-card")).not.toBeNull(),
  );
}
async function showCloud() {
  if (!document.querySelector('[data-view="cloud"]'))
    click('[aria-label="打开设置"]');
  click('[data-view="cloud"]');
  await vi.waitFor(() =>
    expect(document.querySelector('[data-apply="web-app"]')).not.toBeNull(),
  );
}

beforeEach(() => {
  vi.resetModules();
  native.listeners.clear();
  document.body.innerHTML = '<div id="app"></div>';
  HTMLDialogElement.prototype.showModal = function () {
    this.open = true;
  };
  stored = {
    centers: [
      {
        id: "center-a",
        name: "中心 A",
        baseUrl: "http://a:8210",
        production: false,
      },
      {
        id: "center-b",
        name: "中心 B",
        baseUrl: "http://b:8210",
        production: false,
      },
    ],
    projects: [],
    scripts: [],
    releases: [],
  };
  configs = async (baseUrl) => [
    cloudProject(baseUrl.includes("b:") ? "项目 B" : "项目 A"),
  ];
  saveConfig = async (config) => config;
  sharedJobs = {};
  native.invoke.mockReset();
  native.invoke.mockImplementation(
    async (command: string, args: Record<string, unknown>) => {
      if (command === "get_mcp_status" || command === "configure_mcp")
        return { enabled: args?.enabled ?? false, running: args?.enabled ?? false, port: args?.port ?? 18210, url: "http://127.0.0.1:18210/mcp", codexConfig: "[mcp_servers.shipyard]" };
      if (command === "register_codex") return "已登记 shipyard MCP";
      if (command === "get_release") return sharedJobs[args.releaseId as string];
      if (command === "start_release") {
        const request = args.request as any;
        const project = stored.projects.find((p) => p.id === request.projectId)!;
        const center = stored.centers.find((c) => c.id === request.centerId)!;
        const id = `mcp-${crypto.randomUUID()}`;
        const job = { id, projectId: project.id, projectName: project.name, centerId: center.id,
          centerName: center.name, baseUrl: center.baseUrl, createdAt: new Date().toISOString(),
          phase: "deploy", state: "SUCCESS", message: "发布完成", taskId: "task-a",
          artifact: { projectId: project.id, artifactName: project.artifactName, artifactPath: `D:/artifacts/${project.artifactName}`, sha256: "a".repeat(64), zipBytes: 1024, fileCount: 1 } };
        sharedJobs[id] = job;
        stored.releases.unshift({ ...job, artifactName: project.artifactName });
        return structuredClone(job);
      }
      if (command === "list_git_branches") return ["main", "release/test"];
      if (command === "get_worktree_directory") return stored.worktreeRoot || "D:/workbench/worktrees";
      if (command === "load_state") return structuredClone(stored);
      if (command === "save_state") {
        stored = structuredClone(args.state as WorkbenchState);
        return;
      }
      if (command === "get_deploy_configs")
        return configs(args.baseUrl as string);
      if (command === "save_deploy_config")
        return saveConfig(args.config as DeployConfig);
      if (command === "run_packaging") {
        const project = args.project as Project;
        return {
          projectId: project.id,
          artifactPath: `D:/artifacts/${project.artifactName}`,
          artifactName: project.artifactName,
          fileCount: 2,
          zipBytes: 1024,
          sha256: "a".repeat(64),
        };
      }
      if (command === "release_artifact")
        return { taskId: "task-a", state: "SUCCESS", message: "发布完成" };
      if (command === "stream_deployment_events") return;
      if (command === "get_deployment_task")
        return {
          taskId: "task-a",
          state: "SUCCESS",
          completed: true,
          message: "发布完成",
        };
      throw new Error(`Unexpected command ${command}`);
    },
  );
});
afterEach(() => {
  document.body.innerHTML = "";
});

test("applying the same cloud code remains isolated by center and cannot duplicate on double click", async () => {
  await start();
  await showCloud();
  const apply = document.querySelector<HTMLButtonElement>(
    '[data-apply="web-app"]',
  )!;
  apply.click();
  apply.click();
  await vi.waitFor(() => expect(stored.projects).toHaveLength(1));
  await vi.waitFor(() =>
    expect(document.querySelector(".project-card")).not.toBeNull(),
  );
  await showCloud();
  const select = document.querySelector<HTMLSelectElement>("#center-select")!;
  select.value = "center-b";
  select.dispatchEvent(new Event("change"));
  await vi.waitFor(() =>
    expect(document.querySelector(".cloud-row strong")?.textContent).toBe(
      "项目 B",
    ),
  );
  expect(document.querySelector(".cloud-row strong")!.textContent).toBe(
    "项目 B",
  );
  click('[data-apply="web-app"]');
  await vi.waitFor(() => expect(stored.projects).toHaveLength(2));
  expect(stored.projects.map((project) => project.centerId)).toEqual([
    "center-a",
    "center-b",
  ]);
  expect(stored.projects[0].id).not.toBe(stored.projects[1].id);
});

test("cloud editor cannot close while a save is pending", async () => {
  const pending = deferred<DeployConfig>();
  saveConfig = () => pending.promise;
  await start();
  await showCloud();
  click('[data-edit-cloud="web-app"]');
  input("name", "更新后的项目");
  submit();
  const dialog = document.querySelector("dialog")!;
  const closeButtons = [
    ...dialog.querySelectorAll<HTMLButtonElement>(
      '[data-action="close-editor"]',
    ),
  ];
  expect(closeButtons.every((button) => button.disabled)).toBe(true);
  closeButtons[0].click();
  dialog.dispatchEvent(new Event("cancel", { cancelable: true }));
  expect(document.querySelector("dialog")).toBe(dialog);
  pending.resolve(cloudProject("更新后的项目"));
  await vi.waitFor(() => expect(document.querySelector("dialog")).toBeNull());
  expect(document.querySelector(".cloud-row strong")!.textContent).toBe(
    "更新后的项目",
  );
});

test("a late project response from the old center URL cannot populate the new center cache", async () => {
  const oldResponse = deferred<DeployConfig[]>();
  configs = (url) =>
    url === "http://a:8210"
      ? oldResponse.promise
      : Promise.resolve([cloudProject("新服务器项目")]);
  await start();
  click('[aria-label="打开设置"]');
  click('[data-view="cloud"]');
  await vi.waitFor(() =>
    expect(document.querySelector(".loading")).not.toBeNull(),
  );
  click('[data-view="centers"]');
  click('[data-edit-center="center-a"]');
  input("baseUrl", "http://new-a:8210");
  submit();
  await vi.waitFor(() =>
    expect(stored.centers[0].baseUrl).toBe("http://new-a:8210"),
  );
  oldResponse.resolve([cloudProject("旧服务器项目")]);
  await vi.waitFor(() => expect(document.querySelector("dialog")).toBeNull());
  await showCloud();
  expect(document.querySelector(".cloud-row strong")!.textContent).toBe(
    "新服务器项目",
  );
  expect(document.body.textContent).not.toContain("旧服务器项目");
});

test("plus card creates one local project with independent bindings for two centers", async () => {
  await start();
  expect(document.querySelector(".settings-sidebar")).toBeNull();
  click(".add-project-card");
  input("name", "门户");
  input("root", "D:\\portal");
  expect(document.querySelector('select[name="scriptId"]')).toBeNull();
  input("buildCommand", '& "{projectDir}/scripts/package.ps1" -OutputDirectory "{artifactDir}" -ArtifactName "{artifactName}"');
  input("outputDir", "dist");
  input("artifactName", "portal.zip");
  for (const id of ["center-a", "center-b"]) {
    (
      document.querySelector(`[name="bind-${id}"]`) as HTMLInputElement
    ).checked = true;
    input(`code-${id}`, id === "center-a" ? "portal-test" : "portal-prod");
  }
  submit();
  await vi.waitFor(() => expect(stored.projects).toHaveLength(1));
  expect(stored.scripts).toHaveLength(0);
  expect(stored.projects[0].buildCommand).toContain('-OutputDirectory "{artifactDir}"');
  expect(
    stored.projects[0].bindings?.map((binding) => binding.deployConfigCode),
  ).toEqual(["portal-test", "portal-prod"]);
  await vi.waitFor(() =>
    expect(document.querySelectorAll("[data-release-project]")).toHaveLength(2),
  );
  expect(
    document.querySelector(".app-footer [aria-label='打开设置']"),
  ).not.toBeNull();
  click('[aria-label="打开设置"]');
  expect(document.querySelectorAll(".settings-project-row")).toHaveLength(1);
});

test("one card can acquire a second center binding from the cloud page", async () => {
  await start();
  await showCloud();
  click('[data-apply="web-app"]');
  await vi.waitFor(() => expect(stored.projects).toHaveLength(1));
  await showCloud();
  const select = document.querySelector<HTMLSelectElement>("#center-select")!;
  select.value = "center-b";
  select.dispatchEvent(new Event("change"));
  await vi.waitFor(() =>
    expect(document.querySelector(".cloud-row strong")?.textContent).toBe(
      "项目 B",
    ),
  );
  const target = document.querySelector<HTMLSelectElement>(
    "#apply-project-select",
  )!;
  target.value = stored.projects[0].id;
  target.dispatchEvent(new Event("change"));
  click('[data-apply="web-app"]');
  await vi.waitFor(() => expect(stored.projects[0].bindings).toHaveLength(2));
  expect(stored.projects).toHaveLength(1);
  expect(
    stored.projects[0].bindings?.map((binding) => binding.centerId),
  ).toEqual(["center-a", "center-b"]);
});

function seedReadyProject() {
  stored.scripts = [
    { id: "build", name: "构建", command: "npm run build", description: "" },
  ];
  stored.projects = [
    {
      id: "local",
      name: "门户",
      root: "D:/portal",
      scriptId: "build",
      outputDir: "dist",
      artifactName: "portal.zip",
      centerId: "center-a",
      deployConfigCode: "portal-test",
      bindings: [
        {
          centerId: "center-a",
          deployConfigCode: "portal-test",
          baseCommand: "",
          arguments: "",
        },
        {
          centerId: "center-b",
          deployConfigCode: "portal-prod",
          baseCommand: "",
          arguments: "",
        },
      ],
    },
  ];
}



test("old single-center configuration renders as a card and remains editable", async () => {
  seedReadyProject();
  delete stored.projects[0].bindings;
  await start();
  expect(document.querySelectorAll("[data-release-project]")).toHaveLength(1);
  click('[data-edit-project="local"]');
  expect(
    (document.querySelector('[name="bind-center-a"]') as HTMLInputElement)
      .checked,
  ).toBe(true);
  input("name", "兼容旧配置");
  submit();
  await vi.waitFor(() => expect(stored.projects[0].name).toBe("兼容旧配置"));
  expect((stored.projects[0] as Project).bindings?.[0].deployConfigCode).toBe(
    "portal-test",
  );
});

test("missing deployment variables block the pipeline before packaging", async () => {
  seedReadyProject();
  stored.projects[0].bindings![0].deploymentArgumentTemplate = "--port {{PORT}}";
  await start(); click('[data-release-center="center-a"]');
  await vi.waitFor(() => expect(document.querySelector(".notification")?.textContent).toContain("PORT"));
  expect(native.invoke.mock.calls.some(([command]) => command === "run_packaging" || command === "release_artifact")).toBe(false);
});







test("branch source settings persist and are passed to packaging", async () => {
  seedReadyProject(); await start(); click('[data-edit-project="local"]');
  click('[name="worktreeEnabled"]'); input("gitRemote","origin"); input("gitBranch","release/test"); input("gitPrepareCommand","npm ci --prefix frontend");
  input("outputDir","D:/releases/portal.zip"); submit();
  await vi.waitFor(()=>expect(document.querySelector("dialog")).toBeNull());
  expect(stored.projects[0]).toMatchObject({sourceMode:"local",worktreeEnabled:true,gitRemote:"origin",gitBranch:"release/test",outputDir:"D:/releases/portal.zip"});
  click('[data-toggle-source="local"]');
  await vi.waitFor(() => expect(document.querySelector('.worktree-mode')).not.toBeNull());
  click('[data-release-center="center-a"]');
  await vi.waitFor(() => expect(document.querySelector('#branch-form')).not.toBeNull(), { timeout: 1500 });
  expect(document.querySelector<HTMLInputElement>('[name="branch"]')!.value).toBe("release/test");
  input("branch", "main");
  document.querySelector('#branch-form')!.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
  await vi.waitFor(()=>expect(stored.releases).toHaveLength(1));
  expect(native.invoke.mock.calls.find(([command])=>command==="start_release")![1].request).toMatchObject({projectId:"local",branch:"main"});
});


test("legacy command is editable and the saved project command is used without a preset", async () => {
  seedReadyProject();
  await start();
  click('[data-edit-project="local"]');
  expect(document.querySelector<HTMLTextAreaElement>('[name="buildCommand"]')!.value).toBe("npm run build");
  const command = '& "{projectDir}/package.ps1" -OutputDirectory "{artifactDir}" -Name "{artifactName}" --mode production';
  input("buildCommand", command);
  submit();
  await vi.waitFor(() => expect(document.querySelector("dialog")).toBeNull());
  expect(stored.projects[0].buildCommand).toBe(command);
  click('[data-release-center="center-a"]');
  await vi.waitFor(() => expect(native.invoke.mock.calls.some(([name]) => name === "start_release")).toBe(true));
  const args = native.invoke.mock.calls.find(([name]) => name === "start_release")![1];
  expect(args.request).toMatchObject({ projectId: "local", centerId: "center-a" });
  expect(args.request).not.toHaveProperty("command");
  await vi.waitFor(() => expect(stored.releases).toHaveLength(1));
});

test("clearing a command cannot silently fall back to the old script binding", async () => {
  seedReadyProject();
  await start();
  click('[data-edit-project="local"]');
  input("buildCommand", "   ");
  submit();
  await vi.waitFor(() => expect(document.body.textContent).toContain("请填写名称、目录、打包命令和产物配置"));
  expect(stored.projects[0].buildCommand).toBeUndefined();
  expect(native.invoke.mock.calls.some(([name]) => name === "run_packaging")).toBe(false);
});

test("an imported script is converted to an escaped editable invocation", async () => {
  seedReadyProject();
  stored.scripts[0].filePath = "D:/my scripts/it's build.ps1";
  await start();
  click('[data-edit-project="local"]');
  expect(document.querySelector<HTMLTextAreaElement>('[name="buildCommand"]')!.value).toBe(`& 'D:/my scripts/it''s build.ps1' "{projectDir}" "{artifactPath}" "{artifactPath}"`);
});

test("double clicking a card opens project settings and double clicking a push button does not", async () => {
  seedReadyProject();
  await start();
  document.querySelector('[data-release-center="center-a"]')!.dispatchEvent(new MouseEvent("dblclick", { bubbles: true }));
  expect(document.querySelector("#editor-form")).toBeNull();
  document.querySelector('[data-project-card="local"]')!.dispatchEvent(new MouseEvent("dblclick", { bubbles: true }));
  expect(document.querySelector<HTMLInputElement>('[name="name"]')!.value).toBe("门户");
  expect(native.invoke.mock.calls.some(([command]) => command === "run_packaging")).toBe(false);
});








test("idle release status is always present and opens details without starting a build", async () => {
  seedReadyProject();
  await start();
  expect(document.querySelector(".card-release-status.idle")).not.toBeNull();
  expect(document.querySelector(".release-status-label")?.textContent).toBe("尚未推送");
  click("[data-open-progress]");
  expect(document.querySelector(".release-dialog[open]")?.textContent).toContain("尚无推送记录");
  expect(native.invoke.mock.calls.some(([command]) => command === "run_packaging")).toBe(false);
  click('[data-action="close-progress"]');
  expect(document.querySelector(".card-release-status.idle")).not.toBeNull();
});

test("successful status remains clickable after closing details and reopening the application", async () => {
  seedReadyProject();
  await start();
  click('[data-release-center="center-a"]');
  await vi.waitFor(() => expect(document.querySelector(".card-release-status.success")).not.toBeNull());
  click('[data-action="close-progress"]');
  expect(document.querySelector(".release-status-label")?.textContent).toBe("5/5 发布成功");
  click("[data-open-progress]");
  expect(document.querySelector(".release-console")?.textContent).toContain("发布完成");
  vi.resetModules();
  document.body.innerHTML = '<div id="app"></div>';
  await start();
  expect(document.querySelector(".card-release-status.success")).not.toBeNull();
  click("[data-open-progress]");
  expect(document.querySelector(".release-console")?.textContent).toContain("发布完成");
});





function worktreeProject(branch = "release/test") {
  seedReadyProject(); Object.assign(stored.projects[0], { worktreeEnabled: true, sourceMode: "branch", gitRemote: "origin", gitBranch: branch });
}
function doublePush(center = "center-a") {
  const button = document.querySelector(`[data-release-center="${center}"]`)!;
  button.dispatchEvent(new MouseEvent("click", { bubbles: true, detail: 1 }));
  button.dispatchEvent(new MouseEvent("click", { bubbles: true, detail: 2 }));
  button.dispatchEvent(new MouseEvent("dblclick", { bubbles: true, detail: 2 }));
}
test("worktree double click publishes once to clicked center without delayed picker", async () => {
  worktreeProject(); await start(); doublePush("center-b");
  await vi.waitFor(() => expect(stored.releases).toHaveLength(1));
  await new Promise((resolve) => setTimeout(resolve, 550));
  expect(document.querySelector("#branch-form")).toBeNull();
  expect(native.invoke.mock.calls.filter(([name]) => name === "start_release")).toHaveLength(1);
  expect(native.invoke.mock.calls.find(([name]) => name === "start_release")![1].request.centerId).toBe("center-b");
  expect(stored.projects[0].gitBranch).toBe("release/test");
});
test("worktree double click without history opens picker and cancel does not build", async () => {
  worktreeProject(""); await start(); doublePush();
  await vi.waitFor(() => expect(document.querySelector("#branch-form")).not.toBeNull());
  click("[data-close-branch]");
  expect(native.invoke.mock.calls.some(([name]) => name === "run_packaging")).toBe(false);
  expect(stored.projects[0].gitBranch).toBe("");
});
test("switching to local cancels pending branch selection and publishes local snapshot", async () => {
  worktreeProject(); await start(); click('[data-release-center="center-a"]'); click('[data-toggle-source="local"]');
  await vi.waitFor(() => expect(document.querySelector(".local-mode")).not.toBeNull());
  click('[data-release-center="center-a"]');
  await vi.waitFor(() => expect(stored.releases).toHaveLength(1));
  await new Promise((resolve) => setTimeout(resolve, 550));
  expect(document.querySelector("#branch-form")).toBeNull();
  expect(native.invoke.mock.calls.find(([name]) => name === "start_release")![1].request.branch).toBeUndefined();
  expect(stored.projects[0].gitBranch).toBe("release/test");
});
test("closing picker ignores late remote responses", async () => {
  worktreeProject(""); const pending = deferred<string[]>();
  const original = native.invoke.getMockImplementation()!;
  native.invoke.mockImplementation((name, args) => name === "list_git_branches" ? pending.promise : original(name, args));
  await start(); doublePush();
  await vi.waitFor(() => expect(document.querySelector("#branch-form")).not.toBeNull());
  click("[data-close-branch]"); pending.resolve(["new-branch"]);
  await new Promise((resolve) => setTimeout(resolve, 20));
  expect(document.querySelector("dialog")).toBeNull();
  expect(native.invoke.mock.calls.some(([name]) => name === "run_packaging")).toBe(false);
});
test("managed directory is saved without losing project or center settings", async () => {
  seedReadyProject(); await start(); click('[aria-label="打开设置"]'); click('[data-view="worktrees"]');
  await vi.waitFor(() => expect(document.querySelector('.worktree-settings')?.textContent).toContain("D:/workbench/worktrees"));
  input("worktreeRoot", "E:/Build Workspaces");
  document.querySelector('#worktree-settings-form')!.dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
  await vi.waitFor(() => expect(stored.worktreeRoot).toBe("E:/Build Workspaces"));
  expect(stored.projects).toHaveLength(1); expect(stored.centers).toHaveLength(2);
});



function emitJob(changes: Record<string, unknown> = {}) {
  const job = { id: "mcp-external", projectId: "local", projectName: "门户", centerId: "center-a", centerName: "中心 A",
    baseUrl: "http://a:8210", createdAt: new Date().toISOString(), state: "RUNNING", phase: "prepare", message: "准备代码", ...changes };
  sharedJobs[job.id] = job;
  native.listeners.get("release-job")!({ payload: job });
  return job;
}
test("MCP jobs appear on the project card and share progress and failure logs", async () => {
  seedReadyProject(); await start();
  emitJob();
  expect(document.querySelector<HTMLButtonElement>('[data-release-center="center-a"]')!.disabled).toBe(true);
  click("[data-open-progress]");
  native.listeners.get("build-log")!({ payload: { projectId: "local", stream: "stage", line: "verify" } });
  native.listeners.get("build-log")!({ payload: { projectId: "local", stream: "stderr", line: "SHA-256 不一致 <script>" } });
  emitJob({ phase: "verify", state: "FAILED", message: "制品校验失败" });
  expect(document.querySelector('[data-release-stage="verify"]')?.classList.contains("failed")).toBe(true);
  expect(document.querySelector(".release-console")?.textContent).toContain("SHA-256 不一致 <script>");
  expect(document.querySelector(".release-console script")).toBeNull();
  expect(native.invoke.mock.calls.some(([name]) => name === "run_packaging" || name === "release_artifact")).toBe(false);
});
test("closing shared progress keeps the task and server progress can finish it", async () => {
  seedReadyProject(); await start(); emitJob({ phase: "build" }); click("[data-open-progress]");
  click('[data-action="close-progress"]');
  emitJob({ phase: "upload", message: "上传制品" });
  expect(document.querySelector(".release-status-label")?.textContent).toContain("上传制品");
  click("[data-open-progress]");
  emitJob({ phase: "deploy", taskId: "server-1", serverProgress: 65, message: "正在部署" });
  expect(document.querySelector<HTMLProgressElement>("#server-progress")!.value).toBe(65);
  emitJob({ phase: "deploy", state: "SUCCESS", serverProgress: 100, message: "服务启动完成" });
  expect(document.querySelectorAll(".release-stages .done")).toHaveLength(5);
  expect(document.querySelector(".release-summary.complete")?.textContent).toContain("服务启动完成");
});
test("UI sends only configured IDs and a distinct idempotency key for each push", async () => {
  seedReadyProject(); await start(); click('[data-release-center="center-a"]');
  await vi.waitFor(() => expect(stored.releases).toHaveLength(1));
  await vi.waitFor(() => expect(document.querySelector('[data-action="close-progress"]')).not.toBeNull());
  click('[data-action="close-progress"]'); click('[data-release-center="center-b"]');
  await vi.waitFor(() => expect(stored.releases).toHaveLength(2));
  const requests = native.invoke.mock.calls.filter(([name]) => name === "start_release").map(([, args]) => args.request);
  expect(requests).toHaveLength(2); expect(requests[0].requestId).not.toBe(requests[1].requestId);
  expect(requests[1]).toMatchObject({ projectId: "local", centerId: "center-b", confirmProduction: false });
  expect(requests[0]).not.toHaveProperty("baseUrl"); expect(requests[0]).not.toHaveProperty("command");
});
test("uncertain MCP results keep the original task blocked and refresh without another release", async () => {
  seedReadyProject(); await start(); const job = emitJob({ phase: "upload", state: "UNKNOWN", message: "中心受理结果待核实" });
  click("[data-open-progress]"); expect(document.querySelector(".release-summary.uncertain")).not.toBeNull();
  sharedJobs[job.id] = { ...job, state: "SUCCESS", phase: "deploy", message: "核实成功" };
  click('[data-action="retry-tracking"]');
  await vi.waitFor(() => expect(document.querySelector(".release-summary.complete")).not.toBeNull());
  expect(native.invoke.mock.calls.some(([name]) => name === "start_release")).toBe(false);
});
test("MCP settings can enable the endpoint and register Codex", async () => {
  await start(); click('[aria-label="打开设置"]'); click('[data-view="mcp"]');
  await vi.waitFor(() => expect(document.querySelector(".mcp-status")?.textContent).toContain("服务未启动"));
  click('[name="mcpEnabled"]'); input("mcpPort", "18211");
  document.querySelector("#mcp-settings-form")!.dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
  await vi.waitFor(() => expect(document.querySelector(".mcp-status")?.textContent).toContain("服务已启动"));
  expect(native.invoke.mock.calls.find(([name]) => name === "configure_mcp")![1]).toEqual({ enabled: true, port: 18211 });
  click('[data-action="register-codex"]');
  await vi.waitFor(() => expect(native.invoke.mock.calls.some(([name]) => name === "register_codex")).toBe(true));
});
