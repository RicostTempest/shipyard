<script setup lang="ts">
/**
 * @author xiesong
 * @date 2026-11-19
 * @description 面板设置内独立的平台更新进度、日期与日志查看区域
 */
import {
  computed,
  onBeforeUnmount,
  onMounted,
  ref,
  watch,
  nextTick,
} from "vue";
import { ChevronDown, RefreshCw, Terminal } from "@lucide/vue";
import StatusNotice from "./StatusNotice.vue";
import { api, errorText } from "../api";

type UpdateRecord = {
  id: string;
  fileName: string;
  state: string;
  progress: number;
  message: string;
  error?: string;
  createdAt: number;
  finishedAt?: number;
};
type Activity = {
  serverTime?: number;
  startedAt: number;
  lastUpdatedAt?: number | null;
  records: UpdateRecord[];
};
const emit = defineEmits<{ lastUpdated: [time: number | null] }>();
const activity = ref<Activity>({ startedAt: 0, records: [] });
const loading = ref(true);
const refreshing = ref(false);
const failure = ref("");
const selectedId = ref("");
const logOpen = ref(false);
const logSource = ref<"update" | "startup">("update");
const logs = ref("");
const logError = ref("");
const logBusy = ref(false);
const follow = ref(true);
const output = ref<HTMLElement>();
const current = computed(() => activity.value.records[0]);
const selected = computed(() =>
  activity.value.records.find((r) => r.id === selectedId.value),
);
const recentRecords = computed(() => activity.value.records.slice(0, 3));
const activeRecord = computed(() => {
  const record = current.value;
  return record &&
    record.createdAt >= activity.value.startedAt &&
    ["PENDING", "RUNNING"].includes(record.state)
    ? record
    : undefined;
});
const controller = new AbortController();
let timer: ReturnType<typeof setInterval> | undefined;
let disposed = false;
let logVersion = 0;

function date(value?: number) {
  return value
    ? new Date(value).toLocaleString("zh-CN", { hour12: false })
    : "日期未记录";
}
function label(record: UpdateRecord) {
  if (record.state === "FAILED") return "更新失败";
  if (record.state === "SUCCESS") {
    if (activity.value.startedAt > (record.finishedAt || record.createdAt))
      return "服务已恢复 · 版本待核验";
    return (activity.value.serverTime || Date.now()) -
      (record.finishedAt || record.createdAt) >
      120000
      ? "重启尚未确认 · 请核查启动输出"
      : "更新包已就绪 · 等待重启";
  }
  if (activity.value.startedAt > record.createdAt)
    return "执行中断 · 请核查日志";
  return record.state === "PENDING" ? "等待更新" : "正在更新";
}
function tone(record: UpdateRecord) {
  return record.state === "FAILED"
    ? "failed"
    : record.state === "SUCCESS"
      ? "ready"
      : "pending";
}
function amount(record: UpdateRecord) {
  return Math.max(0, Math.min(100, record.progress || 0));
}
async function refreshLogs() {
  const id = selectedId.value;
  const source = logSource.value;
  if (!logOpen.value || !id) return;
  const version = ++logVersion;
  logBusy.value = true;
  try {
    const value = await api<string>(
      source === "startup"
        ? "/platform-update/startup-log"
        : `/platform-update/logs?recordId=${encodeURIComponent(id)}`,
      {
        signal: AbortSignal.any([
          controller.signal,
          AbortSignal.timeout(12000),
        ]),
      },
    );
    if (disposed || version !== logVersion) return;
    logs.value = value;
    logError.value = "";
    if (follow.value) {
      await nextTick();
      if (output.value) output.value.scrollTop = output.value.scrollHeight;
    }
  } catch (e) {
    if (!disposed && version === logVersion) logError.value = errorText(e);
  } finally {
    if (version === logVersion) logBusy.value = false;
  }
}
async function refresh() {
  if (disposed || refreshing.value) return;
  refreshing.value = true;
  try {
    const value = await api<Activity>("/platform-update/activity", {
      signal: AbortSignal.any([controller.signal, AbortSignal.timeout(12000)]),
    });
    if (disposed) return;
    activity.value = value;
    emit("lastUpdated", value.lastUpdatedAt ?? null);
    failure.value = "";
    if (!selectedId.value) selectedId.value = value.records[0]?.id || "";
    await refreshLogs();
  } catch {
    if (!disposed)
      failure.value =
        "暂时无法连接平台，正在重新连接。已有记录已保留；若刚提交更新，请勿重复上传。";
  } finally {
    refreshing.value = false;
    loading.value = false;
  }
}
function showLogs(record: UpdateRecord) {
  if (logOpen.value && selectedId.value === record.id) {
    logOpen.value = false;
    return;
  }
  selectedId.value = record.id;
  logOpen.value = true;
  logSource.value = "update";
  logs.value = "";
  logError.value = "";
  void refreshLogs();
}
function submitted(taskId: string) {
  selectedId.value = `task:${taskId}`;
  logOpen.value = true;
  logSource.value = "update";
  logs.value = "";
  void refresh();
}
watch(logSource, () => {
  logs.value = "";
  logError.value = "";
  void refreshLogs();
});
onMounted(() => {
  void refresh();
  timer = setInterval(() => {
    void refresh();
  }, 3000);
});
onBeforeUnmount(() => {
  disposed = true;
  controller.abort();
  clearInterval(timer);
});
defineExpose({ refresh, submitted });
</script>

