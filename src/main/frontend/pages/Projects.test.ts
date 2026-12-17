// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import Projects from "./Projects.vue";
import { api, auth } from "../api";
import { projectPreferencesKey } from "../project-preferences";
import { notify } from "../ui";
import { announceDeployment } from "../deploymentQueue";

vi.mock("vue-router", () => ({
  useRoute: () => ({ query: {} }),
  useRouter: () => ({ push: routerPush }),
}));
vi.mock("../api", async () => ({
  auth: (await import("vue")).reactive({ username: "admin", fullCapabilities: true }),
  api: vi.fn(),
  credentials: {},
  bytes: String,
  json: (method: string, data?: unknown) => ({
    method,
    body: JSON.stringify(data),
  }),
  errorText: (e: unknown) => (e instanceof Error ? e.message : String(e)),
}));
vi.mock("../ui", () => ({
  notify: vi.fn(),
  confirmAction: vi.fn().mockResolvedValue(true),
}));
vi.mock("../deploymentQueue", () => ({ announceDeployment: vi.fn(), deploymentQueue: { tasks: [] } }));
const routerPush = vi.hoisted(() => vi.fn());
const configs = [
  {
    id: 1,
    name: "omni知识库",
    code: "omni-knowledge",
    deployType: "BACKEND",
    workingDirectory: "/ktwork/python/run/omni-knowledge",
  },
  { id: 2, name: "其他服务", code: "other", deployType: "BACKEND" },
  { id: 3, name: "静态网站", code: "static", deployType: "FRONTEND" },
];
const state = (name = "RUNNING") => ({
  type: "CONTAINER",
  runtimeReference: "pywork-omni-knowledge",
  runtimeId: "container-id",
  state: name,
  health: "UNKNOWN",
  message: "已核实容器身份",
  bound: true,
  canStart: false,
  canStop: true,
  startCommand: "",
  healthUrl: "",
});
let runtimeState: ReturnType<typeof state> & {
  artifactFileId?: number;
  artifactName?: string;
  artifactAvailable?: boolean;
  canRestart?: boolean;
  canSelectArtifact?: boolean;
} = state();
let resourceFiles: { id: number; configId: number }[] = [];
let releaseStates: { configId: number; baselineVersion: string; independentUpdate: boolean }[] = [];
let failFirst = false;
let failSecond = false;
const wrappers: ReturnType<typeof mount>[] = [];
beforeEach(() => {
  vi.useFakeTimers();
  vi.clearAllMocks();
  localStorage.clear();
  auth.username = "admin";
  auth.fullCapabilities = true;
  localStorage.setItem(
    projectPreferencesKey("admin"),
    JSON.stringify({ onlyPinned: false, pinnedIds: [] }),
  );
  runtimeState = state();
  resourceFiles = [];
  releaseStates = [];
  failFirst = false;
  failSecond = false;
  Object.defineProperty(document, "visibilityState", {
    configurable: true,
    value: "visible",
  });
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path === "/configs") return configs;
    if (path === "/files") return resourceFiles;
    if (path === "/deployment-projects") return [];
    if (path === "/projects/release-state") return releaseStates;
    if (path === "/configs/1/runtime/restart") return { taskId: "artifact-restart", configId: 1 };
    if (path === "/configs/1/workspace")
      return "/ktwork/python/run/omni-knowledge";
    if (path === "/configs/1/runtime/stop") {
      runtimeState = { ...state("STOPPED"), canStart: true, canStop: false };
      return runtimeState;
    }
    if (path === "/configs/1/runtime/start") {
      runtimeState = state();
      return runtimeState;
    }
    if (path === "/configs/1/runtime/logs")
      return {
        name: "omni知识库",
        path: "pywork-omni-knowledge",
        source: "CONTAINER",
        content: "ready",
        checkedAt: Date.now(),
      };
    if (path === "/configs/1/runtime/health") {
      runtimeState = { ...runtimeState, ...JSON.parse(String(options?.body)) };
      return { ...runtimeState };
    }
    if (path === "/configs/1/runtime") {
      if (failFirst) throw new Error("运行状态查询超时");
      return { ...runtimeState };
    }
    if (path === "/configs/2/runtime") {
      if (failSecond) throw new Error("第二个项目读取失败");
      return { ...state("UNBOUND"), bound: false };
    }
    throw new Error(`Unexpected request: ${path}`);
  });
});
afterEach(() => {
  wrappers.splice(0).forEach((w) => w.unmount());
  vi.restoreAllMocks();
  vi.useRealTimers();
});
async function open() {
  const wrapper = mount(Projects, {
    global: {
      stubs: {
        Teleport: true,
        Modal: {
          template: '<section class="runtime-modal"><slot /><slot name="footer" /></section>',
        },
      },
    },
  });
  wrappers.push(wrapper);
  await flushPromises();
  return wrapper;
}
describe("project runtime status", () => {
  it("offers four launch modes and saves a free script configuration", async () => {
    const wrapper = await open();
    await wrapper.findAll("button").find((button) => button.text().includes("创建服务"))!.trigger("click");
    const mode = wrapper.findAll("select").find((select) => select.text().includes("Java 启动"))!;
    expect(mode.findAll("option").map((option) => option.text())).toEqual([
      "Java 启动", "Python 启动", "Docker 镜像启动", "自由脚本启动",
    ]);
    await mode.setValue("PYTHON_SCRIPT");
    expect(wrapper.get('input[value="shipyard-python-start.sh"]').attributes("readonly")).toBeDefined();
    await mode.setValue("DOCKER_COMMAND");
    expect(wrapper.text()).toContain("从 docker run 命令映射参数");
    await mode.setValue("FREE_SCRIPT");
    await wrapper.get('input[placeholder="例如：订单服务"]').setValue("订单服务");
    await wrapper.get('input[placeholder="例如：order-service"]').setValue("order-service");
    await wrapper.get('input[placeholder*="服务器绝对路径"]').setValue("/srv/apps/order");
    await wrapper.get('textarea[placeholder="资源包上传后执行的服务器命令"]').setValue("bash ./start.sh");
    await wrapper.get("form#project-form").trigger("submit");
    await flushPromises();
    const saved = vi.mocked(api).mock.calls.find(([path, init]) => path === "/configs" && init?.method === "POST");
    expect(saved).toBeDefined();
    const body = JSON.parse(String(saved?.[1]?.body));
    expect(body).toMatchObject({
      deployType: "FREE_SCRIPT", command: "bash ./start.sh", deployPath: "/srv/apps/order",
    });
    expect(body).not.toHaveProperty("profile");
  });

  it("keeps deployment available and edits only existing values on an execution center", async () => {
    auth.fullCapabilities = false;
    const profile = {
      runtime: "JAVA", script: "shipyard-java-start.sh", healthUrl: "",
      parameters: [
        { name: "SERVER_PORT", label: "端口", defaultValue: "8210", value: "8200", secret: false, required: false },
        { name: "DB_PASSWORD", label: "数据库密码", defaultValue: "", value: null, secret: true, required: true },
      ],
    };
    const allowedApi = vi.mocked(api).getMockImplementation()!;
    vi.mocked(api).mockImplementation(async (path, options) =>
      path === "/configs/1/parameters" ? structuredClone(profile) : allowedApi(path, options),
    );
    const wrapper = await open();
    expect(wrapper.text()).toContain("发布");
    expect(wrapper.text()).toContain("版本发版");
    expect(wrapper.text()).toContain("创建服务");
    expect(wrapper.text()).not.toContain("服务配置");
    const action = wrapper.get(".project-card").findAll("button").find((button) => button.text() === "服务参数")!;
    await action.trigger("click");
    await flushPromises();
    const form = wrapper.get("#project-parameters");
    expect(form.find("select").exists()).toBe(false);
    expect(form.find('input[aria-label="SERVER_PORT默认值"]').exists()).toBe(false);
    expect(form.text()).not.toContain("添加参数");
    await form.get('input[aria-label="SERVER_PORT服务值"]').setValue("8300");
    await form.trigger("submit");
    expect(api).toHaveBeenCalledWith("/configs/1/parameters", {
      method: "PUT", body: '{"parameters":[{"name":"SERVER_PORT","value":"8300"}]}',
    });
  });
  it("shows the current artifact and submits a package restart to the task queue", async () => {
    runtimeState = { ...state(), artifactFileId: 7, artifactName: "omni-knowledge.tar", artifactAvailable: true, canRestart: true };
    const wrapper = await open();
    const card = wrapper.get(".project-card");
    expect(card.get(".project-runtime-artifact").text()).toContain("omni-knowledge.tar");
    expect(card.get(".project-action-run").text()).toBe("启动");
    const action = card.findAll("button").find((button) => button.text() === "重启")!;
    expect(action.text()).toBe("重启");
    await action.trigger("click");
    await flushPromises();
    expect(api).toHaveBeenCalledWith("/configs/1/runtime/restart", expect.objectContaining({ method: "POST" }), "runtime");
    expect(announceDeployment).toHaveBeenCalledWith({ taskId: "artifact-restart", configId: 1 });
  });
  it("keeps Start available while running and submits the chosen resource ID", async () => {
    runtimeState = { ...state(), artifactFileId: 7, canRestart: true, canSelectArtifact: true };
    const otherwise = vi.mocked(api).getMockImplementation()!;
    vi.mocked(api).mockImplementation(async (path, options) => {
      if (path === "/configs/1/runtime/artifacts") return [
        { id: 7, name: "omni-knowledge.tar", gitBranch: "main", size: 42, uploadTimeText: "10:00" },
        { id: 8, name: "omni-knowledge.tar", gitBranch: "release/knowledge", size: 42, uploadTimeText: "11:00" },
      ];
      if (path === "/configs/1/runtime/start?fileId=8") return { launchTask: { taskId: "artifact-start", configId: 1 } };
      return otherwise(path, options);
    });
    const wrapper = await open();
    await wrapper.get(".project-action-run").trigger("click");
    await flushPromises();
    const form = wrapper.get("#launch-artifact");
    expect(form.text()).toContain("release/knowledge");
    expect((form.get('input[value="7"]').element as HTMLInputElement).checked).toBe(true);
    await form.get('input[value="8"]').setValue();
    await form.trigger("submit");
    await flushPromises();
    expect(api).toHaveBeenCalledWith("/configs/1/runtime/start?fileId=8", expect.objectContaining({ method: "POST" }), "runtime");
    expect(announceDeployment).toHaveBeenCalledWith({ taskId: "artifact-start", configId: 1 });
  });
  it("shows the running baseline beside runtime status and refreshes the independent-update badge", async () => {
    releaseStates = [{ configId: 1, baselineVersion: "v1.2.0", independentUpdate: true }];
    const wrapper = await open();
    const card = wrapper.get(".project-card");
    expect(card.get(".project-code-row .project-baseline code").text()).toBe("v1.2.0");
    expect(card.get(".project-code-row .project-independent-update").text()).toBe("独立包更新");
    expect(wrapper.findAll(".project-baseline")).toHaveLength(1);
    releaseStates = [{ configId: 1, baselineVersion: "v1.3.0", independentUpdate: false }];
    window.dispatchEvent(new Event("shipyard:deployment-updated"));
    await flushPromises();
    expect(card.get(".project-code-row .project-baseline code").text()).toBe("v1.3.0");
    expect(card.find(".project-independent-update").exists()).toBe(false);
  });
  it("reads real runtime states on load without opening a modal and skips static sites", async () => {
    const wrapper = await open();
    expect(wrapper.findAll(".project-runtime").map((b) => b.text())).toEqual([
      "运行中",
      "未关联实例",
    ]);
    expect(wrapper.find(".runtime-modal").exists()).toBe(false);
    expect(api).not.toHaveBeenCalledWith(
      "/configs/3/runtime",
      expect.anything(),
      expect.anything(),
    );
  });
  it("shows query failures independently and recovers on the next refresh", async () => {
    failFirst = true;
    const wrapper = await open();
    expect(wrapper.findAll(".project-runtime")[0].text()).toBe("读取失败");
    expect(wrapper.findAll(".project-runtime")[1].text()).toBe("未关联实例");
    failFirst = false;
    window.dispatchEvent(new Event("shipyard:deployment-updated"));
    await flushPromises();
    expect(wrapper.findAll(".project-runtime")[0].text()).toBe("运行中");
  });
  it("polls visible pages, pauses while hidden, refreshes on return and stops on unmount", async () => {
    const wrapper = await open();
    runtimeState = state("STOPPED");
    await vi.advanceTimersByTimeAsync(30_000);
    await flushPromises();
    expect(wrapper.find(".project-runtime").text()).toBe("已停止");
    vi.mocked(api).mockClear();
    Object.defineProperty(document, "visibilityState", {
      configurable: true,
      value: "hidden",
    });
    await vi.advanceTimersByTimeAsync(30_000);
    expect(api).not.toHaveBeenCalled();
    runtimeState = state();
    Object.defineProperty(document, "visibilityState", {
      configurable: true,
      value: "visible",
    });
    document.dispatchEvent(new Event("visibilitychange"));
    await flushPromises();
    expect(wrapper.find(".project-runtime").text()).toBe("运行中");
    const count = vi.mocked(api).mock.calls.length;
    wrapper.unmount();
    await vi.advanceTimersByTimeAsync(60_000);
    expect(vi.mocked(api).mock.calls).toHaveLength(count);
  });
  it("opens live details from a card status and never reuses another project's binding", async () => {
    const wrapper = await open();
    await wrapper.find(".project-runtime").trigger("click");
    await flushPromises();
    expect(wrapper.find(".runtime-modal").text()).toContain("已核实容器身份");
    expect(
      wrapper.find<HTMLInputElement>(".runtime-advanced input[required]")
        .element.value,
    ).toBe("pywork-omni-knowledge");
    failSecond = true;
    await wrapper.findAll(".project-runtime")[1].trigger("click");
    await flushPromises();
    expect(wrapper.find(".runtime-modal").text()).toContain(
      "第二个项目读取失败",
    );
    expect(
      wrapper.find<HTMLInputElement>(".runtime-advanced input[required]")
        .element.value,
    ).toBe("");
    expect(wrapper.find(".runtime-status").exists()).toBe(false);
  });
  it("does not label a running instance healthy unless the probe reports it", async () => {
    runtimeState = { ...state(), health: "UNHEALTHY" };
    const wrapper = await open();
    expect(wrapper.find(".project-runtime").text()).toBe("运行中");
    expect(wrapper.find(".project-business").text()).toBe("业务异常");
    expect(wrapper.find(".project-business").classes()).toContain("bad");
    runtimeState = { ...state(), health: "HEALTHY" };
    await vi.advanceTimersByTimeAsync(30_000);
    await flushPromises();
    expect(wrapper.find(".project-business").text()).toBe("业务正常");
  });
});

