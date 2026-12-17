<script setup lang="ts">
import StatusNotice from "../components/StatusNotice.vue";
import { ref, computed, onMounted } from "vue";
import { Search, RefreshCw, History, FileText } from "@lucide/vue";
import { api, errorText } from "../api";
import type { Deployment, Config } from "../types";
import Modal from "../components/Modal.vue";
const items = ref<Deployment[]>([]);
const configs = ref<Config[]>([]);
const loading = ref(false);
const error = ref("");
const search = ref("");
const selected = ref<Deployment>();
const status = ref("all");
const page = ref(1);
const filtered = computed(() =>
  items.value.filter(
    (d) =>
      (status.value === "all" || d.status === status.value) &&
      (
        d.fileName +
        " " +
        d.deployId +
        " " +
        configs.value.find((c) => c.id === d.configId)?.name
      )
        .toLowerCase()
        .includes(search.value.toLowerCase()),
  ),
);
const max = computed(() => Math.max(1, Math.ceil(filtered.value.length / 20)));
const visible = computed(() =>
  filtered.value.slice(
    (Math.min(page.value, max.value) - 1) * 20,
    Math.min(page.value, max.value) * 20,
  ),
);
async function load() {
  loading.value = true;
  try {
    const [d, c] = await Promise.all([
      api<Deployment[]>("/deployments"),
      api<Config[]>("/configs"),
    ]);
    items.value = d;
    configs.value = c;
    error.value = "";
  } catch (e) {
    error.value = errorText(e);
  } finally {
    loading.value = false;
  }
}
onMounted(load);
</script>
<template>
  <Teleport to="#page-actions"
    ><button class="button" :disabled="loading" @click="load">
      <RefreshCw :size="15" />刷新
    </button></Teleport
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
          @input="page = 1"
          placeholder="搜索服务、文件或发布编号"
          aria-label="搜索发布记录"
        />
      </div>
      <select v-model="status" @change="page = 1" aria-label="发布状态">
        <option value="all">全部状态</option>
        <option value="SUCCESS">成功</option>
        <option value="FAILED">失败</option>
      </select>
    </div>
    <div v-if="loading && !items.length" class="loading-panel">
      正在读取发布记录…
    </div>
    <div v-else-if="filtered.length" class="table-wrap">
      <table>
        <thead>
          <tr>
            <th>部署资源 / 编号</th>
            <th>服务</th>
            <th>发布时间</th>
            <th>结果</th>
            <th class="right">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="d in visible" :key="d.id">
            <td>
              <strong>{{ d.fileName }}</strong
              ><code class="block muted">{{ d.deployId }}</code>
            </td>
            <td>
              {{
                configs.find((c) => c.id === d.configId)?.name ?? "服务已删除"
              }}
            </td>
            <td>{{ d.deployTimeText }}</td>
            <td>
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
              >
            </td>
            <td>
              <div class="row-actions">
                <button class="text-button" @click="selected = d">
                  <FileText :size="14" />查看详情
                </button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <div v-else class="empty">
      <History :size="38" /><strong>{{
        search ? "没有匹配的发布记录" : "发布历史还是空的"
      }}</strong>
      <p>服务发布完成后，结果会记录在这里。</p>
      <RouterLink to="/projects" class="button">前往服务</RouterLink>
    </div>
    <div class="table-footer">
      <span>共 {{ filtered.length }} 条记录</span>
      <div class="actions">
        <button class="button small" :disabled="page <= 1" @click="page--">
          上一页</button
        ><span>{{ Math.min(page, max) }} / {{ max }}</span
        ><button class="button small" :disabled="page >= max" @click="page++">
          下一页
        </button>
      </div>
    </div>
  </section>
  <Modal v-if="selected" title="发布详情" wide @close="selected = undefined"
    ><dl class="info-list">
      <div>
        <dt>文件</dt>
        <dd>{{ selected.fileName }}</dd>
      </div>
      <div>
        <dt>编号</dt>
        <dd>
          <code>{{ selected.deployId }}</code>
        </dd>
      </div>
      <div>
        <dt>时间</dt>
        <dd>{{ selected.deployTimeText }}</dd>
      </div>
      <div>
        <dt>结果</dt>
        <dd>
          {{ selected.reasonText || selected.statusText || selected.status }}
        </dd>
      </div>
    </dl>
    <StatusNotice v-if="selected.errorMessage" variant="error">{{
      selected.errorMessage
    }}</StatusNotice>
    <h3>执行输出</h3>
    <pre class="native-output">{{
      selected.logPath || "该记录未保存执行输出"
    }}</pre>
  </Modal>
</template>
