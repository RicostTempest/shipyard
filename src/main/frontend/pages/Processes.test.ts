// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import Processes from "./Processes.vue";
import { api } from "../api";
import { confirmAction } from "../ui";
vi.mock("../api", () => ({
  api: vi.fn(),
  json: (method: string, data: unknown) => ({
    method,
    body: JSON.stringify(data),
  }),
  bytes: String,
  percent: String,
  errorText: (e: Error) => e.message,
  credentials: {},
}));
vi.mock("../ui", () => ({
  confirmAction: vi.fn().mockResolvedValue(false),
  notify: vi.fn(),
}));
const wrappers: ReturnType<typeof mount>[] = [];
const sample = {
  name: "java",
  applicationName: "orders.jar",
  commandSummary: "java -jar orders.jar --server.port=8088",
  executablePath: "/usr/bin/java",
  workingDirectory: "/apps/orders",
  pid: 123,
  parentPid: 1,
  user: "root",
  cpuPercent: 1,
  memoryBytes: 1024,
  threads: 12,
  state: "SLEEPING",
  startTime: 1794960000000,
  identity: "123:1794960000000",
  protectedProcess: false,
};
beforeEach(() => {
  vi.useFakeTimers();
  vi.clearAllMocks();
  vi.mocked(api).mockResolvedValue([
    sample,
    {
      ...sample,
      pid: 124,
      identity: "124:1",
      applicationName: "billing.jar",
      commandSummary: "java -jar billing.jar",
      workingDirectory: "/apps/billing",
    },
  ]);
});
afterEach(() => {
  wrappers.splice(0).forEach((w) => w.unmount());
  vi.useRealTimers();
});
async function open() {
  const w = mount(Processes, { global: { stubs: { Teleport: true } } });
  wrappers.push(w);
  await flushPromises();
  return w;
}
describe("process identification", () => {
  it("distinguishes Java applications and shows the runtime and safe summary", async () => {
    const w = await open();
    expect(w.findAll(".process-title strong").map((x) => x.text())).toEqual([
      "orders.jar",
      "billing.jar",
    ]);
    expect(w.get(".process-executable").text()).toBe("java");
    expect(w.get(".process-command").text()).toContain("--server.port=8088");
    expect(w.get(".process-command").attributes("title")).toBe(
      sample.commandSummary,
    );
  });
  it.each(["orders.jar", "8088", "/apps/orders", "/usr/bin/java", "123"])(
    "searches identifying metadata %s",
    async (search) => {
      const w = await open();
      await w.get('input[aria-label="搜索进程"]').setValue(search);
      expect(w.findAll("tbody tr").length).toBeGreaterThan(0);
      expect(w.get(".process-title strong").text()).toBe("orders.jar");
    },
  );
  it("offers inline keyboard accessible details without a modal", async () => {
    const w = await open();
    const details = w.get(".process-details");
    expect(details.get("summary").attributes("aria-label")).toContain(
      "PID 123",
    );
    expect(details.text()).toContain("/apps/orders");
    expect(details.text()).toContain("/usr/bin/java");
    expect(details.text()).toContain("启动时间");
    expect(w.find('[role="dialog"]').exists()).toBe(false);
  });
  it("falls back cleanly when metadata is unavailable or an older server responds", async () => {
    vi.mocked(api).mockResolvedValue([
      {
        ...sample,
        applicationName: undefined,
        commandSummary: undefined,
        workingDirectory: "",
        executablePath: "",
        startTime: 0,
      },
    ]);
    const w = await open();
    expect(w.get(".process-title strong").text()).toBe("java");
    expect(w.find(".process-command").exists()).toBe(false);
    expect(w.text()).toContain("系统未提供或无权限读取");
    expect(w.text()).not.toContain("Invalid Date");
  });
  it("identifies the application in stop confirmation without changing the guarded API", async () => {
    const w = await open();
    await w.findAll("tbody button")[0].trigger("click");
    expect(confirmAction).toHaveBeenCalledWith(
      "停止进程",
      expect.stringContaining("orders.jar（java，PID 123）"),
      "停止进程",
    );
    expect(vi.mocked(api).mock.calls.some(([p]) => p.endsWith("/stop"))).toBe(
      false,
    );
  });
  it("renders unusual command text literally without injecting markup", async () => {
    vi.mocked(api).mockResolvedValue([
      {
        ...sample,
        applicationName: "<img src=x onerror=alert(1)>",
        commandSummary: "<script>alert(1)</script>",
      },
    ]);
    const w = await open();
    expect(w.find(".process-identity img").exists()).toBe(false);
    expect(w.get(".process-title strong").text()).toContain("<img");
  });
  it("retains the last snapshot on refresh failure and clears polling on unmount", async () => {
    const w = await open();
    vi.mocked(api).mockRejectedValue(new Error("读取失败"));
    await w
      .findAll("button")
      .find((b) => b.text() === "刷新")!
      .trigger("click");
    await flushPromises();
    expect(w.text()).toContain("读取失败");
    expect(w.findAll("tbody tr")).toHaveLength(2);
    w.unmount();
    expect(vi.getTimerCount()).toBe(0);
  });
});

