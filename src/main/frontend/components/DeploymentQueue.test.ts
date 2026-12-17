// @vitest-environment jsdom
/** @author xiesong @date 2026-11-19 @description 验证制品下载任务跨弹窗执行、结果展示与查询恢复 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import DeploymentQueue from "./DeploymentQueue.vue";
import {
  announceArtifactExport,
  deploymentQueue as queue,
  restoreArtifactExports,
  type ArtifactExport,
  type QueueTask,
} from "../deploymentQueue";
const { api, notify } = vi.hoisted(() => ({ api: vi.fn(), notify: vi.fn() }));
vi.mock("../api", () => ({
  api,
  auth: { csrfToken: "", fullCapabilities: true },
  json: vi.fn(),
  errorText: (e: Error) => e.message,
}));
vi.mock("../ui", () => ({ notify, ui: { confirm: null } }));
let wrapper: ReturnType<typeof mount> | undefined;
const job = (patch: Partial<ArtifactExport> = {}): ArtifactExport => ({
  id: "export-1",
  configId: 1,
  projectName: "演示项目",
  version: "2.0.0",
  fileName: "demo.zip",
  state: "RUNNING",
  mode: "FULL",
  message: "正在收集依赖",
  createdAt: Date.now(),
  updatedAt: new Date().toISOString(),
  ...patch,
});
function render() {
  wrapper = mount(DeploymentQueue, {
    global: {
      stubs: {
        RouterLink: true,
        Modal: {
          template:
            '<section><slot/><footer><slot name="footer"/></footer></section>',
        },
      },
    },
  });
  return wrapper;
}
beforeEach(() => {
  vi.useFakeTimers();
  api.mockReset();
  notify.mockReset();
  api.mockImplementation(async (path: string) =>
    path === "/deploy/tasks" ? [] : job(),
  );
  vi.stubGlobal(
    "EventSource",
    class {
      addEventListener() {}
      close() {}
    },
  );
  queue.tasks = [];
  queue.exports = [];
  queue.open = false;
  sessionStorage.clear();
});
afterEach(() => {
  wrapper?.unmount();
  wrapper = undefined;
  queue.exports = [];
  queue.open = false;
  sessionStorage.clear();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  vi.useRealTimers();
});
describe("制品后台任务", () => {
  it("keeps polling while the panel is closed and exposes the completed ZIP", async () => {
    announceArtifactExport(job());
    queue.open = false;
    const w = render();
    await flushPromises();
    expect(api).toHaveBeenCalledWith("/configs/1/dependency-exports/export-1");
    api.mockImplementation(async (path: string) =>
      path === "/deploy/tasks"
        ? []
        : job({ state: "SUCCESS", message: "准备完成" }),
    );
    await vi.advanceTimersByTimeAsync(1500);
    await flushPromises();
    expect(queue.exports[0]!.state).toBe("SUCCESS");
    expect(notify).toHaveBeenCalledWith(
      expect.stringContaining("可下载"),
      false,
    );
    await w.find(".task-orb").trigger("click");
    expect(
      w
        .find(
          'a[href="/api/v2/configs/1/dependency-exports/export-1/download"]',
        )
        .exists(),
    ).toBe(true);
    expect(w.text()).toContain("完整依赖");
    expect(restoreArtifactExports()[0]!.state).toBe("SUCCESS");
  });
  it("continues querying exports when the deployment service is unavailable", async () => {
    announceArtifactExport(job());
    api.mockImplementation(async (path: string) => {
      if (path === "/deploy/tasks") throw new Error("部署服务不可用");
      return job({ state: "FAILED", message: "源码构建失败：缺少编译器" });
    });
    const w = render();
    await flushPromises();
    expect(queue.exports[0]!.state).toBe("FAILED");
    expect(w.find("a[download]").exists()).toBe(false);
    await w.find(".queue-export-row .queue-task").trigger("click");
    expect(w.find('[aria-label="制品任务详情"]').text()).toContain(
      "缺少编译器",
    );
    expect(notify).toHaveBeenCalledWith(
      expect.stringContaining("打包失败"),
      true,
    );
  });
  it("preserves the running state after a query failure and recovers without resubmitting", async () => {
    announceArtifactExport(job());
    api.mockImplementation(async (path: string) => {
      if (path === "/deploy/tasks") return [];
      throw new Error("连接中断");
    });
    const w = render();
    await flushPromises();
    expect(queue.exports[0]!.state).toBe("RUNNING");
    expect(w.text()).toContain("后台任务仍可能运行");
    api.mockImplementation(async (path: string) =>
      path === "/deploy/tasks" ? [] : job({ state: "SUCCESS" }),
    );
    await w
      .findAll("button")
      .find((b) => b.text() === "重试查询")!
      .trigger("click");
    await flushPromises();
    expect(queue.exports[0]!.queryError).toBe("");
    expect(queue.exports[0]!.state).toBe("SUCCESS");
    expect(api.mock.calls.every((call) => !call[1]?.method)).toBe(true);
  });
  it("separates deployment and package lists and displays their submission times", async () => {
    const createdAt = new Date("2026-11-20T10:12:30+08:00").getTime();
    const task: QueueTask = {
      taskId: "deploy-recent",
      fileId: 1,
      configId: 1,
      fileName: "frontend.zip",
      state: "SUCCESS",
      progress: 100,
      completed: true,
      message: "部署完成",
      error: "",
      createdAt,
    };
    api.mockResolvedValue([task]);
    announceArtifactExport(job({ state: "SUCCESS", createdAt }));
    const w = render();
    await flushPromises();
    const deployments = w.find('[aria-label="部署任务列表"]');
    const packages = w.find('[aria-label="发布包生成列表"]');
    expect(deployments.text()).toContain("frontend.zip");
    expect(deployments.text()).toContain("发布时间");
    expect(deployments.find("time").attributes("datetime")).toBe(
      new Date(createdAt).toISOString(),
    );
    expect(packages.text()).toContain("演示项目");
    expect(packages.text()).toContain("打包时间");
    expect(packages.find("time").attributes("datetime")).toBe(
      new Date(createdAt).toISOString(),
    );
    expect(packages.find(".queue-download").text()).toBe("下载ZIP");
    expect(deployments.find(".queue-export-row").exists()).toBe(false);
    expect(packages.find(".queue-history").exists()).toBe(false);
  });
  it("expires completed packages after thirty minutes while retaining running jobs", async () => {
    const now = Date.now();
    announceArtifactExport(
      job({
        id: "old-success",
        state: "SUCCESS",
        updatedAt: new Date(now - 30 * 60 * 1000 - 1).toISOString(),
      }),
    );
    announceArtifactExport(
      job({
        id: "old-failure",
        state: "FAILED",
        updatedAt: new Date(now - 31 * 60 * 1000).toISOString(),
      }),
    );
    announceArtifactExport(
      job({
        id: "recent",
        state: "SUCCESS",
        updatedAt: new Date(now - 29 * 60 * 1000).toISOString(),
      }),
    );
    announceArtifactExport(
      job({ id: "long-running", createdAt: now - 60 * 60 * 1000 }),
    );
    api.mockImplementation(async (path: string) =>
      path === "/deploy/tasks" ? [] : job({ id: "long-running" }),
    );
    const w = render();
    await flushPromises();
    expect(w.findAll(".queue-export-row")).toHaveLength(2);
    expect(w.find('[aria-label="发布包生成列表"]').text()).toContain(
      "近 30 分钟",
    );
    expect(restoreArtifactExports().map((item) => item.id)).toEqual([
      "long-running",
      "recent",
    ]);
    await vi.advanceTimersByTimeAsync(60 * 1000 + 1500);
    await flushPromises();
    expect(w.findAll(".queue-export-row")).toHaveLength(1);
    expect(
      queue.exports.find((item) => item.id === "long-running")?.state,
    ).toBe("RUNNING");
  });
  it("stops polling tasks that expired or were lost after a server restart", async () => {
    announceArtifactExport(job());
    api.mockImplementation(async (path: string) => {
      if (path === "/deploy/tasks") return [];
      throw Object.assign(
        new Error("导出任务不存在、已过期或服务已重启，请重新收集"),
        { status: 400 },
      );
    });
    render();
    await flushPromises();
    expect(queue.exports[0]!.state).toBe("FAILED");
    expect(queue.exports[0]!.message).toContain("请重新收集");
    const calls = api.mock.calls.filter((call) =>
      call[0].includes("dependency-exports"),
    ).length;
    await vi.advanceTimersByTimeAsync(5000);
    await flushPromises();
    expect(
      api.mock.calls.filter((call) => call[0].includes("dependency-exports")),
    ).toHaveLength(calls);
  });
});

describe("deployment log following", () => {
  it("follows output, pauses for history, resumes and resets on reopen", async () => {
    const task: QueueTask = {
      taskId: "deploy-1",
      fileId: 1,
      configId: 1,
      fileName: "demo.tar",
      state: "RUNNING",
      progress: 80,
      completed: false,
      message: "deploying",
      error: "",
    };
    let content = "first output";
    let height = 1000;
    vi.spyOn(HTMLElement.prototype, "scrollHeight", "get").mockImplementation(
      function (this: HTMLElement) {
        return this.classList.contains("queue-log") ? height : 0;
      },
    );
    vi.spyOn(HTMLElement.prototype, "clientHeight", "get").mockReturnValue(300);
    api.mockImplementation(async (path: string) =>
      path.endsWith("/logs") ? [{ line: content }] : [task],
    );
    const w = render();
    await flushPromises();
    await w.find(".task-orb").trigger("click");
    await flushPromises();
    await w.find(".queue-task").trigger("click");
    await flushPromises();
    const output = w.find('[aria-label="部署日志内容"]');
    expect((output.element as HTMLElement).scrollTop).toBe(1000);
    content += "\nnew output";
    height = 1200;
    await vi.advanceTimersByTimeAsync(1500);
    await flushPromises();
    expect((output.element as HTMLElement).scrollTop).toBe(1200);
    (output.element as HTMLElement).scrollTop = 100;
    await output.trigger("scroll");
    content += "\nmore output";
    height = 1400;
    await vi.advanceTimersByTimeAsync(1500);
    await flushPromises();
    expect((output.element as HTMLElement).scrollTop).toBe(100);
    await w
      .findAll("button")
      .find((b) => b.text() === "回到最新")!
      .trigger("click");
    expect((output.element as HTMLElement).scrollTop).toBe(1400);
    (output.element as HTMLElement).scrollTop = 100;
    await output.trigger("scroll");
    (output.element as HTMLElement).scrollTop = 1100;
    await output.trigger("scroll");
    content += "\nlatest output";
    height = 1600;
    await vi.advanceTimersByTimeAsync(1500);
    await flushPromises();
    expect((output.element as HTMLElement).scrollTop).toBe(1600);
    (output.element as HTMLElement).scrollTop = 100;
    await output.trigger("scroll");
    await w
      .findAll("button")
      .find((b) => b.text() === "关闭")!
      .trigger("click");
    await w.find(".task-orb").trigger("click");
    await flushPromises();
    await w.find(".queue-task").trigger("click");
    await flushPromises();
    expect(
      (w.find('[aria-label="部署日志内容"]').element as HTMLElement).scrollTop,
    ).toBe(1600);
  });
});
