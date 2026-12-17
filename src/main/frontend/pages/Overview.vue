<script setup lang="ts">
import StatusNotice from "../components/StatusNotice.vue";
import { ref, computed, onMounted, onBeforeUnmount } from "vue";
import {
  RefreshCw,
  ArrowUpRight,
  ArrowUp,
  ArrowDown,
  Server,
  Clock3,
  Cpu,
  HardDrive,
  Database,
  Activity,
  Boxes,
  Package,
  Monitor,
  CheckCircle2,
  Pause,
  Play,
} from "@lucide/vue";
import { api, bytes, percent, errorText } from "../api";
import type { Metric, Config, Deployment, Artifact } from "../types";
import TrendChart from "../components/TrendChart.vue";
const history = ref<Metric[]>([]);
const configs = ref<Config[]>([]);
const deployments = ref<Deployment[]>([]);
const artifacts = ref<Artifact[]>([]);
const databases = ref<unknown[]>([]);
const error = ref("");
const businessError = ref("");
const busy = ref(false);
const paused = ref(false);
const tab = ref("network");
const nic = ref("all");
const mount = ref("");
const clock = ref(Date.now());
let timer: ReturnType<typeof setInterval>;
let ticker: ReturnType<typeof setInterval>;
let mounted = true;
const metric = computed(() => history.value[history.value.length - 1]);
const disk = computed(
  () =>
    metric.value?.disks.find((d) => d.mount === mount.value) ??
    metric.value?.disks[0],
);
const stale = computed(() =>
  metric.value ? clock.value - metric.value.timestamp > 15000 : true,
);
const counts = computed(() => [
  { label: "服务总数", value: configs.value.length, icon: Boxes },
  { label: "数据库", value: databases.value.length, icon: Database },
  { label: "部署资源", value: artifacts.value.length, icon: Package },
  { label: "发布记录", value: deployments.value.length, icon: CheckCircle2 },
]);
const gauges = computed(() => [
  {
    name: "负载",
    value:
      metric.value?.load1 == null
        ? null
        : Math.min(
            100,
            (metric.value.load1 / Math.max(1, metric.value.logicalCores)) * 100,
          ),
    detail:
      metric.value?.load1 == null
        ? "当前系统未提供负载均值"
        : `1 / 5 / 15 分钟：${[metric.value.load1, metric.value.load5, metric.value.load15].map((n) => n?.toFixed(2) ?? "—").join(" / ")}`,
    caption: "按逻辑核心归一化",
    icon: Activity,
  },
  {
    name: "CPU",
    value: metric.value?.cpuPercent,
    detail: metric.value
      ? `${metric.value.physicalCores} 物理核 / ${metric.value.logicalCores} 逻辑核`
      : "等待采样",
    caption: "处理器使用率",
    icon: Cpu,
  },
  {
    name: "内存",
    value: metric.value?.memoryPercent,
    detail: `${bytes(metric.value?.memoryUsed)} / ${bytes(metric.value?.memoryTotal)}`,
    caption: "操作系统物理内存",
    icon: Database,
  },
  {
    name: "磁盘",
    value: disk.value?.percent,
    detail: `${bytes(disk.value?.used)} / ${bytes(disk.value?.total)}`,
    caption: disk.value?.mount ?? "挂载点不可用",
    icon: HardDrive,
  },
]);
const chart = computed(() => {
  const points = history.value;
  const net = (p: Metric, key: "sentPerSecond" | "receivedPerSecond") =>
    nic.value === "all"
      ? key === "sentPerSecond"
        ? p.networkSentPerSecond
        : p.networkReceivedPerSecond
      : (p.networks.find((n) => n.name === nic.value)?.[key] ?? null);
  const value = (n: number | null | undefined) => (n == null ? null : n / 1024);
  return tab.value === "network"
    ? [
        {
          name: "上行",
          color: "#315efb",
          values: points.map((p) => value(net(p, "sentPerSecond"))),
        },
        {
          name: "下行",
          color: "#33aa8c",
          values: points.map((p) => value(net(p, "receivedPerSecond"))),
        },
      ]
    : tab.value === "disk"
      ? [
          {
            name: "读取",
            color: "#315efb",
            values: points.map((p) => value(p.diskReadPerSecond)),
          },
          {
            name: "写入",
            color: "#ed9a39",
            values: points.map((p) => value(p.diskWritePerSecond)),
          },
        ]
      : [
          {
            name: "CPU",
            color: "#315efb",
            values: points.map((p) => p.cpuPercent),
          },
          {
            name: "内存",
            color: "#33aa8c",
            values: points.map((p) => p.memoryPercent),
          },
        ];
});
const uptime = computed(() => {
  const s = metric.value?.uptime;
  if (s == null) return "—";
  return `${Math.floor(s / 86400)} 天 ${Math.floor((s % 86400) / 3600)} 小时 ${Math.floor((s % 3600) / 60)} 分钟`;
});
async function refresh() {
  if (busy.value) return;
  busy.value = true;
  try {
    const result = await api<Metric[]>("/system/metrics");
    if (!mounted) return;
    history.value = result;
    error.value = "";
  } catch (e) {
    if (mounted) error.value = errorText(e);
  } finally {
    busy.value = false;
  }
}
async function business() {
  try {
    const [c, d, a, db] = await Promise.all([
      api<Config[]>("/configs"),
      api<Deployment[]>("/deployments"),
      api<Artifact[]>("/files"),
      api<unknown[]>("/databases"),
    ]);
    if (!mounted) return;
    configs.value = c.filter((x) => x.code !== "quick-deploy-platform");
    deployments.value = d;
    artifacts.value = a;
    databases.value = db;
    businessError.value = "";
  } catch (e) {
    businessError.value = errorText(e);
  }
}
function visibility() {
  if (!document.hidden && !paused.value) void refresh();
}
onMounted(() => {
  void refresh();
  void business();
  timer = setInterval(() => {
    if (!document.hidden && !paused.value) void refresh();
  }, 3000);
  ticker = setInterval(() => (clock.value = Date.now()), 1000);
  document.addEventListener("visibilitychange", visibility);
});
onBeforeUnmount(() => {
  mounted = false;
  clearInterval(timer);
  clearInterval(ticker);
  document.removeEventListener("visibilitychange", visibility);
});
</script>
<template>
  <Teleport to="#page-actions"
    ><div class="actions">
      <span class="live-label" :class="{ muted: paused || stale }"
        ><i class="dot" :class="paused || stale ? 'neutral' : 'success'"></i
        >{{
          paused ? "已暂停刷新" : stale ? "等待实时数据" : "每 3 秒更新"
        }}</span
      ><button
        class="button icon-only"
        :aria-label="paused ? '恢复刷新' : '暂停刷新'"
        @click="
          paused = !paused;
          !paused && refresh();
        "
      >
        <Play v-if="paused" :size="16" /><Pause v-else :size="16" /></button
      ><button
        class="button"
        :disabled="busy"
        @click="
          refresh();
          business();
        "
      >
        <RefreshCw :size="15" :class="{ spinning: busy }" />刷新
      </button>
    </div></Teleport
  >
  <StatusNotice v-if="error" variant="error"
    >{{ error }}；现有数据不会被清空。<template #actions
      ><button class="text-button" @click="refresh">重试</button></template
    ></StatusNotice
  >
  <StatusNotice v-if="businessError" variant="warning"
    >业务统计暂不可用：{{ businessError
    }}<template #actions
      ><button class="text-button" @click="business">重试</button></template
    ></StatusNotice
  >
  <div v-if="!metric && !error" class="loading-panel">
    正在读取服务器真实状态…
  </div>
  <div class="overview-layout">
    <div class="overview-main">
      <section class="panel summary-panel">
        <div class="section-head">
          <h2>工作空间</h2>
          <RouterLink to="/projects" class="text-link"
            >管理服务<ArrowUpRight :size="14"
          /></RouterLink>
        </div>
        <div class="summary-grid">
          <RouterLink
            v-for="count in counts"
            :key="count.label"
            :to="
              count.label === '部署资源'
                ? '/projects?tab=resources'
                : count.label === '数据库'
                  ? '/databases/connections'
                  : count.label === '发布记录'
                    ? '/history'
                    : '/projects'
            "
            class="summary-item"
            ><component :is="count.icon" :size="18" /><span>{{
              count.label
            }}</span
            ><strong>{{
              businessError ? "—" : count.value
            }}</strong></RouterLink
          >
        </div>
      </section>
      <section class="panel status-panel">
        <div class="section-head">
          <h2>资源状态</h2>
          <select v-model="mount" aria-label="选择磁盘挂载点">
            <option value="">默认磁盘</option>
            <option v-for="d in metric?.disks" :key="d.mount" :value="d.mount">
              {{ d.mount }}
            </option>
          </select>
        </div>
        <div class="gauges">
          <article v-for="g in gauges" :key="g.name" class="gauge-item">
            <div
              class="gauge"
              :class="{
                warning: (g.value ?? 0) > 80,
                danger: (g.value ?? 0) > 95,
              }"
              :style="{ '--value': Math.max(0, Math.min(100, g.value ?? 0)) }"
            >
              <svg viewBox="0 0 120 120" aria-hidden="true">
                <circle class="gauge-track" cx="60" cy="60" r="51" />
                <circle
                  class="gauge-fill"
                  cx="60"
                  cy="60"
                  r="51"
                  :stroke-dasharray="`${(g.value ?? 0) * 3.2044} 320.44`"
                />
              </svg>
              <div class="gauge-value">
                <strong
                  >{{ g.value == null ? "—" : g.value.toFixed(1)
                  }}<small v-if="g.value != null">%</small></strong
                ><span>{{ g.name }}</span>
              </div>
            </div>
            <p class="gauge-detail">{{ g.detail }}</p>
            <span class="caption">{{ g.caption }}</span>
          </article>
        </div>
        <StatusNotice
          v-if="metric?.warnings.length"
          variant="warning"
          class="overview-notice"
        >
          {{ metric.warnings.join("；") }}
        </StatusNotice>
        <StatusNotice
          v-if="stale && metric"
          variant="warning"
          class="overview-notice"
        >
          数据已超过 15 秒未更新，最后采样
          {{ new Date(metric.timestamp).toLocaleTimeString() }}
        </StatusNotice>
      </section>
      <section class="panel monitor-panel">
        <div class="section-head">
          <h2>实时监控</h2>
          <div class="actions">
            <div class="segmented" role="group" aria-label="监控指标">
              <button
                v-for="item in [
                  { id: 'network', label: '网络流量' },
                  { id: 'disk', label: '磁盘 IO' },
                  { id: 'cpu', label: 'CPU / 内存' },
                ]"
                :key="item.id"
                :class="{ selected: tab === item.id }"
                @click="tab = item.id"
              >
                {{ item.label }}
              </button>
            </div>
            <select
              v-if="tab === 'network'"
              v-model="nic"
              aria-label="选择网卡"
            >
              <option value="all">全部网卡</option>
              <option
                v-for="n in metric?.networks"
                :key="n.name"
                :value="n.name"
              >
                {{ n.name }}
              </option>
            </select>
          </div>
        </div>
        <div class="monitor-stats" v-if="tab === 'network'">
          <span
            ><ArrowUp :size="13" />上行
            <b
              >{{
                bytes(
                  nic === "all"
                    ? metric?.networkSentPerSecond
                    : metric?.networks.find((n) => n.name === nic)
                        ?.sentPerSecond,
                )
              }}/s</b
            ></span
          ><span
            ><ArrowDown :size="13" />下行
            <b
              >{{
                bytes(
                  nic === "all"
                    ? metric?.networkReceivedPerSecond
                    : metric?.networks.find((n) => n.name === nic)
                        ?.receivedPerSecond,
                )
              }}/s</b
            ></span
          ><span
            >累计发送 <b>{{ bytes(metric?.networkSent) }}</b></span
          ><span
            >累计接收 <b>{{ bytes(metric?.networkReceived) }}</b></span
          >
        </div>
        <div class="monitor-stats" v-else-if="tab === 'disk'">
          <span
            >读取 <b>{{ bytes(metric?.diskReadPerSecond) }}/s</b></span
          ><span
            >写入 <b>{{ bytes(metric?.diskWritePerSecond) }}/s</b></span
          >
        </div>
        <div class="monitor-stats" v-else>
          <span
            >CPU <b>{{ percent(metric?.cpuPercent) }}</b></span
          ><span
            >内存 <b>{{ percent(metric?.memoryPercent) }}</b></span
          >
        </div>
        <TrendChart
          :times="history.map((p) => p.timestamp)"
          :series="chart"
          :unit="tab === 'cpu' ? '%' : 'KB/s'"
        />
        <div class="chart-footer">
          <Clock3 :size="13" />最近 {{ history.length }} 个采样 · 最多保留 180
          个，重启清空<span v-if="metric?.samplingDurationMillis != null">
            · 采样耗时 {{ metric.samplingDurationMillis.toFixed(1) }} ms</span
          ><span v-if="history.length < 2"> · 正在等待下一次采样</span>
        </div>
      </section>
    </div>
    <aside class="overview-side">
      <section class="panel">
        <div class="section-head">
          <h2>服务器信息</h2>
          <Server :size="17" class="muted" />
        </div>
        <div class="host-title">
          <span class="host-icon"><Server :size="24" /></span>
          <div>
            <strong>{{ metric?.hostname || "读取中" }}</strong
            ><span :class="stale ? 'muted' : 'success-text'">{{
              stale ? "采样待更新" : "正在采集"
            }}</span>
          </div>
        </div>
        <dl class="info-list">
          <div>
            <dt>操作系统</dt>
            <dd>{{ metric?.operatingSystem || "—" }}</dd>
          </div>
          <div>
            <dt>处理器</dt>
            <dd>{{ metric?.cpuModel || "—" }}</dd>
          </div>
          <div>
            <dt>系统架构</dt>
            <dd>{{ metric?.architecture || "—" }}</dd>
          </div>
          <div>
            <dt>运行时间</dt>
            <dd>{{ uptime }}</dd>
          </div>
          <div>
            <dt>Swap</dt>
            <dd>
              {{ bytes(metric?.swapUsed) }} / {{ bytes(metric?.swapTotal) }}
            </dd>
          </div>
          <div>
            <dt>采集范围</dt>
            <dd>
              {{
                metric?.scope === "container-visible"
                  ? "容器可见系统（非完整宿主机）"
                  : "当前操作系统"
              }}
            </dd>
          </div>
        </dl>
        <div class="interface-list">
          <div
            v-for="n in metric?.networks.filter((n) => n.addresses.length)"
            :key="n.name"
          >
            <span class="dot success"></span><b>{{ n.name }}</b
            ><code>{{ n.addresses.join(", ") }}</code>
          </div>
        </div>
      </section>
      <section class="panel recent-panel">
        <div class="section-head">
          <h2>最近发布</h2>
          <RouterLink to="/history" class="text-link"
            >全部<ArrowUpRight :size="14"
          /></RouterLink>
        </div>
        <div v-if="!deployments.length" class="empty compact">
          <Package :size="30" /><strong>{{
            businessError ? "发布记录未加载" : "还没有发布记录"
          }}</strong>
          <p>上传制品并关联服务后，即可在这里查看部署资源。</p>
          <RouterLink to="/projects?tab=resources" class="button">前往部署资源</RouterLink>
        </div>
        <RouterLink
          v-for="d in deployments.slice(0, 5)"
          :key="d.id"
          to="/history"
          class="deployment-row"
          ><span class="deployment-icon"><Package :size="17" /></span>
          <div>
            <strong>{{ d.fileName }}</strong
            ><span>{{ d.deployTimeText }}</span>
          </div>
          <span
            class="badge"
            :class="
              d.status === 'SUCCESS'
                ? 'good'
                : d.status === 'FAILED'
                  ? 'bad'
                  : ''
            "
            >{{ d.statusText || d.status }}</span
          ></RouterLink
        >
      </section>
    </aside>
  </div>
</template>
