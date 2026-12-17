<!-- @author xiesong @date 2026-11-18 @description 单个 SQL Tab 的上下文、服务器脚本及独立异步执行结果 -->
<script setup lang="ts">
import StatusNotice from "../components/StatusNotice.vue";
import { ref, computed, onMounted, onBeforeUnmount, watch, toRef } from "vue";
import {
  Database,
  Play,
  Square,
  FolderOpen,
  FileCode,
  ChevronRight,
  ArrowUp,
  RefreshCw,
  Download,
  CheckCircle2,
  AlertCircle,
  LoaderCircle,
  Upload,
  Terminal,
} from "@lucide/vue";
import { api, json, errorText, bytes, ApiError } from "../api";
import { confirmAction, notify } from "../ui";
import Modal from "../components/Modal.vue";
import SqlEditor from "../components/SqlEditor.vue";
import type { SqlTabState, SqlJob as Job } from "../databaseTabs";
import DatabasePicker from "../components/DatabasePicker.vue";
interface Connection {
  id: string;
  name: string;
  type: string;
  host: string;
  port: number;
  database: string;
  username: string;
  passwordSet: boolean;
  oracleMode: string;
  sslMode: string;
}
interface Entry {
  name: string;
  path: string;
  directory: boolean;
  size: number;
  readable: boolean;
}
interface Script {
  name: string;
  path: string;
  content: string;
  hash: string;
  bytes: number;
}
const props = defineProps<{ state: SqlTabState }>();
const emit = defineEmits<{ changed: [] }>();
const connections = ref<Connection[]>([]),
  loadError = ref(""),
  loading = ref(true);
const selectedId = toRef(props.state, "connectionId");
const selected = computed(() =>
  connections.value.find((c) => c.id === selectedId.value),
);
const sqlText = toRef(props.state, "sqlText"),
  source = toRef(props.state, "source"),
  script = toRef(props.state, "script");
const maxRows = toRef(props.state, "maxRows"),
  timeout = toRef(props.state, "timeout"),
  transaction = toRef(props.state, "transaction");
const job = toRef(props.state, "job"),
  resultIndex = toRef(props.state, "resultIndex");
const sqlEditor = ref<InstanceType<typeof SqlEditor>>(),
  sending = ref(false),
  pollError = ref("");
const running = computed(
  () =>
    sending.value ||
    (!!job.value && ["PENDING", "RUNNING"].includes(job.value.state)),
);
const result = computed(() => job.value?.results[resultIndex.value]);
// Keep measured columns bounded so long values never compress adjacent fields.
function displayLength(value: string) {
  let length = 0;
  for (const character of value) {
    length += character.codePointAt(0)! > 255 ? 2 : 1;
    if (length >= 48) return 48;
  }
  return length;
}
const resultColumnWidths = computed(() => {
  const value = result.value;
  if (!value) return [];
  return value.columns.map((column, index) => {
    const headerLength =
      displayLength(column) + displayLength(value.columnTypes[index] || "") + 2;
    let length = Math.min(headerLength, 48);
    for (const row of value.rows) {
      length = Math.max(
        length,
        Math.min(displayLength(row[index] ?? "NULL"), 48),
      );
      if (length >= 48) break;
    }
    return Math.min(360, Math.max(100, length * 7 + 24));
  });
});
const resultTableWidth = computed(() =>
  resultColumnWidths.value.reduce((width, column) => width + column, 52),
);
const cellPreview = ref<{
  column: string;
  type: string;
  row: number;
  value: string;
  truncated: boolean;
} | null>(null);
function previewCell(
  value: string | null,
  columnIndex: number,
  rowIndex: number,
) {
  if (value === null || !result.value) return;
  cellPreview.value = {
    column: result.value.columns[columnIndex]!,
    type: result.value.columnTypes[columnIndex] || "",
    row: rowIndex + 1,
    value,
    truncated: result.value.cellTruncated,
  };
}
watch(result, () => {
  cellPreview.value = null;
});
const database = toRef(props.state, "database"),
  databases = ref<string[]>([]),
  databaseLoading = ref(false),
  databaseError = ref("");
