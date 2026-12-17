// @vitest-environment jsdom
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import LogViewer from "./LogViewer.vue";
import { api } from "../api";
vi.mock("../api", () => ({ api: vi.fn(), errorText: (e: Error) => e.message }));
const wrappers: ReturnType<typeof mount>[] = [];
const sample = (content = "ready\n") => ({
  path: "/srv/app.log",
  source: "FILE",
  content,
  checkedAt: Date.now(),
  truncated: false,
});
beforeEach(() => {
  vi.useFakeTimers();
  vi.clearAllMocks();
  Object.defineProperty(document, "hidden", {
    configurable: true,
    value: false,
  });
  vi.mocked(api).mockResolvedValue(sample());
});
afterEach(() => {
  wrappers.splice(0).forEach((w) => w.unmount());
  vi.useRealTimers();
});
async function open() {
  const wrapper = mount(LogViewer, {
    props: { title: "应用", endpoint: "/file-manager/tail?path=app.log" },
    global: { stubs: { Modal: { template: "<section><slot /></section>" } } },
  });
  wrappers.push(wrapper);
  await flushPromises();
  return wrapper;
}
it("loads latest lines and polls until paused, resumed or unmounted", async () => {
  const wrapper = await open();
  expect(wrapper.find("pre").text()).toBe("ready");
  await vi.advanceTimersByTimeAsync(2000);
  expect(api).toHaveBeenCalledTimes(2);
  await wrapper.find(".button").trigger("click");
  await vi.advanceTimersByTimeAsync(6000);
  expect(api).toHaveBeenCalledTimes(2);
  await wrapper.find(".button").trigger("click");
  await flushPromises();
  expect(api).toHaveBeenCalledTimes(3);
  wrapper.unmount();
  await vi.advanceTimersByTimeAsync(6000);
  expect(api).toHaveBeenCalledTimes(3);
});
it("preserves last successful output on errors and recovers automatically", async () => {
  const wrapper = await open();
  vi.mocked(api).mockRejectedValueOnce(new Error("文件轮转中"));
  await vi.advanceTimersByTimeAsync(2000);
  expect(wrapper.text()).toContain("文件轮转中");
  expect(wrapper.find("pre").text()).toBe("ready");
  vi.mocked(api).mockResolvedValue(sample("new output"));
  await vi.advanceTimersByTimeAsync(2000);
  expect(wrapper.find("pre").text()).toBe("new output");
  expect(wrapper.text()).not.toContain("文件轮转中");
});
it("suspends polling while hidden and resumes once visible", async () => {
  await open();
  Object.defineProperty(document, "hidden", {
    configurable: true,
    value: true,
  });
  document.dispatchEvent(new Event("visibilitychange"));
  await vi.advanceTimersByTimeAsync(6000);
  expect(api).toHaveBeenCalledTimes(1);
  Object.defineProperty(document, "hidden", {
    configurable: true,
    value: false,
  });
  document.dispatchEvent(new Event("visibilitychange"));
  await flushPromises();
  expect(api).toHaveBeenCalledTimes(2);
});
it("renders log HTML as inert text", async () => {
  vi.mocked(api).mockResolvedValue(
    sample("<script>alert(1)</script><img src=x onerror=alert(1)>"),
  );
  const wrapper = await open();
  expect(wrapper.find("pre img").exists()).toBe(false);
  expect(wrapper.find("pre script").exists()).toBe(false);
  expect(wrapper.find("pre").text()).toContain("<script>");
});
it("never overlaps slow log requests and aborts on close", async () => {
  let signal: AbortSignal | undefined;
  vi.mocked(api).mockImplementation((_path, options) => {
    signal = options?.signal as AbortSignal;
    return new Promise(() => undefined);
  });
  const wrapper = await open();
  await vi.advanceTimersByTimeAsync(8000);
  expect(api).toHaveBeenCalledTimes(1);
  wrapper.unmount();
  expect(signal?.aborted).toBe(true);
});
