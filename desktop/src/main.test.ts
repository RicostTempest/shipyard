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
import { open as pickFile } from "@tauri-apps/plugin-dialog";

let stored: WorkbenchState;
let sharedJobs: Record<string, any> = {};
let configs: (baseUrl: string) => Promise<DeployConfig[]>;
let saveConfig: (config: DeployConfig) => Promise<DeployConfig>;
let launchContext: (args: any) => Promise<any>;
let saveParameters: (args: any) => Promise<any>;
const standardContext = (code = "web-app") => ({
  config: { ...cloudProject(), code, deployType: "BACKEND", command: "bash /ktwork/python/scripts/shipyard-python-start.sh" },
  profile: { runtime: "PYTHON", script: "shipyard-python-start.sh", parameters: [
    { name: "APP_COMMAND_JSON", label: "入口", value: '["python","main.py","all"]', defaultValue: "", secret: false, required: true },
    { name: "NACOS_AUTH_PWD", label: "密码", value: null, defaultValue: "", secret: true, required: true },
  ] },
  roots: { javaRoot: "/ktwork/java", pythonRoot: "/ktwork/python" },
  artifacts: [{ id: 1, name: "omni-knowledge.tar" }],
});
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
function addCenterBinding(id: string) {
  click("[data-add-binding]");
  document.querySelector<HTMLSelectElement>("[data-binding-select]")!.value = id;
  click("[data-confirm-add-binding]");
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
  launchContext = async () => { throw new Error("此发布中心不支持平台启动参数"); };
  saveParameters = async args => args.profile;
  sharedJobs = {};
  native.invoke.mockReset();
  native.invoke.mockImplementation(
    async (command: string, args: Record<string, unknown>) => {
      if (command === "get_mcp_status" || command === "configure_mcp")
        return { enabled: args?.enabled ?? false, running: args?.enabled ?? false, codexConfig: "[mcp_servers.shipyard]" };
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
      if (command === "get_project_launch_context") return launchContext(args);
      if (command === "save_project_parameters") return saveParameters(args);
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
    addCenterBinding(id);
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
      .value,
  ).toBe("on");
  input("name", "兼容旧配置");
  submit();
  await vi.waitFor(() => expect(stored.projects[0].name).toBe("兼容旧配置"));
  expect((stored.projects[0] as Project).bindings?.[0].deployConfigCode).toBe(
    "portal-test",
  );
});

test("legacy local deployment variables no longer block cloud-configured releases", async () => {
  seedReadyProject();
  stored.projects[0].bindings![0].deploymentArgumentTemplate = "--port {{PORT}}";
  await start(); click('[data-release-center="center-a"]');
  await vi.waitFor(() => expect(native.invoke.mock.calls.some(([command]) => command === "start_release")).toBe(true));
  const request = native.invoke.mock.calls.find(([command]) => command === "start_release")![1].request;
  expect(request).not.toHaveProperty("deploymentArgs");
  expect(JSON.stringify(request)).not.toContain("PORT");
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
  click('[name="mcpEnabled"]');
  document.querySelector("#mcp-settings-form")!.dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
  await vi.waitFor(() => expect(document.querySelector(".mcp-status")?.textContent).toContain("服务已启动"));
  expect(native.invoke.mock.calls.find(([name]) => name === "configure_mcp")![1]).toEqual({ enabled: true });
  click('[data-action="register-codex"]');
  await vi.waitFor(() => expect(native.invoke.mock.calls.some(([name]) => name === "register_codex")).toBe(true));
});

test("center login hands credentials only to native auth and never persists them", async () => {
  const original = native.invoke.getMockImplementation()!;
  native.invoke.mockImplementation(async (name: string, args: any) => name === "login_center" ? "已登录" : original(name, args));
  await start(); click('[aria-label="打开设置"]'); click('[data-view="centers"]');
  click('[data-edit-center="center-a"]');
  const credential = document.querySelector<HTMLInputElement>('[name="centerCredential"]')!;
  expect(credential.type).toBe("text");
  expect(credential.autocomplete).toBe("off");
  expect(credential.classList.contains("masked-input")).toBe(true);
  input("loginUsername", "admin"); input("centerCredential", "test-only-password");
  document.querySelector("#editor-form")!.dispatchEvent(new Event("submit", {bubbles: true, cancelable: true}));
  await vi.waitFor(() => expect(native.invoke.mock.calls.some(([name]) => name === "login_center")).toBe(true));
  await vi.waitFor(() => expect(document.querySelector("#editor-form")).toBeNull());
  expect(JSON.stringify(stored)).not.toContain("test-only-password");
  expect(JSON.stringify(stored)).not.toContain("loginPassword");
  expect(JSON.stringify(stored)).not.toContain("centerCredential");
  expect(native.invoke.mock.calls.find(([name]) => name === "login_center")![1]).toEqual({baseUrl: "http://a:8210", username: "admin", password: "test-only-password"});
});


test("cloud editor renders the shared full command and preserves only the executable configuration on save", async () => {
  configs = async () => [standardContext().config];
  launchContext = async () => standardContext();
  await start(); await showCloud(); click('[data-edit-cloud="web-app"]');
  await vi.waitFor(() => expect(document.querySelector<HTMLTextAreaElement>('[data-launch-command]')?.value).toContain("SHIPYARD_PROJECT_CODE='web-app'"));
  const rendered = document.querySelector<HTMLTextAreaElement>('[data-launch-command]')!.value;
  expect(rendered).toContain("SHIPYARD_ARTIFACT='/ktwork/python/sources/omni-knowledge.tar'");
  expect(rendered).toContain(`APP_COMMAND_JSON='["python","main.py","all"]'`);
  expect(rendered).toContain("NACOS_AUTH_PWD: ");
  expect(document.querySelector<HTMLElement>('[data-cloud-command]')!.hidden).toBe(true);
  expect(native.invoke.mock.calls.find(([command]) => command === "get_project_launch_context")![1]).toEqual({baseUrl:"http://a:8210",configCode:"web-app"});
  submit();
  await vi.waitFor(() => expect(document.querySelector("dialog")).toBeNull());
  const saved = native.invoke.mock.calls.find(([command]) => command === "save_deploy_config")![1].config;
  expect(saved.command).toBe("bash /ktwork/python/scripts/shipyard-python-start.sh");
  expect(JSON.stringify(saved)).not.toContain("SHIPYARD_PROJECT_CODE");
});

