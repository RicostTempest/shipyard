// @vitest-environment jsdom
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { mount, flushPromises } from "@vue/test-utils";
import Databases from "./Databases.vue";
import { api } from "../api";
import { confirmAction } from "../ui";
vi.mock("../api", () => ({
  api: vi.fn(),
  json: (method: string, body: unknown) => ({
    method,
    body: JSON.stringify(body),
  }),
  errorText: (error: unknown) => String(error),
}));
vi.mock("../ui", () => ({ notify: vi.fn(), confirmAction: vi.fn() }));
vi.mock("vue-router", () => ({ useRouter: () => ({ push: vi.fn() }) }));
const connection = {
  id: "mysql",
  name: "MySQL",
  type: "MYSQL",
  host: "127.0.0.1",
  port: 3306,
  database: "app",
  username: "app",
  passwordSet: true,
  oracleMode: "SERVICE",
  sslMode: "PREFERRED",
};
const wrappers: ReturnType<typeof mount>[] = [];
beforeEach(() => {
  const target = document.createElement("div");
  target.id = "page-actions";
  document.body.append(target);
  vi.mocked(api).mockImplementation(async (path, options) => {
    if (path.endsWith("/test"))
      return { product: "MySQL", version: "8" } as never;
    return (options?.method ? connection : [connection]) as never;
  });
});
afterEach(() => {
  wrappers.splice(0).forEach((w) => w.unmount());
  document.body.replaceChildren();
  vi.clearAllMocks();
});
async function editor() {
  const wrapper = mount(Databases, {
    attachTo: document.body,
    global: {
      stubs: {
        Modal: { template: '<section role="dialog"><slot /></section>' },
        DatabaseIcon: true,
      },
    },
  });
  wrappers.push(wrapper);
  await flushPromises();
  await wrapper.get('[aria-label="编辑连接 MySQL"]').trigger("click");
  return wrapper;
}
describe("connection password controls", () => {
  it("masks by default, toggles visibility, and resets visibility on reopen", async () => {
    const w = await editor();
    const credential = w.get("#database-credential");
    expect(credential.attributes()).toMatchObject({
      type: "text",
      autocomplete: "off",
    });
    expect(credential.classes()).toContain("masked-input");
    await credential.setValue("transient-test-value");
    await w.get('[aria-label="显示密码"]').trigger("click");
    expect(credential.attributes("type")).toBe("text");
    expect(credential.classes()).not.toContain("masked-input");
    expect((credential.element as HTMLInputElement).value).toBe(
      "transient-test-value",
    );
    expect(w.get('[aria-label="隐藏密码"]').attributes("aria-pressed")).toBe(
      "true",
    );
    const cancel = w.findAll("button").find((b) => b.text() === "取消")!;
    vi.mocked(confirmAction).mockResolvedValueOnce(false);
    await cancel.trigger("click");
    expect(confirmAction).toHaveBeenCalledWith(
      "有未保存的更改",
      expect.any(String),
      "放弃更改",
      true,
      { cancelLabel: "继续编辑", warning: true },
    );
    expect((credential.element as HTMLInputElement).value).toBe("transient-test-value");
    vi.mocked(confirmAction).mockResolvedValueOnce(true);
    await cancel.trigger("click");
    expect(w.find("#database-credential").exists()).toBe(false);
    await w.get('[aria-label="编辑连接 MySQL"]').trigger("click");
    expect(w.get("#database-credential").classes()).toContain("masked-input");
    expect((w.get("#database-credential").element as HTMLInputElement).value).toBe("");
  });
  it("keeps the saved password on blank edits when save password is checked", async () => {
    const w = await editor();
    await w.get("form").trigger("submit");
    await flushPromises();
    const call = vi
      .mocked(api)
      .mock.calls.find(
        ([path, options]) =>
          path === "/databases/mysql" && options?.method === "PUT",
      )!;
    expect(JSON.parse(call[1]!.body as string)).toMatchObject({
      password: "",
      clearPassword: false,
    });
  });
  it("tests a transient password without persisting it when saving is unchecked", async () => {
    const w = await editor();
    await w.get("#database-credential").setValue("transient-test-value");
    await w.get('[type="checkbox"]').setValue(false);
    await w
      .findAll("button")
      .find((b) => b.text() === "测试连接")!
      .trigger("click");
    await flushPromises();
    const test = vi
      .mocked(api)
      .mock.calls.find(([path]) => path === "/databases/mysql/test")!;
    expect(JSON.parse(test[1]!.body as string)).toMatchObject({
      password: "transient-test-value",
      clearPassword: false,
    });
    await w.get("form").trigger("submit");
    await flushPromises();
    const save = vi
      .mocked(api)
      .mock.calls.find(
        ([path, options]) =>
          path === "/databases/mysql" && options?.method === "PUT",
      )!;
    expect(JSON.parse(save[1]!.body as string)).toMatchObject({
      password: "",
      clearPassword: true,
    });
  });
  it("tests with an empty password instead of falling back to saved credentials when unchecked", async () => {
    const w = await editor();
    await w.get('[type="checkbox"]').setValue(false);
    await w
      .findAll("button")
      .find((b) => b.text() === "测试连接")!
      .trigger("click");
    await flushPromises();
    const call = vi
      .mocked(api)
      .mock.calls.find(([path]) => path === "/databases/mysql/test")!;
    expect(JSON.parse(call[1]!.body as string)).toMatchObject({
      password: "",
      clearPassword: true,
    });
  });
});

