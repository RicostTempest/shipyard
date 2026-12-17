// @vitest-environment jsdom
import { describe, it, expect } from "vitest";
import { mount } from "@vue/test-utils";
import Modal from "./components/Modal.vue";
describe("Accessible confirmation dialog", () => {
  it("declares modal semantics and closes on Escape", async () => {
    const wrapper = mount(Modal, {
      props: { title: "测试对话框" },
      slots: { default: "真实内容" },
      attachTo: document.body,
    });
    expect(
      document.querySelector('[role="dialog"]')?.getAttribute("aria-modal"),
    ).toBe("true");
    expect(
      document.querySelector('[role="dialog"]')?.getAttribute("aria-label"),
    ).toBe("测试对话框");
    document.dispatchEvent(new KeyboardEvent("keydown", { key: "Escape" }));
    expect(wrapper.emitted("close")).toHaveLength(1);
    wrapper.unmount();
  });
  it("provides an explicit accessible close control", async () => {
    const wrapper = mount(Modal, {
      props: { title: "编辑文件" },
      attachTo: document.body,
    });
    (
      document.querySelector('[aria-label="关闭对话框"]') as HTMLButtonElement
    ).click();
    expect(wrapper.emitted("close")).toHaveLength(1);
    wrapper.unmount();
  });
});
