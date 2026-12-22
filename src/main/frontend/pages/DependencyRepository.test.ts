// @vitest-environment jsdom
/** @author xiesong @date 2026-11-19 @description 验证依赖仓库保存、上传、检测和后台任务恢复交互 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import DependencyRepository from "./DependencyRepository.vue";
const { api, notify, confirmAction } = vi.hoisted(() => ({ api: vi.fn(), notify: vi.fn(), confirmAction: vi.fn() }));
vi.mock("../api", () => ({ api, auth: { fullCapabilities: true, authenticated: true, username: "admin" }, json: (method: string, data?: unknown) => ({ method, body: JSON.stringify(data) }), bytes: (n: number) => String(n), errorText: (e: Error) => e.message }));
vi.mock("../ui", () => ({ notify, confirmAction }));
let wrapper: ReturnType<typeof mount> | undefined;
const resource = { id: "a".repeat(64), name: "demo", version: "1.0", fileName: "demo-1.0-py3-none-any.whl", tags: "py3 / none / any", type: "WHEEL", size: 128, sha256: "a".repeat(64), origin: "UPLOAD" };
const settings = { directory: "/srv/dependencies", autoPull: false, configured: true, available: true, writable: true, packageCount: 1, packageBytes: 128, cacheBytes: 0, legacyCacheBytes: 1024, freeBytes: 10000, activeTasks: 0 };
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
  it("finds partial package names, filters architectures and selects local wheels", async () => {
    const original = api.getMockImplementation()!;
    api.mockImplementation(async (path: string) => {
      if (path.endsWith("/settings")) return { ...settings, autoPull: true, legacyCacheBytes: 0 };
      if (path.endsWith("/suggest?name=openpy")) return ["openpyxl", "other-openpy"];
      if (path.endsWith("/candidates?name=other-openpy")) return {upstream:"mirror.test", files:[]};
      if (path.endsWith("/candidates?name=openpyxl")) return {upstream:"mirror.test", files:["linux_aarch64", "linux_x86_64"].map(tags => ({
        fileName: "openpyxl-1.0-cp311-cp311-" + tags + ".whl", sha256: tags
      }))};
      return original(path);
    });
    const view = render(); await flushPromises();
    expect(view.text()).not.toContain("整理依赖缓存");
    const click = (title: string) => view.findAll("button").find(b => b.text() === title)!.trigger("click");
    await click("联网搜索");
    await view.get('[aria-label="搜索依赖包"]').setValue("openpy");
    await view.get("form.repository-toolbar").trigger("submit"); await flushPromises();
    expect(view.get("table").text()).toContain("openpyxl");
    expect(view.findAll("tbody tr").find(row => row.text().includes("other-openpy"))!.text()).toContain("mirror.test");
    await view.get('[aria-label="筛选架构"]').setValue("arm");
    await click("1.0");
    expect(view.text()).toContain("linux_aarch64.whl");
    expect(view.text()).not.toContain("linux_x86_64.whl");
    await click("加入仓库"); await flushPromises();
    expect(api.mock.calls.some(([path]) => path.endsWith("/wheels/pull"))).toBe(true);
    await click("联网搜索");
    expect(view.text()).not.toContain("linux_aarch64.whl");
    await view.get('[aria-label="搜索依赖包"]').setValue("");
    await view.get('[aria-label="全选筛选出的 Wheel"]').setValue(true);
    expect(view.text()).toContain("导出 Wheel ZIP（1）");
  });
  it("paginates by package and resets to the first page on size change", async () => {
    const original = api.getMockImplementation()!;
    api.mockImplementation(async (path: string) => path.endsWith("/packages") ?
      Array.from({length:101}, (_,i) => ({...resource, name:"demo"+i, id:String(i)})) : original(path));
    const view = render(); await flushPromises();
    await view.get('[aria-label="第 11 页"]').trigger("click");
    expect(view.findAll("tbody tr")).toHaveLength(1);
    expect(view.get('[aria-label="下一页"]').attributes("disabled")).toBeDefined();
    await view.get('[aria-label="每页包数"]').setValue("20");
    expect(view.findAll("tbody tr")).toHaveLength(20);
    expect(view.get('[aria-current="page"]').text()).toBe("1");
  });

  it("offers source intake and shows the index and download hosts", async () => {
    const original = api.getMockImplementation()!;
    api.mockImplementation(async (path: string) => {
      if (path.endsWith("/settings")) return {...settings, autoPull:true};
      if (path.includes("/suggest?")) return ["num2chars"];
      if (path.includes("/candidates?")) return {upstream:"mirror.test", files:[
        {fileName:"num2chars-1.0.tar.gz", sourceVersion:"1.0", sha256:"b".repeat(64), downloadHost:"cdn.test"}
      ]};
      return original(path);
    });
    const view = render(); await flushPromises();
    await view.get('[role="switch"]').trigger("click");
    await view.get('[aria-label="搜索依赖包"]').setValue("num2chars");
    expect(view.get('.search-control button[type="submit"]').text()).toBe("搜索");
    await view.get("form.repository-toolbar").trigger("submit"); await flushPromises();
    expect(view.get(".origin-list").text()).toContain("mirror.test");
    await view.get(".version-number").trigger("click");
    expect(view.text()).toContain("cdn.test");
    expect(view.text()).toContain("仅用于内部构建");
    await view.get(".catalog-file > button").trigger("click"); await flushPromises();
    expect(api.mock.calls.some(([path]) => path.endsWith("/wheels/source"))).toBe(true);
    expect(api.mock.calls.some(([path]) => path.endsWith("/wheels/pull"))).toBe(false);
  });
  it("offers other platforms without misrepresenting an incompatible wheel as missing upstream", async () => {
    const original = api.getMockImplementation()!;
    api.mockImplementation(async (path: string) => {
      if (path.endsWith("/settings")) return {...settings, autoPull:true};
      if (path.includes("/suggest?")) return ["other"];
      if (path.includes("/candidates?")) return {upstream:"mirror.test", files:[
        {fileName:"other-1.0-cp311-cp311-linux_x86_64.whl", sha256:"c".repeat(64)}
      ]};
      return original(path);
    });
    const view = render(); await flushPromises();
    await view.get('[role="switch"]').trigger("click");
    await view.get('[aria-label="筛选架构"]').setValue("arm");
    await view.get('[aria-label="搜索依赖包"]').setValue("other");
    await view.get("form.repository-toolbar").trigger("submit"); await flushPromises();
    expect(view.get(".versions").text()).toContain("查看全部架构");
    await view.get(".versions button").trigger("click");
    expect(view.get(".version-number").text()).toBe("1.0");
  });
  it("keeps recorded hosts separate from the current search source when offline", async () => {
    const original = api.getMockImplementation()!;
    api.mockImplementation(async (path: string) => path.endsWith("/packages")
      ? [{...resource, origin:"UPSTREAM@old.test@files.old.test"}] : original(path));
    const view = render(); await flushPromises();
    expect(view.get(".origin-list").text()).toContain("拉取 · old.test");
    await view.get(".version-number").trigger("click");
    expect(view.text()).toContain("下载 · files.old.test");
  });
  it("pins multi-index search, filters tags and submits a specific source to an ARM build", async () => {
    const original = api.getMockImplementation()!;
    api.mockImplementation(async (path: string, options?: {method?:string}) => {
      if (path.endsWith("/settings")) return {...settings,autoPull:true};
      if (path.endsWith("/candidates?name=sample&version=1.2")) return {
        upstream:"first.test、second.test", failedSources:["offline.test"],
        files:[{fileName:"sample-1.2.zip", sourceVersion:"1.2", sha256:"b".repeat(64), indexes:"second.test"}]
      };
      if (path.endsWith("/build")) return options?.method ? {id:"1",state:"RUNNING"} : {};
      return original(path);
    });
    const view = render(); await flushPromises();
    expect(view.get(".local-tag").text()).toContain("128");
    await view.get(".local-tag").trigger("click");
    expect(view.get(".local-tag").attributes("aria-pressed")).toBe("true");
    await view.get(".local-tag").trigger("click");
    await view.get('[role="switch"]').trigger("click");
    await view.get('[aria-label="搜索依赖包"]').setValue("sample==1.2"); await flushPromises();
    expect(view.get(".origin-list").text()).toContain("外部查询 · second.test");
    expect(view.text()).toContain("offline.test");
    await view.get(".version-number").trigger("click");
    await view.get('[aria-label="构建架构"]').setValue("linux/arm64");
    await view.get(".source-build button").trigger("click"); await flushPromises();
    expect(api.mock.calls.some(([path, opts]) => path.endsWith("/build") && opts?.body?.includes("linux/arm64"))).toBe(true);
  });
  it("groups normalized local names and reveals only the clicked release", async () => {
    const original = api.getMockImplementation()!;
    api.mockImplementation(async (path: string) => path.endsWith("/packages") ?
      ["1.0","2.0","10.0","3.0","4.0"].map((version, index) => ({...resource, version, id: String(index),
        sha256: String(index), name: index ? "DEMO" : "demo", fileName: "demo-" + version + "-py3-none-any.whl" })) : original(path));
    const view = render(); await flushPromises();
    expect(view.findAll(".catalog-table tbody tr")).toHaveLength(1);
    expect(view.findAll(".version-number").map(b => b.text())).toEqual(["10.0","4.0","3.0","2.0"]);
    await view.get(".versions .text-button").trigger("click");
    expect(view.findAll(".version-number")).toHaveLength(5);
    await view.get(".version-number").trigger("click");
    expect(view.text()).toContain("demo-10.0-py3-none-any.whl");
    expect(view.text()).not.toContain("demo-1.0-py3-none-any.whl");
    expect(view.get('[role="switch"]').attributes("disabled")).toBeDefined();
  });
  it("discards late upstream results when the switch turns off", async () => {
    let resolve!: (names: string[]) => void;
    const original = api.getMockImplementation()!;
    api.mockImplementation(async (path: string) => {
      if (path.endsWith("/settings")) return {...settings, autoPull: true};
      if (path.includes("/suggest?")) return new Promise<string[]>(done => {resolve = done;});
      return original(path);
    });
    const view = render(); await flushPromises();
    await view.get('[role="switch"]').trigger("click");
    await view.get('[aria-label="搜索依赖包"]').setValue("demo");
    await view.get("form.repository-toolbar").trigger("submit");
    await view.get('[role="switch"]').trigger("click");
    resolve(["demo-remote"]); await flushPromises();
    expect(view.text()).not.toContain("demo-remote");
    expect(view.get("table").text()).toContain("demo");
  });
  it("shows a file scan report after admin confirmation", async () => {
    const original = api.getMockImplementation()!;
    api.mockImplementation(async (path: string) => path.endsWith("/catalog/rebuild")
      ? {files: 2, added: 1, issues: ["broken.whl · 摘要不符"]} : original(path));
    const view = render(); await flushPromises();
    await view.get(".repository-settings-toggle").trigger("click");
    await view.findAll("button").find(b => b.text() === "从文件重建依赖目录")!.trigger("click");
    await flushPromises();
    expect(confirmAction).toHaveBeenCalled();
    expect(view.text()).toContain("新增 1 个");
    expect(view.text()).toContain("broken.whl");
  });
  it("shows the pip endpoint and the local-first fallback policy", async () => {
    api.mockResolvedValueOnce({ ...settings, pipEnabled: true, autoPull: true });
    const view = render(); await flushPromises();
    const info = view.get(".pip-index");
    expect(info.text()).toContain("本地优先");
    expect(info.text()).toContain("/wheelhouse/simple/");
    expect(info.text()).toContain("/wheelhouse/resolve/simple/");
  });
  it("loads resources and keeps unsaved settings from triggering uploads", async () => {
    const view = render(); await flushPromises();
    expect(view.text()).toContain("demo");
    await view.get(".repository-settings-toggle").trigger("click");
    await view.get("#repository-settings input").setValue("/srv/new-dependencies");
    expect(view.get('[aria-label="上传依赖包"]').attributes("disabled")).toBeDefined();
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
    await view.get(".version-number").trigger("click");
    await view.get('[aria-label="删除 ' + resource.fileName + '"]').trigger("click"); await flushPromises();
    expect(confirmAction).toHaveBeenCalled();
    expect(api).toHaveBeenCalledWith("/dependency-repository/packages/" + resource.id, expect.objectContaining({ method: "DELETE" }));
  });
  it("selects the ARM64 runtime for offline checks", async () => {
    const view = render(); await flushPromises();
    await view.get("#repository-check-tab").trigger("click");
    await view.get('[aria-label="服务"]').setValue("1"); await flushPromises();
    await view.get('[aria-label="目标版本"]').setValue("2");
    await view.findAll(".repository-check-form select")[2]!.setValue("linux/arm64");
    await view.get(".repository-check-form").trigger("submit"); await flushPromises();
    expect(api).toHaveBeenCalledWith("/dependency-repository/checks", expect.objectContaining({body: expect.stringContaining("linux/arm64")}));
  });
  it("keeps environment credentials out of the rotation flow", async () => {
    api.mockResolvedValueOnce({ ...settings, pipEnabled: true, pipExternalToken: true });
    const view = render(); await flushPromises();
    expect(view.text()).toContain("停用 pip 安装源");
    expect(view.text()).toContain("环境变量管理");
    expect(view.text()).not.toContain("重置令牌");
  });
  it("manages pip access separately from repository settings", async () => {
    const view = render(); await flushPromises();
    expect(view.find("#repository-images-tab").exists()).toBe(false);
    const click = async (name: string) => {
      await view.findAll("button").find(button => button.text() === name)!.trigger("click");
      await flushPromises();
    };
    confirmAction.mockResolvedValueOnce(false);
    await click("启用 pip 安装源");
    expect(api).not.toHaveBeenCalledWith("/dependency-repository/pip/enable", expect.anything());
    api.mockResolvedValueOnce({ pipEnabled: true, token: "one-time" });
    await click("启用 pip 安装源");
    expect(api).toHaveBeenCalledWith("/dependency-repository/pip/enable", expect.objectContaining({method:"POST"}));
    expect(view.get<HTMLInputElement>(".pip-secret input").element.value).toBe("one-time");
    await click("已保存，隐藏");
    expect(view.find(".pip-secret").exists()).toBe(false);
    api.mockResolvedValueOnce({ pipEnabled: true, token: "rotated" });
    await click("重置令牌");
    expect(view.get<HTMLInputElement>(".pip-secret input").element.value).toBe("rotated");
    api.mockResolvedValueOnce({ pipEnabled: false });
    await click("停用 pip 安装源");
    expect(view.find(".pip-secret").exists()).toBe(false);
    expect(view.text()).toContain("启用 pip 安装源");
    await click("检查离线发布");
    await click("返回依赖包");
    await view.get(".version-number").trigger("click");
    expect(view.text()).toContain(resource.fileName);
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
  it("显示全量恢复步骤和受影响的架构", async () => {
    const original = api.getMockImplementation()!;
    api.mockImplementation(async (path: string, init?: RequestInit) => {
      if (path.endsWith("/migrations")) return [{ id: "old", state: "PARTIAL", message: "待核对",
        result: { failed: 1, errors: [{ entry: "archive-v0/abc", fileName: "demo-1.0-cp311-cp311-linux_aarch64.whl", reason: "摘要不一致" }] } }];
      return original(path, init);
    });
    const view = render(); await flushPromises();
    expect(view.text()).toContain("从正式环境");
    expect(view.text()).toContain("全依赖包（FULL）");
    expect(view.get(".repository-job .badge").text()).toBe("ARM64");
    expect(view.text()).toContain("demo-1.0-cp311-cp311-linux_aarch64.whl");
  });

  it("submits cache conversion in the background and shows progress", async () => {
    const original = api.getMockImplementation()!;
    api.mockImplementation(async (path: string, init?: RequestInit) => {
      if (path.endsWith("/migrations")) return init?.method === "POST" ? { id: "migration", state: "RUNNING", image: "runtime:cache", message: "正在重建 Wheel" } : [];
      return original(path, init);
    });
    const view = render(); await flushPromises();
    await view.get(".repository-settings-toggle").trigger("click");
    await view.findAll("button").find(button => button.text() === "整理依赖缓存")!.trigger("click");
    await view.get("#cache-migration-form input").setValue("runtime:cache");
    await view.get("#cache-migration-form").trigger("submit"); await flushPromises();
    expect(api).toHaveBeenCalledWith("/dependency-repository/migrations", expect.objectContaining({ method: "POST", body: JSON.stringify({ image: "runtime:cache" }) }));
    expect(view.text()).toContain("正在重建 Wheel");
    expect(view.text()).toContain("缓存迁移中");
  });
});