const isPostgres = computed(() => selected.value?.type === "POSTGRESQL");
const databaseOptions = computed(() =>
  databases.value.map((value) => ({ value, label: value, type: "POSTGRESQL" })),
);
const contextBlocked = computed(
  () =>
    databaseLoading.value ||
    !!databaseError.value ||
    (isPostgres.value && !database.value),
);
const schema = toRef(props.state, "schema"),
  schemas = ref<string[]>([]),
  schemaLoading = ref(false),
  schemaError = ref("");
let databaseRequest = 0,
  schemaRequest = 0,
  browseRequest = 0;
const connectionOptions = computed(() =>
  connections.value.map((c) => ({
    value: c.id,
    label: c.name,
    type: c.type,
    description:
      databaseName(c.type) + " · " + c.host + ":" + c.port + " / " + c.database,
  })),
);
const schemaOptions = computed(() =>
  schemas.value.map((value) => ({ value, label: value })),
);
async function loadSchemas() {
  const id = selectedId.value,
    request = ++schemaRequest;
  schemas.value = [];
  schemaError.value = "";
  schemaLoading.value = !!id && !contextBlocked.value;
  if (!id || contextBlocked.value) return;
  try {
    const value = await api<{ schemas: string[]; defaultSchema: string }>(
      `/databases/${id}/schemas` +
        (isPostgres.value
          ? "?database=" + encodeURIComponent(database.value)
          : ""),
    );
    if (!mounted || request !== schemaRequest) return;
    schemas.value = value.schemas;
    if (!schemas.value.includes(schema.value))
      schema.value = value.defaultSchema || value.schemas[0] || "";
  } catch (e) {
    if (mounted && request === schemaRequest) {
      schemaError.value = errorText(e);
      schema.value = "";
    }
  } finally {
    if (mounted && request === schemaRequest) schemaLoading.value = false;
  }
}
async function loadContext() {
  const id = selectedId.value,
    request = ++databaseRequest;
  ++schemaRequest;
  schemas.value = [];
  schemaError.value = "";
  schemaLoading.value = false;
  databaseError.value = "";
  databases.value = [];
  databaseLoading.value = !!id && isPostgres.value;
  if (!id) {
    databaseLoading.value = false;
    return;
  }
  if (isPostgres.value) {
    try {
      const value = await api<{ databases: string[]; defaultDatabase: string }>(
        `/databases/${id}/databases`,
      );
      if (!mounted || request !== databaseRequest) return;
      databases.value = value.databases;
      if (!databases.value.includes(database.value)) {
        database.value = databases.value.includes(value.defaultDatabase)
          ? value.defaultDatabase
          : value.databases[0] || "";
        schema.value = "";
      }
      if (!database.value)
        throw new Error("当前账号没有可连接的数据库，请检查 CONNECT 权限");
    } catch (e) {
      if (mounted && request === databaseRequest) {
        databaseError.value = errorText(e);
        schema.value = "";
      }
    } finally {
      if (mounted && request === databaseRequest) databaseLoading.value = false;
    }
  } else database.value = "";
  if (mounted && request === databaseRequest && !databaseError.value)
    await loadSchemas();
}
function selectDatabase(value: string) {
  if (running.value || databaseLoading.value || database.value === value)
    return;
  database.value = value;
  schema.value = "";
  void loadSchemas();
}
watch(selectedId, (id, old) => {
  if (id !== old) {
    database.value = "";
    schema.value = "";
  }
  void loadContext();
});
watch(
  running,
  (value) => {
    props.state.busy = value;
  },
  { immediate: true },
);
watch(
  () => job.value?.id,
  (id) => {
    props.state.jobId = id || "";
    emit("changed");
  },
);
const browseOpen = ref(false),
  directory = ref(""),
  pathInput = ref(""),
  entries = ref<Entry[]>([]),
  browseError = ref(""),
  browseBusy = ref(false),
  scriptPath = ref("");
const localFile = ref<HTMLInputElement>();
const databaseName = (type: string) =>
  ({ MYSQL: "MySQL", POSTGRESQL: "PostgreSQL", ORACLE: "Oracle" })[type] ||
  type;
const stateName = (state: string) =>
  ({
    PENDING: "等待执行",
    RUNNING: "执行中",
    SUCCESS: "执行完成",
    FAILED: "执行失败",
    CANCELLED: "已取消",
  })[state] || state;
const transactionName = (state: string) =>
  ({
    AUTOCOMMIT: "自动提交",
    PENDING: "等待事务",
    ACTIVE: "事务执行中",
    COMMITTED: "事务已提交",
    ROLLED_BACK: "事务已回滚",
    UNKNOWN: "事务状态待核查",
  })[state] || state;