test("local binding reads exact center and project without persisting cloud configuration", async () => {
  seedReadyProject(); stored.projects[0].artifactName = "omni-knowledge.tar";
  launchContext = async args => standardContext(args.configCode);
  await start(); click('[data-edit-project="local"]');
  click('[data-read-launch="center-b"]');
  await vi.waitFor(() => expect(document.querySelector<HTMLTextAreaElement>('[data-launch-context="center-b"] [data-launch-command]')?.value).toContain("SHIPYARD_PROJECT_CODE='portal-prod'"));
  expect(native.invoke.mock.calls.some(([command, args]) => command === "get_project_launch_context" && args.baseUrl === "http://b:8210" && args.configCode === "portal-prod")).toBe(true);
  expect(document.querySelector('[name^="deployment-template-"]')).toBeNull();
  expect(document.body.textContent).not.toContain("兼容模式：本地附加参数");
  input("name", "更新后的本机项目"); submit();
  await vi.waitFor(() => expect(stored.projects[0].name).toBe("更新后的本机项目"));
  expect(JSON.stringify(stored)).not.toContain("NACOS_AUTH_PWD");
  expect(JSON.stringify(stored)).not.toContain("SHIPYARD_PROJECT_CODE");
  expect(stored.projects[0].bindings![1].deploymentArgumentTemplate ?? "").toBe("");
});

test("changing a binding or artifact invalidates an already rendered command", async () => {
  seedReadyProject(); stored.projects[0].artifactName = "omni-knowledge.tar";
  launchContext = async args => standardContext(args.configCode);
  await start(); click('[data-edit-project="local"]'); click('[data-read-launch="center-a"]');
  await vi.waitFor(() => expect(document.querySelector('[data-launch-command]')).not.toBeNull());
  input("artifactName", "new.tar");
  expect(document.querySelector('[data-launch-command]')).toBeNull();
  expect(document.querySelector('[data-launch-context="center-a"]')!.textContent).toContain("已变化");
  click('[data-read-launch="center-a"]');
  await vi.waitFor(() => expect(document.querySelector<HTMLTextAreaElement>('[data-launch-command]')?.value).toContain("/sources/new.tar"));
  input("code-center-a", "different-project");
  expect(document.querySelector('[data-launch-command]')).toBeNull();
});

test("a late cloud response cannot populate a closed or different project editor", async () => {
  const pending = deferred<any>(); launchContext = () => pending.promise;
  await start(); await showCloud(); click('[data-edit-cloud="web-app"]');
  click('[data-action="close-editor"]'); click('[data-action="new-cloud"]');
  pending.resolve(standardContext());
  await new Promise(resolve => setTimeout(resolve, 10));
  expect(document.querySelector('[data-launch-command]')).toBeNull();
  expect(document.querySelector<HTMLInputElement>('[name="code"]')!.value).toBe("");
});

test("unsupported centers keep custom commands available with a readable error", async () => {
  await start(); await showCloud(); click('[data-edit-cloud="web-app"]');
  await vi.waitFor(() => expect(document.querySelector('[data-launch-content]')?.textContent).toContain("不支持"));
  expect(document.querySelector<HTMLElement>('[data-cloud-command]')!.hidden).toBe(false);
  expect(document.querySelector('[data-launch-command]')).toBeNull();
});

test("local project profiles are read on demand and never expose a local override editor", async () => {
  seedReadyProject();
  stored.projects[0].bindings![0].deploymentArgumentTemplate = "--port {{PORT}}";
  launchContext = async args => standardContext(args.configCode);
  await start(); click('[data-edit-project="local"]');
  expect(native.invoke.mock.calls.filter(([command]) => command === "get_project_launch_context")).toHaveLength(0);
  click('[data-read-launch="center-a"]'); click('[data-read-launch="center-b"]');
  await vi.waitFor(() => expect(document.querySelectorAll('[data-cloud-parameter="0"]')).toHaveLength(2));
  expect(document.querySelector('[name^="deployment-template-"]')).toBeNull();
  expect(document.querySelector('[data-parse-binding]')).toBeNull();
  expect(native.invoke.mock.calls.filter(([command]) => command === "get_project_launch_context")).toHaveLength(2);
  input("name", "仅修改名称"); submit();
  await vi.waitFor(() => expect(stored.projects[0].name).toBe("仅修改名称"));
  expect(stored.projects[0].bindings![0].deploymentArgumentTemplate).toBe("--port {{PORT}}");
  expect(JSON.stringify(stored)).not.toContain("NACOS_AUTH_PWD");
});

async function openCloudBoundProject() {
  seedReadyProject(); stored.projects[0].artifactName = "omni-knowledge.tar";
  launchContext = async args => standardContext(args.configCode);
  await start(); click('[data-edit-project="local"]'); click('[data-read-launch="center-b"]');
  await vi.waitFor(() => expect(document.querySelector('[data-launch-context="center-b"] [data-cloud-parameter="0"]')).not.toBeNull());
  return document.querySelector<HTMLElement>('[data-launch-context="center-b"]')!;
}
function changeCloudValue(panel: HTMLElement, index: number, value: string) {
  const field = panel.querySelector<HTMLInputElement>(`[data-cloud-parameter="${index}"]`)!;
  field.value=value; field.dispatchEvent(new Event("input", {bubbles:true}));
}

test("cloud edits save only to the selected center and preserve the hidden password", async () => {
  const panel=await openCloudBoundProject();
  const before=structuredClone(stored);
  const confirm=vi.spyOn(window,"confirm").mockReturnValue(true);
  let saved:any;
  saveParameters=async args=>{saved=args;return args.profile;};
  launchContext=async args=>({...standardContext(args.configCode),profile:saved?.profile ?? standardContext(args.configCode).profile});
  changeCloudValue(panel,0,'["python","main.py","all","--new"]');
  panel.querySelector<HTMLButtonElement>('[data-save-cloud-parameters]')!.click();
  await vi.waitFor(()=>expect(panel.querySelector('[data-cloud-save-status]')?.textContent).toContain("已保存到云端"));
  expect(confirm).toHaveBeenCalledWith(expect.stringContaining("中心 B / portal-prod"));
  expect(saved).toMatchObject({baseUrl:"http://b:8210",configCode:"portal-prod"});
  expect(saved.expectedProfile).toEqual(standardContext("portal-prod").profile);
  expect(saved.profile.parameters[1].value).toBeNull();
  expect(panel.querySelector<HTMLTextAreaElement>('[data-launch-command]')!.value).toContain('--new');
  expect(stored).toEqual(before);
  expect(native.invoke.mock.calls.some(([c])=>c==="save_state"||c==="start_release")).toBe(false);
  confirm.mockRestore();
});

test("cancelling a cloud save performs no write", async () => {
  const panel=await openCloudBoundProject();
  const confirm=vi.spyOn(window,"confirm").mockReturnValue(false);
  changeCloudValue(panel,0,"new value"); panel.querySelector<HTMLButtonElement>('[data-save-cloud-parameters]')!.click();
  await Promise.resolve();
  expect(native.invoke.mock.calls.some(([c])=>c==="save_project_parameters")).toBe(false);
  expect(panel.dataset.dirty).toBe("true"); confirm.mockRestore();
});

