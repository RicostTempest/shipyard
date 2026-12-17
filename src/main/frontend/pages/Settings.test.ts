// @vitest-environment jsdom
/**
 * @author xiesong
 * @date 2026-11-18
 * @description 平台自更新上传目录与完整启动命令的保存交互及空闲限制测试
 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import Settings from "./Settings.vue";
import { api, auth } from "../api";
import { confirmAction } from "../ui";
vi.mock("../api", async () => ({
  api: vi.fn(), auth: (await import("vue")).reactive({ csrfToken: "test", enabled: true, authenticated: true, username: "admin", mustChangePassword: false, centerRole: "FULL_CAPABILITY", fullCapabilities: true }),
  bytes: (size: number) => `${size} B`,
  json: (method: string, body: unknown) => ({ method, body: JSON.stringify(body) }),
  errorText: (error: unknown) => String(error),
}));
vi.mock("../ui", () => ({ notify: vi.fn(), confirmAction: vi.fn(), ui: {} }));
vi.mock("../deploymentQueue", () => ({ announceDeployment: vi.fn(), deploymentQueue: { open: false } }));
const initial = {
  artifactName: "shipyard-server.jar", uploadDirectory: "/home/ktwork/java/sources",
  startupCommand: "sh /home/ktwork/java/bin/shipyard-java-start.sh shipyard-server",
};
const wrappers: ReturnType<typeof mount>[] = [];
let busy = false;
beforeEach(() => {
  busy = false; Object.assign(auth, { enabled: true, authenticated: true, username: "admin", mustChangePassword: false, centerRole: "FULL_CAPABILITY", fullCapabilities: true }); vi.clearAllMocks();
  vi.mocked(confirmAction).mockResolvedValue(true);
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path === "/platform-update/settings") return options?.method === "PUT" ? JSON.parse(String(options.body)) : { ...initial };
    if (path === "/platform-update/workspace-migration") return [];
    if (path === "/project-settings") return { javaRoot: "/srv/java", pythonRoot: "/srv/python" };
    if (path === "/project-settings/python/base-images/environment") return { engineVersion: "29.10.0", composeVersion: "5.8.0", hostOs: "Windows 11", hostArchitecture: "amd64", dockerPlatform: "linux/arm64", pythonPlatformSupported: true, images: ["local/runtime:v2"] };
    if (path.startsWith("/project-settings/python/base-images/tasks")) return [];
    if (path.startsWith("/project-settings/python/base-images/arm-build?")) return { image: "local/runtime:v2-arm64", dockerAvailable: true, ready: false, present: false };
    if (path.startsWith("/project-settings/python/base-images?")) return { dockerAvailable: true, ready: false, present: false, message: "缺少镜像" };
    if (path.startsWith("/project-settings/python/base-images/java?")) return { image: "eclipse-temurin:8-jre", dockerAvailable: true, ready: true, present: true, message: "Java 镜像已就绪" };
    if (path === "/environment-bundles/version") return { version: "1.2.3", builtAt: "2026-11-21T08:00:00Z", jarExportable: true, dockerInstallerExportable: true };
    if (path === "/environment-bundles/tasks/latest") return null;
    if (path === "/platform-update/activity") return { startedAt: 1795235100000, lastUpdatedAt: 1795234200000, records: [] };
    if (path === "/platform-update/status") return { activeCount: busy ? 1 : 0, updateAllowed: !busy, configured: true, restarting: false, message: "发布任务处理中" };
    throw new Error(`Unexpected request: ${path}`);
  });
});
afterEach(() => { wrappers.splice(0).forEach(w => w.unmount()); });
async function open() {
  const wrapper = mount(Settings, { global: { stubs: { RouterLink: true, Teleport: true } } });
  wrappers.push(wrapper); await flushPromises(); return wrapper;
}
describe("platform update command settings", () => {
  it("keeps environment preparation available before and after unlocking", async () => {
    auth.centerRole = "RELEASE_EXECUTION";
    auth.fullCapabilities = false;
    const wrapper = await open();
    expect(wrapper.text()).toContain("平台自更新");
    expect(wrapper.text()).toContain("发布工作目录");
    const toolbar = wrapper.get(".environment-toolbar");
    const unlock = toolbar.get('button[aria-haspopup="dialog"]');
    expect(toolbar.findAll("button").map((button) => button.text())).toEqual([
      "解锁维护能力", "导入环境", "导出环境",
    ]);
    expect(wrapper.find('#center-state-form').exists()).toBe(false);
    await unlock.trigger("click");
    const dialog = wrapper.get('[role="dialog"][aria-label="解锁维护能力"]');
    const allowedApi = vi.mocked(api).getMockImplementation()!;
    vi.mocked(api).mockImplementation(async (path, options) => {
      if (path !== "/auth/center-unlock" && path !== "/auth/center-lock") return allowedApi(path, options);
      if (JSON.parse(String(options?.body)).key !== "center-key") throw new Error("维护密钥错误");
      return { fullCapabilities: path === "/auth/center-unlock" };
    });
    await dialog.get('input[type="password"]').setValue("wrong");
    await dialog.get("form").trigger("submit");
    await flushPromises();
    expect(wrapper.text()).toContain("维护密钥错误");
    expect(wrapper.text()).toContain("平台自更新");
    await dialog.get('input[type="password"]').setValue("discard-me");
    await dialog.get('button[type="button"]').trigger("click");
    expect(wrapper.find('#center-state-form').exists()).toBe(false);
    await unlock.trigger("click");
    const reopened = wrapper.get('#center-state-form');
    expect(reopened.get<HTMLInputElement>('input[type="password"]').element.value).toBe("");
    expect(reopened.text()).not.toContain("维护密钥错误");
    await reopened.get('input[type="password"]').setValue("center-key");
    await reopened.trigger("submit");
    await flushPromises();
    expect(wrapper.text()).toContain("平台自更新");
    expect(wrapper.find('#center-state-form').exists()).toBe(false);
    const lock = toolbar.get('button[aria-haspopup="dialog"]');
    expect(lock.text()).toBe("锁定维护能力");
    await lock.trigger("click");
    const lockForm = wrapper.get('#center-state-form');
    await lockForm.get('input[type="password"]').setValue("center-key");
    await lockForm.trigger("submit");
    await flushPromises();
    expect(toolbar.get('button[aria-haspopup="dialog"]').text()).toBe("解锁维护能力");
  });
  it("shows the Docker, image, directory and platform update sections in preparation order", async () => {
    const wrapper = await open();
    expect(wrapper.findAll(".settings-layout > section h2").map((heading) => heading.text())).toEqual([
      "平台自更新", "Docker 与 Compose", "Java 基础镜像", "Python 基础镜像", "发布工作目录",
    ]);
    expect(wrapper.text()).toContain("29.10.0");
    expect(wrapper.text()).toContain("Windows 11 · X86_64 (amd64)");
    expect(wrapper.text()).toContain("linux/arm64");
    expect(wrapper.text()).toContain("1.2.3");
    expect(wrapper.text()).toContain("构建时间");
    expect(wrapper.find(".settings-update-panel").text()).toContain("上次更新时间");
    expect(wrapper.get(".platform-build time").attributes("datetime")).toBe(new Date(1795234200000).toISOString());
    expect(wrapper.find(".environment-exchange-actions").text()).toContain("导出环境");
    for (const label of ["提取安装脚本", "导入 Java 镜像", "导入 Python 镜像", "导入 ARM64 镜像", "导入工作目录"]) {
      expect(wrapper.findAll("button").some((button) => button.text() === label && button.isVisible())).toBe(true);
    }
    expect(wrapper.find("#java-base-image-transfer").isVisible()).toBe(false);
    expect(wrapper.find("#python-base-image-transfer").isVisible()).toBe(false);
    expect(wrapper.find('input[value="local/runtime:v2"]').exists()).toBe(true);
  });
  it("presents migration and requires the full source path before deletion", async () => {
    const implementation = vi.mocked(api).getMockImplementation()!;
    vi.mocked(api).mockImplementation(async (path, options) => {
      if (path === "/platform-update/workspace-migration") return [{ id: "fixture", runtime: "JAVA", source: "/srv/old-java", target: "/srv/java", state: "SUCCESS", message: "迁移成功", createdAt: 1 }];
      if (path === "/platform-update/workspace-migration/cleanup") return {};
      return implementation(path, options);
    });
    const wrapper = await open();
    const button = (label: string) => wrapper.findAll("button").find(item => item.text() === label)!;
    await button("迁移工作目录").trigger("click");
    expect(wrapper.get('[role="dialog"][aria-label="迁移发布工作目录"]').text()).toContain("目标目录");
    await button("取消").trigger("click");
    await button("删除源目录").trigger("click");
    const dialog = wrapper.get('[role="dialog"][aria-label="删除迁移源目录"]');
    expect(button("永久删除").attributes("disabled")).toBeDefined();
    await dialog.get("input").setValue("/srv/old-java");
    expect(button("永久删除").attributes("disabled")).toBeUndefined();
    await button("永久删除").trigger("click");
    await flushPromises();
    expect(vi.mocked(api)).toHaveBeenCalledWith("/platform-update/workspace-migration/cleanup", expect.objectContaining({ method: "POST", body: JSON.stringify({ id: "fixture", source: "/srv/old-java" }) }));
  });
  it("opens the import flow inside the selected card", async () => {
    const wrapper = await open();
    const findButton = (label: string) => wrapper.findAll("button").find((button) => button.text() === label)!;
    await findButton("导入 Java 镜像").trigger("click");
    expect(wrapper.get("#java-base-image-transfer").isVisible()).toBe(true);
    expect(wrapper.get("#python-base-image-transfer").isVisible()).toBe(false);
    await findButton("导入 ARM64 镜像").trigger("click");
    expect(wrapper.get("#python-base-image-transfer").text()).toContain("导入 ARM64 Python 基础镜像");
    await findButton("导入工作目录").trigger("click");
    expect(wrapper.get('[role="dialog"]').attributes("aria-label")).toBe("导入发布工作目录");
  });
  it("routes pasted archives to the most recently opened image importer", async () => {
    const wrapper = await open();
    const findButton = (label: string) => wrapper.findAll("button").find((button) => button.text() === label)!;
    const paste = (target: EventTarget, files: File[]) => {
      const event = new Event("paste", { bubbles: true, cancelable: true });
      Object.defineProperty(event, "clipboardData", { value: { files } });
      target.dispatchEvent(event);
      return event;
    };
    const archive = new File(["archive"], "fixture.tar.gz");
    await findButton("导入 Java 镜像").trigger("click");
    await findButton("导入 ARM64 镜像").trigger("click");
    expect(paste(window, [archive]).defaultPrevented).toBe(true);
    await flushPromises();
    expect(wrapper.get("#python-base-image-transfer").text()).toContain("fixture.tar.gz");
    expect(wrapper.get("#java-base-image-transfer").text()).not.toContain("fixture.tar.gz");
    await findButton("导入 ARM64 镜像").trigger("click");
    expect(paste(window, [archive]).defaultPrevented).toBe(true);
    await flushPromises();
    expect(wrapper.get("#java-base-image-transfer").text()).toContain("fixture.tar.gz");
    expect(paste(window, [archive, archive]).defaultPrevented).toBe(true);
    await flushPromises();
    expect(wrapper.get("#java-base-image-transfer").text()).toContain("每次只能导入一个镜像归档");
  });
  it("labels upload directory and complete startup command without script-path semantics", async () => {
    const wrapper = await open();
    expect(wrapper.text()).toContain("上传目录");
    expect(wrapper.text()).toContain("启动命令");
    expect(wrapper.text()).not.toContain("启动脚本路径");
    expect(wrapper.findAll<HTMLInputElement>(".settings-update-panel input")[2].element.value).toBe(initial.startupCommand);
    expect(wrapper.find(".platform-update-dropzone").attributes("disabled")).toBeUndefined();
  });
  it("folds the JAR drop area behind the upload button next to the release status", async () => {
    const wrapper = await open();
    const trigger = wrapper.get('button[aria-controls="platform-update-upload-panel"]');
    const panel = wrapper.get<HTMLDivElement>("#platform-update-upload-panel");
    expect(wrapper.get(".settings-upload-actions").text()).toContain("发布空闲");
    expect(trigger.attributes("aria-expanded")).toBe("false");
    expect(panel.element.style.display).toBe("none");
    await trigger.trigger("click");
    expect(trigger.attributes("aria-expanded")).toBe("true");
    expect(panel.element.style.display).not.toBe("none");
    await trigger.trigger("click");
    expect(panel.element.style.display).toBe("none");
  });
  it("preserves arguments and quoted paths on save; requires save before upload", async () => {
    const wrapper = await open();
    const command = 'sh "/home/deploy tools/shipyard-java-start.sh" shipyard-server --profile=prod';
    await wrapper.findAll<HTMLInputElement>(".settings-update-panel input")[2].setValue(command);
    expect(wrapper.find(".platform-update-dropzone").attributes("disabled")).toBeDefined();
    await wrapper.find(".settings-update-panel form").trigger("submit"); await flushPromises();
    const request = vi.mocked(api).mock.calls.find(([path, options]) => path === "/platform-update/settings" && options?.method === "PUT");
    expect(JSON.parse(String(request?.[1]?.body))).toEqual({ ...initial, startupCommand: command });
    expect(wrapper.findAll<HTMLInputElement>(".settings-update-panel input")[2].element.value).toBe(command);
    expect(wrapper.find(".platform-update-dropzone").attributes("disabled")).toBeUndefined();
  });
  it("blocks saving and uploading while deployments are active", async () => {
    busy = true; const wrapper = await open();
    expect(wrapper.find(".settings-update-panel form button").attributes("disabled")).toBeDefined();
    expect(wrapper.find(".platform-update-dropzone").attributes("disabled")).toBeDefined();
  });
});

it("hides platform updates and avoids privileged requests for non-admin", async () => {
  auth.username = "viewer";
  const wrapper = mount(Settings, { global: { stubs: { RouterLink: true } } }); wrappers.push(wrapper);
  await flushPromises();
  expect(wrapper.find(".settings-update-panel").exists()).toBe(false);
  expect(wrapper.text()).toContain("仅限 admin");
  expect(vi.mocked(api).mock.calls.some(([path]) => path.startsWith("/platform-update/"))).toBe(false);
});
