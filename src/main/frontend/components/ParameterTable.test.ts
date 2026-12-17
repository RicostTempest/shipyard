// @vitest-environment jsdom
import { mount } from "@vue/test-utils";
import { reactive } from "vue";
import { describe, expect, it } from "vitest";
import ParameterTable from "./ParameterTable.vue";
const makeParameters = () => [
  {
    name: "SERVER_PORT",
    label: "服务端口",
    defaultValue: "8080",
    value: null as string | null,
    secret: false,
    required: true,
  },
  {
    name: "NACOS_AUTH_PWD",
    label: "认证密码",
    defaultValue: "",
    value: null as string | null,
    secret: true,
    required: false,
  },
];
describe("compact startup parameter table", () => {
  it("renders one row per parameter with protected secret fields", async () => {
    const parameters = reactive(makeParameters());
    const wrapper = mount(ParameterTable, { props: { parameters } });
    expect(wrapper.findAll("tbody tr")).toHaveLength(2);
    expect(wrapper.get("tbody tr").findAll("th, td")[1].classes()).toContain(
      "parameter-project-cell",
    );
    expect(wrapper.findAll("col")[1].classes()).toContain(
      "parameter-value-col",
    );
    expect(wrapper.findAll("thead th").map((th) => th.text())).toEqual([
      "参数名",
      "服务值 优先使用",
      "显示名称",
      "默认值",
      "敏感",
      "必填",
      "操作",
    ]);
    for (const label of ["NACOS_AUTH_PWD服务值", "NACOS_AUTH_PWD默认值"]) {
      const field = wrapper.get(`[aria-label="${label}"]`);
      expect(field.attributes()).toMatchObject({
        type: "text",
        autocomplete: "off",
      });
      expect(field.classes()).toContain("masked-input");
    }
    await wrapper
      .get('[aria-label="NACOS_AUTH_PWD服务值"]')
      .setValue("secret value");
    expect(parameters[1].value).toBe("secret value");
    await wrapper.get('[aria-label^="NACOS_AUTH_PWD敏感值"]').setValue(false);
    expect(
      wrapper.get('[aria-label="NACOS_AUTH_PWD服务值"]').classes(),
    ).not.toContain("masked-input");
    await wrapper.get('[aria-label="SERVER_PORT服务值"]').setValue("9090");
    expect(parameters[0].value).toBe("9090");
    await wrapper.get('[aria-label="SERVER_PORT服务值"]').setValue("");
    expect(parameters[0].value).toBeNull();
    await wrapper.get('[aria-label="SERVER_PORT必填"]').setValue(false);
    expect(parameters[0].required).toBe(false);
  });
  it("synchronizes the visible horizontal slider with table scrolling", async () => {
    const wrapper = mount(ParameterTable, {
      props: { parameters: makeParameters() },
    });
    const region = wrapper.get(".parameter-table-scroll");
    Object.defineProperty(region.element, "scrollWidth", { value: 1200 });
    Object.defineProperty(region.element, "clientWidth", { value: 700 });
    const slider = wrapper.get('[aria-label="横向滚动参数表"]');
    await slider.setValue("50");
    expect(region.element.scrollLeft).toBe(250);
    region.element.scrollLeft = 500;
    await region.trigger("scroll");
    expect((slider.element as HTMLInputElement).value).toBe("100");
  });
  it("searches names and labels only and removes the original index", async () => {
    const parameters = makeParameters();
    parameters[0].value = "do-not-search-secret-values";
    const wrapper = mount(ParameterTable, { props: { parameters } });
    await wrapper.get('[aria-label="搜索启动参数"]').setValue("认证");
    expect(wrapper.findAll("tbody tr")).toHaveLength(1);
    await wrapper.get('[aria-label="移除 NACOS_AUTH_PWD"]').trigger("click");
    expect(wrapper.emitted("remove")).toEqual([[1]]);
    await wrapper
      .get('[aria-label="搜索启动参数"]')
      .setValue("do-not-search-secret-values");
    expect(wrapper.text()).toContain("没有匹配的参数");
    await wrapper.get('[aria-label="搜索启动参数"]').setValue("missing");
    await wrapper
      .findAll("button")
      .find((b) => b.text().includes("添加参数"))!
      .trigger("click");
    expect(wrapper.emitted("add")).toHaveLength(1);
    expect(wrapper.findAll("tbody tr")).toHaveLength(2);
    await wrapper
      .findAll("button")
      .find((b) => b.text().includes("Nacos"))!
      .trigger("click");
    expect(wrapper.emitted("nacos")).toHaveLength(1);
  });
  it("opens either import source without a local file input", async () => {
    const wrapper = mount(ParameterTable, { props: { parameters: makeParameters() } });
    expect(wrapper.find('input[type="file"]').exists()).toBe(false);
    const actions = wrapper.get(".parameter-toolbar-actions").findAll("button");
    await actions.find(button => button.text() === "选择服务器文件")!.trigger("click");
    await actions.find(button => button.text() === "粘贴参数文本")!.trigger("click");
    expect(wrapper.emitted("importEnv")).toEqual([["file"], ["text"]]);
  });
});