test("failed cloud saves retain the draft and never overwrite local state", async () => {
  const panel=await openCloudBoundProject();
  const confirm=vi.spyOn(window,"confirm").mockReturnValue(true);
  saveParameters=async()=>{throw new Error("云端参数已被修改，请刷新");};
  changeCloudValue(panel,0,"new value"); panel.querySelector<HTMLButtonElement>('[data-save-cloud-parameters]')!.click();
  await vi.waitFor(()=>expect(panel.querySelector('[data-cloud-save-status]')?.textContent).toContain("请刷新"));
  expect(panel.querySelector<HTMLInputElement>('[data-cloud-parameter="0"]')!.value).toBe("new value");
  expect(panel.querySelector<HTMLButtonElement>('[data-save-cloud-parameters]')!.disabled).toBe(false);
  expect(native.invoke.mock.calls.some(([c])=>c==="save_state")).toBe(false); confirm.mockRestore();
});

test("pending cloud save cannot be duplicated or closed", async () => {
  const panel=await openCloudBoundProject(), pending=deferred<any>();
  const confirm=vi.spyOn(window,"confirm").mockReturnValue(true);
  saveParameters=()=>pending.promise;
  changeCloudValue(panel,0,"new value");
  const button=panel.querySelector<HTMLButtonElement>('[data-save-cloud-parameters]')!;
  button.click();button.click();click('[data-action="close-editor"]');
  expect(document.querySelector("dialog")).not.toBeNull();
  expect(native.invoke.mock.calls.filter(([c])=>c==="save_project_parameters")).toHaveLength(1);
  expect(document.querySelector<HTMLInputElement>('[name="code-center-b"]')!.disabled).toBe(true);
  pending.resolve(standardContext().profile);
  await vi.waitFor(()=>expect(panel.querySelector('[data-cloud-save-status]')?.textContent).toContain("已保存"));
  expect(document.querySelector<HTMLInputElement>('[name="code-center-b"]')!.disabled).toBe(false);
  confirm.mockRestore();
});

test("switching cloud project reads the new source and cannot keep the previous parameter draft", async () => {
  const panel=await openCloudBoundProject(); changeCloudValue(panel,0,"draft");
  input("code-center-b","omni-knowledge");
  document.querySelector<HTMLInputElement>('[name="code-center-b"]')!.dispatchEvent(new Event("change",{bubbles:true}));
  await vi.waitFor(()=>expect(panel.querySelector<HTMLTextAreaElement>('[data-launch-command]')?.value).toContain("SHIPYARD_PROJECT_CODE='omni-knowledge'"));
  expect(panel.dataset.dirty).toBe("false");
  expect(native.invoke.mock.calls.some(([c])=>c==="save_project_parameters")).toBe(false);
});

test("old native program errors explain upgrading instead of exposing an unknown command", async () => {
  seedReadyProject();launchContext=async()=>{throw new Error("Command get_project_launch_context not found");};
  await start();click('[data-edit-project="local"]');click('[data-read-launch="center-a"]');
  await vi.waitFor(()=>expect(document.querySelector('[data-launch-content]')?.textContent).toContain("版本过旧"));
  expect(document.querySelector('[data-launch-content]')?.textContent).not.toContain("Command");
});

test("unsaved cloud edits block the outer save without losing the editable draft", async () => {
  const panel=await openCloudBoundProject();changeCloudValue(panel,0,"unsaved");submit();
  await vi.waitFor(()=>expect(document.querySelector('.notification')?.textContent).toContain("请先保存云端参数"));
  expect(document.querySelector('fieldset')!.disabled).toBe(false);
  expect(panel.querySelector<HTMLInputElement>('[data-cloud-parameter="0"]')!.value).toBe("unsaved");
  expect(native.invoke.mock.calls.some(([c])=>c==="save_state")).toBe(false);
});

test("custom cloud projects use their cloud command and do not expose local arguments", async () => {
  seedReadyProject();launchContext=async args=>({...standardContext(args.configCode),profile:{runtime:"CUSTOM",script:"",parameters:[]},config:{...cloudProject(),code:args.configCode,command:"sh original-start.sh"}});
  await start();click('[data-edit-project="local"]');click('[data-read-launch="center-a"]');
  await vi.waitFor(()=>expect(document.querySelector('[data-cloud-save-status]')).not.toBeNull());
  expect(document.querySelector('.cloud-custom-command')!.textContent).toBe("sh original-start.sh");
  expect(document.querySelector('[name^="deployment-template-"]')).toBeNull();
  input("name","only name");submit();
  await vi.waitFor(()=>expect(stored.projects[0].name).toBe("only name"));
  expect(native.invoke.mock.calls.some(([c])=>c==="save_project_parameters")).toBe(false);
});

