// @vitest-environment jsdom
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { reactive } from "vue";
import Files from "./Files.vue";
import { api } from "../api";
const route = vi.hoisted(() => ({ query: { path: "/srv/project" } }));
vi.mock("vue-router", () => ({
  useRoute: () => reactive(route),
  onBeforeRouteLeave: vi.fn(),
}));
vi.mock("../api", () => ({
  api: vi.fn(),
  bytes: String,
  credentials: {},
  download: vi.fn(),
  errorText: (e: Error) => e.message,
  json: (method: string) => ({ method }),
}));
vi.mock("../ui", () => ({
  notify: vi.fn(),
  confirmAction: vi.fn().mockResolvedValue(true),
}));
const wrappers: ReturnType<typeof mount>[] = [];
beforeEach(() => {
  vi.useFakeTimers();
  vi.clearAllMocks();
  route.query.path = "/srv/project";
  vi.mocked(api).mockImplementation(async (path) => {
    if (path === "/file-manager/roots")
      return [{ name: "/", path: "/", directory: true }];
    if (path.startsWith("/file-manager/entries"))
      return [
        {
          name: "service.LOG",
          path: "/srv/project/service.LOG",
          directory: false,
          size: 900000000,
          readable: true,
          editable: false,
          writable: false,
          modifiedTime: 1,
        },
      ];
    if (path.startsWith("/file-manager/tail"))
      return {
        path: "/srv/project/service.LOG",
        source: "FILE",
        content: "large log tail",
        checkedAt: 1,
        truncated: true,
      };
    throw new Error("unexpected API: " + path);
  });
});
afterEach(() => {
  wrappers.splice(0).forEach((w) => w.unmount());
  vi.useRealTimers();
});
async function open() {
  const wrapper = mount(Files, {
    global: {
      stubs: {
        Teleport: true,
        Modal: { template: "<section><slot /></section>" },
      },
    },
  });
  wrappers.push(wrapper);
  await flushPromises();
  return wrapper;
}
it("loads a deep-linked workspace immediately instead of the filesystem root", async () => {
  await open();
  expect(api).toHaveBeenCalledWith(
    "/file-manager/entries?path=%2Fsrv%2Fproject",
    {},
    "files",
  );
});
it("opens large case-insensitive log files in read-only tail preview without requesting editor content", async () => {
  const wrapper = await open();
  await wrapper.find(".file-name").trigger("click");
  await flushPromises();
  expect(wrapper.find(".live-log-output").text()).toBe("large log tail");
  expect(wrapper.find(".code-editor").exists()).toBe(false);
  expect(
    vi
      .mocked(api)
      .mock.calls.some(([path]) => path.startsWith("/file-manager/content")),
  ).toBe(false);
});