describe("business health on project cards", () => {
  it("keeps business health distinct from process state and skips static sites", async () => {
    const wrapper = await open();
    expect(wrapper.find(".project-runtime").text()).toBe("运行中");
    expect(wrapper.findAll(".project-business").map((b) => b.text())).toEqual([
      "业务未检测",
      "业务状态未知",
    ]);
    expect(wrapper.find(".project-business").attributes("title")).toContain(
      "健康检查 URL",
    );
    expect(wrapper.find(".project-business").classes()).not.toContain("good");
  });
  it.each([
    ["RUNNING", "HEALTHY", "业务正常", "good"],
    ["RUNNING", "UNHEALTHY", "业务异常", "bad"],
    ["RUNNING", "STARTING", "业务就绪中", "pending"],
    ["STOPPED", "HEALTHY", "业务未运行", "bad"],
    ["IDENTITY_MISMATCH", "HEALTHY", "业务状态未知", "neutral"],
  ])(
    "maps %s/%s to an honest health label",
    async (status, health, label, tone) => {
      runtimeState = { ...state(status), health };
      const wrapper = await open();
      expect(wrapper.find(".project-business").text()).toBe(label);
      expect(wrapper.find(".project-business").classes()).toContain(tone);
    },
  );
  it("makes failed reads unknown instead of leaving a stale healthy badge", async () => {
    runtimeState = { ...state(), health: "HEALTHY" };
    const wrapper = await open();
    expect(wrapper.find(".project-business").text()).toBe("业务正常");
    failFirst = true;
    await vi.advanceTimersByTimeAsync(30_000);
    await flushPromises();
    expect(wrapper.find(".project-business").text()).toBe("业务状态未知");
    expect(wrapper.find(".project-business").classes()).not.toContain("good");
  });
  it("opens health configuration directly from the business badge", async () => {
    const wrapper = await open();
    await wrapper.find(".project-business").trigger("click");
    await flushPromises();
    expect(wrapper.find(".runtime-modal").text()).toContain("健康检查 URL");
    expect(wrapper.find(".runtime-modal").text()).toContain("业务未检测");
  });
});