<template>
  <div class="update-activity" aria-label="平台更新进度与记录">
    <header class="update-activity-head">
      <h3>更新动态</h3>
      <button
        type="button"
        class="button small"
        :disabled="refreshing"
        @click="refresh"
      >
        <RefreshCw :size="13" aria-hidden="true" />刷新
      </button>
    </header>
    <StatusNotice v-if="failure" variant="warning" :message="failure" />
    <p v-if="loading" class="update-empty" role="status">
      正在读取平台更新记录…
    </p>
    <p v-else-if="!current && !failure" class="update-empty">暂无更新记录</p>
    <ol
      v-if="recentRecords.length"
      class="update-records"
      aria-label="最近 3 条更新记录"
    >
      <li v-for="record in recentRecords" :key="record.id">
        <button
          type="button"
          class="update-record-row"
          :aria-expanded="logOpen && selectedId === record.id"
          :aria-label="`${record.fileName}，${date(record.createdAt)}，${label(record)}，查看日志`"
          :title="`查看日志：${record.fileName}`"
          @click="showLogs(record)"
        >
          <span class="update-record-info">
            <strong>{{ record.fileName }}</strong>
            <time
              :datetime="
                record.createdAt
                  ? new Date(record.createdAt).toISOString()
                  : undefined
              "
              >{{ date(record.createdAt) }}</time
            >
          </span>
          <span :class="['update-record-state', tone(record)]">
            {{ label(record)
            }}<template v-if="record === activeRecord">
              · {{ amount(record) }}%</template
            >
          </span>
          <Terminal :size="14" aria-hidden="true" />
        </button>
        <progress
          v-if="record === activeRecord"
          class="update-record-progress"
          :value="amount(record)"
          max="100"
          aria-label="平台更新执行进度"
        />
      </li>
    </ol>
    <section
      v-if="logOpen && selected"
      class="update-log"
      aria-label="平台更新日志"
    >
      <header class="update-log-head">
        <strong><Terminal :size="14" aria-hidden="true" />更新日志</strong>
        <button type="button" class="button small" @click="logOpen = false">
          <ChevronDown :size="13" aria-hidden="true" />收起
        </button>
      </header>
      <div class="update-log-context">
        {{ selected.fileName }} · {{ date(selected.createdAt) }}
        <template v-if="selected.finishedAt">
          · 结束于 {{ date(selected.finishedAt) }}</template
        >
      </div>
      <StatusNotice
        v-if="selected.error"
        variant="error"
        :message="selected.error"
      />
      <p
        v-else-if="selected.state !== 'SUCCESS' && selected.message"
        class="update-note"
      >
        {{ selected.message }}
      </p>
      <div class="update-log-tools">
        <div role="group" aria-label="日志类型">
          <button
            type="button"
            :aria-pressed="logSource === 'update'"
            @click="logSource = 'update'"
          >
            更新过程
          </button>
          <button
            type="button"
            :aria-pressed="logSource === 'startup'"
            @click="logSource = 'startup'"
          >
            启动输出（当前目录）
          </button>
        </div>
        <label><input v-model="follow" type="checkbox" />跟随输出</label>
      </div>
      <p v-if="logSource === 'startup'" class="update-note">
        当前配置目录中的累计启动输出，非所选历史任务专属日志。
      </p>
      <StatusNotice v-if="logError" variant="warning" :message="logError" />
      <pre ref="output" tabindex="0" aria-label="平台更新日志内容">{{
        logs || (logBusy ? "正在读取日志…" : "暂无输出，执行后将自动刷新。")
      }}</pre>
      <p class="update-note">每 3 秒刷新 · 仅显示日志尾部，最多 65,536 字符</p>
    </section>
  </div>