const platformFixture = () => ({
  settings: { artifactName: "shipyard-server.jar", uploadDirectory: "/srv/shipyard/sources", startupCommand: "sh /srv/shipyard/bin/shipyard-java-start.sh shipyard-server" },
  status: { configured: true, updateAllowed: true, message: "当前可以更新" },
  activity: { startedAt: Date.now(), records: [{ id: "task:update-1", state: "SUCCESS", progress: 100, message: "更新完成", createdAt: Date.now() }] },
});
async function openPlatform() {
  await start(); click('[data-view="projects"]'); click('[data-view="platform-update"]');
}
function mockPlatform(read: (base: string) => Promise<unknown> = async () => platformFixture()) {
  const fallback = native.invoke.getMockImplementation()!;
  native.invoke.mockImplementation(async (command, args) => {
    if (command === "platform_update_context") return read(args.baseUrl);
    if (command === "platform_update_logs") return "platform update log";
    if (command === "platform_update_upload") return { taskId: "new-update" };
    return fallback(command, args);
  });
}
test("platform updates use a separate view and read-only cloud settings", async () => {
  mockPlatform(); await openPlatform();
  await vi.waitFor(() => expect(document.querySelector('.platform-update-details')?.textContent).toContain("shipyard-server.jar"));
  expect(document.querySelector('.platform-update-details')!.textContent).toContain("/srv/shipyard/bin/shipyard-java-start.sh");
  expect(document.querySelector('.platform-update-logs')!.textContent).toContain("platform update log");
  expect(stored.projects).toEqual([]); expect(stored.releases).toEqual([]);
  click('[data-view="workspace"]');
});
test("non-admin or expired sessions cannot select or submit a platform package", async () => {
  mockPlatform(async () => { throw new Error("仅 admin 可以更新研发中心平台"); }); await openPlatform();
  await vi.waitFor(() => expect(document.querySelector('.platform-update-panel [role="alert"]')?.textContent).toContain("仅 admin"));
  expect(document.querySelector('[data-action="upload-platform"]')).toBeNull();
  expect(document.querySelector('[data-action="choose-platform-jar"]')).toBeNull();
  click('[data-view="workspace"]');
});
test("a status refresh preserves a pending platform JAR selection", async () => {
  const selection = deferred<string>();
  mockPlatform();
  vi.mocked(pickFile).mockReturnValue(selection.promise);
  await openPlatform();
  await vi.waitFor(() => expect(document.querySelector('[data-action="choose-platform-jar"]')).not.toBeNull());
  click('[data-action="choose-platform-jar"]');
  click('[data-action="refresh-platform"]');
  await vi.waitFor(() => {
    expect(native.invoke.mock.calls.filter(([command]) => command === "platform_update_context")).toHaveLength(2);
    expect(document.querySelector<HTMLButtonElement>('[data-action="refresh-platform"]')!.disabled).toBe(false);
  });
  selection.resolve("D:/build/shipyard-server.jar");
  await vi.waitFor(() => expect(document.querySelector<HTMLInputElement>('.platform-update-toolbar input')!.value).toBe("D:/build/shipyard-server.jar"));
  click('[data-view="workspace"]');
});
test("platform updates require confirmation and do not enter ordinary releases", async () => {
  mockPlatform(); vi.mocked(pickFile).mockResolvedValue("D:/build/shipyard-server.jar");
  const confirm = vi.spyOn(window, "confirm").mockReturnValue(false);
  await openPlatform();
  await vi.waitFor(() => expect(document.querySelector('[data-action="choose-platform-jar"]')).not.toBeNull());
  click('[data-action="choose-platform-jar"]');
  await vi.waitFor(() => expect(document.querySelector<HTMLButtonElement>('[data-action="upload-platform"]')!.disabled).toBe(false));
  click('[data-action="upload-platform"]');
  expect(native.invoke.mock.calls.some(([cmd]) => cmd === "platform_update_upload")).toBe(false);
  confirm.mockReturnValue(true); click('[data-action="upload-platform"]');
  await vi.waitFor(() => expect(native.invoke).toHaveBeenCalledWith("platform_update_upload", { baseUrl: "http://a:8210", artifactPath: "D:/build/shipyard-server.jar" }));
  await vi.waitFor(() => expect(document.querySelector<HTMLButtonElement>('[data-action="upload-platform"]')!.disabled).toBe(true));
  expect(confirm.mock.calls.at(-1)?.[0]).toContain("http://a:8210");
  expect(stored.releases).toEqual([]); expect(stored.projects).toEqual([]);
  confirm.mockRestore(); click('[data-view="workspace"]');
});
test("active server deployments disable platform upload", async () => {
  mockPlatform(async () => ({ ...platformFixture(), status: { configured:true, updateAllowed:false, message:"存在发布任务" } }));
  vi.mocked(pickFile).mockResolvedValue("D:/build/shipyard-server.jar"); await openPlatform();
  await vi.waitFor(() => expect(document.querySelector('[data-action="choose-platform-jar"]')).not.toBeNull());
  click('[data-action="choose-platform-jar"]');
  await vi.waitFor(() => expect(document.querySelector<HTMLInputElement>('[aria-label="平台 JAR 路径"]')!.value).toContain("shipyard-server.jar"));
  expect(document.querySelector<HTMLButtonElement>('[data-action="upload-platform"]')!.disabled).toBe(true);
  click('[data-view="workspace"]');
});
test("navigation discards stale platform authorization responses", async () => {
  const pending = deferred<unknown>(); mockPlatform(async base => base.includes("a:") ? pending.promise : platformFixture());
  await openPlatform();
  const select = document.querySelector<HTMLSelectElement>("#platform-center")!;
  // User can navigate away even while an old request is pending.
  click('[data-view="workspace"]'); click('[data-view="projects"]');
  pending.resolve(platformFixture()); await Promise.resolve(); await Promise.resolve();
  expect(document.querySelector('.platform-update-panel')).toBeNull();
  expect(select).not.toBeNull();
});

test("switching centers clears the selected JAR and uses the new target", async () => {
  mockPlatform(); vi.mocked(pickFile).mockResolvedValue("D:/build/shipyard-server.jar"); await openPlatform();
  await vi.waitFor(() => expect(document.querySelector('[data-action="choose-platform-jar"]')).not.toBeNull());
  click('[data-action="choose-platform-jar"]');
  await vi.waitFor(() => expect(document.querySelector<HTMLInputElement>('[aria-label="平台 JAR 路径"]')!.value).not.toBe(""));
  const select=document.querySelector<HTMLSelectElement>("#platform-center")!;
  select.value="center-b";select.dispatchEvent(new Event("change"));
  await vi.waitFor(() => expect(native.invoke).toHaveBeenCalledWith("platform_update_context", {baseUrl:"http://b:8210"}));
  await vi.waitFor(() => expect(document.querySelector<HTMLInputElement>('[aria-label="平台 JAR 路径"]')?.value).toBe(""));
  expect(document.querySelector<HTMLButtonElement>('[data-action="upload-platform"]')!.disabled).toBe(true);
  click('[data-view="workspace"]');
});

test("lost upload responses never retry or retain an immediately reusable package", async () => {
  mockPlatform(); const fallback=native.invoke.getMockImplementation()!;
  native.invoke.mockImplementation(async (command,args) => {
    if(command === "platform_update_upload") throw "连接中断，更新结果待核实";
    return fallback(command,args);
  });
  vi.mocked(pickFile).mockResolvedValue("D:/build/shipyard-server.jar");
  const confirm=vi.spyOn(window,"confirm").mockReturnValue(true);await openPlatform();
  await vi.waitFor(()=>expect(document.querySelector('[data-action="choose-platform-jar"]')).not.toBeNull());
  click('[data-action="choose-platform-jar"]');
  await vi.waitFor(()=>expect(document.querySelector<HTMLButtonElement>('[data-action="upload-platform"]')!.disabled).toBe(false));
  click('[data-action="upload-platform"]');
  await vi.waitFor(()=>expect(document.querySelector('[data-platform-submission]')?.textContent).toContain("更新结果待核实"));
  expect(document.querySelector<HTMLInputElement>('[aria-label="平台 JAR 路径"]')!.value).toBe("");
  click('[data-action="refresh-platform"]');
  await vi.waitFor(()=>expect(document.querySelector<HTMLButtonElement>('[data-action="refresh-platform"]')!.disabled).toBe(false));
  expect(document.querySelector('[data-platform-submission]')!.textContent).toContain("先核实更新记录");
  expect(native.invoke.mock.calls.filter(([cmd])=>cmd === "platform_update_upload")).toHaveLength(1);
  confirm.mockRestore();click('[data-view="workspace"]');
});