async function navigate(
  wrapper: Awaited<ReturnType<typeof open>>,
  path: string,
) {
  await wrapper.get('input[aria-label="目录路径"]').setValue(path);
  await wrapper.get(".path-form").trigger("submit");
  await flushPromises();
}
function directoryRequests() {
  return vi
    .mocked(api)
    .mock.calls.filter(([url]) => url.startsWith("/file-manager/entries?"))
    .map(([url]) => decodeURIComponent(url.split("?path=")[1]!));
}
it.each([
  ["/srv/project/releases/", ["/srv/project", "/srv", "/"]],
  ["C:\\apps\\shipyard\\logs\\", ["C:/apps/shipyard", "C:/apps", "C:/"]],
  ["\\\\server\\share\\apps\\logs", ["//server/share/apps", "//server/share"]],
  ["/ab/project", ["/ab", "/"]],
  ["/a/project", ["/a", "/"]],
])(
  "moves up exactly one level from %s and stops at its root",
  async (initial, parents) => {
    route.query.path = initial;
    const wrapper = await open();
    for (const parent of parents) {
      const button = wrapper.get('button[aria-label="返回上级目录"]');
      expect(button.attributes("disabled")).toBeUndefined();
      await button.trigger("click");
      await flushPromises();
      expect(
        wrapper.get<HTMLInputElement>('input[aria-label="目录路径"]').element
          .value,
      ).toBe(parent);
      expect(directoryRequests().at(-1)).toBe(parent);
    }
    expect(
      wrapper.get('button[aria-label="返回上级目录"]').attributes("disabled"),
    ).toBeDefined();
  },
);
it.each(["/", "C:\\", "\\\\server\\share\\"])(
  "disables up and history navigation at initial root %s",
  async (initial) => {
    route.query.path = initial;
    const wrapper = await open();
    for (const label of ["返回上级目录", "后退", "前进"]) {
      expect(
        wrapper.get(`button[aria-label="${label}"]`).attributes("disabled"),
      ).toBeDefined();
    }
    expect(directoryRequests()).toHaveLength(1);
  },
);
it("navigates backward and forward without adding duplicate history on refresh", async () => {
  const wrapper = await open();
  await navigate(wrapper, "/srv/one");
  await navigate(wrapper, "/srv/two");
  await wrapper.get('button[aria-label="后退"]').trigger("click");
  await flushPromises();
  expect(directoryRequests().at(-1)).toBe("/srv/one");
  const refresh = wrapper
    .findAll("button")
    .find((button) => button.text() === "刷新")!;
  await refresh.trigger("click");
  await flushPromises();
  expect(
    wrapper.get('button[aria-label="前进"]').attributes("disabled"),
  ).toBeUndefined();
  await wrapper.get('button[aria-label="前进"]').trigger("click");
  await flushPromises();
  expect(directoryRequests().at(-1)).toBe("/srv/two");
  expect(
    wrapper.get('button[aria-label="前进"]').attributes("disabled"),
  ).toBeDefined();
  await wrapper.get('button[aria-label="后退"]').trigger("click");
  await flushPromises();
  await navigate(wrapper, "/srv/three");
  expect(
    wrapper.get('button[aria-label="前进"]').attributes("disabled"),
  ).toBeDefined();
  await wrapper.get('button[aria-label="后退"]').trigger("click");
  await flushPromises();
  expect(directoryRequests().at(-1)).toBe("/srv/one");
});
it("records navigation via folder entries, parents and filesystem roots", async () => {
  const wrapper = await open();
  vi.mocked(api).mockResolvedValueOnce([
    {
      name: "child",
      path: "/srv/project/child",
      directory: true,
      readable: true,
    },
  ]);
  await navigate(wrapper, "/srv/project");
  await wrapper.get(".file-name").trigger("click");
  await flushPromises();
  expect(directoryRequests().at(-1)).toBe("/srv/project/child");
  await wrapper.get('button[aria-label="返回上级目录"]').trigger("click");
  await flushPromises();
  expect(directoryRequests().at(-1)).toBe("/srv/project");
  await wrapper.get(".file-roots > button").trigger("click");
  await flushPromises();
  expect(directoryRequests().at(-1)).toBe("/");
  await wrapper.get('button[aria-label="后退"]').trigger("click");
  await flushPromises();
  expect(directoryRequests().at(-1)).toBe("/srv/project");
});
it("retains the current listing and history when directory navigation fails", async () => {
  const wrapper = await open();
  await navigate(wrapper, "/srv/one");
  vi.mocked(api).mockRejectedValueOnce(new Error("目录不存在或无权访问"));
  await navigate(wrapper, "/missing");
  expect(wrapper.text()).toContain("目录不存在或无权访问");
  expect(wrapper.get(".table-footer code").text()).toBe("/srv/one");
  await wrapper.get('button[aria-label="后退"]').trigger("click");
  await flushPromises();
  expect(directoryRequests().at(-1)).toBe("/srv/project");
  vi.mocked(api).mockRejectedValueOnce(new Error("访问失败"));
  await wrapper.get('button[aria-label="前进"]').trigger("click");
  await flushPromises();
  expect(wrapper.get(".table-footer code").text()).toBe("/srv/project");
  expect(
    wrapper.get('button[aria-label="前进"]').attributes("disabled"),
  ).toBeUndefined();
  await wrapper.get('button[aria-label="前进"]').trigger("click");
  await flushPromises();
  expect(directoryRequests().at(-1)).toBe("/srv/one");
});
it("normalizes typed paths and prevents relative or empty path requests", async () => {
  const wrapper = await open();
  await navigate(wrapper, " /srv/project/../logs//./ ");
  expect(directoryRequests().at(-1)).toBe("/srv/logs");
  const count = directoryRequests().length;
  for (const path of ["", "../tmp", "logs", "C:relative", "//server"]) {
    await navigate(wrapper, path);
    expect(directoryRequests()).toHaveLength(count);
  }
  expect(wrapper.get(".table-footer code").text()).toBe("/srv/logs");
});
it("does not duplicate history when submitting the current normalized directory", async () => {
  const wrapper = await open();
  await navigate(wrapper, "/srv/project/./");
  expect(
    wrapper.get('button[aria-label="后退"]').attributes("disabled"),
  ).toBeDefined();
});
it.each(["ctrlKey", "metaKey"])(
  "selects the complete path with %s+A without bubbling the shortcut",
  async (modifier) => {
    const wrapper = await open();
    const input = wrapper.get<HTMLInputElement>('input[aria-label="目录路径"]');
    input.element.setSelectionRange(3, 3);
    const bubbled = vi.fn();
    wrapper.element.addEventListener("keydown", bubbled);
    await input.trigger("keydown", { key: "a", [modifier]: true });
    expect(input.element.selectionStart).toBe(0);
    expect(input.element.selectionEnd).toBe(input.element.value.length);
    expect(bubbled).not.toHaveBeenCalled();
  },
);
it("restores the loaded path with Escape and leaves other editing shortcuts untouched", async () => {
  const wrapper = await open();
  const input = wrapper.get<HTMLInputElement>('input[aria-label="目录路径"]');
  await input.setValue("/not/submitted");
  await input.trigger("keydown", { key: "Escape" });
  expect(input.element.value).toBe("/srv/project");
  const event = new KeyboardEvent("keydown", {
    key: "c",
    ctrlKey: true,
    cancelable: true,
  });
  input.element.dispatchEvent(event);
  expect(event.defaultPrevented).toBe(false);
  expect(directoryRequests()).toHaveLength(1);
});
it("disables all directory navigation while a request is pending", async () => {
  const wrapper = await open();
  let resolve!: (value: never[]) => void;
  vi.mocked(api).mockImplementationOnce(
    () =>
      new Promise((done) => {
        resolve = done;
      }),
  );
  await wrapper
    .get<HTMLInputElement>('input[aria-label="目录路径"]')
    .setValue("/slow");
  await wrapper.get(".path-form").trigger("submit");
  for (const button of wrapper.findAll(
    ".file-navigation button, .path-form button, .file-roots > button",
  )) {
    expect(button.attributes("disabled")).toBeDefined();
  }
  resolve([]);
  await flushPromises();
  expect(wrapper.get(".table-footer code").text()).toBe("/slow");
});
