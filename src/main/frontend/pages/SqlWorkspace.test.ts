// @vitest-environment jsdom
/** @author xiesong @date 2026-11-18 @description PostgreSQL 数据库与 Schema 联动、异步竞态及 SQL 执行目标测试 */
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { defineComponent } from "vue";
import { flushPromises, mount } from "@vue/test-utils";
import SqlWorkspace from "./SqlWorkspace.vue";
import DatabasePicker from "../components/DatabasePicker.vue";
import { addSqlTab, sqlTabs, type SqlStatementResult } from "../databaseTabs";
import { api } from "../api";
import { confirmAction } from "../ui";
vi.mock("../api", () => ({
  api: vi.fn(),
  json: (method: string, body: unknown) => ({
    method,
    body: JSON.stringify(body),
  }),
  errorText: (error: unknown) => String(error),
  bytes: (n: number) => String(n),
  ApiError: class extends Error {
    status = 500;
  },
}));
vi.mock("../ui", () => ({ notify: vi.fn(), confirmAction: vi.fn() }));
const pg = {
  id: "pg",
  name: "PostgreSQL",
  type: "POSTGRESQL",
  host: "localhost",
  port: 5432,
  database: "primary",
};
const mysql = {
  ...pg,
  id: "mysql",
  name: "MySQL",
  type: "MYSQL",
  database: "app",
};
const wrappers: ReturnType<typeof mount>[] = [];
const job = {
  id: "job",
  connectionId: "pg",
  connectionName: "PostgreSQL",
  database: "omni_knowledge",
  schema: "knowledge",
  source: "SQL 编辑器",
  state: "SUCCESS",
  results: [],
  warnings: [],
  finishedAt: 1,
  startedAt: 1,
  totalStatements: 1,
  completedStatements: 1,
  transactionState: "AUTOCOMMIT",
};
const editor = defineComponent({
  props: ["modelValue", "type"],
  setup(_, { expose }) {
    expose({ selected: () => "" });
  },
  template: '<div class="editor-stub" />',
});
function reply(path: string) {
  if (path === "/databases") return [pg, mysql];
  if (path.endsWith("/databases"))
    return {
      databases: ["primary", "omni_knowledge"],
      defaultDatabase: "primary",
    };
  if (path.includes("/schemas"))
    return path.includes("omni_knowledge")
      ? { schemas: ["knowledge", "public"], defaultSchema: "knowledge" }
      : { schemas: ["public"], defaultSchema: "public" };
  if (path.includes("/executions")) return job;
  throw new Error("Unexpected API " + path);
}
beforeEach(() => {
  vi.mocked(api).mockImplementation(async (path) => reply(path) as never);
  vi.mocked(confirmAction).mockResolvedValue(true);
});
afterEach(() => {
  wrappers.splice(0).forEach((w) => w.unmount());
  sqlTabs.splice(0);
  vi.clearAllMocks();
});
async function workspace(connectionId = "pg", jobId = "") {
  addSqlTab(connectionId, jobId);
  const state = sqlTabs[sqlTabs.length - 1]!;
  state.sqlText = "SELECT current_database()";
  const wrapper = mount(SqlWorkspace, {
    props: { state },
    attachTo: document.body,
    global: { stubs: { SqlEditor: editor, RouterLink: true } },
  });
  wrappers.push(wrapper);
  await flushPromises();
  return { wrapper, state };
}
function picker(wrapper: ReturnType<typeof mount>, label: string) {
  return wrapper
    .findAllComponents(DatabasePicker)
    .find((p) => p.props("label") === label)!;
}
async function select(
  wrapper: ReturnType<typeof mount>,
  label: string,
  value: string,
) {
  picker(wrapper, label).vm.$emit("update:modelValue", value);
  await flushPromises();
}
async function execute(wrapper: ReturnType<typeof mount>) {
  await wrapper
    .findAll("button")
    .find((b) => /执行 SQL|执行服务器脚本/.test(b.text()))!
    .trigger("click");
  await flushPromises();
}
describe("PostgreSQL execution database context", () => {
  it("separates the database and schema, and loads schemas from the selected database", async () => {
    const { wrapper, state } = await workspace();
    expect(picker(wrapper, "数据库").props("modelValue")).toBe("primary");
    expect(state.schema).toBe("public");
    await select(wrapper, "数据库", "omni_knowledge");
    expect(state.database).toBe("omni_knowledge");
    expect(state.schema).toBe("knowledge");
    expect(api).toHaveBeenCalledWith(
      "/databases/pg/schemas?database=omni_knowledge",
    );
    expect(pg.database).toBe("primary");
  });
  it("captures database and schema in confirmation, editor execution and result metadata", async () => {
    const { wrapper } = await workspace();
    await select(wrapper, "数据库", "omni_knowledge");
    await execute(wrapper);
    const call = vi
      .mocked(api)
      .mock.calls.find(
        ([path, options]) =>
          path === "/databases/executions" && options?.method === "POST",
      )!;
    expect(JSON.parse(call[1]!.body as string)).toMatchObject({
      database: "omni_knowledge",
      schema: "knowledge",
      connectionId: "pg",
      sql: "SELECT current_database()",
    });
    expect(vi.mocked(confirmAction).mock.calls[0]![1]).toContain(
      "5432/omni_knowledge",
    );
    expect(wrapper.text()).toContain("数据库 omni_knowledge");
  });
  it("uses the same selected target for server SQL scripts", async () => {
    const { wrapper, state } = await workspace();
    await select(wrapper, "数据库", "omni_knowledge");
    state.source = "server";
    state.script = {
      path: "/srv/release.sql",
      hash: "snapshot",
      name: "release.sql",
      bytes: 8,
      content: "SELECT 1",
    };
    await flushPromises();
    await execute(wrapper);
    const call = vi
      .mocked(api)
      .mock.calls.find(
        ([path, options]) =>
          path === "/databases/executions" && options?.method === "POST",
      )!;
    expect(JSON.parse(call[1]!.body as string)).toMatchObject({
      database: "omni_knowledge",
      schema: "knowledge",
      scriptPath: "/srv/release.sql",
      scriptHash: "snapshot",
    });
    expect(JSON.parse(call[1]!.body as string)).not.toHaveProperty("sql");
  });
  it("rejects stale schema responses after a second database change", async () => {
    const { wrapper, state } = await workspace();
    let resolve!: (value: unknown) => void;
    vi.mocked(api).mockImplementation(async (path) =>
      path.includes("omni_knowledge")
        ? ((await new Promise<unknown>((r) => {
            resolve = r;
          })) as never)
        : (reply(path) as never),
    );
    picker(wrapper, "数据库").vm.$emit("update:modelValue", "omni_knowledge");
    await flushPromises();
    expect(state.schema).toBe("");
    expect(
      wrapper
        .findAll("button")
        .find((b) => /执行 SQL|执行服务器脚本/.test(b.text()))!
        .attributes("disabled"),
    ).toBeDefined();
    await select(wrapper, "数据库", "primary");
    expect(state.schema).toBe("public");
    resolve({ schemas: ["stale"], defaultSchema: "stale" });
    await flushPromises();
    expect(state.schema).toBe("public");
    expect(state.database).toBe("primary");
  });
  it("blocks execution on schema errors rather than falling back to the default database", async () => {
    const { wrapper, state } = await workspace();
    vi.mocked(api).mockImplementation(async (path) => {
      if (path.includes("omni_knowledge")) throw new Error("permission denied");
      return reply(path) as never;
    });
    await select(wrapper, "数据库", "omni_knowledge");
    expect(state.schema).toBe("");
    expect(wrapper.text()).toContain("permission denied");
    await execute(wrapper);
    expect(confirmAction).not.toHaveBeenCalled();
    expect(state.database).toBe("omni_knowledge");
  });
  it("shows database load errors with retry and never executes without a database", async () => {
    vi.mocked(api).mockImplementation(async (path) => {
      if (path.endsWith("/databases") && path !== "/databases")
        throw new Error("catalog denied");
      return reply(path) as never;
    });
    const { wrapper } = await workspace();
    expect(wrapper.text()).toContain("catalog denied");
    await execute(wrapper);
    expect(confirmAction).not.toHaveBeenCalled();
  });
  it("keeps each tab context independent and preserves the existing MySQL selector", async () => {
    const first = await workspace();
    const second = await workspace();
    await select(first.wrapper, "数据库", "omni_knowledge");
    expect(second.state.database).toBe("primary");
    expect(second.state.schema).toBe("public");
    await select(first.wrapper, "数据源", "mysql");
    expect(first.state.database).toBe("");
    expect(first.wrapper.findAllComponents(DatabasePicker)).toHaveLength(2);
    expect(api).toHaveBeenCalledWith("/databases/mysql/schemas");
  });
  it("restores the historical job database and schema rather than the connection default", async () => {
    const { state } = await workspace("pg", "job");
    expect(state.database).toBe("omni_knowledge");
    expect(state.schema).toBe("knowledge");
  });
  it("disables target changes while SQL is running", async () => {
    const { wrapper, state } = await workspace();
    state.job = {
      ...job,
      state: "RUNNING",
      finishedAt: 0,
      createdAt: 1,
      cancelRequested: false,
    };
    await flushPromises();
    expect(picker(wrapper, "数据库").props("disabled")).toBe(true);
    expect(picker(wrapper, "Schema").props("disabled")).toBe(true);
  });
});