test("log observation is explicit per center and survives project edits", async () => {
  seedReadyProject(); await start(); click('[data-edit-project="local"]');
  const toggle = document.querySelector<HTMLInputElement>('[name="observe-center-a"]')!;
  expect(toggle.checked).toBe(false); toggle.checked = true;
  input("log-zone-center-a", "UTC"); input("name", "日志观察项目"); submit();
  await vi.waitFor(() => expect(stored.projects[0].name).toBe("日志观察项目"));
  expect(stored.projects[0].bindings![0].logObservationEnabled).toBe(true);
  expect(stored.projects[0].bindings![0].logTimezone).toBe("UTC");
  expect(stored.projects[0].bindings![1].logObservationEnabled).toBe(false);
  expect(document.querySelector('[data-project-card="local"]')!.textContent).toContain("MCP 日志观察已启用");
  click('[data-edit-project="local"]');
  expect(document.querySelector<HTMLInputElement>('[name="observe-center-a"]')!.checked).toBe(true);
  expect(document.querySelector<HTMLInputElement>('[name="log-zone-center-a"]')!.value).toBe("UTC");
});


test("enabled log observation rejects invalid timezones before saving", async () => {
  seedReadyProject(); await start(); click('[data-edit-project="local"]');
  document.querySelector<HTMLInputElement>('[name="observe-center-a"]')!.checked = true;
  input("log-zone-center-a", "not/a-zone"); submit();
  await vi.waitFor(() => expect(document.body.textContent).toContain("日志时区无效"));
  expect(stored.projects[0].bindings![0].logObservationEnabled).not.toBe(true);
});

test("authentication rejection unlocks release and login continues the original artifact without rebuilding", async () => {
  seedReadyProject(); await start();
  const job = emitJob({ phase: "upload", state: "AUTH_REQUIRED", message: "发布中心未登录，登录后继续上传", artifact: { projectId: "local", artifactName: "web.zip", artifactPath: "D:/artifacts/web.zip", sha256: "a".repeat(64), zipBytes: 1024, fileCount: 1 } });
  expect(document.querySelector<HTMLButtonElement>('[data-release-center="center-a"]')!.disabled).toBe(false);
  expect(document.querySelector(".release-status-label")?.textContent).toContain("等待登录");
  click("[data-open-progress]");
  expect(document.querySelector(".release-summary")?.textContent).toContain("等待登录发布中心");
  expect(document.querySelector('[data-action="retry-tracking"]')).toBeNull();
  click('[data-action="login-release"]');
  expect(document.querySelector("#editor-title")?.textContent).toBe("登录并继续发布");
  input("loginUsername", "admin"); input("loginPassword", "test-only-password");
  const original = native.invoke.getMockImplementation()!;
  native.invoke.mockImplementation(async (name: string, args: any) => {
    if (name === "login_center") return "已登录";
    if (name === "resume_release") return { ...job, state: "RUNNING", message: "继续上传原制品" };
    return original(name, args);
  });
  const form = document.querySelector("#editor-form")!;
  form.dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
  form.dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
  await vi.waitFor(() => expect(document.querySelector("#editor-form")).toBeNull());
  expect(document.querySelector(".release-summary")?.textContent).toContain("继续上传原制品");
  expect(native.invoke.mock.calls.filter(([name]) => name === "resume_release")).toEqual([["resume_release", { releaseId: job.id }]]);
  expect(native.invoke.mock.calls.some(([name]) => ["start_release", "run_packaging", "release_artifact"].includes(name))).toBe(false);
  expect(native.invoke.mock.calls.find(([name]) => name === "login_center")![1]).toEqual({ baseUrl: job.baseUrl, username: "admin", password: "test-only-password" });
  expect(JSON.stringify(stored)).not.toContain("test-only-password");
});

test("failed login keeps the recovery form usable and cancelling returns to the release", async () => {
  seedReadyProject(); await start(); emitJob({ phase: "upload", state: "AUTH_REQUIRED" });
  const original = native.invoke.getMockImplementation()!;
  native.invoke.mockImplementation(async (name: string, args: any) => {
    if (name === "login_center") throw new Error("账号或密码错误");
    return original(name, args);
  });
  click("[data-open-progress]"); click('[data-action="login-release"]');
  input("loginPassword", "wrong");
  document.querySelector("#editor-form")!.dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
  await vi.waitFor(() => expect(document.querySelector("#form-error")?.textContent).toContain("账号或密码错误"));
  expect(document.querySelector<HTMLButtonElement>('[type="submit"]')!.disabled).toBe(false);
  expect(native.invoke.mock.calls.some(([name]) => name === "resume_release")).toBe(false);
  document.querySelector("dialog")!.dispatchEvent(new Event("cancel", { cancelable: true }));
  expect(document.querySelector("#editor-form")).toBeNull();
  expect(document.querySelector('[data-action="login-release"]')).not.toBeNull();
});

test("continuing after settings login cannot submit the same artifact twice", async () => {
  seedReadyProject(); await start();
  const job = emitJob({ phase: "upload", state: "AUTH_REQUIRED" });
  const pending = deferred<any>();
  const original = native.invoke.getMockImplementation()!;
  native.invoke.mockImplementation(async (name: string, args: any) => name === "resume_release" ? pending.promise : original(name, args));
  click("[data-open-progress]"); click('[data-action="continue-release"]');
  expect(document.querySelector<HTMLButtonElement>('[data-action="continue-release"]')!.disabled).toBe(true);
  click('[data-action="continue-release"]');
  pending.resolve({ ...job, state: "RUNNING", message: "继续上传" });
  await vi.waitFor(() => expect(document.querySelector(".release-summary")?.textContent).toContain("继续上传"));
  expect(native.invoke.mock.calls.filter(([name]) => name === "resume_release")).toHaveLength(1);
  expect(native.invoke.mock.calls.some(([name]) => name === "login_center" || name === "start_release")).toBe(false);
});

test("a definite failure can be republished directly from its progress dialog", async () => {
  seedReadyProject(); await start(); emitJob({ phase: "upload", state: "FAILED", message: "云端项目不存在，未受理发布" });
  click("[data-open-progress]"); click('[data-action="retry-release"]');
  await vi.waitFor(() => expect(document.querySelector(".release-summary.complete")).not.toBeNull());
  expect(native.invoke.mock.calls.filter(([name]) => name === "start_release")).toHaveLength(1);
});

