// @vitest-environment jsdom
/**
 * @author xiesong
 * @date 2026-11-19
 * @description 验证命令预览随着项目参数及资源包变化更新并支持安全复制。
 */
import { mount } from "@vue/test-utils";
import { afterEach, expect, test, vi } from "vitest";
import ProjectCommand from "./components/ProjectCommand.vue";
const profile = {
  runtime: "PYTHON",
  script: "shipyard-python-start.sh",
  parameters: [
    {
      name: "SERVER_PORT",
      label: "端口",
      defaultValue: "18120",
      value: null,
      secret: false,
      required: true,
    },
  ],
};
const roots = { pythonRoot: "/ktwork/python", javaRoot: "/ktwork/java" };
const artifact = (id: number, name: string) => ({
  id,
  name,
  size: 1,
  configId: 7,
  uploadTimeText: "",
  status: "SUCCESS",
});
afterEach(() => vi.unstubAllGlobals());
test("updates immediately when a parameter changes, without saving or leaking secrets", async () => {
  const wrapper = mount(ProjectCommand, {
    props: {
      profile,
      code: "omni-knowledge",
      roots,
      artifacts: [artifact(1, "omni.tar")],
    },
  });
  expect(wrapper.get("textarea").element.value).toContain(
    "SERVER_PORT='18120'",
  );
  await wrapper.setProps({
    profile: {
      ...profile,
      parameters: [{ ...profile.parameters[0], value: "18121" }],
    },
  });
  expect(wrapper.get("textarea").element.value).toContain(
    "SERVER_PORT='18121'",
  );
  expect(wrapper.get("textarea").attributes("readonly")).toBeDefined();
  wrapper.unmount();
});
test("selects latest compatible artifact and lets the user select an exact older package", async () => {
  const wrapper = mount(ProjectCommand, {
    props: {
      profile,
      code: "omni-knowledge",
      roots,
      artifacts: [
        artifact(1, "old.tar"),
        artifact(9, "other.jar"),
        artifact(2, "new.tar"),
      ],
    },
  });
  expect(wrapper.get("textarea").element.value).toContain("/sources/new.tar");
  expect(wrapper.findAll("option")).toHaveLength(2);
  await wrapper.get("select").setValue("/ktwork/python/sources/old.tar");
  expect(wrapper.get("textarea").element.value).toContain("/sources/old.tar");
  wrapper.unmount();
});
test("requires an explicit existing package path when there are no uploads", async () => {
  const wrapper = mount(ProjectCommand, {
    props: { profile, code: "omni-knowledge", roots, artifacts: [] },
  });
  expect(wrapper.find("textarea").exists()).toBe(false);
  expect(wrapper.get("button").attributes("disabled")).toBeDefined();
  await wrapper.get("input").setValue("/ktwork/python/sources/manual.tar");
  expect(wrapper.get("textarea").element.value).toContain("manual.tar");
  wrapper.unmount();
});
test("copies the rendered command and clears copied state after edits", async () => {
  const writeText = vi.fn().mockResolvedValue(undefined);
  vi.stubGlobal("navigator", { clipboard: { writeText } });
  const wrapper = mount(ProjectCommand, {
    props: {
      profile,
      code: "omni-knowledge",
      roots,
      artifacts: [artifact(1, "omni.tar")],
    },
  });
  await wrapper.get("button").trigger("click");
  expect(writeText).toHaveBeenCalledWith(wrapper.get("textarea").element.value);
  await wrapper.get("input").setValue("/ktwork/python/sources/other.tar");
  expect(wrapper.get("button").text()).toContain("复制命令");
  wrapper.unmount();
});
test("reports a clipboard fallback failure instead of a false success", async () => {
  vi.stubGlobal("navigator", {});
  const wrapper = mount(ProjectCommand, {
    props: {
      profile,
      code: "omni-knowledge",
      roots,
      artifacts: [artifact(1, "omni.tar")],
    },
  });
  await wrapper.get("button").trigger("click");
  expect(wrapper.text()).toContain("Ctrl+C");
  expect(wrapper.get("button").text()).not.toContain("已复制");
  wrapper.unmount();
});
