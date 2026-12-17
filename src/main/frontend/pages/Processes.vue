<script setup lang="ts">
import StatusNotice from "../components/StatusNotice.vue";
import Modal from "../components/Modal.vue";
import TrendChart from "../components/TrendChart.vue";
import { ref, onMounted, onBeforeUnmount, computed } from "vue";
import {
  Activity,
  History,
  RefreshCw,
  Search,
  Square,
  ShieldCheck,
} from "@lucide/vue";
import { api, json, bytes, percent, errorText } from "../api";
import type { Process } from "../types";
import { confirmAction, notify } from "../ui";
const processes = ref<Process[]>([]);
const error = ref("");
const loading = ref(false);
const search = ref("");
const sort = ref("memory");
const auto = ref(false);
const stopping = ref<number>();
const updated = ref<number>();
const monitorPath = "/system/process-monitors";
type MonitorSummary = {
  id: string;
  pid: number;
  identity: string;
  name: string;
  startedAt: number;
  endedAt: number | null;
  status: "ACTIVE" | "STOPPED" | "PROCESS_UNAVAILABLE";
};
type MonitorDetail = {
  summary: MonitorSummary;
  baselineThreads: number | null;
  samples: {
    timestamp: number;
    cpuPercent: number | null;
    memoryBytes: number;
    threads: number | null;
  }[];
  events: {
    type: "HIGH_CPU" | "THREAD_GROWTH";
    startedAt: number;
    recoveredAt: number | null;
    peak: number;
    hotThreads: {
      tid: number;
      name: string;
      state: string;
      cpuPercent: number;
    }[];
  }[];
};
type MonitorThread = {
  tid: number;
  name: string | null;
  state: string | null;
};
const monitorRecords = ref<MonitorSummary[]>([]);
const monitorsReady = ref(false);
const monitorError = ref("");
const monitorsLoading = ref(false);
const changing = ref(false);
const historyOpen = ref(false);
const detailId = ref("");
const monitorDetail = ref<MonitorDetail>();
const detailError = ref("");
const detailLoading = ref(false);
const monitorThreads = ref<MonitorThread[]>([]);
const threadError = ref("");
const threadLoading = ref(false);
type Metric = "cpuPercent" | "memoryBytes" | "threads";
const metric = ref<Metric>("cpuPercent");
const metrics = {
  cpuPercent: { name: "区间 CPU", unit: "%", color: "#2563eb" },
  memoryBytes: { name: "常驻物理内存", unit: "MiB", color: "#0f766e" },
  threads: { name: "线程数", unit: "个", color: "#7c3aed" },
};
const monitorStatuses = {
  ACTIVE: "监控中",
  STOPPED: "已手动关闭",
  PROCESS_UNAVAILABLE: "进程已退出或不可见",
};
const activeMonitors = computed(
  () =>
    new Map(
      monitorRecords.value
        .filter((item) => item.status === "ACTIVE")
        .map((item) => [item.identity, item]),
    ),
);
const samples = computed(() => monitorDetail.value?.samples ?? []);
const latestSample = computed(() => samples.value[samples.value.length - 1]);
const chartTimes = computed(() =>
  samples.value.map((point) => point.timestamp),
);
const chartSeries = computed(() => [
  {
    ...metrics[metric.value],
    values: samples.value.map((point) =>
      metric.value === "memoryBytes"
        ? point.memoryBytes / 1024 ** 2
        : point[metric.value],
    ),
  },
]);
let listRevision = 0;
let detailRevision = 0;
let threadRevision = 0;
let timer: ReturnType<typeof setInterval>;
let alive = true;
const filtered = computed(() =>
  processes.value.filter((p) =>
    [
      p.name,
      p.applicationName,
      p.commandSummary,
      p.executablePath,
      p.workingDirectory,
      p.pid,
      p.parentPid,
      p.user,
    ]
      .join(" ")
      .toLowerCase()
      .includes(search.value.toLowerCase()),
  ),
);
async function load() {
  if (loading.value) return;
  void loadMonitors();
  loading.value = true;
  try {
    const data = await api<Process[]>(
      "/system/processes?sort=" + sort.value,
      {},
      "system",
    );
    if (!alive) return;
    processes.value = data;
    updated.value = Date.now();
    error.value = "";
  } catch (e) {
    error.value = errorText(e);
  } finally {
    loading.value = false;
  }
}
async function loadMonitors() {
  if (changing.value || monitorsLoading.value) return;
  const revision = ++listRevision;
  monitorsLoading.value = true;
  try {
    const result = await api<MonitorSummary[]>(monitorPath, {}, "system");
    if (!alive || revision !== listRevision) return;
    monitorRecords.value = result;
    monitorError.value = "";
    monitorsReady.value = true;
  } catch (e) {
    if (alive && revision === listRevision) monitorError.value = errorText(e);
  } finally {
    if (revision === listRevision) monitorsLoading.value = false;
  }
}
async function setMonitoring(process?: Process, current?: MonitorSummary) {
  if (changing.value || (!process && !current)) return;
  ++listRevision;
  monitorsLoading.value = false;
  changing.value = true;
  try {
    const saved = current
      ? await api<MonitorSummary>(
          monitorPath + "/" + current.id + "/stop",
          json("POST", {}),
          "system",
        )
      : await api<MonitorSummary>(
          monitorPath,
          json("POST", { pid: process!.pid, identity: process!.identity }),
          "system",
        );
    if (!alive) return;
    monitorRecords.value = [
      saved,
      ...monitorRecords.value.filter((item) => item.id !== saved.id),
    ];
    notify(current ? "监控已关闭，记录可在监控历史中查看" : "监控已开启");
    if (detailId.value === saved.id) await loadDetail(saved.id);
  } catch (e) {
    if (alive) notify(errorText(e), true);
  } finally {
    changing.value = false;
    if (alive) void loadMonitors();
  }
}
async function loadDetail(id: string) {
  if (detailId.value !== id) {
    monitorDetail.value = undefined;
    metric.value = "cpuPercent";
    monitorThreads.value = [];
  }
  detailId.value = id;
  const revision = ++detailRevision;
  detailLoading.value = true;
  detailError.value = "";
  try {
    const result = await api<MonitorDetail>(
      monitorPath + "/" + id,
      {},
      "system",
    );
    if (alive && revision === detailRevision) {
      monitorDetail.value = result;
      await loadThreads(id);
    }
  } catch (e) {
    if (alive && revision === detailRevision) detailError.value = errorText(e);
  } finally {
    if (revision === detailRevision) detailLoading.value = false;
  }
}
async function loadThreads(id: string) {
  const revision = ++threadRevision;
  threadLoading.value = true;
  threadError.value = "";
  try {
    const result = await api<MonitorThread[]>(
      monitorPath + "/" + id + "/threads",
      {},
      "system",
    );
    if (alive && revision === threadRevision) monitorThreads.value = result;
  } catch (e) {
    if (alive && revision === threadRevision) threadError.value = errorText(e);
  } finally {
    if (revision === threadRevision) threadLoading.value = false;
  }
}
function showHistory() {
  historyOpen.value = true;
  void loadMonitors();
}
function clearDetail() {
  ++detailRevision;
  ++threadRevision;
  detailId.value = "";
  monitorDetail.value = undefined;
  monitorThreads.value = [];
  detailError.value = "";
  threadError.value = "";
  detailLoading.value = false;
  threadLoading.value = false;
}
function closeHistory() {
  historyOpen.value = false;
  clearDetail();
}
function time(timestamp: number) {
  return new Date(timestamp).toLocaleString();
}
async function stop(p: Process) {
  if (
    !(await confirmAction(
      "停止进程",
      `确认停止 ${p.applicationName || p.name}（${p.name}，PID ${p.pid}）？相关服务可能中断。后端会重新校验创建时间，禁止停止平台自身及祖先进程。`,
      "停止进程",
    ))
  )
    return;
  stopping.value = p.pid;
  try {
    await api(
      "/system/processes/stop",
      json("POST", { pid: p.pid, identity: p.identity, confirmed: true }),
      "system",
    );
    notify("已提交正常终止信号，请检查进程是否退出");
    await load();
  } catch (e) {
    notify(errorText(e), true);
  } finally {
    stopping.value = undefined;
  }
}
onMounted(() => {
  void load();
  timer = setInterval(() => {
    if (auto.value && !document.hidden) {
      void load();
      if (detailId.value && monitorDetail.value?.summary.status === "ACTIVE") {
        void loadThreads(detailId.value);
      }
    }
  }, 5000);
});
onBeforeUnmount(() => {
  alive = false;
  clearInterval(timer);
});
</script>
<template>
  <Teleport to="#page-actions"
    ><div class="actions">
      <label class="check-label"
        ><input type="checkbox" v-model="auto" />自动刷新</label
      ><button class="button" :disabled="loading" @click="load">
        <RefreshCw :size="15" />刷新
      </button>
      <button class="button" @click="showHistory">
        <History :size="15" />监控历史
      </button>
    </div></Teleport
  >
  <StatusNotice v-if="monitorError && !historyOpen" variant="error">
    读取监控状态失败：{{ monitorError }}
    <template #actions
      ><button class="text-button" @click="loadMonitors">重试</button></template
    >
  </StatusNotice>
  <StatusNotice variant="info"
    >CPU
    为进程生命周期平均值，按逻辑核心归一化；内存为常驻物理内存。最多显示排序后的
    500 项。</StatusNotice
  >
  <StatusNotice v-if="error" variant="error"
    >{{ error
    }}<template #actions
      ><button class="text-button" @click="load">重试</button></template
    ></StatusNotice
  >
  <section class="panel">
    <div class="table-toolbar">
      <div class="search-box">
        <Search :size="17" /><input
          v-model="search"
          placeholder="搜索应用、命令、目录、PID 或用户"
          aria-label="搜索进程"
        />
      </div>
      <div class="actions">
        <span v-if="updated" class="help"
          >更新于 {{ new Date(updated).toLocaleTimeString() }}</span
        ><select v-model="sort" aria-label="排序方式" @change="load">
          <option value="memory">按内存排序</option>
          <option value="cpu">按 CPU 排序</option>
          <option value="pid">按 PID 排序</option>
          <option value="name">按名称排序</option>
        </select>
      </div>
    </div>
    <div v-if="loading && !processes.length" class="loading-panel">
      正在读取进程快照…
    </div>
    <div class="table-wrap" v-else-if="filtered.length">
      <table class="process-table">
        <thead>
          <tr>
            <th>进程名称</th>
            <th>PID / PPID</th>
            <th>用户</th>
            <th>CPU</th>
            <th>物理内存</th>
            <th>线程</th>
            <th>状态</th>
            <th class="right">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="p in filtered" :key="p.identity">
            <td>
              <div class="process-identity">
                <div class="process-title">
                  <Activity :size="17" class="blue" aria-hidden="true" /><strong
                    :title="p.applicationName || p.name"
                    >{{ p.applicationName || p.name }}</strong
                  ><span
                    v-if="p.applicationName && p.applicationName !== p.name"
                    class="process-executable"
                    >{{ p.name }}</span
                  >
                </div>
                <code
                  v-if="p.commandSummary"
                  class="process-command"
                  :title="p.commandSummary"
                  >{{ p.commandSummary }}</code
                >
                <details class="process-details">
                  <summary
                    :aria-label="
                      '查看进程详情：' +
                      (p.applicationName || p.name) +
                      '，PID ' +
                      p.pid
                    "
                  >
                    进程详情
                  </summary>
                  <dl>
                    <dt>可执行文件</dt>
                    <dd>{{ p.executablePath || "系统未提供或无权限读取" }}</dd>
                    <dt>工作目录</dt>
                    <dd>
                      {{ p.workingDirectory || "系统未提供或无权限读取" }}
                    </dd>
                    <dt>启动时间</dt>
                    <dd>
                      {{
                        p.startTime > 0
                          ? new Date(p.startTime).toLocaleString()
                          : "系统未提供"
                      }}
                    </dd>
                    <dt>安全启动摘要</dt>
                    <dd>{{ p.commandSummary || "暂无可用摘要" }}</dd>
                  </dl>
                  <p>
                    仅展示应用入口和白名单参数，不返回完整命令行或环境变量。
                  </p>
                </details>
              </div>
            </td>
            <td>
              <code>{{ p.pid }} / {{ p.parentPid }}</code>
            </td>
            <td>{{ p.user || "—" }}</td>
            <td>{{ percent(p.cpuPercent) }}</td>
            <td>{{ bytes(p.memoryBytes) }}</td>
            <td>{{ p.threads }}</td>
            <td>
              <span
                class="badge"
                :class="p.state === 'RUNNING' ? 'good' : ''"
                >{{ p.state }}</span
              >
            </td>
            <td>
              <div class="row-actions">
                <span v-if="p.protectedProcess" class="protected"
                  ><ShieldCheck :size="15" />已保护</span
                ><button
                  v-else
                  class="text-button danger-text"
                  :disabled="stopping != null"
                  @click="stop(p)"
                >
                  <Square :size="13" />{{
                    stopping === p.pid ? "停止中…" : "停止"
                  }}
                </button>
                <button
                  class="text-button"
                  :disabled="!monitorsReady || changing || p.startTime <= 0"
                  :aria-pressed="activeMonitors.has(p.identity)"
                  :aria-label="
                    (activeMonitors.has(p.identity) ? '关闭监控' : '开启监控') +
                    '，PID ' +
                    p.pid
                  "
                  @click="setMonitoring(p, activeMonitors.get(p.identity))"
                >
                  {{ activeMonitors.has(p.identity) ? "关闭监控" : "开启监控" }}
                </button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <div v-else class="empty">
      <Activity :size="38" /><strong>{{
        updated ? "没有匹配的进程" : "连接服务器进程管理"
      }}</strong>
      <p>
        {{ updated ? "尝试其他关键字。" : "读取当前服务器的真实进程。" }}
      </p>
    </div>
    <div class="table-footer">
      <span>{{ filtered.length }} 个进程</span
      ><span>正常终止 · 无强制结束 · 校验 PID 创建身份</span>
    </div>
  </section>
  <Modal v-if="historyOpen" title="监控历史" wide @close="closeHistory">
    <template #header-actions>
      <button
        v-if="detailId"
        class="button"
        @click="
          clearDetail();
          loadMonitors();
        "
      >
        返回列表
      </button>
      <button
        class="button"
        :disabled="detailId ? detailLoading : monitorsLoading"
        @click="detailId ? loadDetail(detailId) : loadMonitors()"
      >
        <RefreshCw :size="15" />刷新
      </button>
    </template>
    <template v-if="!detailId">
      <StatusNotice v-if="monitorError" variant="error">{{
        monitorError
      }}</StatusNotice>
      <div v-if="monitorsLoading && !monitorsReady" class="loading-panel">
        正在读取监控记录…
      </div>
      <div v-else-if="monitorRecords.length" class="table-wrap">
        <table>
          <thead>
            <tr>
              <th>进程</th>
              <th>开始时间</th>
              <th>结束时间</th>
              <th>状态</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="item in monitorRecords" :key="item.id">
              <td>
                <strong>{{ item.name }}</strong
                ><br /><span class="help">PID {{ item.pid }}</span>
              </td>
              <td>{{ time(item.startedAt) }}</td>
              <td>{{ item.endedAt == null ? "—" : time(item.endedAt) }}</td>
              <td>
                <span
                  class="badge"
                  :class="{ good: item.status === 'ACTIVE' }"
                  >{{ monitorStatuses[item.status] }}</span
                >
              </td>
              <td>
                <button class="text-button" @click="loadDetail(item.id)">
                  查看记录
                </button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-else-if="monitorsReady && !monitorError" class="empty">
        <History :size="32" /><strong>暂无监控记录</strong>
        <p>在进程列表开启监控后，进程退出也可以在这里查看记录。</p>
      </div>
    </template>
    <template v-else>
      <StatusNotice v-if="detailError" variant="error">{{
        detailError
      }}</StatusNotice>
      <div v-if="detailLoading && !monitorDetail" class="loading-panel">
        正在读取监控详情…
      </div>
      <div v-if="monitorDetail" class="monitor-detail">
        <div class="table-toolbar">
          <div>
            <strong
              >{{ monitorDetail.summary.name }} · PID
              {{ monitorDetail.summary.pid }}</strong
            >
            <div class="help">
              {{ time(monitorDetail.summary.startedAt) }} 开启
              <template v-if="monitorDetail.summary.endedAt != null">
                · {{ time(monitorDetail.summary.endedAt) }} 结束</template
              >
              · {{ monitorStatuses[monitorDetail.summary.status] }}
            </div>
          </div>
          <button
            v-if="monitorDetail.summary.status === 'ACTIVE'"
            class="button"
            :disabled="changing"
            @click="setMonitoring(undefined, monitorDetail.summary)"
          >
            关闭监控
          </button>
        </div>
        <section class="panel monitor-metrics" aria-label="采样趋势">
          <div class="table-toolbar">
            <strong>采样趋势</strong>
            <select v-model="metric" aria-label="监控指标">
              <option v-for="(value, key) in metrics" :key="key" :value="key">
                {{ value.name }}
              </option>
            </select>
          </div>
          <TrendChart
            v-if="samples.length > 1"
            :times="chartTimes"
            :series="chartSeries"
            :unit="metrics[metric].unit"
            show-single-point
          />
          <p v-if="latestSample" class="monitor-note help">
            最近采样 {{ time(latestSample.timestamp) }} · CPU
            {{
              latestSample.cpuPercent == null
                ? "—"
                : percent(latestSample.cpuPercent)
            }}
            · 内存 {{ bytes(latestSample.memoryBytes) }} · 线程
            {{ latestSample.threads ?? "—" }}
          </p>
          <p class="monitor-note help">
            约每 10 秒采样，保留最近 360 个点。CPU 按单个逻辑核计量，100%
            表示占满一个核。
          </p>
        </section>
        <section class="panel" aria-label="线程列表">
          <div class="table-toolbar">
            <strong>当前线程</strong>
            <button
              class="button"
              :disabled="threadLoading"
              @click="loadThreads(detailId)"
            >
              <RefreshCw :size="15" />刷新线程
            </button>
          </div>
          <StatusNotice v-if="threadError" variant="error">
            {{ threadError }}
            <template #actions
              ><button class="text-button" @click="loadThreads(detailId)">
                重试
              </button></template
            >
          </StatusNotice>
          <div
            v-if="threadLoading && !monitorThreads.length"
            class="loading-panel"
          >
            正在读取线程列表…
          </div>
          <div v-else-if="monitorThreads.length" class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>线程名称</th>
                  <th>TID</th>
                  <th>状态</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="thread in monitorThreads" :key="thread.tid">
                  <td>
                    <code>{{ thread.name || "未命名线程" }}</code>
                  </td>
                  <td><code>{{ thread.tid }}</code></td>
                  <td>{{ thread.state || "系统未提供" }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else class="monitor-note help">
            当前记录没有可读取的实时线程，进程结束后也不会继续提供线程列表。
          </p>
          <p class="monitor-note help">
            这里只能读取线程名称、TID 和运行状态。通用进程监控无法获取线程正在执行的业务代码。
          </p>
        </section>
        <section class="panel" aria-label="异常记录">
          <div class="table-toolbar"><strong>异常记录</strong></div>
          <p v-if="!monitorDetail.events.length" class="monitor-note help">
            暂无异常记录。
          </p>
          <div v-else class="table-wrap">
            <table>
              <thead>
                <tr>
                  <th>异常</th>
                  <th>开始时间</th>
                  <th>恢复时间</th>
                  <th>峰值</th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="event in [...monitorDetail.events].reverse()"
                  :key="event.type + event.startedAt"
                >
                  <td>
                    <strong>{{
                      event.type === "HIGH_CPU"
                        ? "CPU 持续偏高"
                        : "线程数异常增长"
                    }}</strong>
                    <details v-if="event.hotThreads.length">
                      <summary>热点线程</summary>
                      <ul>
                        <li
                          v-for="thread in event.hotThreads"
                          :key="thread.tid"
                        >
                          {{ thread.name || "线程" }}（TID {{ thread.tid }}） ·
                          {{ thread.state }} · {{ percent(thread.cpuPercent) }}
                        </li>
                      </ul>
                    </details>
                  </td>
                  <td>{{ time(event.startedAt) }}</td>
                  <td>
                    {{
                      event.recoveredAt != null
                        ? time(event.recoveredAt)
                        : monitorDetail.summary.endedAt != null
                          ? "结束前未观测到恢复"
                          : "尚未观测到恢复"
                    }}
                  </td>
                  <td>
                    {{
                      event.type === "HIGH_CPU"
                        ? percent(event.peak)
                        : event.peak + " 个线程"
                    }}
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <p
            v-if="monitorDetail.baselineThreads != null"
            class="monitor-note help"
          >
            线程基线 {{ monitorDetail.baselineThreads }} 个。超过基线至少 16
            个且增幅达到 50%，持续 5 分钟时记录异常，可用于排查疑似泄漏。
          </p>
        </section>
      </div>
    </template>
  </Modal>
</template>
<style scoped>
.monitor-detail {
  display: grid;
  gap: 12px;
}
.monitor-note {
  margin: 10px 16px 14px;
}
</style>
