// @vitest-environment jsdom
/**
 * @author xiesong
 * @date 2026-11-19
 * @description Python 基础镜像初始化缺失状态、离线导入导出和任务恢复交互测试
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import PythonBaseImages from "./PythonBaseImages.vue";
import { api } from "../api";
vi.mock("../api", () => ({
  api: vi.fn(),
  auth: { csrfToken: "csrf" },
  bytes: (size: number) => `${size} B`,
  json: (method: string) => ({ method }),
  errorText: (error: unknown) =>
    error instanceof Error ? error.message : String(error),
}));
const root = "/project-settings/python/base-images";
const image = "pywork/python-runtime:3.11.14-uv0.13.7-bookworm-20261110";
const wrappers: ReturnType<typeof mount>[] = [];
let present = false;
let jobs: unknown[] = [];
let task = {
  id: "one",
  image,
  operation: "EXPORT",
  state: "RUNNING",
  message: "导出中",
  output: "",
  archiveSize: 14,
};
class UploadRequest {
  static last: UploadRequest;
  upload: { onprogress?: (event: unknown) => void } = {};
  status = 200;
  responseText = "";
  timeout = 0;
  onload?: () => void;
  onerror?: () => void;
  ontimeout?: () => void;
  onabort?: () => void;
  open = vi.fn();
  setRequestHeader = vi.fn();
  send = vi.fn();
  abort = vi.fn();
  constructor() {
    UploadRequest.last = this;
  }
}
beforeEach(() => {
  vi.useFakeTimers();
  vi.clearAllMocks();
  present = false;
  jobs = [];
  task = {
    id: "one",
    image,
    operation: "EXPORT",
    state: "RUNNING",
    message: "导出中",
    output: "",
    archiveSize: 14,
  };
  vi.stubGlobal("XMLHttpRequest", UploadRequest);
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === root + "/tasks") return jobs;
    if (path.startsWith(root + "?"))
      return {
        image,
        dockerAvailable: true,
        present,
        ready: present,
        message: present ? "镜像就绪" : "请先导入对应的离线镜像包",
        architecture: "amd64",
        os: "linux",
        size: 123,
      };
    if (path.startsWith(root + "/exports?")) return { ...task };
    if (path === root + "/tasks/one") return { ...task };
    throw new Error(path);
  });
});
afterEach(() => {
  wrappers.splice(0).forEach((w) => w.unmount());
  vi.useRealTimers();
  vi.unstubAllGlobals();
});
async function open(images?: string[]) {
  const wrapper = mount(PythonBaseImages, { props: { images } });
  wrappers.push(wrapper);
  await flushPromises();
  return wrapper;
}
async function select(wrapper: ReturnType<typeof mount>, file: File) {
  const input = wrapper.get<HTMLInputElement>('input[type="file"]');
  Object.defineProperty(input.element, "files", {
    value: [file],
    configurable: true,
  });
  await input.trigger("change");
}
function button(wrapper: ReturnType<typeof mount>, text: string) {
  return wrapper.findAll("button").find((b) => b.text().includes(text))!;
}
describe("Python base image initialization", () => {
  it("explains missing image and disables exporting absent image", async () => {
    const wrapper = await open();
    expect(wrapper.text()).toContain("缺少基础镜像");
    expect(wrapper.text()).toContain("服务版本包不包含基础镜像");
    expect(
      button(wrapper, "导出基础镜像").attributes("disabled"),
    ).toBeDefined();
    expect(
      button(wrapper, "导入基础镜像").attributes("disabled"),
    ).toBeDefined();
  });
  it("exports in background and offers a direct streaming download after success", async () => {
    present = true;
    const wrapper = await open();
    await button(wrapper, "导出基础镜像").trigger("click");
    await flushPromises();
    expect(
      vi
        .mocked(api)
        .mock.calls.some(
          ([path, options]) =>
            path.startsWith(root + "/exports?") && options?.method === "POST",
        ),
    ).toBe(true);
    expect(wrapper.get("fieldset").attributes("disabled")).toBeDefined();
    task.state = "SUCCESS";
    task.message = "基础镜像导出成功";
    await vi.advanceTimersByTimeAsync(2000);
    await flushPromises();
    expect(wrapper.get("a[download]").attributes("download")).toBe(
      "python-base-image.tar",
    );
    expect(wrapper.get("a[download]").attributes("href")).toBe(
      "/api/v2" + root + "/tasks/one/download",
    );
  });
  it("uploads selected archive with CSRF and tracks import task", async () => {
    const wrapper = await open();
    const file = new File(["archive"], "base.tar.gz");
    await select(wrapper, file);
    await button(wrapper, "导入基础镜像").trigger("click");
    const xhr = UploadRequest.last;
    expect(xhr.open).toHaveBeenCalledWith(
      "POST",
      "/api/v2" + root + "/imports?image=" + encodeURIComponent(image),
    );
    expect(xhr.setRequestHeader).toHaveBeenCalledWith("X-CSRF-Token", "csrf");
    expect(xhr.send.mock.calls[0][0].get("file")).toBe(file);
    xhr.responseText = JSON.stringify({
      code: 0,
      data: { ...task, operation: "IMPORT" },
    });
    xhr.onload?.();
    await flushPromises();
    expect(wrapper.text()).toContain("正在导入");
  });
  it("rejects non archives and empty files without sending them", async () => {
    const wrapper = await open();
    await select(wrapper, new File(["x"], "app.zip"));
    expect(wrapper.text()).toContain("请选择非空");
    await select(wrapper, new File([], "empty.tar"));
    expect(
      button(wrapper, "导入基础镜像").attributes("disabled"),
    ).toBeDefined();
    expect(
      vi.mocked(api).mock.calls.some(([path]) => path.includes("imports")),
    ).toBe(false);
  });
  it("resumes running task on remount and shows Docker failures", async () => {
    jobs = [{ ...task, operation: "IMPORT" }];
    const wrapper = await open();
    expect(wrapper.text()).toContain("正在导入");
    task = {
      ...task,
      operation: "IMPORT",
      state: "FAILED",
      message: "镜像版本不匹配",
      output: "loaded wrong tag",
    };
    await vi.advanceTimersByTimeAsync(2000);
    await flushPromises();
    expect(wrapper.get('[role="alert"]').text()).toContain("镜像版本不匹配");
    expect(wrapper.text()).toContain("loaded wrong tag");
  });
  it("invalidates previous image check when the reference changes", async () => {
    present = true;
    const wrapper = await open();
    await wrapper.get('input[value="_custom"]').setValue(true);
    await wrapper
      .get('input[placeholder="仓库/镜像:标签"]')
      .setValue("other/image:v1");
    expect(
      button(wrapper, "导出基础镜像").attributes("disabled"),
    ).toBeDefined();
    expect(wrapper.text()).not.toContain("镜像已就绪");
  });
  it("checks the selected server image and discards the previously selected archive", async () => {
    const alternate = "local/runtime:v2";
    const wrapper = await open([alternate]);
    await select(wrapper, new File(["archive"], "default.tar"));
    await wrapper.get(`input[value="${alternate}"]`).setValue(true);
    await flushPromises();
    expect(vi.mocked(api)).toHaveBeenCalledWith(
      root + "?image=" + encodeURIComponent(alternate),
      expect.objectContaining({ signal: expect.any(AbortSignal) }),
    );
    expect(
      button(wrapper, "导入基础镜像").attributes("disabled"),
    ).toBeDefined();
    expect(wrapper.text()).not.toContain("default.tar");
  });
});
