<!-- @author xiesong @date 2026-12-17 @description 统一仓库的 Docker 归档和恢复 -->
<script setup lang="ts">
import { computed, onMounted, ref } from "vue";

import { api, auth, bytes, errorText, json } from "../api";
import { confirmAction, notify } from "../ui";
import StatusNotice from "./StatusNotice.vue";

defineEmits<{ back: [] }>();
type Artifact = {
  reference: string; imageId: string; platform: string; sha256: string;
  qemuHost?: string; size: number; savedAt: number;
};
const endpoint = "/docker-images/artifacts";
const items = ref<Artifact[]>([]);
const search = ref("");
const loading = ref(false);
const restoring = ref("");
const failure = ref("");
const filtered = computed(() => items.value.filter(item =>
  [item.reference, item.platform, item.imageId, item.sha256, item.qemuHost ? "QEMU" : ""]
    .join(" ").toLowerCase().includes(search.value.trim().toLowerCase())));
async function load() {
  failure.value = "";
  loading.value = true;
  try { items.value = await api<Artifact[]>(endpoint); }
  catch (e) { failure.value = errorText(e); }
  finally { loading.value = false; }
}
async function restore(item: Artifact) {
  if (restoring.value || !auth.fullCapabilities) return;
  if (!await confirmAction("恢复镜像", `校验并加载 ${item.reference}（${item.platform}）？已有同名镜像不会被覆盖。`, "恢复到 Docker")) return;
  restoring.value = item.sha256;
  failure.value = "";
  try {
    await api(endpoint + "/restore", { ...json("POST", { sha256: item.sha256 }), signal: AbortSignal.timeout(1800000) });
    notify("已确认 Docker 镜像与仓库制品一致");
  } catch (e) { failure.value = errorText(e); }
  finally { restoring.value = ""; }
}
onMounted(load);
</script>
<template>
  <div class="panel-heading">
    <div><h2>镜像归档 · {{ items.length }}</h2>
      <p class="help">归档是已保存的镜像 TAR 文件。恢复会将镜像加载到本机 Docker，不会启动容器或覆盖同名镜像。</p>
    </div>
    <div class="archive-actions">
      <button class="button secondary" :disabled="loading || !!restoring" @click="load">刷新归档</button>
      <button class="button secondary" :disabled="!!restoring" @click="$emit('back')">返回服务器镜像</button>
    </div>
  </div>
  <input v-model="search" type="search" aria-label="搜索镜像归档" placeholder="标签、架构、QEMU 或摘要" />
  <StatusNotice v-if="failure" variant="error" :message="failure" />
  <div v-if="filtered.length" class="table-wrap archive-table">
    <table aria-label="镜像归档列表">
      <thead><tr><th>镜像标签</th><th>架构</th><th>归档 SHA-256</th><th>大小</th><th>入库时间</th><th v-if="auth.fullCapabilities">操作</th></tr></thead>
      <tbody><tr v-for="item in filtered" :key="item.sha256">
        <td><strong>{{ item.reference }}</strong><div class="help" :title="item.imageId">{{ item.imageId.slice(0, 19) }}</div></td>
        <td data-label="架构">{{ item.platform }}<div v-if="item.qemuHost" class="help">内置 QEMU · {{ item.qemuHost }} 宿主</div></td>
        <td data-label="SHA-256"><code :title="item.sha256">{{ item.sha256.slice(0, 12) }}…</code></td>
        <td data-label="大小">{{ bytes(item.size) }}</td><td data-label="入库时间">{{ new Date(item.savedAt).toLocaleString() }}</td>
        <td v-if="auth.fullCapabilities"><a class="text-link" :href="`/api/v2/docker-images/artifacts/${item.sha256}/download`" download>下载归档</a> <button class="button secondary" :disabled="!!restoring" @click="restore(item)">{{ restoring === item.sha256 ? "正在恢复" : "恢复到 Docker" }}</button></td>
      </tr></tbody>
    </table>
  </div>
  <p v-else-if="!failure" class="empty-state">{{ loading ? "正在读取制品…" : search ? "没有匹配的镜像归档" : "还没有归档镜像" }}</p>
</template>
<style scoped>
.panel-heading, .archive-actions { display: flex; gap: 12px; align-items: center; flex-wrap: wrap; }
.panel-heading { justify-content: space-between; }
h2 { margin: 0; }
.help { margin: 6px 0 0; }
input { width: min(100%, 360px); margin: 16px 0; }
.archive-table { container: archives / inline-size; margin-inline: 0; overflow: visible; }
.archive-table table { table-layout: fixed; white-space: normal; }
.archive-table :is(td, th) { padding: 13px 8px; overflow-wrap: anywhere; }
th:first-child { width: 26%; }
th:nth-child(4) { width: 90px; }
th:nth-child(6) { width: 196px; }
.text-link { display: inline-block; margin-right: 8px; }
@container archives (max-width: 850px) {
  table, tbody, tr, td { display: block; }
  thead { display: none; }
  tr { border-top: 1px solid var(--line); padding-block: 12px; }
  .archive-table td { padding: 4px 0; border: 0; }
  td[data-label]::before { content: attr(data-label); display: inline-block; width: 72px; color: var(--muted); }
}
</style>