describe("stable runtime target interaction", () => {
  it("shows actual container ID read-only and places manual association behind advanced settings", async () => {
    const wrapper = await open();
    await wrapper.find(".project-runtime").trigger("click");
    await flushPromises();
    expect(wrapper.find(".runtime-identity-summary").text()).toContain(
      "pywork-omni-knowledge",
    );
    expect(wrapper.find(".runtime-identity-summary").text()).toContain(
      "container-id",
    );
    expect(wrapper.find(".runtime-identity-summary input").exists()).toBe(
      false,
    );
    expect(
      wrapper.find("details.runtime-advanced").attributes("open"),
    ).toBeUndefined();
    expect(
      wrapper.find(".runtime-advanced input[required]").element,
    ).toHaveProperty("value", "pywork-omni-knowledge");
  });
  it("saves health without requiring IDs, rebinding, or executing a start/stop action", async () => {
    const wrapper = await open();
    await wrapper.find(".project-business").trigger("click");
    await flushPromises();
    await wrapper
      .find(".runtime-health-form input")
      .setValue("http://127.0.0.1:18120/ready");
    vi.mocked(api).mockClear();
    await wrapper.find(".runtime-health-form").trigger("submit");
    await flushPromises();
    const calls = vi.mocked(api).mock.calls;
    const update = calls.find(([path]) => path === "/configs/1/runtime/health");
    expect(update?.[1]?.method).toBe("PUT");
    expect(JSON.parse(String(update?.[1]?.body))).toEqual({
      healthUrl: "http://127.0.0.1:18120/ready",
      logPath: "",
    });
    expect(
      calls.every(
        ([path, options]) => !options?.method || path.endsWith("/health"),
      ),
    ).toBe(true);
  });
  it("allows saving a probe before any instance exists", async () => {
    runtimeState = {
      ...state("UNBOUND"),
      runtimeId: "",
      runtimeReference: "",
      bound: false,
    };
    const wrapper = await open();
    await wrapper.find(".project-business").trigger("click");
    await flushPromises();
    expect(
      wrapper.find(".runtime-health-form button").attributes("disabled"),
    ).toBeUndefined();
    await wrapper
      .find(".runtime-health-form input")
      .setValue("http://127.0.0.1:18120/ready");
    await wrapper.find(".runtime-health-form").trigger("submit");
    await flushPromises();
    expect(api).toHaveBeenCalledWith(
      "/configs/1/runtime/health",
      expect.objectContaining({ method: "PUT" }),
      "runtime",
    );
    expect(wrapper.find(".runtime-identity-summary").exists()).toBe(false);
  });
});