describe("process monitoring", () => {
  const monitorPath = "/system/process-monitors";
  const record = {
    id: "run-1",
    pid: sample.pid,
    identity: sample.identity,
    name: sample.applicationName,
    startedAt: sample.startTime,
    endedAt: null,
    status: "ACTIVE",
  };

  it("leaves monitoring off until enabled and supports manually closing it", async () => {
    let history: (typeof record)[] = [];
    vi.mocked(api).mockImplementation(async (path, options) => {
      if (path === monitorPath && options?.method === "POST") {
        history = [record];
        return record;
      }
      if (path === monitorPath + "/run-1/stop") {
        const stopped = { ...record, status: "STOPPED" };
        history = [stopped];
        return stopped;
      }
      return path === monitorPath ? history : [sample];
    });
    const w = await open();
    expect(
      vi
        .mocked(api)
        .mock.calls.every(([, options]) => options?.method !== "POST"),
    ).toBe(true);
    await w.get('button[aria-label="开启监控，PID 123"]').trigger("click");
    await flushPromises();
    expect(api).toHaveBeenCalledWith(
      monitorPath,
      {
        method: "POST",
        body: JSON.stringify({ pid: 123, identity: sample.identity }),
      },
      "system",
    );
    await w.get('button[aria-label="关闭监控，PID 123"]').trigger("click");
    await flushPromises();
    expect(api).toHaveBeenCalledWith(
      monitorPath + "/run-1/stop",
      {
        method: "POST",
        body: "{}",
      },
      "system",
    );
    expect(w.find('button[aria-label="开启监控，PID 123"]').exists()).toBe(
      true,
    );
  });

  it("shows retained metrics and anomalies when the process is gone", async () => {
    const ended = {
      ...record,
      status: "PROCESS_UNAVAILABLE",
      endedAt: record.startedAt + 10_000,
    };
    vi.mocked(api).mockImplementation(async (path) => {
      if (path === monitorPath) return [ended];
      if (path === monitorPath + "/run-1")
        return {
          summary: ended,
          baselineThreads: 12,
          samples: [
            {
              timestamp: record.startedAt,
              cpuPercent: 95,
              memoryBytes: 1024,
              threads: 40,
            },
          ],
          events: [
            {
              type: "THREAD_GROWTH",
              startedAt: record.startedAt,
              recoveredAt: null,
              peak: 40,
              hotThreads: [],
            },
          ],
        };
      return [];
    });
    const w = await open();
    expect(w.text()).toContain("没有匹配的进程");
    await w
      .findAll("button")
      .find((button) => button.text() === "监控历史")!
      .trigger("click");
    await flushPromises();
    expect(w.get('[role="dialog"]').text()).toContain("进程已退出或不可见");
    await w
      .findAll("button")
      .find((button) => button.text() === "查看记录")!
      .trigger("click");
    await flushPromises();
    expect(w.get('[role="dialog"]').text()).toContain("线程数异常增长");
    expect(w.get('[role="dialog"]').text()).toContain("40 个线程");
    expect(w.get('[role="dialog"]').text()).toContain("最近采样");
  });

  it("shows current thread names while an active monitor is open", async () => {
    vi.mocked(api).mockImplementation(async (path) => {
      if (path === monitorPath) return [record];
      if (path === monitorPath + "/run-1") {
        return {
          summary: record,
          baselineThreads: 12,
          samples: [],
          events: [],
        };
      }
      if (path === monitorPath + "/run-1/threads") {
        return [
          { tid: 321, name: "orders-worker-1", state: "RUNNING" },
          { tid: 322, name: null, state: "SLEEPING" },
        ];
      }
      return [sample];
    });
    const w = await open();
    await w
      .findAll("button")
      .find((button) => button.text() === "监控历史")!
      .trigger("click");
    await flushPromises();
    await w
      .findAll("button")
      .find((button) => button.text() === "查看记录")!
      .trigger("click");
    await flushPromises();
    const dialog = w.get('[role="dialog"]');
    expect(dialog.text()).toContain("当前线程");
    expect(dialog.text()).toContain("orders-worker-1");
    expect(dialog.text()).toContain("321");
    expect(dialog.text()).toContain("无法获取线程正在执行的业务代码");
  });
});
