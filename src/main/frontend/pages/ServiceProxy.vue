<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { useRoute } from "vue-router";
import { ArrowUpRight, Plus, RefreshCw, Save, Trash2 } from "@lucide/vue";
import { api, auth, errorText, json } from "../api";
import { confirmAction, notify } from "../ui";
import StatusNotice from "../components/StatusNotice.vue";
import { trackUnsavedChanges } from "../unsavedChanges";

type Route = { name: string; slug: string; port: number; preservePrefix?: boolean };
type State = {
  managed: boolean;
  mode: "direct" | "nginx";
  accessPort: number;
  servicePort: number;
  routes: Route[];
};
const state = ref<State>();
const currentRoute = useRoute();
const routes = ref<Route[]>([]);
const loading = ref(false);
const saving = ref(false);
const error = ref("");
const editing = computed(() => state.value?.managed && auth.username === "admin");
const active = computed(() => state.value?.managed && state.value.mode === "nginx");
const changed = computed(() => JSON.stringify(routes.value) !== JSON.stringify(state.value?.routes ?? []));
trackUnsavedChanges(() => !!state.value && changed.value);

function accept(next: State) {
  state.value = next;
  routes.value = next.routes.map((route) => ({ ...route }));
}
async function load() {
  if (changed.value && !(await confirmAction("重新读取代理配置", "尚未保存的修改会被丢弃。", "重新读取"))) return;
  error.value = "";
  loading.value = true;
  try {
    accept(await api<State>("/service-proxy"));
    if (editing.value && currentRoute.query.preset === "dbx") {
      const selected = Number(currentRoute.query.port);
      const port = Number.isInteger(selected) && selected >= 1 && selected <= 65535 ? selected : 4224;
      const dbx = routes.value.find((route) => route.slug === "dbx");
      if (dbx) Object.assign(dbx, { port, preservePrefix: true });
      else if (routes.value.length < 100) routes.value.push({ name: "DBX 工作台", slug: "dbx", port, preservePrefix: true });
    }
  } catch (e) {
    error.value = errorText(e);
  } finally {
    loading.value = false;
  }
}
async function save() {
  saving.value = true;
  error.value = "";
  try {
    accept(await api<State>("/service-proxy", {
      ...json("PUT", routes.value),
      signal: AbortSignal.timeout(35000),
    }));
    notify(active.value ? "服务代理已应用" : "已保存，将在代理模式下生效");
  } catch (e) {
    error.value = errorText(e);
  } finally {
    saving.value = false;
  }
}
function remove(index: number) {
  routes.value.splice(index, 1);
}
function path(slug: string) {
  return `/apps/${slug}/`;
}
function published(route: Route) {
  return active.value && state.value?.routes.some((saved) => saved.slug === route.slug && saved.port === route.port);
}
onMounted(load);
</script>

