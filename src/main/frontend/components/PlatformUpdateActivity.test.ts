// @vitest-environment jsdom
/**
 * @author xiesong
 * @date 2026-11-19
 * @description 平台更新面板内的进度、日志、恢复及历史记录交互回归
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { readFileSync } from "node:fs";
import PlatformUpdateActivity from "./PlatformUpdateActivity.vue";
const { api } = vi.hoisted(() => ({ api: vi.fn() }));
vi.mock("../api", () => ({ api, errorText: (error: Error) => error.message }));
const wrappers: ReturnType<typeof mount>[] = [];
const record = (overrides = {}) => ({
  id: "task:update-1",
  fileName: "shipyard-server.jar",
  state: "SUCCESS",
  progress: 100,
  message: "发布完成",
  createdAt: 1795010000000,
  finishedAt: 1795010010000,
  ...overrides,
});
let data: { startedAt: number; records: ReturnType<typeof record>[] };
const render = () => {
  const wrapper = mount(PlatformUpdateActivity);
  wrappers.push(wrapper);
  return wrapper;
};
beforeEach(() => {
  vi.useFakeTimers();
  vi.setSystemTime(1795010020000);
  api.mockReset();
  data = { startedAt: 1795009000000, records: [record()] };
  api.mockImplementation(async (path: string) =>
    path === "/platform-update/activity"
      ? data
      : "<script>literal output</script>",
  );
});
afterEach(() => {
  wrappers.forEach((wrapper) => wrapper.unmount());
  wrappers.length = 0;
  vi.useRealTimers();
});
describe("independent platform update activity", () => {
  it("shows the update date and distinguishes a copied package from a verified start", async () => {
    const wrapper = render();
    await flushPromises();
    expect(wrapper.text()).toContain("等待重启");
    expect(wrapper.get("time").attributes("datetime")).toBe(
      new Date(data.records[0].createdAt).toISOString(),
    );
    expect(wrapper.find("progress").exists()).toBe(false);
    expect(
      api.mock.calls.every(([path]) => path.startsWith("/platform-update/")),
    ).toBe(true);
    expect(wrapper.find('[role="dialog"]').exists()).toBe(false);
  });
  it("expands escaped logs inline and switches to explicitly labelled cumulative startup output", async () => {
    const wrapper = render();
    await flushPromises();
    await wrapper.get(".update-record-row").trigger("click");
    await flushPromises();
    expect(wrapper.get("pre").text()).toContain(
      "<script>literal output</script>",
    );
    expect(wrapper.find("script").exists()).toBe(false);
    await wrapper
      .findAll("button")
      .find((button) => button.text().includes("启动输出"))!
      .trigger("click");
    await flushPromises();
    expect(api).toHaveBeenCalledWith(
      "/platform-update/startup-log",
      expect.anything(),
    );
    expect(wrapper.text()).toContain("非所选历史任务专属日志");
  });
  it("retains data while reconnecting, then reports only service recovery rather than version validation", async () => {
    const wrapper = render();
    await flushPromises();
    api.mockRejectedValueOnce(new Error("network down"));
    await (wrapper.vm as any).refresh();
    await flushPromises();
    expect(wrapper.text()).toContain("请勿重复上传");
    expect(wrapper.text()).toContain("shipyard-server.jar");
    data = { ...data, startedAt: 1795010020000 };
    await (wrapper.vm as any).refresh();
    await flushPromises();
    expect(wrapper.text()).toContain("服务已恢复 · 版本待核验");
    expect(wrapper.text()).not.toContain("请勿重复上传");
  });
  it("shows the latest three records, with active progress and per-record logs", async () => {
    data.records = [
      record({ state: "RUNNING", progress: 42 }),
      record({ id: "task:failed", state: "FAILED", error: "脚本退出 1" }),
      record({ id: "history:old", state: "RUNNING", createdAt: 1794000000000 }),
      record({ id: "history:hidden", fileName: "old-archive.jar" }),
    ];
    const wrapper = render();
    await flushPromises();
    const rows = wrapper.findAll(".update-record-row");
    expect(rows).toHaveLength(3);
    expect(rows[0].text()).toContain("42%");
    expect(wrapper.get("progress").attributes("value")).toBe("42");
    expect(rows[1].text()).toContain("更新失败");
    expect(rows[2].text()).toContain("执行中断");
    expect(wrapper.text()).not.toContain("old-archive.jar");
    await rows[1].trigger("click");
    await flushPromises();
    expect(wrapper.text()).toContain("脚本退出 1");
    await rows[2].trigger("click");
    await flushPromises();
    expect(api).toHaveBeenCalledWith(
      "/platform-update/logs?recordId=history%3Aold",
      expect.anything(),
    );
    expect(rows[2].attributes("aria-expanded")).toBe("true");
    await rows[2].trigger("click");
    expect(rows[2].attributes("aria-expanded")).toBe("false");
    expect(wrapper.find(".update-log").exists()).toBe(false);
  });
  it("provides an empty state and stops polling on unmount", async () => {
    data.records = [];
    const wrapper = render();
    await flushPromises();
    expect(wrapper.text()).toContain("暂无更新记录");
    wrapper.unmount();
    const count = api.mock.calls.length;
    await vi.advanceTimersByTimeAsync(9000);
    expect(api.mock.calls.length).toBe(count);
  });
  it("settings never sends platform update tasks into the global deployment bubble", () => {
    const source = readFileSync("pages/Settings.vue", "utf8");
    expect(source).not.toContain("announceDeployment");
    expect(source).toMatch(/<PlatformUpdateActivity\s+ref="updateActivity"/);
    expect(source).not.toContain("latestTask");
  });
});