</template>

<style scoped>
.update-activity {
  min-width: 0;
}
.update-activity-head,
.update-log-head,
.update-log-tools {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
.update-activity-head {
  min-height: 36px;
  margin-bottom: 8px;
}
.update-activity h3 {
  margin: 0;
  font-size: 14px;
}
.update-empty,
.update-note {
  color: var(--muted);
  font-size: 12px;
  line-height: 1.65;
}
.update-empty {
  margin: 0;
}
.update-note {
  margin: 7px 0;
}
.update-records {
  list-style: none;
  margin: 0;
  padding: 0;
}
.update-records li {
  border-top: 1px solid var(--line);
}
.update-record-row {
  display: flex;
  align-items: center;
  gap: 8px;
  width: 100%;
  min-height: 44px;
  padding: 6px 4px;
  border: 0;
  border-radius: 4px;
  background: transparent;
  color: inherit;
  cursor: pointer;
  text-align: left;
}
.update-record-row:hover,
.update-record-row[aria-expanded="true"] {
  background: var(--feedback-info-bg);
}
.update-record-row > svg {
  flex: none;
  color: var(--muted);
}
.update-record-info {
  flex: 1;
  min-width: 0;
  display: grid;
  gap: 2px;
}
.update-record-info strong {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 12px;
  font-weight: 600;
}
.update-record-info time,
.update-record-state {
  color: var(--muted);
  font-size: 11px;
}
.update-record-state {
  max-width: 48%;
  text-align: end;
}
.update-record-state.failed {
  color: var(--danger);
}
.update-record-state.ready {
  color: var(--feedback-warning);
}
.update-record-progress {
  display: block;
  width: 100%;
  height: 4px;
  margin: 0 0 4px;
  accent-color: var(--blue);
}
.update-log {
  margin-top: 16px;
  padding-top: 14px;
  border-top: 1px solid var(--line);
}
.update-log-head strong {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
}
.update-log-context {
  color: var(--muted);
  font-size: 11px;
  overflow-wrap: anywhere;
  margin: 7px 0 10px;
}
.update-log-tools {
  flex-wrap: wrap;
  font-size: 11px;
}
.update-log-tools [role="group"] {
  display: flex;
  gap: 4px;
  flex-wrap: wrap;
}
.update-log-tools button {
  cursor: pointer;
  padding: 5px 7px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--muted);
  border-radius: 5px;
}
.update-log-tools button[aria-pressed="true"] {
  background: var(--feedback-info-bg);
  color: var(--feedback-info);
}
.update-log-tools label {
  display: flex;
  flex-direction: row;
  white-space: nowrap;
  align-items: center;
  gap: 5px;
  color: var(--muted);
}
.update-log-tools input {
  width: 13px;
  height: 13px;
  margin: 0;
}
.update-log pre {
  height: 240px;
  resize: vertical;
  overflow: auto;
  min-height: 120px;
  max-height: 560px;
  margin: 10px 0 0;
  padding: 12px;
  border-radius: 7px;
  background: #172033;
  color: #dce5f3;
  font:
    11px/1.7 "IBM Plex Mono",
    monospace;
  white-space: pre;
}
button:focus-visible,
pre:focus-visible {
  outline: 2px solid var(--blue);
  outline-offset: 3px;
}
</style>