async function testButton(w: ReturnType<typeof mount>) {
  await w
    .findAll("button")
    .find((button) => button.text() === "测试连接")!
    .trigger("click");
}

describe("connection test feedback", () => {
  it("renders a compact semantic success with a status icon and separate version text", async () => {
    const w = await editor();
    expect(w.find(".database-connection-feedback").exists()).toBe(false);
    await testButton(w);
    await flushPromises();
    const feedback = w.get(".database-connection-feedback");
    expect(feedback.classes()).toContain("is-success");
    expect(feedback.attributes("role")).toBe("status");
    expect(feedback.attributes("aria-live")).toBe("polite");
    expect(feedback.get("svg").attributes("aria-hidden")).toBe("true");
    expect(feedback.get("strong").text()).toBe("连接成功");
    expect(feedback.get("span").text()).toBe("MySQL 8");
  });
  it("shows pending feedback and disables duplicate tests until the request settles", async () => {
    const w = await editor();
    let resolve!: (value: unknown) => void;
    vi.mocked(api).mockImplementationOnce(
      () =>
        new Promise((done) => {
          resolve = done;
        }) as never,
    );
    await testButton(w);
    expect(w.get(".database-connection-feedback").classes()).toContain(
      "is-pending",
    );
    expect(w.get("[role=status] strong").text()).toBe("正在测试连接");
    expect(
      w
        .findAll("button")
        .find((button) => button.text() === "测试中…")!
        .attributes("disabled"),
    ).toBeDefined();
    resolve({ product: "PostgreSQL", version: "16.14" });
    await flushPromises();
    expect(w.get(".database-connection-feedback").classes()).toContain(
      "is-success",
    );
    expect(w.get("[role=status] span").text()).toBe("PostgreSQL 16.14");
  });
  it("renders failed tests as accessible errors without stale success content", async () => {
    const w = await editor();
    await testButton(w);
    await flushPromises();
    vi.mocked(api).mockRejectedValueOnce(
      new Error("Connection refused: " + "unreachable-host.".repeat(30)),
    );
    await testButton(w);
    await flushPromises();
    const feedback = w.get("[role=alert]");
    expect(feedback.classes()).toContain("is-error");
    expect(feedback.get("strong").text()).toBe("连接失败");
    expect(feedback.text()).toContain("Connection refused");
    expect(feedback.text()).not.toContain("连接成功");
  });
  it("clears outdated results after editing connection fields or password policy", async () => {
    const w = await editor();
    await testButton(w);
    await flushPromises();
    await w.get('[placeholder="127.0.0.1"]').setValue("192.0.2.10");
    expect(w.find(".database-connection-feedback").exists()).toBe(false);
    await testButton(w);
    await flushPromises();
    await w.get('[type="checkbox"]').setValue(false);
    expect(w.find(".database-connection-feedback").exists()).toBe(false);
  });
  it("ignores stale responses when the connection changes during a test", async () => {
    const w = await editor();
    let resolve!: (value: unknown) => void;
    vi.mocked(api).mockImplementationOnce(
      () =>
        new Promise((done) => {
          resolve = done;
        }) as never,
    );
    await testButton(w);
    await w.get('[placeholder="127.0.0.1"]').setValue("192.0.2.11");
    resolve({ product: "MySQL", version: "8" });
    await flushPromises();
    expect(w.find(".database-connection-feedback").exists()).toBe(false);
  });
  it("does not show a previous test result after reopening the editor", async () => {
    const w = await editor();
    await testButton(w);
    await flushPromises();
    await w
      .findAll("button")
      .find((button) => button.text() === "取消")!
      .trigger("click");
    await w.get('[aria-label="编辑连接 MySQL"]').trigger("click");
    expect(w.find(".database-connection-feedback").exists()).toBe(false);
  });
  it("distinguishes a save failure from a connection test failure", async () => {
    const w = await editor();
    vi.mocked(api).mockRejectedValueOnce(new Error("保存连接失败"));
    await w.get("form").trigger("submit");
    await flushPromises();
    expect(w.get("[role=alert] strong").text()).toBe("保存失败");
  });
});
