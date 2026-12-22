// @vitest-environment jsdom
import { afterEach, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import DockerImages from "./DockerImages.vue";

const { api, notify, auth } = vi.hoisted(() => ({
  api: vi.fn(), notify: vi.fn(), auth: { fullCapabilities: true },
}));
vi.mock("../api", () => ({
  api, auth, bytes: (n: number) => String(n), json: (method: string, data: unknown) => ({ method, body: JSON.stringify(data) }),
  errorText: (e: Error) => e.message,
}));
vi.mock("../ui", () => ({ notify, confirmAction: vi.fn().mockResolvedValue(true) }));

const id = "sha256:" + "a".repeat(64);
const reference = "registry:5000/team/sandbox:1.0.0";
const sha256 = "b".repeat(64);
async function render(full = true) {
  auth.fullCapabilities = full;
  api.mockResolvedValueOnce([
    { reference, id, repository: "registry:5000/team/sandbox", tag: "1.0.0" },
    { reference: id, id, repository: "<none>", tag: "<none>" },
  ]).mockResolvedValueOnce([]);
  const view = mount(DockerImages, { global: { stubs: { RouterLink: true } } });
  await flushPromises();
  return view;
}
afterEach(() => { vi.restoreAllMocks(); api.mockReset(); notify.mockReset(); });

it("exports the exact tagged image through the verified archive download", async () => {
  const view = await render();
  const links: string[] = [];
  vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(function (this: HTMLAnchorElement) {
    links.push(this.pathname);
  });
  const buttons = view.findAll('[aria-label^="导出镜像"]');
  expect(buttons).toHaveLength(1);
  let finish!: (data: unknown) => void;
  api.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
  await buttons[0].trigger("click");
  expect(buttons[0].attributes("disabled")).toBeDefined();
  expect(api).toHaveBeenLastCalledWith("/docker-images/artifacts", expect.objectContaining({
    method: "POST", body: JSON.stringify({ reference, id }),
  }));
  finish({ sha256 });
  await flushPromises();
  expect(links).toEqual([`/api/v2/docker-images/artifacts/${sha256}/download`]);
  expect(buttons[0].attributes("disabled")).toBeUndefined();
  api.mockResolvedValueOnce({ sha256 });
  await view.get('[aria-label^="保存归档"]').trigger("click");
  await flushPromises();
  expect(links).toHaveLength(1);
  view.unmount();
});

it("keeps failed or invalid exports from starting downloads", async () => {
  const view = await render();
  const click = vi.spyOn(HTMLAnchorElement.prototype, "click").mockImplementation(() => {});
  api.mockRejectedValueOnce(new Error("镜像已变化")).mockResolvedValueOnce({ sha256: "../invalid" });
  for (const message of ["镜像已变化", "镜像归档摘要无效，请重新导出"]) {
    await view.get('[aria-label^="导出镜像"]').trigger("click");
    await flushPromises();
    expect(notify).toHaveBeenLastCalledWith(message, true);
    expect(click).not.toHaveBeenCalled();
  }
  view.unmount();
});

it("restores an archive by digest and returns to Docker images", async () => {
  const view = await render();
  api.mockResolvedValueOnce([{ reference, platform: "linux/arm64", imageId: id, sha256, size: 1024, savedAt: 1, qemuHost: "amd64" }]);
  await view.get("#image-archives").trigger("click"); await flushPromises();
  expect(view.text()).toContain("内置 QEMU");
  await view.get('[aria-label="镜像归档列表"] tbody button').trigger("click"); await flushPromises();
  expect(api).toHaveBeenCalledWith("/docker-images/artifacts/restore", expect.objectContaining({ method: "POST", body: JSON.stringify({sha256}) }));
  api.mockResolvedValueOnce([]).mockResolvedValueOnce([]);
  await view.findAll("button").find(button => button.text() === "返回服务器镜像")!.trigger("click");
  await flushPromises();
  expect(view.find('[aria-label="镜像归档列表"]').exists()).toBe(false);
  view.unmount();
});

it("hides exports on locked centers", async () => {
  const view = await render(false);
  expect(view.find('[aria-label^="导出镜像"]').exists()).toBe(false);
  view.unmount();
});