test("failed status refresh preserves the uncertain state and its recovery action", async () => {
  seedReadyProject(); await start(); emitJob({ phase: "upload", state: "UNKNOWN", message: "受理结果待核实" });
  const original = native.invoke.getMockImplementation()!;
  native.invoke.mockImplementation(async (name: string, args: any) => {
    if (name === "get_release") throw new Error("暂时无法读取发布状态");
    return original(name, args);
  });
  click("[data-open-progress]"); click('[data-action="retry-tracking"]');
  await vi.waitFor(() => expect(document.querySelector("#notification")?.textContent).toContain("暂时无法读取发布状态"));
  expect(document.querySelector(".release-summary.uncertain")?.textContent).toContain("受理结果待核实");
  expect(document.querySelector('[data-action="retry-tracking"]')).not.toBeNull();
  expect(document.querySelector<HTMLButtonElement>('[data-release-center="center-a"]')!.disabled).toBe(true);
});

test("loading an older failure after the latest login-blocked job keeps its recovery entry visible", async () => {
  seedReadyProject(); await start();
  emitJob({ id: "mcp-newest", phase: "upload", state: "AUTH_REQUIRED", createdAt: "2026-11-19T10:04:54Z", message: "请登录后继续发布" });
  emitJob({ id: "mcp-older", phase: "deploy", state: "FAILED", createdAt: "2026-11-18T10:00:00Z", message: "较早的部署失败" });
  expect(document.querySelector(".release-status-label")?.textContent).toContain("等待登录");
  click("[data-open-progress]");
  expect(document.querySelector(".release-summary")?.textContent).toContain("请登录后继续发布");
  expect(document.querySelector('[data-action="login-release"]')).not.toBeNull();
  expect(document.querySelector<HTMLButtonElement>('[data-release-center="center-a"]')!.disabled).toBe(false);
});


test.each(["prepare", "build", "verify", "upload", "deploy"])("%s keeps unrelated configuration and new projects editable", async (phase) => {
  seedReadyProject();
  stored.projects.push({ ...structuredClone(stored.projects[0]), id: "other", name: "其他项目", buildCommand: "npm run build", bindings: [] });
  await start(); emitJob({ phase });
  expect(document.querySelector<HTMLButtonElement>('[data-action="new-project"]')!.disabled).toBe(false);
  click('[data-action="new-project"]');
  expect(document.querySelector('fieldset')!.disabled).toBe(false);
  input("name", "新项目"); input("root", "D:/new-project"); input("buildCommand", "npm run build");
  input("outputDir", "dist/new.zip"); input("artifactName", "new.zip"); submit();
  await vi.waitFor(() => expect(stored.projects).toHaveLength(3));
  await vi.waitFor(() => expect(document.querySelector("dialog")).toBeNull());
  click('[data-edit-project="other"]'); input("name", "已修改的其他项目"); submit();
  await vi.waitFor(() => expect(stored.projects.find(item => item.id === "other")?.name).toBe("已修改的其他项目"));
  await vi.waitFor(() => expect(document.querySelector("dialog")).toBeNull());
  click('[aria-label="打开设置"]'); click('[data-view="projects"]');
  expect(document.querySelector<HTMLButtonElement>('[data-action="new-project"]')!.disabled).toBe(false);
  expect(document.querySelector('[data-edit-project="local"]')?.textContent).toContain("只读");
  click('[data-edit-project="local"]');
  expect(document.querySelector('fieldset')!.disabled).toBe(true);
  expect(document.querySelector('[data-editor-restriction]')?.textContent).toContain("任务结束后恢复编辑");
  expect(document.querySelector<HTMLButtonElement>('[type="submit"]')!.disabled).toBe(true);
  submit();
  expect(stored.projects.find(item => item.id === "local")?.name).toBe("门户");
});

test("active center metadata and login can be saved while only its address is read-only", async () => {
  seedReadyProject(); await start(); emitJob({ phase: "build" });
  const original = native.invoke.getMockImplementation()!;
  native.invoke.mockImplementation(async (name: string, args: any) => name === "login_center" ? undefined : original(name, args));
  click('[aria-label="打开设置"]'); click('[data-view="centers"]'); click('[data-edit-center="center-a"]');
  expect(document.querySelector('fieldset')!.disabled).toBe(false);
  expect(document.querySelector<HTMLInputElement>('[name="baseUrl"]')!.readOnly).toBe(true);
  expect(document.querySelector('[data-center-address-note]')?.textContent).toContain("名称、生产环境标记和登录信息仍可修改");
  input("name", "更新后的中心"); input("loginUsername", "operator"); input("centerCredential", "new-session-password");
  document.querySelector<HTMLInputElement>('[name="production"]')!.checked = true; submit();
  await vi.waitFor(() => expect(stored.centers[0].name).toBe("更新后的中心"));
  expect(stored.centers[0].baseUrl).toBe("http://a:8210"); expect(stored.centers[0].production).toBe(true);
  expect(native.invoke).toHaveBeenCalledWith("login_center", { baseUrl: "http://a:8210", username: "operator", password: "new-session-password" });
  await vi.waitFor(() => expect(document.querySelector("dialog")).toBeNull());
  click('[data-edit-center="center-b"]');
  expect(document.querySelector<HTMLInputElement>('[name="baseUrl"]')!.readOnly).toBe(false);
  input("baseUrl", "http://new-b:8210"); submit();
  await vi.waitFor(() => expect(stored.centers[1].baseUrl).toBe("http://new-b:8210"));
  await vi.waitFor(() => expect(document.querySelector("dialog")).toBeNull());
  click('[data-action="new-center"]'); input("name", "新中心"); input("baseUrl", "http://new:8210"); submit();
  await vi.waitFor(() => expect(stored.centers).toHaveLength(3));
});

test.each(["UNKNOWN", "TRACKING_ERROR"])("%s keeps the project and center address protected until the result is confirmed", async (state) => {
  seedReadyProject(); await start(); emitJob({ phase: "deploy", state });
  click('[data-edit-project="local"]');
  expect(document.querySelector('fieldset')!.disabled).toBe(true);
  expect(document.querySelector('[data-editor-restriction]')?.textContent).toContain("请先确认原任务状态");
  emitJob({ phase: "deploy", state: "SUCCESS" });
  expect(document.querySelector('fieldset')!.disabled).toBe(false);
  expect(document.querySelector<HTMLButtonElement>('[type="submit"]')!.disabled).toBe(false);
  expect(document.querySelector<HTMLElement>('[data-editor-restriction]')!.hidden).toBe(true);
});