function statement(
  overrides: Partial<SqlStatementResult> = {},
): SqlStatementResult {
  return {
    index: 1,
    sql: "SELECT * FROM chunks",
    columns: ["id", "content"],
    columnTypes: ["int4", "text"],
    rows: [["1", "正文"]],
    affectedRows: -1,
    durationMs: 42,
    errorCode: 0,
    truncated: false,
    cellTruncated: false,
    ...overrides,
  };
}
async function resultWorkspace(results = [statement()]) {
  const context = await workspace();
  context.state.job = {
    ...job,
    createdAt: 1,
    cancelRequested: false,
    results,
  };
  await flushPromises();
  return context;
}
describe("SQL result table presentation", () => {
  it("sizes columns from headers, types and values within fixed bounds", async () => {
    const longHeader = "knowledge_base_document_chunk_identifier".repeat(3);
    const { wrapper } = await resultWorkspace([
      statement({
        columns: ["id", "中文字段", longHeader, "content"],
        columnTypes: ["int4", "text", "text", "text"],
        rows: [["1", "中文内容", "short", "长文本".repeat(3000)]],
      }),
    ]);
    const widths = wrapper
      .findAll("col")
      .map((col) => Number.parseInt((col.element as HTMLElement).style.width));
    expect(widths[0]).toBe(52);
    expect(widths[1]).toBe(100);
    expect(widths[2]).toBeGreaterThan(widths[1]!);
    expect(widths.slice(1).every((width) => width >= 100 && width <= 360)).toBe(
      true,
    );
    expect(widths[3]).toBe(360);
    expect(widths[4]).toBe(360);
    expect(wrapper.find("table").attributes("style")).toContain(
      `width: ${widths.reduce((sum, width) => sum + width, 0)}px`,
    );
    expect(wrapper.findAll("th")[3]!.attributes("title")).toContain(longHeader);
    expect(wrapper.findAll("tbody tr")[0]!.findAll("td")).toHaveLength(5);
    expect(wrapper.findAll(".database-result-cell")[3]!.text()).toBe(
      "长文本".repeat(3000),
    );
  });
  it("opens the exact multiline value on double click and closes with Escape", async () => {
    const text =
      '第一行\n第二行 <script>alert("safe")</script>\n' +
      "完整内容".repeat(200);
    const { wrapper } = await resultWorkspace([
      statement({ rows: [["1", text]] }),
    ]);
    const cell = wrapper.findAll("tbody td")[2]!;
    (cell.element as HTMLElement).focus();
    await cell.trigger("dblclick");
    const dialog = document.querySelector('[role="dialog"]')!;
    expect(dialog.getAttribute("aria-label")).toBe("单元格完整内容");
    expect(dialog.querySelector(".database-cell-content")!.textContent).toBe(
      text,
    );
    expect(dialog.querySelector(".database-cell-meta")!.textContent).toContain(
      "第 1 行",
    );
    expect(dialog.querySelector(".database-cell-meta")!.textContent).toContain(
      "content",
    );
    expect(dialog.querySelector("script")).toBeNull();
    document.dispatchEvent(new KeyboardEvent("keydown", { key: "Escape" }));
    await flushPromises();
    expect(document.querySelector('[role="dialog"]')).toBeNull();
    expect(document.activeElement).toBe(cell.element);
  });
  it("supports Enter and preserves an empty string without treating it as NULL", async () => {
    const { wrapper } = await resultWorkspace([
      statement({ rows: [["1", ""]] }),
    ]);
    const cell = wrapper.findAll("tbody td")[2]!;
    expect(cell.attributes("tabindex")).toBe("0");
    expect(cell.attributes("aria-haspopup")).toBe("dialog");
    await cell.trigger("keydown", { key: "Enter" });
    expect(document.querySelector(".database-cell-content")!.textContent).toBe(
      "",
    );
    (
      document.querySelector('[aria-label="关闭对话框"]') as HTMLButtonElement
    ).click();
    await flushPromises();
    expect(document.querySelector('[role="dialog"]')).toBeNull();
  });
  it("keeps NULL cells distinct and does not open a meaningless preview", async () => {
    const { wrapper } = await resultWorkspace([
      statement({ rows: [["1", null]] }),
    ]);
    const cell = wrapper.findAll("tbody td")[2]!;
    expect(cell.classes()).toContain("database-null");
    expect(cell.text()).toBe("NULL");
    expect(cell.attributes("tabindex")).toBeUndefined();
    await cell.trigger("dblclick");
    expect(document.querySelector('[role="dialog"]')).toBeNull();
  });
  it("warns when only server-truncated data is available and resets on result changes", async () => {
    const { wrapper, state } = await resultWorkspace([
      statement({ cellTruncated: true }),
      statement({ index: 2 }),
    ]);
    await wrapper.findAll("tbody td")[2]!.trigger("dblclick");
    expect(document.querySelector('[role="dialog"]')!.textContent).toContain(
      "这里只能展示已返回的内容",
    );
    state.resultIndex = 1;
    await flushPromises();
    expect(document.querySelector('[role="dialog"]')).toBeNull();
    await wrapper.findAll("tbody td")[2]!.trigger("dblclick");
    expect(
      document.querySelector('[role="dialog"]')!.textContent,
    ).not.toContain("被服务端截断");
  });
  it("retains the full-width empty result message", async () => {
    const { wrapper } = await resultWorkspace([statement({ rows: [] })]);
    expect(wrapper.find("tbody td").attributes("colspan")).toBe("3");
    expect(wrapper.find("tbody td").text()).toBe("查询成功，没有数据行");
  });
});
