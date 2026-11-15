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
  native.invoke.mockReset();
  native.invoke.mockImplementation(
    async (command: string, args: Record<string, unknown>) => {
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

test("deployment arguments belong to each center binding and never affect packaging", async () => {
  seedReadyProject();
  await start();
  click('[data-edit-project="local"]');
  input(
    "deployment-template-center-b",
    '--project {{PROJECT}} --port {{PORT}} --package "{deployFilePath}" --mount {{MOUNT}} -- python main.py all',
  );
  click('[data-parse-binding="center-b"]');
  input("deployment-variable-center-b-PROJECT", "omni-knowledge");
  input("deployment-variable-center-b-PORT", "18120");
  input(
    "deployment-variable-center-b-MOUNT",
    "/server path/fonts:/etc/fonts:ro",
  );
  expect(
    document.querySelector('[data-deployment-preview="center-b"]')?.textContent,
  ).toContain("-- python main.py all");
  submit();
  await vi.waitFor(() => expect(document.querySelector("dialog")).toBeNull());
  expect(stored.projects[0].bindings?.[1].deploymentParameterValues).toEqual({
    PROJECT: "omni-knowledge",
    PORT: "18120",
    MOUNT: "/server path/fonts:/etc/fonts:ro",
  });
  expect(stored.projects[0].bindings?.[0].deploymentArgumentTemplate).toBe("");
  expect(document.querySelector('[data-action="open-parameters"]')).toBeNull();
  expect(document.querySelector("[data-build-target]")).toBeNull();
  click('[data-release-center="center-a"]');
  await vi.waitFor(() => expect(stored.releases).toHaveLength(1));
  const build = native.invoke.mock.calls.find(
    ([command]) => command === "run_packaging",
  )!;
  expect(build[1].options).toBeUndefined();
  click('[data-release-center="center-b"]');
  await vi.waitFor(() => expect(stored.releases).toHaveLength(2));
  const uploads = native.invoke.mock.calls.filter(
    ([command]) => command === "release_artifact",
  );
  expect(uploads[0][1].deploymentArgs).toBe("");
  expect(uploads[1][1]).toMatchObject({
    baseUrl: "http://b:8210",
    deployConfig: "portal-prod",
    deploymentArgs:
      "--project omni-knowledge --port 18120 --package \"{deployFilePath}\" --mount '/server path/fonts:/etc/fonts:ro' -- python main.py all",
  });
});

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

test("each push packages again and sends the current artifact checksum", async () => {
  seedReadyProject(); await start();
  expect(document.querySelector("[data-build-project]")).toBeNull();
  expect(document.querySelector(".project-paths")).toBeNull();
  expect(document.querySelector(".artifact")).toBeNull();
  click('[data-release-center="center-a"]'); await vi.waitFor(() => expect(stored.releases).toHaveLength(1));
  click('[data-edit-project="local"]'); input("deployment-template-center-a", "--port 18120 -- python main.py all"); submit();
  await vi.waitFor(() => expect(document.querySelector("dialog")).toBeNull());
  click('[data-release-center="center-a"]'); await vi.waitFor(() => expect(stored.releases).toHaveLength(2));
  expect(native.invoke.mock.calls.filter(([command]) => command === "run_packaging")).toHaveLength(2);
  const uploads=native.invoke.mock.calls.filter(([command])=>command==="release_artifact");
  expect(uploads[1][1]).toMatchObject({deploymentArgs:"--port 18120 -- python main.py all",expectedSha256:"a".repeat(64),expectedSize:1024});
});

test("a failed rebuild never uploads a previous successful artifact", async () => {
  seedReadyProject(); await start();
  click('[data-release-center="center-a"]'); await vi.waitFor(() => expect(stored.releases).toHaveLength(1));
  const base=native.invoke.getMockImplementation()!;
  native.invoke.mockImplementation(async(command,args)=>{if(command==="run_packaging")throw new Error("制品声明不一致");return base(command,args)});
  click('[data-release-center="center-a"]');
  await vi.waitFor(()=>expect(document.querySelector(".release-status-tooltip")?.textContent).toContain("制品声明不一致"));
  expect(native.invoke.mock.calls.filter(([command])=>command==="release_artifact")).toHaveLength(1);
});

test("the upload waits until packaging completes and prevents duplicate pushes", async () => {
  seedReadyProject(); const pending=deferred<unknown>(); const base=native.invoke.getMockImplementation()!;
  native.invoke.mockImplementation(async(command,args)=>command==="run_packaging"?pending.promise:base(command,args));
  await start(); click('[data-release-center="center-a"]');
  expect(document.querySelector<HTMLButtonElement>('[data-release-center="center-b"]')?.disabled).toBe(true);
  expect(native.invoke.mock.calls.some(([command])=>command==="release_artifact")).toBe(false);
  pending.resolve({projectId:"local",artifactName:"portal.zip",artifactPath:"D:/artifacts/portal.zip",sha256:"b".repeat(64),zipBytes:123,fileCount:1});
  await vi.waitFor(()=>expect(stored.releases).toHaveLength(1));
  const commands=native.invoke.mock.calls.map(([command])=>command);
  expect(commands.indexOf("run_packaging")).toBeLessThan(commands.indexOf("release_artifact"));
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
  expect(native.invoke.mock.calls.find(([command])=>command==="run_packaging")![1].project).toMatchObject({sourceMode:"branch",worktreeEnabled:true,gitBranch:"main"});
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
  await vi.waitFor(() => expect(native.invoke.mock.calls.some(([name]) => name === "run_packaging")).toBe(true));
  const args = native.invoke.mock.calls.find(([name]) => name === "run_packaging")![1];
  expect(args.project.buildCommand).toBe(command);
  expect(args.script.command).toBe(command);
  expect(args.script.filePath).toBeUndefined();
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

test("progress window receives real packaging stages and logs, then advances through upload and server output", async () => {
  seedReadyProject();
  const build = deferred<unknown>();
  const upload = deferred<unknown>();
  const task = deferred<unknown>();
  const base = native.invoke.getMockImplementation()!;
  native.invoke.mockImplementation(async (command, args) => {
    if (command === "run_packaging") return build.promise;
    if (command === "release_artifact") return upload.promise;
    if (command === "stream_deployment_events") throw new Error("日志连接中断");
    if (command === "get_deployment_task") return task.promise;
    return base(command, args);
  });
  await start();
  click('[data-release-center="center-a"]');
  expect(document.querySelector(".release-dialog[open]")).not.toBeNull();
  expect(document.querySelector('[data-release-stage="prepare"]')?.classList.contains("active")).toBe(true);
  native.listeners.get("build-log")!({ payload: { projectId: "local", stream: "stage", line: "build" } });
  native.listeners.get("build-log")!({ payload: { projectId: "local", stream: "stdout", line: "frontend build passed" } });
  expect(document.querySelector(".release-console")!.textContent).toContain("frontend build passed");
  native.listeners.get("build-log")!({ payload: { projectId: "local", stream: "stage", line: "verify" } });
  expect(document.querySelector('[data-release-stage="verify"]')?.getAttribute("aria-current")).toBe("step");
  expect(native.invoke.mock.calls.some(([command]) => command === "release_artifact")).toBe(false);
  build.resolve({ projectId: "local", artifactName: "portal.zip", artifactPath: "D:/artifacts/portal.zip", sha256: "c".repeat(64), zipBytes: 123, fileCount: 1 });
  await vi.waitFor(() => expect(document.querySelector('[data-release-stage="upload"]')?.classList.contains("active")).toBe(true));
  upload.resolve({ taskId: "task-a", state: "RUNNING", progress: 10, message: "开始部署", completed: false });
  await vi.waitFor(() => expect(stored.releases).toHaveLength(1));
  await vi.waitFor(() => expect(document.querySelector(".release-log-note")?.textContent).toContain("服务端日志连接中断"));
  const releaseId = stored.releases[0].id;
  native.listeners.get("deployment-event")!({ payload: { releaseId, kind: "log", data: { line: "container started" } } });
  native.listeners.get("deployment-event")!({ payload: { releaseId, kind: "progress", data: { taskId: "task-a", state: "RUNNING", progress: 65, message: "正在启动服务", completed: false } } });
  expect(document.querySelector(".release-console")!.textContent).toContain("container started");
  expect(document.querySelector<HTMLProgressElement>("#server-progress")!.value).toBe(65);
  task.resolve({ taskId: "task-a", state: "SUCCESS", progress: 100, message: "服务启动完成", completed: true });
  await vi.waitFor(() => expect(document.querySelector(".release-summary.complete")?.textContent).toContain("服务启动完成"));
  expect(document.querySelectorAll(".release-stages .done")).toHaveLength(5);
  expect(document.querySelector(".release-log-note")?.textContent).not.toContain("服务端日志连接中断");
});

test("closing progress keeps packaging active, reopening preserves logs and reports the failed stage", async () => {
  seedReadyProject();
  const pending = deferred<unknown>();
  const base = native.invoke.getMockImplementation()!;
  native.invoke.mockImplementation(async (command, args) => command === "run_packaging" ? pending.promise : base(command, args));
  await start();
  click('[data-release-center="center-a"]');
  native.listeners.get("build-log")!({ payload: { projectId: "local", stream: "stage", line: "verify" } });
  native.listeners.get("build-log")!({ payload: { projectId: "local", stream: "stderr", line: "checking artifact" } });
  click('[aria-label="关闭发布进度"]');
  expect(document.querySelector(".release-dialog")).toBeNull();
  expect(document.querySelector(".release-status-label")?.textContent).toBe("3/5 校验制品");
  expect(document.querySelector(".release-status-track")?.getAttribute("aria-valuenow")).toBe("40");
  native.listeners.get("build-log")!({ payload: { projectId: "local", stream: "stage", line: "build" } });
  expect(document.querySelector(".release-status-label")?.textContent).toBe("2/5 执行打包");
  native.listeners.get("build-log")!({ payload: { projectId: "local", stream: "stage", line: "verify" } });
  expect(document.querySelector<HTMLButtonElement>('[data-release-center="center-a"]')!.disabled).toBe(true);
  click("[data-open-progress]");
  expect(document.querySelector(".release-console")!.textContent).toContain("checking artifact");
  pending.resolve(Promise.reject(new Error("SHA-256 不一致")));
  await vi.waitFor(() => expect(document.querySelector(".release-summary.error")?.textContent).toContain("SHA-256 不一致"));
  expect(document.querySelector('[data-release-stage="verify"]')?.classList.contains("failed")).toBe(true);
  expect(native.invoke.mock.calls.some(([command]) => command === "release_artifact")).toBe(false);
});

test("a server status query failure is shown as unknown and allows tracking again", async () => {
  seedReadyProject();
  let failing = true;
  const base = native.invoke.getMockImplementation()!;
  native.invoke.mockImplementation(async (command, args) => {
    if (command === "release_artifact") return { taskId: "task-a", state: "RUNNING", progress: 20, completed: false, message: "开始部署" };
    if (command === "get_deployment_task" && failing) throw new Error("连接超时");
    return base(command, args);
  });
  await start();
  click('[data-release-center="center-a"]');
  await vi.waitFor(() => expect(document.querySelector(".release-summary.uncertain")?.textContent).toContain("状态跟踪中断"));
  expect(document.querySelector(".release-summary.error")).toBeNull();
  failing = false;
  click('[data-action="retry-tracking"]');
  await vi.waitFor(() => expect(document.querySelector(".release-summary.complete")?.textContent).toContain("发布完成"));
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
  expect(document.querySelector(".release-console")?.textContent).toContain("[历史记录]");
  expect(document.querySelector(".release-console")?.textContent).toContain("上次应用会话");
});

test("an error is attached to the status tooltip and can open the original failed-stage logs", async () => {
  seedReadyProject();
  const base = native.invoke.getMockImplementation()!;
  native.invoke.mockImplementation(async (command, args) => {
    if (command === "run_packaging") throw new Error('SHA-256 不一致 <script>alert(1)</script>');
    return base(command, args);
  });
  await start();
  click('[data-release-center="center-a"]');
  await vi.waitFor(() => expect(document.querySelector(".card-release-status.failed")).not.toBeNull());
  click('[data-action="close-progress"]');
  const button = document.querySelector<HTMLButtonElement>("[data-open-progress]")!;
  const hint = document.getElementById(button.getAttribute("aria-describedby")!);
  expect(hint?.getAttribute("role")).toBe("tooltip");
  expect(hint?.textContent).toContain('SHA-256 不一致 <script>alert(1)</script>');
  expect(hint?.querySelector("script")).toBeNull();
  button.click();
  expect(document.querySelector('[data-release-stage="prepare"]')?.classList.contains("failed")).toBe(true);
  expect(document.querySelector(".release-console")?.textContent).toContain("SHA-256 不一致");
});

test("center buttons show only the name with a send icon and retain their scroll position during stage updates", async () => {
  seedReadyProject();
  stored.centers = Array.from({ length: 8 }, (_, index) => ({ id: `center-${index}`, name: `中心 ${index + 1}`, baseUrl: `http://center-${index}:8210`, production: false }));
  stored.projects[0].bindings = stored.centers.map((center) => ({ centerId: center.id, deployConfigCode: "portal", baseCommand: "", arguments: "" }));
  const pending = deferred<unknown>();
  const base = native.invoke.getMockImplementation()!;
  native.invoke.mockImplementation(async (command, args) => command === "run_packaging" ? pending.promise : base(command, args));
  await start();
  const buttons = [...document.querySelectorAll<HTMLButtonElement>("[data-release-center]")];
  expect(buttons).toHaveLength(8);
  expect(buttons[0].textContent).toBe("中心 1");
  expect(buttons[0].getAttribute("aria-label")).toBe("本地打包发布到 中心 1");
  expect(buttons[0].querySelector("svg.lucide-send")).not.toBeNull();
  click('[data-release-center="center-0"]');
  click('[data-action="close-progress"]');
  document.querySelector<HTMLElement>("[data-target-project]")!.scrollTop = 40;
  native.listeners.get("build-log")!({ payload: { projectId: "local", stream: "stage", line: "build" } });
  expect(document.querySelector<HTMLElement>("[data-target-project]")!.scrollTop).toBe(40);
  expect(document.querySelector(".release-status-label")?.textContent).toBe("2/5 执行打包");
  pending.resolve(Promise.reject(new Error("模拟中止")));
  await vi.waitFor(() => expect(document.querySelector(".card-release-status.failed")).not.toBeNull());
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
  expect(native.invoke.mock.calls.filter(([name]) => name === "run_packaging")).toHaveLength(1);
  expect(native.invoke.mock.calls.find(([name]) => name === "release_artifact")![1].baseUrl).toBe("http://b:8210");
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
  expect(native.invoke.mock.calls.find(([name]) => name === "run_packaging")![1].project.sourceMode).toBe("local");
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

test("a failed remote-branch build does not upload or fall back to local source", async () => {
  worktreeProject(); const original = native.invoke.getMockImplementation()!;
  native.invoke.mockImplementation((name, args) => name === "run_packaging" ? Promise.reject("受保护工作区存在修改，拒绝发布") : original(name, args));
  await start(); doublePush();
  await vi.waitFor(() => expect(document.querySelector("dialog")?.textContent).toContain("拒绝发布"));
  expect(native.invoke.mock.calls.filter(([name]) => name === "run_packaging")).toHaveLength(1);
  expect(native.invoke.mock.calls.some(([name]) => name === "release_artifact")).toBe(false);
  expect(native.invoke.mock.calls.find(([name]) => name === "run_packaging")![1].project.sourceMode).toBe("branch");
});
