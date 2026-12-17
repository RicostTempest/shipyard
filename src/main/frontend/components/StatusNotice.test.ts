// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from "vitest";
import { mount } from "@vue/test-utils";
import { readFileSync, readdirSync } from "node:fs";
import { resolve } from "node:path";
import StatusNotice from "./StatusNotice.vue";
const wrappers: ReturnType<typeof mount>[] = [];
afterEach(() => wrappers.splice(0).forEach((wrapper) => wrapper.unmount()));
function notice(options: Parameters<typeof mount>[1] = {}) {
  const wrapper = mount(StatusNotice, options);
  wrappers.push(wrapper);
  return wrapper;
}
describe("shared feedback presentation", () => {
  it.each([
    ["success", "status", "polite", "lucide-circle-check"],
    ["error", "alert", "assertive", "lucide-circle-alert"],
    ["warning", "status", "polite", "lucide-triangle-alert"],
    ["info", "status", "off", "lucide-info"],
    ["pending", "status", "polite", "lucide-loader-circle"],
  ] as const)(
    "provides consistent %s semantics and icons",
    (variant, role, live, icon) => {
      const wrapper = notice({ props: { variant, message: "测试提示" } });
      expect(wrapper.classes()).toContain(variant);
      expect(wrapper.attributes("role")).toBe(role);
      expect(wrapper.attributes("aria-live")).toBe(live);
      expect(wrapper.attributes("aria-atomic")).toBe("true");
      expect(wrapper.get("svg").classes()).toContain(icon);
      expect(wrapper.get("svg").attributes("aria-hidden")).toBe("true");
      expect(wrapper.get(".status-notice-message span").text()).toBe(
        "测试提示",
      );
    },
  );
  it("keeps titles, multiline messages, and SQL details in separate text regions", () => {
    const wrapper = notice({
      props: { variant: "error", title: "执行失败", message: "第一行\n第二行" },
      slots: { detail: "SQLState: 42000 · Code: 1064" },
    });
    expect(wrapper.get("strong").text()).toBe("执行失败");
    expect(wrapper.get(".status-notice-message span").text()).toBe(
      "第一行\n第二行",
    );
    expect(wrapper.get(".status-notice-detail").text()).toContain(
      "SQLState: 42000",
    );
  });
  it("preserves retry interaction in a dedicated action slot", async () => {
    const retry = vi.fn();
    const wrapper = notice({
      props: { variant: "error" },
      slots: {
        default: "无法读取连接",
        actions: '<button type="button">重试</button>',
      },
    });
    wrapper.get("button").element.addEventListener("click", retry);
    await wrapper.get(".status-notice-actions button").trigger("click");
    expect(retry).toHaveBeenCalledOnce();
    expect(wrapper.get(".status-notice-message").text()).not.toContain("重试");
  });
  it("escapes API messages instead of interpreting HTML", () => {
    const wrapper = notice({
      props: { message: '<img src=x onerror="alert(1)">' },
    });
    expect(wrapper.find("img").exists()).toBe(false);
    expect(wrapper.text()).toContain("<img");
    expect(wrapper.find(".status-notice-actions").exists()).toBe(false);
    expect(wrapper.find("strong").exists()).toBe(false);
  });
  it("updates visual and accessible states when a request changes from pending to error", async () => {
    const wrapper = notice({
      props: { variant: "pending", message: "测试中" },
    });
    await wrapper.setProps({ variant: "error", message: "连接失败" });
    expect(wrapper.attributes("role")).toBe("alert");
    expect(wrapper.find(".spinning").exists()).toBe(false);
    expect(wrapper.get("svg").classes()).toContain("lucide-circle-alert");
  });
  it("routes every maintained console inline notice through the shared component", () => {
    const root = resolve(".");
    const files = [
      resolve(root, "App.vue"),
      ...["pages", "components"].flatMap((dir) =>
        readdirSync(resolve(root, dir))
          .filter(
            (file) => file.endsWith(".vue") && file !== "StatusNotice.vue",
          )
          .map((file) => resolve(root, dir, file)),
      ),
    ];
    for (const file of files) {
      const content = readFileSync(file, "utf8");
      expect(content, file).not.toMatch(
        /class="(?:alert\s+(?:success|error|warning|info)|queue-error)"/,
      );
      if (content.includes("<StatusNotice"))
        expect(content, file).toContain("import StatusNotice");
    }
  });
});