describe("project card shortcuts", () => {
  it.each([0, 125])(
    "keeps %i resources in the tooltip without widening the icon action",
    async (count) => {
      resourceFiles = [
        ...Array.from({ length: count }, (_, i) => ({
          id: i + 1,
          configId: 1,
        })),
        { id: count + 1, configId: 2 },
      ];
      const wrapper = await open();
      const resource = wrapper.get(".project-card .project-resources");
      expect(resource.find("svg").exists()).toBe(true);
      expect(resource.find(".project-resource-count").exists()).toBe(false);
      expect(resource.element.children).toHaveLength(2);
      expect(resource.element.children[0].tagName.toLowerCase()).toBe("svg");
      expect(resource.element.children[1].getAttribute("role")).toBe("tooltip");
      expect(resource.attributes("aria-label")).toBe(
        "查看资源包：omni知识库，" + count + " 个资源包",
      );
      expect(resource.get('[role="tooltip"]').text()).toBe(
        "资源包 · " + count + " 个",
      );
      expect(resource.text()).not.toContain("个资源包");
      await resource.trigger("click");
      expect(routerPush).toHaveBeenCalledWith({
        path: "/projects",
        query: { tab: "resources" },
      });
    },
  );
  it("keeps the business badge outside header flow and opens monitoring", async () => {
    runtimeState = { ...state(), health: "HEALTHY" };
    const wrapper = await open();
    const card = wrapper.get(".project-card");
    expect(card.find("header .project-monitor").exists()).toBe(false);
    const badge = card.get(":scope > .project-monitor");
    expect(badge.text()).toBe("业务正常");
    expect(badge.attributes("aria-label")).toContain("查看运行详情");
    expect(badge.attributes("title")).toContain("不代表全部业务功能已验证");
    await badge.trigger("click");
    await flushPromises();
    expect(wrapper.find(".runtime-modal").exists()).toBe(true);
    expect(wrapper.find(".runtime-modal").text()).toContain("已核实容器身份");
  });
  it("starts and stops from card buttons without opening runtime settings", async () => {
    const wrapper = await open();
    const card = wrapper.find(".project-card");
    const stop = card
      .findAll("footer button")
      .find((button) => button.text() === "停止")!;
    await stop.trigger("click");
    await flushPromises();
    expect(
      vi
        .mocked(api)
        .mock.calls.some(
          ([path, init]) =>
            path === "/configs/1/runtime/stop" && init?.method === "POST",
        ),
    ).toBe(true);
    expect(wrapper.find(".project-runtime-settings").exists()).toBe(false);
    expect(
      card.find(".project-action-run").attributes("disabled"),
    ).toBeUndefined();
    await card.find(".project-action-run").trigger("click");
    await flushPromises();
    expect(
      vi
        .mocked(api)
        .mock.calls.some(([path]) => path === "/configs/1/runtime/start"),
    ).toBe(true);
    expect(
      card.find(".project-action-run").attributes("disabled"),
    ).toBeDefined();
  });
  it("navigates directly to the resolved project workspace", async () => {
    const wrapper = await open();
    await wrapper.find(".project-workspace").trigger("click");
    await flushPromises();
    expect(routerPush).toHaveBeenCalledWith({
      path: "/system/files",
      query: { path: "/ktwork/python/run/omni-knowledge" },
    });
  });
  it("places monitoring at the card corner and opens project logs directly", async () => {
    const wrapper = await open();
    expect(wrapper.find(".project-card > .project-monitor").exists()).toBe(
      true,
    );
    await wrapper.find(".project-logs").trigger("click");
    await flushPromises();
    expect(wrapper.find(".live-log-output").text()).toBe("ready");
    expect(
      vi
        .mocked(api)
        .mock.calls.some(([path]) => path === "/configs/1/runtime/logs"),
    ).toBe(true);
    expect(wrapper.find(".project-runtime-settings").exists()).toBe(false);
  });
});