test("release events update the restrictions of an open project form without losing its draft", async () => {
  seedReadyProject(); await start(); click('[data-edit-project="local"]'); input("name", "未保存的草稿");
  emitJob({ phase: "upload" });
  expect(document.querySelector('fieldset')!.disabled).toBe(true);
  expect(document.querySelector<HTMLInputElement>('[name="name"]')!.value).toBe("未保存的草稿");
  const writes = native.invoke.mock.calls.filter(([name]) => name === "save_state").length;
  submit(); expect(native.invoke.mock.calls.filter(([name]) => name === "save_state")).toHaveLength(writes);
  emitJob({ phase: "deploy", state: "SUCCESS" });
  expect(document.querySelector('fieldset')!.disabled).toBe(false); submit();
  await vi.waitFor(() => expect(stored.projects[0].name).toBe("未保存的草稿"));
});

test("center address changes are rejected even if a release begins after the form was opened", async () => {
  seedReadyProject(); await start(); click('[aria-label="打开设置"]'); click('[data-view="centers"]'); click('[data-edit-center="center-a"]');
  input("baseUrl", "http://changed:8210"); emitJob({ phase: "build" });
  expect(document.querySelector<HTMLInputElement>('[name="baseUrl"]')!.readOnly).toBe(true);
  submit(); await vi.waitFor(() => expect(document.querySelector('#form-error')?.textContent).toContain("暂时不能修改服务地址"));
  expect(stored.centers[0].baseUrl).toBe("http://a:8210");
  input("baseUrl", "http://a:8210"); input("name", "可编辑名称"); submit();
  await vi.waitFor(() => expect(stored.centers[0].name).toBe("可编辑名称"));
});

test("an open center form unlocks its address after every release at that center ends", async () => {
  seedReadyProject(); await start(); emitJob(); emitJob({ id: "mcp-other", projectId: "other" });
  click('[aria-label="打开设置"]'); click('[data-view="centers"]'); click('[data-edit-center="center-a"]');
  emitJob({ state: "SUCCESS" });
  expect(document.querySelector<HTMLInputElement>('[name="baseUrl"]')!.readOnly).toBe(true);
  emitJob({ id: "mcp-other", projectId: "other", state: "FAILED" });
  expect(document.querySelector<HTMLInputElement>('[name="baseUrl"]')!.readOnly).toBe(false);
});

test("saving configuration preserves release events received during the write", async () => {
  seedReadyProject(); await start(); emitJob({ phase: "build" });
  click('[aria-label="打开设置"]'); click('[data-view="centers"]'); click('[data-edit-center="center-b"]');
  const write = deferred<void>(); const original = native.invoke.getMockImplementation()!;
  native.invoke.mockImplementation(async (name: string, args: any) => {
    if (name === "save_state") { await write.promise; return original(name, args); }
    return original(name, args);
  });
  input("name", "保存中的中心"); submit();
  await vi.waitFor(() => expect(native.invoke.mock.calls.some(([name]) => name === "save_state")).toBe(true));
  emitJob({ phase: "deploy", state: "SUCCESS", message: "保存期间发布完成" }); write.resolve();
  await vi.waitFor(() => expect(document.querySelector("dialog")).toBeNull());
  click('[data-view="workspace"]'); click('[data-edit-project="local"]');
  expect(document.querySelector('fieldset')!.disabled).toBe(false);
});

test("only scripts used by a releasing project are read-only", async () => {
  seedReadyProject(); stored.scripts.push({ id: "unused", name: "备用脚本", command: "echo ready", description: "" });
  await start(); emitJob({ phase: "build" });
  click('[aria-label="打开设置"]'); click('[data-view="scripts"]'); click('[data-edit-script="build"]');
  expect(document.querySelector('fieldset')!.disabled).toBe(true);
  click('[data-action="close-editor"]'); click('[data-edit-script="unused"]');
  expect(document.querySelector('fieldset')!.disabled).toBe(false); input("name", "修改备用脚本"); submit();
  await vi.waitFor(() => expect(stored.scripts[1].name).toBe("修改备用脚本"));
});

test("applying a cloud binding cannot change the project that is currently releasing", async () => {
  seedReadyProject(); await start(); emitJob({ phase: "deploy" }); await showCloud();
  const select = document.querySelector<HTMLSelectElement>('#apply-project-select')!; select.value = "local"; select.dispatchEvent(new Event("change"));
  click('[data-apply="web-app"]');
  await vi.waitFor(() => expect(document.querySelector('#notification')?.textContent).toContain("配置暂时只读"));
  expect(stored.projects[0].bindings![0].deployConfigCode).toBe("portal-test");
});


test("only selected development centers appear as collapsed cards", async () => {
  seedReadyProject(); stored.centers.push({ id: "center-c", name: "备用中心", baseUrl: "http://c:8210", production: false });
  await start(); click('[data-edit-project="local"]');
  const cards = [...document.querySelectorAll<HTMLDetailsElement>('[data-binding-center]')];
  expect(cards.map(card => card.dataset.bindingCenter)).toEqual(["center-a", "center-b"]);
  expect(cards.every(card => !card.open)).toBe(true);
  expect(document.querySelector('[data-binding-center="center-c"]')).toBeNull();
  expect(cards[0].querySelector('summary')?.textContent).toContain("portal-test");
  expect(native.invoke.mock.calls.some(([name]) => name === "get_deploy_configs" || name === "get_project_launch_context")).toBe(false);
});

test("new projects add only chosen centers and exclude duplicates from the picker", async () => {
  await start(); click('[data-action="new-project"]');
  expect(document.querySelectorAll('[data-binding-center]')).toHaveLength(0);
  expect(document.querySelector<HTMLElement>('[data-binding-empty]')!.hidden).toBe(false);
  addCenterBinding("center-b");
  expect(document.querySelectorAll('[data-binding-center]')).toHaveLength(1);
  expect(document.querySelector<HTMLDetailsElement>('[data-binding-center="center-b"]')!.open).toBe(false);
  click('[data-add-binding]');
  expect([...document.querySelectorAll<HTMLOptionElement>('[data-binding-select] option')].map(option => option.value)).toEqual(["center-a"]);
  click('[data-cancel-add-binding]'); addCenterBinding("center-a");
  expect(document.querySelector<HTMLButtonElement>('[data-add-binding]')!.disabled).toBe(true);
  expect(document.querySelectorAll('[data-binding-center]')).toHaveLength(2);
});

test("adding a center keeps the form, scroll position, expanded cards and unsaved cloud values", async () => {
  stored.centers.push({ id: "center-c", name: "备用中心", baseUrl: "http://c:8210", production: false });
  const panel = await openCloudBoundProject();
  const card = panel.closest<HTMLDetailsElement>('[data-binding-center]')!; card.open = true;
  const form = document.querySelector('#editor-form'); const scroller = document.querySelector<HTMLElement>('.editor-fields')!;
  input("name", "未保存的项目名称"); changeCloudValue(panel, 0, "未保存的云端值"); scroller.scrollTop = 420;
  addCenterBinding("center-c");
  expect(document.querySelector('#editor-form')).toBe(form); expect(scroller.scrollTop).toBe(420); expect(card.open).toBe(true);
  expect(document.querySelector<HTMLInputElement>('[name="name"]')!.value).toBe("未保存的项目名称");
  expect(panel.querySelector<HTMLInputElement>('[data-cloud-parameter="0"]')!.value).toBe("未保存的云端值");
  expect(panel.dataset.dirty).toBe("true"); expect(native.invoke.mock.calls.some(([name]) => name === "save_state")).toBe(false);
});

