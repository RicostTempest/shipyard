// @vitest-environment jsdom
/**
 * @author xiesong
 * @date 2026-11-17
 * @description 验证统一登录后的工作台挂载顺序及头部操作区回归
 */
import { afterEach, describe, expect, it, vi } from "vitest";
import { defineComponent, nextTick, ref } from "vue";
import { mount, flushPromises } from "@vue/test-utils";
import { useRoute } from "vue-router";
import App from "./App.vue";
import { auth, refreshSession } from "./api";
import { ui } from "./ui";
const routerReplace = vi.hoisted(() => vi.fn());
vi.mock("vue-router", async () => {
  const { reactive } = await import("vue");
  const route = reactive({ path: "/", matched: [{ path: "/" }], meta: { title: "概览" } });
  return { useRoute: () => route, useRouter: () => ({ push: vi.fn(), replace: routerReplace }) };
});
describe("Authenticated shell mount order", () => {
  afterEach(() => {
    ui.toast = "";
    ui.error = false;
    vi.unstubAllGlobals();
    localStorage.clear();
    Object.assign(auth, {
      ready: false,
      authenticated: false,
      mustChangePassword: false,
      csrfToken: "",
      fullCapabilities: false,
    });
    Object.assign(useRoute(), { path: "/", matched: [{ path: "/" }], meta: { title: "概览" } });
    routerReplace.mockClear();
    document.body.replaceChildren();
  });
  it("keeps the full navigation and deep links available on an execution center", async () => {
    Object.assign(auth, { ready: true, authenticated: true, fullCapabilities: false });
    const route = useRoute();
    Object.assign(route, { matched: [] });
    const wrapper = mount(App, { global: { stubs: { DeploymentQueue: true, RouterLink: { template: "<a><slot /></a>" }, RouterView: true } } });
    await nextTick();
    expect(routerReplace).not.toHaveBeenCalled();
    Object.assign(route, { path: "/settings", matched: [{ path: "/settings" }] });
    await nextTick();
    expect(routerReplace).not.toHaveBeenCalled();
    Object.assign(route, { path: "/users", matched: [{ path: "/users" }] });
    await nextTick();
    expect(routerReplace).not.toHaveBeenCalled();
    expect(wrapper.get('nav[aria-label="主导航"]').text()).toContain("用户管理");
    expect(wrapper.get('nav[aria-label="主导航"]').text()).toContain("文件管理");
    expect(wrapper.get('nav[aria-label="主导航"]').text()).toContain("依赖仓库");
    wrapper.unmount();
  });
  it("mounts routed header actions only after their teleport target exists", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn().mockResolvedValue({
        ok: true,
        status: 200,
        json: async () => ({
          code: 0,
          data: {
            enabled: true,
            authenticated: true,
            mustChangePassword: false,
            fullCapabilities: true,
          },
        }),
      }),
    );
    const value = ref("initial");
    const routed = defineComponent({
      setup() {
        return { value };
      },
      template:
        '<Teleport to="#page-actions"><button>{{ value }}</button></Teleport><p>page</p>',
    });
    const wrapper = mount(App, {
      attachTo: document.body,
      global: {
        stubs: {
          DeploymentQueue: true,
          RouterLink: { template: "<a><slot /></a>" },
          RouterView: routed,
        },
      },
    });
    await flushPromises();
    await nextTick();
    await nextTick();
    expect(auth.authenticated).toBe(true);
    expect(wrapper.find(".page-heading h1").exists()).toBe(false);
    expect(wrapper.find(".page-heading p").exists()).toBe(false);
    expect(wrapper.get("h1.page-title-sr-only").text()).toBe("概览");
    expect(document.querySelector("#page-actions button")?.textContent).toBe(
      "initial",
    );
    value.value = "live metrics";
    await nextTick();
    expect(document.querySelector("#page-actions button")?.textContent).toBe(
      "live metrics",
    );
    auth.authenticated = false;
    await nextTick();
    expect(document.querySelector("#page-actions")).toBeNull();
    await refreshSession();
    await nextTick();
    await nextTick();
    expect(document.querySelector("#page-actions button")?.textContent).toBe(
      "live metrics",
    );
    wrapper.unmount();
  });
  it("collapses each real navigation group and remembers its state", async () => {
    vi.stubGlobal(
      "fetch",
      vi.fn().mockResolvedValue({
        ok: true,
        status: 200,
        json: async () => ({
          code: 0,
          data: {
            enabled: true,
            authenticated: true,
            mustChangePassword: false,
            fullCapabilities: true,
          },
        }),
      }),
    );
    const options = {
      global: {
        stubs: {
          DeploymentQueue: true,
          RouterLink: { template: "<a><slot /></a>" },
          RouterView: true,
        },
      },
    };
    const wrapper = mount(App, options);
    await flushPromises();
    const groups = wrapper.findAll(".nav-group-toggle");
    expect(groups.map((button) => button.text())).toEqual([
      "发布",
      "制品",
      "数据库",
      "操作系统",
      "设置",
    ]);
    expect(
      wrapper.find('[aria-controls="navigation-publish"] svg').classes(),
    ).toContain("lucide-rocket");
    expect(wrapper.find("#navigation-publish svg").classes()).toContain(
      "lucide-boxes",
    );
    expect(
      wrapper.find('[aria-controls="navigation-database"] svg').classes(),
    ).toContain("lucide-database");
    expect(wrapper.find("#navigation-database svg").classes()).toContain(
      "lucide-plug",
    );
    expect(wrapper.find("#navigation-publish").text()).toContain("发布记录");
    expect(wrapper.find("#navigation-database").text()).toContain("连接器");
    for (const button of groups) {
      expect(button.attributes("aria-expanded")).toBe("true");
      await button.trigger("click");
      expect(button.attributes("aria-expanded")).toBe("false");
      expect(
        wrapper.find(`#${button.attributes("aria-controls")}`).classes(),
      ).toContain("is-closed");
    }
    expect(
      JSON.parse(localStorage.getItem("shipyard.sidebar")!).groups,
    ).toEqual({
      publish: false,
      artifacts: false,
      database: false,
      system: false,
      settings: false,
    });
    wrapper.unmount();
    const restored = mount(App, options);
    await flushPromises();
    expect(
      restored
        .findAll(".nav-group-toggle")
        .every((button) => button.attributes("aria-expanded") === "false"),
    ).toBe(true);
    await restored.find(".collapse-button").trigger("click");
    expect(restored.find(".app-shell").classes()).toContain("is-collapsed");
    expect(
      JSON.parse(localStorage.getItem("shipyard.sidebar")!).collapsed,
    ).toBe(true);
    restored.unmount();
  });
  it("announces global failures as alerts and keeps the toast dismissible", async () => {
    Object.assign(auth, {
      ready: true,
      authenticated: true,
      mustChangePassword: false,
      fullCapabilities: true,
    });
    const wrapper = mount(App, {
      global: {
        stubs: {
          DeploymentQueue: true,
          LoginGate: true,
          RouterLink: true,
          RouterView: true,
        },
      },
    });
    ui.toast = "数据库连接失败";
    ui.error = true;
    await nextTick();
    expect(wrapper.get(".toast").attributes("role")).toBe("alert");
    expect(wrapper.get(".toast").attributes("aria-live")).toBe("assertive");
    ui.error = false;
    ui.toast = "配置已保存";
    await nextTick();
    expect(wrapper.get(".toast").attributes("role")).toBe("status");
    expect(wrapper.get(".toast").attributes("aria-live")).toBe("polite");
    await wrapper.get('[aria-label="关闭提示"]').trigger("click");
    expect(ui.toast).toBe("");
    wrapper.unmount();
  });
});