describe("project pins and compact actions", () => {
  it("defaults to pinned-only without silently pinning projects and offers an escape", async () => {
    localStorage.clear();
    const wrapper = await open();
    expect(
      (wrapper.get(".projects-pinned-filter input").element as HTMLInputElement)
        .checked,
    ).toBe(true);
    expect(wrapper.findAll(".project-card")).toHaveLength(0);
    expect(wrapper.text()).toContain("还没有置顶服务");
    await wrapper
      .findAll("button")
      .find((b) => b.text() === "查看全部服务")!
      .trigger("click");
    expect(wrapper.findAll(".project-card")).toHaveLength(3);
    expect(
      JSON.parse(localStorage.getItem(projectPreferencesKey("admin"))!)
        .onlyPinned,
    ).toBe(false);
  });
  it("keeps all five icon actions on one resource row, never in the footer", async () => {
    const wrapper = await open();
    const card = wrapper.get(".project-card");
    expect(card.findAll(".project-meta .project-shortcut")).toHaveLength(5);
    for (const shortcut of [
      ".project-resources",
      ".project-logs",
      ".project-workspace",
      ".project-export",
      ".project-pin",
    ]) {
      expect(card.find(".project-meta " + shortcut).exists()).toBe(true);
      expect(card.find("footer " + shortcut).exists()).toBe(false);
      expect(card.get(shortcut).attributes("aria-label")).toBeTruthy();
      expect(card.get(shortcut).attributes("aria-describedby")).toBe(
        card.get(shortcut + ' [role="tooltip"]').attributes("id"),
      );
    }
    expect(
      wrapper.findAll(".project-card")[2].find(".project-logs").exists(),
    ).toBe(false);
    expect(wrapper.find(".projects-toolbar .projects-tabs").exists()).toBe(
      true,
    );
    expect(
      wrapper.find(".projects-filters .projects-pinned-filter").exists(),
    ).toBe(true);
    expect(wrapper.get(".projects-toolbar-actions .primary").text()).toBe("发布");
  });
  it("pins with stable order, persists, filters, and recovers after unpinning the last project", async () => {
    const wrapper = await open();
    await wrapper.findAll(".project-pin")[1].trigger("click");
    expect(wrapper.findAll(".project-card h2").map((b) => b.text())).toEqual([
      "其他服务",
      "omni知识库",
      "静态网站",
    ]);
    expect(wrapper.get(".project-pin").attributes("aria-pressed")).toBe("true");
    await wrapper.get(".projects-pinned-filter input").setValue(true);
    expect(wrapper.findAll(".project-card")).toHaveLength(1);
    const restored = await open();
    expect(restored.findAll(".project-card h2").map((b) => b.text())).toEqual([
      "其他服务",
    ]);
    await restored.get(".project-pin").trigger("click");
    expect(restored.findAll(".project-card")).toHaveLength(0);
    expect(restored.text()).toContain("查看全部服务");
  });
  it("combines search with pins without exposing unpinned matches", async () => {
    localStorage.setItem(
      projectPreferencesKey("admin"),
      JSON.stringify({ onlyPinned: true, pinnedIds: [1] }),
    );
    const wrapper = await open();
    await wrapper.get('input[aria-label="搜索项目、服务或资源"]').setValue("其他");
    expect(wrapper.findAll(".project-card")).toHaveLength(0);
    await wrapper.get(".projects-pinned-filter input").setValue(false);
    expect(wrapper.findAll(".project-card h2").map((b) => b.text())).toEqual([
      "其他服务",
    ]);
  });
  it("switches browser preferences when the signed-in user changes", async () => {
    const wrapper = await open();
    await wrapper.get(".project-pin").trigger("click");
    auth.username = "another-user";
    await flushPromises();
    expect(wrapper.findAll(".project-card")).toHaveLength(0);
    auth.username = "admin";
    await flushPromises();
    expect(wrapper.findAll(".project-card")).toHaveLength(3);
    expect(wrapper.get(".project-pin").attributes("aria-pressed")).toBe("true");
  });
  it("retains in-memory selection and warns when browser storage is unavailable", async () => {
    const wrapper = await open();
    vi.spyOn(Storage.prototype, "setItem").mockImplementation(() => {
      throw new Error("denied");
    });
    await wrapper.findAll(".project-pin")[1].trigger("click");
    expect(wrapper.get(".project-card h2").text()).toBe("其他服务");
    await wrapper.get(".projects-pinned-filter input").setValue(true);
    expect(wrapper.findAll(".project-card")).toHaveLength(1);
  });
  it("exports JSON from the resource row, with no duplicate action in settings", async () => {
    const create = vi.fn(() => "blob:export");
    const revoke = vi.fn();
    const oldCreate = URL.createObjectURL,
      oldRevoke = URL.revokeObjectURL;
    URL.createObjectURL = create;
    URL.revokeObjectURL = revoke;
    vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(
      () => undefined,
    );
    const apiImpl = vi.mocked(api).getMockImplementation()!;
    vi.mocked(api).mockImplementation(async (...args) =>
      args[0] === "/configs/1/export"
        ? { code: "omni-knowledge" }
        : apiImpl(...args),
    );
    try {
      const wrapper = await open();
      await wrapper.get(".project-export").trigger("click");
      await flushPromises();
      expect(create).toHaveBeenCalledOnce();
      expect(api).toHaveBeenCalledWith("/configs/1/export");
      await wrapper
        .findAll(".project-card footer button")
        .find((b) => b.text() === "服务配置")!
        .trigger("click");
      await flushPromises();
      expect(wrapper.find(".runtime-modal").text()).not.toContain("导出配置");
    } finally {
      URL.createObjectURL = oldCreate;
      URL.revokeObjectURL = oldRevoke;
    }
  });
});


