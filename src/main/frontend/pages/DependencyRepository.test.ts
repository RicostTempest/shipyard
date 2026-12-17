// @vitest-environment jsdom
/** @author xiesong @date 2026-11-19 @description 验证依赖仓库保存、上传、检测和后台任务恢复交互 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import DependencyRepository from "./DependencyRepository.vue";
const { api, notify, confirmAction } = vi.hoisted(() => ({ api: vi.fn(), notify: vi.fn(), confirmAction: vi.fn() }));
vi.mock("../api", () => ({ api, json: (method: string, data?: unknown) => ({ method, body: JSON.stringify(data) }), bytes: (n: number) => String(n), errorText: (e: Error) => e.message }));
vi.mock("../ui", () => ({ notify, confirmAction }));
let wrapper: ReturnType<typeof mount> | undefined;
const resource = { id: "a".repeat(64), name: "demo", version: "1.0", fileName: "demo-1.0-py3-none-any.whl", tags: "py3 / none / any", type: "WHEEL", size: 128, sha256: "a".repeat(64), origin: "UPLOAD" };
const settings = { directory: "/srv/dependencies", autoPull: false, configured: true, available: true, writable: true, packageCount: 1, packageBytes: 128, cacheBytes: 0, freeBytes: 10000, activeTasks: 0 };
function render() { wrapper = mount(DependencyRepository); return wrapper; }
beforeEach(() => {
  vi.useFakeTimers(); api.mockReset(); notify.mockReset(); confirmAction.mockResolvedValue(true);
  api.mockImplementation(async (path: string, options?: { method?: string }) => {
    if (path.endsWith("/settings")) return settings;
    if (path.endsWith("/packages")) return options?.method === "POST" ? resource : [resource];
    if (path === "/configs") return [{ id: 1, name: "示例项目" }];
    if (path.endsWith("/parameters")) return { runtime: "PYTHON", parameters: [{ name: "PYTHON_IMAGE", value: "runtime:configured" }] };
    if (path.endsWith("/releases")) return [{ id: "2", version: "1.0" }];
    if (path.endsWith("/migrations")) return [];
    if (path.endsWith("/checks")) return options?.method === "POST" ? { id: "task", state: "RUNNING", configId: "1", releaseId: "2", image: "runtime:configured", message: "检测中" } : [];
    return true;
  });
});
afterEach(() => { wrapper?.unmount(); wrapper = undefined; vi.useRealTimers(); });
describe("依赖仓库", () => {
  it("loads resources and keeps unsaved settings from triggering uploads", async () => {
    const view = render(); await flushPromises();
    expect(view.text()).toContain("demo");
    await view.get(".repository-settings-toggle").trigger("click");
    await view.get("#repository-settings input").setValue("/srv/new-dependencies");
    expect(view.get(".repository-toolbar .primary").attributes("disabled")).toBeDefined();
    await view.get("#repository-settings").trigger("submit"); await flushPromises();
    expect(api).toHaveBeenCalledWith("/dependency-repository/settings", expect.objectContaining({ method: "PUT", body: JSON.stringify({ directory: "/srv/new-dependencies", autoPull: false }) }));
  });
  it("uploads selected wheel resources using multipart", async () => {
    const view = render(); await flushPromises();
    const input = view.get('input[type="file"]');
    Object.defineProperty(input.element, "files", { value: [new File(["wheel"], resource.fileName)] });
    await input.trigger("change"); await flushPromises();
    expect(api).toHaveBeenCalledWith("/dependency-repository/packages", expect.objectContaining({ method: "POST", body: expect.any(FormData) }));
    expect(notify).toHaveBeenCalledWith("依赖资源已入库", false);
  });
  it("confirms resource deletion and uses the content identifier", async () => {
    const view = render(); await flushPromises();
    await view.get('[aria-label="删除 ' + resource.fileName + '"]').trigger("click"); await flushPromises();
    expect(confirmAction).toHaveBeenCalled();
    expect(api).toHaveBeenCalledWith("/dependency-repository/packages/" + resource.id, expect.objectContaining({ method: "DELETE" }));
  });
  it("uses project image and submits an asynchronous version check", async () => {
    const view = render(); await flushPromises();
    await view.get("#repository-check-tab").trigger("click");
    const selectors = view.findAll(".repository-check-form select");
    await selectors[0]!.setValue("1"); await flushPromises();
    await view.findAll(".repository-check-form select")[1]!.setValue("2");
    expect((view.get(".repository-image input").element as HTMLInputElement).value).toBe("runtime:configured");
    await view.get(".repository-check-form").trigger("submit"); await flushPromises();
    expect(api).toHaveBeenCalledWith("/dependency-repository/checks", expect.objectContaining({ method: "POST", body: JSON.stringify({ configId: "1", releaseId: "2", image: "runtime:configured" }) }));
    expect(view.text()).toContain("检测中");
  });
  it("restores running checks on revisit and displays all missing resources", async () => {
    api.mockImplementation(async (path: string) => {
      if (path.endsWith("/settings")) return settings;
      if (path.endsWith("/packages")) return [];
      if (path === "/configs") return [];
      if (path.endsWith("/checks")) return [{ id: "task", state: "MISSING", configId: "1", releaseId: "2", image: "runtime:configured", message: "缺少依赖", result: { checked: 3, missing: [{ name: "requests", version: "==2.0", reason: "本地缺失" }, { name: "urllib3", version: "==1.0", reason: "平台不匹配" }] } }];
    });
    const view = render(); await flushPromises(); await view.get("#repository-check-tab").trigger("click");
    expect(view.text()).toContain("requests"); expect(view.text()).toContain("urllib3");
    expect(view.text()).toContain("已检查 3 项");
  });
  it("distinguishes downloadable wheels from cache and source coverage", async () => {
    const original = api.getMockImplementation()!;
    api.mockImplementation(async (path: string, init?: RequestInit) => {
      if (path.endsWith("/checks")) return [{ id: "check", state: "SUCCESS", configId: "1", releaseId: "2", image: "runtime:configured", message: "离线安装通过", result: { missing: [], coverage: [
        { name: "downloadable", version: "==1.0", status: "WHEEL" },
        { name: "cached", version: "==1.0", status: "CACHE" },
        { name: "source", version: "==1.0", status: "SOURCE" },
      ] } }];
      return original(path, init);
    });
    const view = render(); await flushPromises(); await view.get("#repository-check-tab").trigger("click");
    expect(view.text()).toContain("仓库 Wheel 已覆盖 1 / 3 项");
    const coverage = view.get('[aria-label="Wheel 仓库覆盖详情"]');
    expect(coverage.text()).toContain("已入库，可下载");
    expect(coverage.text()).toContain("仅在缓存，待入库");
    expect(coverage.text()).toContain("仅有源码，待构建");
  });
  it("submits cache conversion in the background and shows progress", async () => {
    const original = api.getMockImplementation()!;
    api.mockImplementation(async (path: string, init?: RequestInit) => {
      if (path.endsWith("/migrations")) return init?.method === "POST" ? { id: "migration", state: "RUNNING", image: "runtime:cache", message: "正在重建 Wheel" } : [];
      return original(path, init);
    });
    const view = render(); await flushPromises();
    await view.findAll("button").find(button => button.text() === "迁移旧缓存")!.trigger("click");
    await view.get("#cache-migration-form input").setValue("runtime:cache");
    await view.get("#cache-migration-form").trigger("submit"); await flushPromises();
    expect(api).toHaveBeenCalledWith("/dependency-repository/migrations", expect.objectContaining({ method: "POST", body: JSON.stringify({ image: "runtime:cache" }) }));
    expect(view.text()).toContain("正在重建 Wheel");
    expect(view.text()).toContain("缓存迁移中");
  });
});