<template>
  <section class="panel proxy-panel" aria-labelledby="proxy-title">
    <div class="section-head">
      <div>
        <h2 id="proxy-title">服务代理</h2>
        <p class="help">通过平台的访问端口打开本机服务。</p>
      </div>
      <button class="button" type="button" :disabled="saving || loading" @click="load">
        <RefreshCw :size="15" />刷新
      </button>
    </div>
    <StatusNotice v-if="error" variant="error">{{ error }}</StatusNotice>
    <div v-if="loading && !state" class="empty-state" role="status">正在读取代理配置…</div>
    <template v-if="state">
      <dl v-if="state.managed" class="proxy-status">
        <div><dt>运行模式</dt><dd>{{ active ? "Nginx 代理" : "直连" }}</dd></div>
        <div><dt>访问端口</dt><dd><code>{{ state.accessPort }}</code></dd></div>
        <div><dt>服务端口</dt><dd><code>{{ state.servicePort }}</code></dd></div>
      </dl>
      <StatusNotice v-if="!state.managed">
        通过 Shipyard 专用脚本启动后可配置服务代理。
      </StatusNotice>
      <StatusNotice v-else-if="!active">
        直连模式可保存规则。切换到 Nginx 代理模式后生效。
      </StatusNotice>
      <p v-if="state.managed" id="proxy-help" class="help">
        仅接入可信服务。平台登录用户可访问。业务前端须支持 /apps/服务标识/ 前缀。
      </p>
      <form v-if="state.managed" class="form-stack" aria-describedby="proxy-help" @submit.prevent="save">
        <div v-if="!routes.length" class="empty-state">
          {{ editing ? "还没有代理规则。添加服务并填写它在本机监听的端口。" : "还没有已配置的服务。" }}
        </div>
        <fieldset v-for="(route, index) in routes" :key="index" class="proxy-rule" :disabled="saving || loading">
          <legend class="sr-only">服务 {{ index + 1 }}</legend>
          <label>服务名称<input v-model.trim="route.name" :readonly="!editing" maxlength="60" required placeholder="例如 业务工作台" /></label>
          <label>服务标识<input v-model.trim="route.slug" :readonly="!editing" pattern="[a-z0-9][a-z0-9\-]{0,47}" maxlength="48" required placeholder="例如 workbench" /></label>
          <label>本机目标端口<input v-model.number="route.port" :readonly="!editing" type="number" min="1" max="65535" required placeholder="例如 18120" /></label>
          <div class="proxy-address">
            <span>访问路径</span>
            <a v-if="published(route)" :href="path(route.slug)" target="_blank" rel="noopener noreferrer" class="text-link" aria-label="在新窗口打开服务">
              <code>{{ path(route.slug) }}</code><ArrowUpRight :size="14" />
            </a>
            <code v-else>{{ route.slug ? path(route.slug) : '—' }}</code>
          </div>
          <button v-if="editing" class="icon-button danger-text proxy-remove" type="button" :aria-label="`移除${route.name || '此规则'}`" @click="remove(index)"><Trash2 :size="16" /></button>
          <label class="proxy-prefix"><input v-model="route.preservePrefix" type="checkbox" :disabled="!editing" />保留路径前缀</label>
        </fieldset>
        <div v-if="editing" class="proxy-actions">
          <button type="button" class="button" :disabled="saving || loading || routes.length >= 100" @click="routes.push({ name: '', slug: '', port: 18120 })"><Plus :size="16" />添加服务</button>
          <button type="submit" class="button primary" :disabled="saving || loading || !changed"><Save :size="16" />{{ saving ? "正在保存…" : "保存规则" }}</button>
        </div>
      </form>
    </template>
  </section>
</template>

<style scoped>
.proxy-panel { display: grid; gap: 16px; }
.proxy-panel .help { margin: 4px 0 0; }
.proxy-status { display: flex; flex-wrap: wrap; gap: 12px 36px; margin: 0; }
.proxy-status dt { font-size: .8125rem; }
.proxy-status dd { margin: 3px 0 0; font-weight: 600; }
.proxy-rule { display: grid; grid-template-columns: minmax(0, 1.15fr) minmax(0, 1fr) minmax(0, .7fr) minmax(0, 1.15fr) auto; align-items: end; gap: 12px; min-width: 0; padding: 12px; margin: 0; border: 1px solid var(--border); border-radius: 8px; }
.proxy-address { display: grid; gap: 6px; min-width: 0; font-size: .8125rem; }
.proxy-address a { display: flex; gap: 4px; align-items: center; }
.proxy-address code { overflow-wrap: anywhere; }
.proxy-remove { align-self: end; }
.proxy-prefix { display: flex; align-items: center; gap: 8px; grid-column: 1 / -1; }
.proxy-prefix input { width: auto; margin: 0; }
.sr-only { position: absolute; width: 1px; height: 1px; padding: 0; overflow: hidden; clip-path: inset(50%); white-space: nowrap; }
.proxy-actions { display: flex; flex-wrap: wrap; justify-content: space-between; gap: 8px; }
@media (max-width: 1050px) { .proxy-rule { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 560px) { .proxy-rule { grid-template-columns: minmax(0, 1fr); } }
</style>