let timer: ReturnType<typeof setTimeout> | undefined,
  mounted = true;
async function refresh() {
  loading.value = true;
  try {
    connections.value = await api<Connection[]>("/databases");
    if (!selected.value) selectedId.value = connections.value[0]?.id || "";
    loadError.value = "";
  } catch (e) {
    loadError.value = errorText(e);
  } finally {
    loading.value = false;
  }
}
async function browse(path = directory.value) {
  const request = ++browseRequest;
  browseBusy.value = true;
  browseError.value = "";
  try {
    const value = await api<Entry[]>(
      "/databases/scripts" + (path ? "?path=" + encodeURIComponent(path) : ""),
    );
    if (!mounted || request !== browseRequest) return;
    entries.value = value;
    directory.value = path;
    pathInput.value = path;
  } catch (e) {
    if (request === browseRequest) browseError.value = errorText(e);
  } finally {
    if (request === browseRequest) browseBusy.value = false;
  }
}
function openBrowser() {
  browseOpen.value = true;
  void browse();
}
function parent() {
  const normalized = directory.value.replaceAll("\\", "/").replace(/\/$/, "");
  const index = normalized.lastIndexOf("/");
  void browse(index < 0 ? "" : normalized.slice(0, index + 1));
}
async function chooseScript(path: string) {
  browseBusy.value = true;
  browseError.value = "";
  try {
    script.value = await api<Script>(
      "/databases/scripts/preview?path=" + encodeURIComponent(path),
    );
    source.value = "server";
    scriptPath.value = script.value.path;
    browseOpen.value = false;
  } catch (e) {
    browseError.value = errorText(e);
  } finally {
    browseBusy.value = false;
  }
}
async function importLocal(event: Event) {
  const input = event.target as HTMLInputElement,
    file = input.files?.[0];
  if (!file) return;
  try {
    if (
      !file.name.toLowerCase().endsWith(".sql") ||
      file.size > 2 * 1024 * 1024
    )
      throw new Error("请选择不超过 2 MiB 的 UTF-8 .sql 文件");
    sqlText.value = new TextDecoder("utf-8", { fatal: true }).decode(
      await file.arrayBuffer(),
    );
    source.value = "editor";
    notify("已载入编辑器，尚未执行");
  } catch (e) {
    notify(errorText(e), true);
  } finally {
    input.value = "";
  }
}
async function execute() {
  if (
    running.value ||
    !selected.value ||
    contextBlocked.value ||
    schemaLoading.value ||
    !schema.value ||
    schemaError.value
  )
    return;
  const target = selected.value;
  const fromServer = source.value === "server";
  const selection = sqlEditor.value?.selected().trim();
  const sql = selection || sqlText.value;
  if (fromServer ? !script.value : !sql.trim()) {
    notify(fromServer ? "请先选择服务器 SQL 脚本" : "请输入 SQL", true);
    return;
  }
  const captured = fromServer
    ? { scriptPath: script.value!.path, scriptHash: script.value!.hash }
    : { sql };
  const capturedDatabase = isPostgres.value ? database.value : undefined;
  const capturedSchema = schema.value;
  const options = {
    transaction: transaction.value,
    maxRows: maxRows.value,
    timeoutSeconds: timeout.value,
  };
  sending.value = true;
  try {
    if (
      !(await confirmAction(
        "确认执行 SQL",
        `目标：${target.name}（${databaseName(target.type)} · ${target.host}:${target.port}/${capturedDatabase || target.database}），Schema：${capturedSchema}。${fromServer ? "执行服务器文件「" + script.value!.name + "」" : selection ? "执行选中的 SQL" : "执行编辑器全部 SQL"}。${transaction.value ? "普通 DML 整批提交，失败尝试回滚。" : "使用自动提交，已执行的修改不会因后续失败或取消自动撤销。"} 请确认目标与 SQL 内容。`,
        "执行 SQL",
        true,
      ))
    )
      return;
    job.value = await api<Job>(
      "/databases/executions",
      json("POST", {
        connectionId: target.id,
        ...(capturedDatabase ? { database: capturedDatabase } : {}),
        schema: capturedSchema,
        ...options,
        ...captured,
        confirmed: true,
      }),
    );
    resultIndex.value = 0;

    pollError.value = "";
    void poll();
  } catch (e) {
    if (e instanceof ApiError && e.status === 409) {
      notify(
        "已有 SQL 任务正在执行，请等待完成或在对应标签页取消后再试。",
        true,
      );
      return;
    }
    notify(
      "提交结果未确认：" +
        errorText(e) +
        "。请检查执行状态，不要直接重复提交。",
      true,
    );
  } finally {
    sending.value = false;
  }
}
async function poll() {
  clearTimeout(timer);
  if (!job.value || !mounted) return;
  try {
    const value = await api<Job>("/databases/executions/" + job.value.id);
    if (!mounted) return;
    job.value = value;
    pollError.value = "";
  } catch (e) {
    if (!mounted) return;
    pollError.value = errorText(e);
  }
  if (mounted && running.value) timer = setTimeout(poll, 1000);
}
async function cancel() {
  if (!job.value || job.value.cancelRequested) return;
  try {
    job.value = await api<Job>(
      "/databases/executions/" + job.value.id + "/cancel",
      json("POST"),
    );
  } catch (e) {
    notify(errorText(e), true);
  }
}
function exportCsv() {
  const value = result.value;
  if (!value) return;
  const cell = (v: unknown) => {
    let text = v == null ? "" : String(v);
    if (/^[=+@-]/.test(text)) text = "'" + text;
    return '"' + text.replaceAll('"', '""') + '"';
  };
  const content = [value.columns, ...value.rows]
    .map((row) => row.map(cell).join(","))
    .join("\r\n");
  const url = URL.createObjectURL(
    new Blob(["\uFEFF", content], {
      type: "text/csv;charset=utf-8",
    }),
  );
  const anchor = document.createElement("a");
  anchor.href = url;
  anchor.download = "sql-result-" + value.index + ".csv";
  anchor.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

onMounted(async () => {
  await refresh();
  if (!databaseRequest) void loadContext();
  const id = props.state.jobId;
  if (id) {
    try {
      const restored = await api<Job>("/databases/executions/" + id);
      if (!mounted) return;
      job.value = restored;
      database.value = restored.database || "";
      schema.value = restored.schema || "";
      void loadContext();
      if (mounted) void poll();
    } catch {
      props.state.jobId = "";
    }
  }
});
onBeforeUnmount(() => {
  mounted = false;
  clearTimeout(timer);
});
</script>
<template>
  <StatusNotice v-if="loadError" variant="error"
    >{{ loadError
    }}<template #actions
      ><button class="text-button" @click="refresh">重试</button></template
    ></StatusNotice
  >
  <div class="database-main">
    <section class="panel database-executor">
      <header
        class="database-context-bar"
        :class="{ 'postgres-context': isPostgres }"
      >
        <div class="database-context-selectors">
          <DatabasePicker
            v-model="selectedId"
            label="数据源"
            :options="connectionOptions"
            :disabled="running || loading"
            placeholder="选择数据源"
          />
          <template v-if="isPostgres">
            <span class="database-context-divider" aria-hidden="true"></span>
            <DatabasePicker
              :model-value="database"
              label="数据库"
              show-label
              :options="databaseOptions"
              :disabled="
                running || databaseLoading || !selected || !!databaseError
              "
              :placeholder="databaseLoading ? '正在读取…' : '选择数据库'"
              @update:model-value="selectDatabase"
            />
          </template>
          <span class="database-context-divider" aria-hidden="true"></span>
          <DatabasePicker
            v-model="schema"
            :label="selected?.type === 'MYSQL' ? '数据库' : 'Schema'"
            show-label
            :options="schemaOptions"
            :disabled="
              running ||
              !selected ||
              contextBlocked ||
              schemaLoading ||
              !!schemaError
            "
            :placeholder="schemaLoading ? '正在读取 Schema…' : '选择 Schema'"
            schema
          />
          <button
            class="icon-button"
            :disabled="running || !selected || databaseLoading || schemaLoading"
            aria-label="刷新数据库与 Schema"
            @click="loadContext"
          >
            <RefreshCw :size="15" />
          </button>
        </div>
        <div class="database-source-tabs" role="tablist" aria-label="SQL 来源">
          <button
            role="tab"
            :aria-selected="source === 'editor'"
            :class="{ active: source === 'editor' }"
            :disabled="running"
            @click="source = 'editor'"
          >
            <Terminal :size="14" /><span>SQL 编辑器</span></button
          ><button
            role="tab"
            :aria-selected="source === 'server'"
            :class="{ active: source === 'server' }"
            :disabled="running"
            @click="source = 'server'"
          >
            <FolderOpen :size="14" /><span>服务器 SQL 脚本</span>
          </button>
        </div>
      </header>
      <StatusNotice
        v-if="databaseError"
        variant="error"
        :message="databaseError"
      >
        <template #actions
          ><button class="text-button" :disabled="running" @click="loadContext">
            重新读取
          </button></template
        >
      </StatusNotice>
      <StatusNotice v-if="schemaError" variant="error"
        >{{ schemaError
        }}<template #actions
          ><button class="text-button" @click="loadSchemas">
            重新读取
          </button></template
        ></StatusNotice
      >
      <div v-if="!loading && !connections.length" class="database-empty">
        <Database :size="28" /><strong>先配置数据库连接</strong
        ><RouterLink class="button" to="/databases/connections"
          >前往连接管理</RouterLink
        >
      </div>
      <div v-if="source === 'server'" class="database-script-bar">
        <div>
          <FileCode :size="20" /><span
            ><strong>{{ script?.name || "选择当前服务器上的 SQL 文件" }}</strong
            ><small :title="script?.path">{{
              script
                ? script.path + " · " + bytes(script.bytes)
                : "执行前预览内容，提交时校验文件是否变化"
            }}</small></span
          >
        </div>
        <button class="button" :disabled="running" @click="openBrowser">
          <FolderOpen :size="15" />选择服务器文件
        </button>
      </div>
      <SqlEditor
        :key="props.state.id"
        ref="sqlEditor"
        :model-value="source === 'server' ? script?.content || '' : sqlText"
        :type="selected?.type || 'MYSQL'"
        :readonly="running || source === 'server'"
        @update:model-value="
          (value) => {
            if (source === 'editor') sqlText = value;
          }
        "
        @execute="execute"
      />
      <div class="database-editor-toolbar">
        <div class="database-execution-options">
          <label
            >返回上限<select
              v-model.number="maxRows"
              :disabled="running"
              aria-label="返回行数上限"
            >
              <option :value="100">100 行</option>
              <option :value="500">500 行</option>
              <option :value="1000">1000 行</option>
              <option :value="5000">5000 行</option>
            </select></label
          ><label
            >超时<select
              v-model.number="timeout"
              :disabled="running"
              aria-label="SQL 超时"
            >
              <option :value="30">30 秒</option>
              <option :value="60">60 秒</option>
              <option :value="120">120 秒</option>
              <option :value="300">300 秒</option>
            </select></label
          ><label class="database-transaction"
            ><input
              v-model="transaction"
              type="checkbox"
              :disabled="running"
            />事务执行
            <span
              title="仅普通 SELECT/INSERT/UPDATE/DELETE/MERGE；DDL 与过程不允许。"
              class="muted"
              >仅 DML</span
            ></label
          >
        </div>
        <div class="database-run-actions">
          <template v-if="source === 'editor'"
            ><input
              ref="localFile"
              type="file"
              accept=".sql"
              hidden
              @change="importLocal"
            /><button
              class="text-button"
              :disabled="running"
              @click="localFile?.click()"
            >
              <Upload :size="14" />载入本地 SQL
            </button></template
          ><button
            v-if="running"
            class="button danger"
            :disabled="!job || job.cancelRequested"
            @click="cancel"
          >
            <Square :size="14" />{{
              job?.cancelRequested ? "取消中…" : "取消执行"
            }}</button
          ><button
            v-else
            class="button primary"
            :disabled="
              !selected ||
              contextBlocked ||
              schemaLoading ||
              !!schemaError ||
              !schema ||
              (source === 'server' ? !script : !sqlText.trim())
            "
            @click="execute"
          >
            <Play :size="15" />{{
              source === "server" ? "执行服务器脚本" : "执行 SQL"
            }}
          </button>
        </div>
      </div>
      <p class="database-safety-note">
        {{
          source === "editor"
            ? "Ctrl / ⌘ + Enter 执行选中 SQL，未选中时执行全部。"
            : "服务器文件只读预览，不会覆盖文件。"
        }}
        自动提交不可撤销；事务不保证回滚 MySQL / Oracle DDL。脚本最大 2 MiB。
      </p>
    </section>
    <section class="panel database-results">
      <div class="section-head">
        <h2>执行结果</h2>
        <span
          v-if="job"
          class="database-job-state"
          :class="job.state.toLowerCase()"
          ><LoaderCircle
            v-if="running"
            :size="15"
            class="spinning"
          /><CheckCircle2
            v-else-if="job.state === 'SUCCESS'"
            :size="15"
          /><AlertCircle v-else :size="15" />{{ stateName(job.state) }} ·
          {{ job.completedStatements }} / {{ job.totalStatements }}</span
        >
      </div>
      <div v-if="!job" class="database-empty database-result-empty">
        <Terminal :size="28" /><strong>结果会显示在这里</strong
        ><span>查询展示数据表格，脚本逐条展示影响行数与错误信息。</span>
      </div>
      <template v-else
        ><div class="database-job-meta">
          <span
            >{{ job.connectionName
            }}<template v-if="job.database">
              · 数据库 {{ job.database }}</template
            >
            · {{ job.schema || "默认 Schema" }} · {{ job.source }}</span
          ><span
            >{{ transactionName(job.transactionState)
            }}<template v-if="job.finishedAt">
              ·
              {{ ((job.finishedAt - job.startedAt) / 1000).toFixed(2) }}
              秒</template
            ></span
          >
        </div>
        <StatusNotice v-if="pollError" variant="warning"
          >进度暂不可用：{{ pollError }}。不要重复执行。<template #actions
            ><button class="text-button" @click="poll">
              刷新状态
            </button></template
          ></StatusNotice
        >
        <StatusNotice v-if="job.error" variant="error">{{
          job.error
        }}</StatusNotice>
        <div class="database-result-tabs" role="tablist" aria-label="SQL 结果">
          <button
            v-for="(item, index) in job.results"
            :key="index"
            role="tab"
            :aria-selected="resultIndex === index"
            :class="{ active: resultIndex === index, failed: !!item.error }"
            @click="resultIndex = index"
          >
            语句 {{ item.index
            }}<span>{{
              item.error
                ? "失败"
                : item.columns.length
                  ? item.rows.length + " 行"
                  : "完成"
            }}</span>
          </button>
        </div>
        <div v-if="result" class="database-result-detail">
          <div class="database-result-summary">
            <span
              >{{ result.durationMs }} ms
              <template v-if="result.columns.length">
                · {{ result.rows.length }} 行 /
                {{ result.columns.length }} 列</template
              ><template v-else-if="result.affectedRows >= 0">
                · 影响 {{ result.affectedRows }} 行</template
              ></span
            ><button
              v-if="result.columns.length"
              class="text-button"
              @click="exportCsv"
            >
              <Download :size="14" />导出 CSV
            </button>
          </div>
          <StatusNotice v-if="result.error" variant="error"
            >{{ result.error
            }}<template #detail
              >SQLState: {{ result.sqlState || "—" }} · Code:
              {{ result.errorCode }}</template
            ></StatusNotice
          >
          <StatusNotice
            v-if="result.truncated || result.cellTruncated"
            variant="warning"
            >结果达到行数 / 容量限制，{{
              result.cellTruncated ? "长字段已截断，" : ""
            }}请缩小查询范围。</StatusNotice
          >
          <div v-if="result.columns.length" class="database-result-table">
            <table :style="{ width: resultTableWidth + 'px' }">
              <colgroup>
                <col style="width: 52px" />
                <col
                  v-for="(width, index) in resultColumnWidths"
                  :key="index"
                  :style="{ width: width + 'px' }"
                />
              </colgroup>
              <thead>
                <tr>
                  <th scope="col">#</th>
                  <th
                    v-for="(column, index) in result.columns"
                    :key="index"
                    scope="col"
                    :title="column + ' · ' + (result.columnTypes[index] || '')"
                  >
                    <div class="database-result-heading">
                      <span>{{ column }}</span>
                      <small>{{ result.columnTypes[index] }}</small>
                    </div>
                  </th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(row, rowIndex) in result.rows" :key="rowIndex">
                  <td class="muted">{{ rowIndex + 1 }}</td>
                  <td
                    v-for="(cell, index) in row"
                    :key="index"
                    :class="{ 'database-null': cell === null }"
                    :tabindex="cell === null ? undefined : 0"
                    :aria-haspopup="cell === null ? undefined : 'dialog'"
                    :title="
                      cell === null ? undefined : '双击或按 Enter 查看完整内容'
                    "
                    @dblclick="previewCell(cell, index, rowIndex)"
                    @keydown.enter.prevent="previewCell(cell, index, rowIndex)"
                  >
                    <span class="database-result-cell">{{
                      cell === null ? "NULL" : cell
                    }}</span>
                  </td>
                </tr>
                <tr v-if="!result.rows.length">
                  <td
                    :colspan="result.columns.length + 1"
                    class="database-empty"
                  >
                    查询成功，没有数据行
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else-if="!result.error" class="database-statement-ok">
            <CheckCircle2 :size="18" />语句执行完成，{{
              result.affectedRows >= 0
                ? "影响 " + result.affectedRows + " 行"
                : "无结果集"
            }}。
          </p>
          <p v-if="result.columns.length" class="database-result-hint">
            单元格单行显示，双击或聚焦后按 Enter 查看完整内容。
          </p>
          <details class="database-sql-detail">
            <summary>查看执行语句</summary>
            <pre>{{ result.sql }}</pre>
          </details>
        </div>
        <p class="database-safety-note">
          {{ job.warnings[0] }} 结果仅保留在进程内最近 30 分钟，最多 10
          批；离开页面不会取消正在执行的 SQL。
        </p>
      </template>
    </section>
  </div>
  <Modal
    v-if="cellPreview"
    title="单元格完整内容"
    wide
    @close="cellPreview = null"
  >
    <p class="database-cell-meta">
      <span>第 {{ cellPreview.row }} 行</span>
      <strong>{{ cellPreview.column }}</strong>
      <span>{{ cellPreview.type }}</span>
    </p>
    <StatusNotice v-if="cellPreview.truncated" variant="warning">
      当前结果包含被服务端截断的长字段；这里只能展示已返回的内容。
    </StatusNotice>
    <pre class="database-cell-content" tabindex="0">{{
      cellPreview.value
    }}</pre>
  </Modal>
  <Modal
    v-if="browseOpen"
    title="选择服务器 SQL 脚本"
    wide
    @close="browseOpen = false"
    ><div class="database-file-browser">
      <p class="muted">
        浏览的是当前部署平台服务器，选择文件后先预览，不会立即执行。支持 UTF-8
        .sql 文件，最大 2 MiB。
      </p>
      <form class="database-path-form" @submit.prevent="browse(pathInput)">
        <button
          type="button"
          class="icon-button"
          aria-label="返回上级目录"
          :disabled="browseBusy || !directory"
          @click="parent"
        >
          <ArrowUp :size="17" /></button
        ><input
          v-model="pathInput"
          aria-label="服务器目录路径"
          placeholder="输入服务器目录，例如 /opt/sql 或 D:\sql"
        /><button class="button" :disabled="browseBusy">打开目录</button
        ><button type="button" class="text-button" @click="browse('')">
          根目录
        </button>
      </form>
      <StatusNotice v-if="browseError" variant="error">{{
        browseError
      }}</StatusNotice>
      <div class="database-server-path">
        <input
          v-model="scriptPath"
          aria-label="服务器 SQL 文件路径"
          placeholder="也可以直接输入完整 .sql 文件路径"
        /><button
          class="button"
          :disabled="browseBusy || !scriptPath.trim()"
          @click="chooseScript(scriptPath)"
        >
          预览文件
        </button>
      </div>
      <div class="database-file-list">
        <div v-if="browseBusy" class="database-empty">正在读取服务器文件…</div>
        <template v-else
          ><button
            v-for="entry in entries"
            :key="entry.path"
            :disabled="!entry.readable"
            @click="
              entry.directory ? browse(entry.path) : chooseScript(entry.path)
            "
          >
            <FolderOpen v-if="entry.directory" :size="18" /><FileCode
              v-else
              :size="18"
            /><span>{{ entry.name }}</span
            ><small>{{ entry.directory ? "文件夹" : bytes(entry.size) }}</small
            ><ChevronRight :size="15" />
          </button>
          <p v-if="!entries.length" class="database-empty">
            该目录没有子文件夹或 SQL 文件
          </p></template
        >
      </div>
    </div></Modal
  >
</template>