test("one read action updates the catalog and cloud configuration without rebuilding or scrolling the editor", async () => {
  seedReadyProject(); const catalog = deferred<DeployConfig[]>(), context = deferred<any>();
  configs = () => catalog.promise; launchContext = () => context.promise;
  await start(); click('[data-edit-project="local"]');
  const card = document.querySelector<HTMLDetailsElement>('[data-binding-center="center-a"]')!; card.open = true;
  expect(card.querySelectorAll('[data-read-launch]')).toHaveLength(1); expect(card.querySelector('[data-fetch-binding]')).toBeNull();
  const form = document.querySelector('#editor-form'); const scroller = document.querySelector<HTMLElement>('.editor-fields')!;
  input("name", "读取期间的项目草稿"); scroller.scrollTop = 420;
  const button = card.querySelector<HTMLButtonElement>('[data-read-launch]')!; button.click(); button.click();
  expect(native.invoke.mock.calls.filter(([name]) => name === "get_deploy_configs")).toHaveLength(1);
  expect(native.invoke.mock.calls.filter(([name]) => name === "get_project_launch_context")).toHaveLength(1);
  catalog.resolve([cloudProject("读取到的项目")]); context.resolve(standardContext("portal-test"));
  await vi.waitFor(() => expect(button.disabled).toBe(false));
  expect(card.querySelector('datalist option')?.textContent).toBe("读取到的项目"); expect(card.querySelector('[data-launch-command]')).not.toBeNull();
  expect(document.querySelector('#editor-form')).toBe(form); expect(card.open).toBe(true); expect(scroller.scrollTop).toBe(420);
  expect(document.querySelector<HTMLInputElement>('[name="name"]')!.value).toBe("读取期间的项目草稿");
});

test("reading without a project code loads the choices before requesting any project profile", async () => {
  await start(); click('[data-action="new-project"]'); addCenterBinding("center-a"); click('[data-read-launch="center-a"]');
  await vi.waitFor(() => expect(document.querySelector('datalist option')).not.toBeNull());
  expect(native.invoke.mock.calls.some(([name]) => name === "get_project_launch_context")).toBe(false);
  expect(document.querySelector('[data-binding-read-status]')?.textContent).toContain("选择或输入项目编码");
});

test("removing a center updates only the local draft and makes that center available to add again", async () => {
  seedReadyProject(); await start(); click('[data-edit-project="local"]');
  const remaining = document.querySelector('[data-binding-center="center-b"]');
  click('[data-remove-binding="center-a"]');
  expect(document.querySelector('[data-binding-center="center-a"]')).toBeNull();
  expect(document.querySelector('[data-binding-center="center-b"]')).toBe(remaining);
  expect(stored.projects[0].bindings).toHaveLength(2);
  click('[data-add-binding]'); expect(document.querySelector<HTMLOptionElement>('[data-binding-select] option')!.value).toBe("center-a");
  click('[data-cancel-add-binding]'); submit();
  await vi.waitFor(() => expect(stored.projects[0].bindings?.map(binding => binding.centerId)).toEqual(["center-b"]));
});

test("cancelling a unified reread preserves unsaved parameters without starting either request", async () => {
  const panel = await openCloudBoundProject();
  await vi.waitFor(() => expect(document.querySelector<HTMLButtonElement>('[data-read-launch="center-b"]')!.disabled).toBe(false));
  changeCloudValue(panel, 0, "保留此草稿"); const calls = native.invoke.mock.calls.length;
  const confirm = vi.spyOn(window, "confirm").mockReturnValue(false);
  click('[data-read-launch="center-b"]');
  expect(window.confirm).toHaveBeenCalledTimes(1); expect(native.invoke.mock.calls).toHaveLength(calls);
  expect(panel.querySelector<HTMLInputElement>('[data-cloud-parameter="0"]')!.value).toBe("保留此草稿");
  expect(panel.dataset.dirty).toBe("true"); confirm.mockRestore();
});

test("removing a development center respects unsaved cloud parameter confirmation", async () => {
  const panel = await openCloudBoundProject(); changeCloudValue(panel, 0, "保留参数");
  const confirm = vi.spyOn(window, "confirm").mockReturnValue(false); click('[data-remove-binding="center-b"]');
  expect(panel.isConnected).toBe(true); expect(panel.dataset.dirty).toBe("true");
  confirm.mockReturnValue(true); click('[data-remove-binding="center-b"]');
  expect(panel.isConnected).toBe(false); expect(native.invoke.mock.calls.some(([name]) => name === "save_project_parameters")).toBe(false);
  confirm.mockRestore();
});

test("failed catalog reads still show the selected project profile and can be retried", async () => {
  seedReadyProject(); configs = async () => { throw new Error("项目列表连接失败"); }; launchContext = async args => standardContext(args.configCode);
  await start(); click('[data-edit-project="local"]'); click('[data-read-launch="center-a"]');
  await vi.waitFor(() => expect(document.querySelector('[data-binding-read-status]')?.textContent).toContain("项目列表连接失败"));
  expect(document.querySelector('[data-launch-command]')).not.toBeNull();
  expect(document.querySelector<HTMLButtonElement>('[data-read-launch="center-a"]')!.disabled).toBe(false);
});


test("unified rereads keep the old panel in place but prevent saving stale values while the request is pending", async () => {
  const panel = await openCloudBoundProject();
  await vi.waitFor(() => expect(document.querySelector<HTMLButtonElement>('[data-read-launch="center-b"]')!.disabled).toBe(false));
  changeCloudValue(panel, 0, "读取前的参数");
  const context = deferred<any>(); launchContext = () => context.promise;
  const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
  click('[data-read-launch="center-b"]');
  expect(panel.isConnected).toBe(true); expect(panel.inert).toBe(true);
  panel.querySelector<HTMLButtonElement>('[data-save-cloud-parameters]')!.click();
  expect(native.invoke.mock.calls.some(([name]) => name === "save_project_parameters")).toBe(false);
  context.resolve(standardContext("portal-prod"));
  await vi.waitFor(() => expect(panel.inert).toBe(false));
  expect(panel.querySelector('[data-cloud-parameter="0"]')).not.toBeNull(); confirm.mockRestore();
});