describe("project save validation", () => {
  let saveError: string;
  const profile = {
    runtime: "PYTHON",
    script: "shipyard-python-start.sh",
    healthUrl: "",
    parameters: [],
  };
  beforeEach(() => {
    saveError = "";
    const previous = vi.mocked(api).getMockImplementation()!;
    vi.mocked(api).mockImplementation(async (path, options) => {
      if (path === "/project-settings")
        return { javaRoot: "/ktwork/java", pythonRoot: "/ktwork/python" };
      if (path === "/configs/1/parameters") return structuredClone(profile);
      if (path === "/configs/1" && options?.method === "PUT") {
        if (saveError) throw new Error(saveError);
        return configs[0];
      }
      return previous(path, options);
    });
  });
  async function openEditor() {
    const wrapper = await open();
    await wrapper.findAll(".project-card footer button")
      .find((button) => button.text() === "服务配置")!.trigger("click");
    await flushPromises();
    return wrapper;
  }
  it("marks and focuses the deployment path on project save, clears on edit, and saves after correction", async () => {
    saveError = "服务部署目标须设为所选工作目录的 sources 子目录：/ktwork/python/sources";
    const wrapper = await openEditor();
    const input = wrapper.get<HTMLInputElement>('#project-form input[placeholder^="服务器绝对路径"]');
    const focus = vi.spyOn(input.element, "focus");
    await wrapper.get("#project-form").trigger("submit");
    await flushPromises();
    expect(input.attributes("aria-invalid")).toBe("true");
    expect(input.attributes("aria-describedby")).toBe("project-deploy-path-error");
    expect(wrapper.get("#project-deploy-path-error").text()).toBe(saveError);
    expect(focus).toHaveBeenCalledOnce();
    expect(notify).toHaveBeenCalledWith(saveError, true);
    expect(wrapper.find("#project-form").exists()).toBe(true);
    expect(vi.mocked(api).mock.calls.some(([path, options]) =>
      path.endsWith("/parameters") && options?.method === "PUT")).toBe(false);

    await input.setValue("/ktwork/python/sources");
    expect(input.attributes("aria-invalid")).toBeUndefined();
    expect(wrapper.find("#project-deploy-path-error").exists()).toBe(false);
    saveError = "";
    await wrapper.get("#project-form").trigger("submit");
    await flushPromises();
    expect(wrapper.find("#project-form").exists()).toBe(false);
    expect(notify).toHaveBeenCalledWith("服务配置已保存");
  });
  it("marks the release mechanism when it conflicts with the saved startup script", async () => {
    saveError = "请将服务发布机制切换为资源包 + 启动脚本";
    const wrapper = await openEditor();
    await wrapper.get("#project-form").trigger("submit");
    await flushPromises();
    const select = wrapper.get("#project-form select");
    expect(select.attributes("aria-invalid")).toBe("true");
    expect(wrapper.get("#project-deploy-type-error").text()).toBe(saveError);
    expect(wrapper.find('#project-form input[aria-invalid="true"]').exists()).toBe(false);
    await select.setValue("BACKEND");
    expect(select.attributes("aria-invalid")).toBeUndefined();
  });
  it("keeps unrelated request failures out of the deployment path field", async () => {
    saveError = "网络连接失败";
    const wrapper = await openEditor();
    await wrapper.get("#project-form").trigger("submit");
    await flushPromises();
    expect(wrapper.find('#project-form [aria-invalid="true"]').exists()).toBe(false);
    expect(notify).toHaveBeenCalledWith(saveError, true);
    expect(wrapper.find("#project-form").exists()).toBe(true);
  });
  it("keeps edited and masked parameters in one draft while switching launch modes", async () => {
    const previous = vi.mocked(api).getMockImplementation()!;
    vi.mocked(api).mockImplementation(async (path, options) => {
      if (path !== "/configs/1/parameters") return previous(path, options);
      return {
        ...profile,
        parameters: [
          { name: "APP_MODE", label: "环境", defaultValue: "prod", value: "qa", secret: false, required: true },
          { name: "APP_TOKEN", label: "令牌", defaultValue: "", value: null, secret: true, required: true },
        ],
      };
    });
    const wrapper = await openEditor();
    const form = wrapper.get("#project-form");
    const mode = form.get("select");
    await form.get('input[aria-label="APP_MODE服务值"]').setValue("updated");
    for (const target of ["JAVA_SCRIPT", "PYTHON_SCRIPT", "DOCKER_COMMAND", "FREE_SCRIPT"]) {
      await mode.setValue(target);
      expect(form.get<HTMLInputElement>('input[aria-label="APP_MODE服务值"]').element.value).toBe("updated");
      expect(form.get<HTMLInputElement>('input[aria-label="APP_TOKEN服务值"]').element.value).toBe("");
    }
    await form.get('textarea[placeholder="资源包上传后执行的服务器命令"]').setValue("bash ./start.sh");
    await form.trigger("submit");
    await flushPromises();
    const mutations = vi.mocked(api).mock.calls.filter(([, options]) => options?.method === "PUT");
    expect(mutations.map(([path]) => path)).toEqual(["/configs/1"]);
    expect(JSON.parse(String(mutations[0][1]?.body))).toMatchObject({
      deployType: "FREE_SCRIPT",
      profile: { parameters: [
        { name: "APP_MODE", defaultValue: "prod", value: "updated", required: true },
        { name: "APP_TOKEN", defaultValue: "", value: null, secret: true, required: true },
      ] },
    });
  });

  it("saves changes to the parameter table and service in one request", async () => {
    const wrapper = await openEditor();
    expect(wrapper.find("#project-parameters").exists()).toBe(false);
    await wrapper.get('input[placeholder="例如：订单服务"]').setValue("Updated service");
    await wrapper.get(".parameter-toolbar button.primary").trigger("click");
    await wrapper.get('input[aria-label="第 1 行参数名"]').setValue("APP_MODE");
    await wrapper.get('input[aria-label="APP_MODE服务值"]').setValue("qa");
    await wrapper.get("#project-form").trigger("submit");
    await flushPromises();
    const mutations = vi.mocked(api).mock.calls.filter(([, options]) => options?.method === "PUT");
    expect(mutations.map(([path]) => path)).toEqual(["/configs/1"]);
    expect(JSON.parse(String(mutations[0][1]?.body))).toMatchObject({
      name: "Updated service",
      profile: { parameters: [{ name: "APP_MODE", value: "qa" }] },
    });
    expect(wrapper.find("#project-form").exists()).toBe(false);
  });
});
