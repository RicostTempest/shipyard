// @vitest-environment jsdom
/** @author xiesong @date 2026-11-18 @description 验证数据源类型图标、Schema 搜索键盘交互及独立 SQL Tab 状态 */
import { afterEach, describe, it, expect, vi } from "vitest";
import { mount } from "@vue/test-utils";
import DatabasePicker from "./components/DatabasePicker.vue";
import DatabaseIcon from "./components/DatabaseIcon.vue";
import {
  sqlTabs,
  addSqlTab,
  rememberSqlJobs,
  clearSqlSession,
} from "./databaseTabs";
afterEach(() => {
  sqlTabs.splice(0);
  sessionStorage.clear();
  vi.restoreAllMocks();
});
describe("database type icons and context picker", () => {
  it.each([
    ["MYSQL", "mysql"],
    ["POSTGRESQL", "postgres"],
    ["ORACLE", "oracle"],
  ])("uses DBX asset for %s", (type, file) => {
    const wrapper = mount(DatabaseIcon, { props: { type } });
    expect(wrapper.get("img").attributes("src")).toContain(
      "/icons/database/" + file + ".svg",
    );
  });
  it("shows engine icons in trigger and data source options and supports keyboard search", async () => {
    const wrapper = mount(DatabasePicker, {
      props: {
        modelValue: "mysql",
        label: "数据源",
        options: [
          { value: "mysql", label: "MySQL测试", type: "MYSQL" },
          { value: "pg", label: "PG测试", type: "POSTGRESQL" },
        ],
      },
    });
    await wrapper.get("button").trigger("click");
    expect(wrapper.findAll("img")).toHaveLength(3);
    await wrapper.get("input").setValue("PG");
    expect(wrapper.findAll("[role=option]")).toHaveLength(1);
    await wrapper.get("input").trigger("keydown", { key: "Enter" });
    expect(wrapper.emitted("update:modelValue")?.[0]).toEqual(["pg"]);
    expect(wrapper.find("[role=listbox]").exists()).toBe(false);
  });
  it("keeps disabled picker closed and renders database icon for schema", async () => {
    const wrapper = mount(DatabasePicker, {
      props: {
        modelValue: "public",
        label: "Schema",
        schema: true,
        disabled: true,
        options: [{ value: "public", label: "public" }],
      },
    });
    expect(wrapper.find("img").exists()).toBe(false);
    expect(wrapper.find("svg").exists()).toBe(true);
    await wrapper.get("button").trigger("click");
    expect(wrapper.find("[role=listbox]").exists()).toBe(false);
  });
  it("isolates SQL, source, schema and results between work tabs and persists only job identifiers", async () => {
    addSqlTab("mysql");
    addSqlTab("pg");
    const [a, b] = sqlTabs;
    a!.schema = "app";
    a!.sqlText = "secret SQL";
    a!.jobId = "job-a";
    b!.schema = "public";
    b!.sqlText = "different SQL";
    expect(b!.schema).toBe("public");
    expect(a!.sqlText).toBe("secret SQL");
    expect(a!.id).not.toBe(b!.id);
    rememberSqlJobs();
    const value = sessionStorage.getItem("shipyard-sql-tabs")!;
    expect(JSON.parse(value)).toEqual([
      { connectionId: "mysql", jobId: "job-a" },
    ]);
    expect(value).not.toContain("secret SQL");
    expect(value).not.toContain("schema");
  });
  it("clears in-memory SQL and restored jobs on logout", () => {
    addSqlTab("sample", "job");
    sqlTabs[0]!.sqlText = "private SQL";
    rememberSqlJobs();
    clearSqlSession();
    expect(sqlTabs).toHaveLength(0);
    expect(sessionStorage.getItem("shipyard-sql-tabs")).toBeNull();
  });
});
