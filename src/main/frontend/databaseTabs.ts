/** @author xiesong @date 2026-11-18 @description SQL 工作标签页状态，SQL 与结果只保存在内存中 */
import { reactive } from "vue";
export interface SqlStatementResult {
  index: number;
  sql: string;
  columns: string[];
  columnTypes: string[];
  rows: (string | null)[][];
  affectedRows: number;
  error?: string;
  sqlState?: string;
  errorCode: number;
  durationMs: number;
  truncated: boolean;
  cellTruncated: boolean;
}
export interface SqlJob {
  id: string;
  connectionId: string;
  connectionName: string;
  database?: string;
  schema?: string;
  source: string;
  state: string;
  error?: string;
  transactionState: string;
  createdAt: number;
  startedAt: number;
  finishedAt: number;
  totalStatements: number;
  completedStatements: number;
  cancelRequested: boolean;
  results: SqlStatementResult[];
  warnings: string[];
}
export interface SqlTabState {
  id: string;
  title: string;
  connectionId: string;
  database: string;
  schema: string;
  sqlText: string;
  source: "editor" | "server";
  script?: {
    name: string;
    path: string;
    content: string;
    hash: string;
    bytes: number;
  };
  maxRows: number;
  timeout: number;
  transaction: boolean;
  busy: boolean;
  jobId: string;
  job?: SqlJob;
  resultIndex: number;
}
export const sqlTabs = reactive<SqlTabState[]>([]);
export function addSqlTab(connectionId = "", jobId = "") {
  const tab: SqlTabState = {
    id: "sql-" + Date.now().toString(36) + "-" + sequence,
    title: "SQL " + ++sequence,
    connectionId,
    database: "",
    schema: "",
    sqlText: "",
    source: "editor",
    maxRows: 500,
    timeout: 60,
    transaction: false,
    busy: false,
    jobId,
    resultIndex: 0,
  };
  sqlTabs.push(tab);
  return tab;
}
let sequence = 0;
try {
  const saved = JSON.parse(sessionStorage.getItem("shipyard-sql-tabs") || "[]");
  if (Array.isArray(saved))
    saved.slice(0, 10).forEach((t) => {
      if (typeof t?.connectionId === "string" && typeof t?.jobId === "string")
        addSqlTab(t.connectionId, t.jobId);
    });
} catch {
  /* 无效的会话快照不阻塞执行器。 */
}
export function rememberSqlJobs() {
  try {
    sessionStorage.setItem(
      "shipyard-sql-tabs",
      JSON.stringify(
        sqlTabs
          .filter((t) => t.jobId)
          .map((t) => ({ connectionId: t.connectionId, jobId: t.jobId })),
      ),
    );
  } catch {
    /* 浏览器禁用存储时继续内存会话。 */
  }
}

export function clearSqlSession() {
  sqlTabs.splice(0);
  try {
    sessionStorage.removeItem("shipyard-sql-tabs");
    sessionStorage.removeItem("shipyard-sql-job");
  } catch {
    /* 不可用的浏览器存储不阻止退出登录。 */
  }
}
