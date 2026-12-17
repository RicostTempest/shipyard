<script setup lang="ts">
import StatusNotice from "../components/StatusNotice.vue";
import { computed, onMounted, onBeforeUnmount, ref } from "vue";
import {
  HardDrive,
  RefreshCw,
  Search,
  FolderOpen,
  ChevronDown,
  ChevronUp,
} from "@lucide/vue";
import { api, bytes, credentials, errorText, percent } from "../api";
import type { Metric } from "../types";
const snapshot = ref<Metric>();
const loading = ref(false);
const error = ref("");
const search = ref("");
const auto = ref(true);
const expanded = ref<string[]>([]);
let alive = true;
let timer: ReturnType<typeof setInterval>;
const filesystems = computed(() =>
  (snapshot.value?.disks ?? []).filter((d) =>
    [d.name, d.mount, d.volume, d.type]
      .join(" ")
      .toLowerCase()
      .includes(search.value.toLowerCase()),
  ),
);
const devices = computed(() =>
  (snapshot.value?.physicalDisks ?? []).filter((d) =>
    [d.name, d.model, ...d.partitions.map((p) => p.mount)]
      .join(" ")
      .toLowerCase()
      .includes(search.value.toLowerCase()),
  ),
);
function toggle(name: string) {
  expanded.value = expanded.value.includes(name)
    ? expanded.value.filter((n) => n !== name)
    : [...expanded.value, name];
}
async function load() {
  if (loading.value) return;
  loading.value = true;
  try {
    const data = await api<Metric>("/system/disks", {}, "system");
    if (!alive) return;
    snapshot.value = data;
    error.value = "";
  } catch (e) {
    if (alive) error.value = errorText(e);
  } finally {
    if (alive) loading.value = false;
  }
}
onMounted(() => {
  void load();
  timer = setInterval(() => {
    if (auto.value && !document.hidden) void load();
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
      >
      <button class="button" :disabled="loading" @click="load">
        <RefreshCw :size="15" />刷新
      </button>
    </div></Teleport
  >
  <StatusNotice variant="info"
    >只读磁盘管理：查看空间、设备、分区与
    IO，不执行格式化、挂载或卸载。容量不跨挂载点相加，避免重复计算；容器只展示其可见设备。</StatusNotice
  >
  <StatusNotice v-if="error" variant="error"
    >{{ error
    }}<template #actions
      ><button class="text-button" @click="load">重试</button></template
    ></StatusNotice
  >
  <StatusNotice
    v-for="warning in snapshot?.warnings"
    :key="warning"
    variant="warning"
    >{{ warning }}</StatusNotice
  >
  <section class="panel">
    <div class="section-head">
      <h2>文件系统与挂载点</h2>
      <span class="badge">{{
        snapshot?.scope === "container-visible"
          ? "容器可见系统"
          : "当前操作系统"
      }}</span>
    </div>
    <div class="table-toolbar">
      <div class="search-box">
        <Search :size="17" /><input
          v-model="search"
          aria-label="搜索磁盘"
          placeholder="搜索设备、挂载点或文件系统"
        />
      </div>
      <span v-if="snapshot" class="help"
        >采样于 {{ new Date(snapshot.timestamp).toLocaleTimeString() }}</span
      >
    </div>
    <div v-if="loading && !snapshot" class="loading-panel">
      正在读取磁盘快照…
    </div>
    <div v-else-if="filesystems.length" class="table-wrap">
      <table>
        <thead>
          <tr>
            <th>挂载点 / 设备</th>
            <th>文件系统</th>
            <th>容量</th>
            <th>已使用</th>
            <th>可用空间</th>
            <th>使用率</th>
            <th>Inode 已用 / 总数</th>
            <th class="right">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="disk in filesystems" :key="disk.mount + disk.volume">
            <td>
              <div class="name-cell">
                <HardDrive :size="18" class="blue" />
                <div>
                  <strong>{{ disk.mount }}</strong
                  ><small class="disk-device">{{
                    disk.volume || disk.name
                  }}</small>
                </div>
              </div>
              <span class="help" :title="disk.options">{{ disk.options }}</span>
            </td>
            <td>{{ disk.type || "—" }}</td>
            <td>{{ bytes(disk.total) }}</td>
            <td>{{ bytes(disk.used) }}</td>
            <td>{{ bytes(disk.available) }}</td>
            <td>
              <div class="disk-usage">
                <progress
                  :value="disk.percent ?? 0"
                  max="100"
                  :class="{ 'is-high': (disk.percent ?? 0) >= 85 }"
                  :aria-label="disk.mount + '空间使用率'"
                />{{ percent(disk.percent) }}
              </div>
            </td>
            <td>
              {{
                disk.totalInodes == null
                  ? "系统未提供"
                  : `${(disk.totalInodes - (disk.freeInodes ?? 0)).toLocaleString()} / ${disk.totalInodes.toLocaleString()}`
              }}
            </td>
            <td class="right">
              <RouterLink
                class="text-link"
                :to="{ path: '/system/files', query: { path: disk.mount } }"
                ><FolderOpen :size="14" />浏览文件</RouterLink
              >
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <div v-else class="empty">
      <HardDrive :size="38" /><strong>{{
        snapshot ? "没有匹配的挂载点" : "连接服务器磁盘管理"
      }}</strong>
      <p>
        {{
          snapshot
            ? "尝试其他关键字；操作系统可能未提供挂载信息。"
            : "读取当前服务器的真实磁盘。"
        }}
      </p>
    </div>
    <div class="table-footer">
      <span>{{ filesystems.length }} 个挂载点</span
      ><span>可用空间扣除系统预留；Inode 未提供时不显示为 0</span>
    </div>
  </section>
  <section class="panel" v-if="snapshot">
    <div class="section-head">
      <h2>物理磁盘与分区</h2>
      <span class="help">每 5 秒刷新 · IO 来自服务器 3 秒采样</span>
    </div>
    <div v-if="!devices.length" class="empty compact">
      <HardDrive :size="30" /><strong>暂无可见的物理磁盘</strong>
      <p>当前系统、容器权限或筛选条件下没有可用设备。</p>
    </div>
    <div v-for="device in devices" :key="device.name" class="disk-device-block">
      <div class="disk-device-head">
        <div class="name-cell">
          <HardDrive :size="21" class="blue" />
          <div>
            <strong>{{ device.name }}</strong
            ><small class="disk-device">{{
              device.model || "型号未提供"
            }}</small>
          </div>
        </div>
        <div class="actions">
          <strong>{{ bytes(device.size) }}</strong
          ><button
            class="button"
            :aria-expanded="expanded.includes(device.name)"
            @click="toggle(device.name)"
          >
            {{ device.partitions.length }} 个分区<ChevronUp
              v-if="expanded.includes(device.name)"
              :size="15"
            /><ChevronDown v-else :size="15" />
          </button>
        </div>
      </div>
      <dl class="disk-io">
        <div>
          <dt>读取速度</dt>
          <dd>{{ bytes(device.readPerSecond) }}/s</dd>
        </div>
        <div>
          <dt>写入速度</dt>
          <dd>{{ bytes(device.writePerSecond) }}/s</dd>
        </div>
        <div>
          <dt>读取 / 写入 IOPS</dt>
          <dd>
            {{
              device.readsPerSecond == null
                ? "—"
                : device.readsPerSecond.toFixed(1)
            }}
            /
            {{
              device.writesPerSecond == null
                ? "—"
                : device.writesPerSecond.toFixed(1)
            }}
          </dd>
        </div>
        <div>
          <dt>累计读取 / 写入</dt>
          <dd>
            {{ bytes(device.readBytes) }} / {{ bytes(device.writeBytes) }}
          </dd>
        </div>
      </dl>
      <div v-if="expanded.includes(device.name)" class="table-wrap">
        <table>
          <thead>
            <tr>
              <th>分区</th>
              <th>类型</th>
              <th>容量</th>
              <th>挂载位置</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="partition in device.partitions" :key="partition.name">
              <td>
                <code>{{ partition.name }}</code>
              </td>
              <td>{{ partition.type || "—" }}</td>
              <td>{{ bytes(partition.size) }}</td>
              <td>{{ partition.mount || "未挂载 / 未提供" }}</td>
            </tr>
            <tr v-if="!device.partitions.length">
              <td colspan="4" class="muted">操作系统未提供分区信息。</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </section>
</template>
