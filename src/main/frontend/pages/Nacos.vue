<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref } from "vue";
import {
  ArrowLeft,
  ArrowRight,
  ChevronLeft,
  ChevronRight,
  FileText,
  Pencil,
  Plus,
  RefreshCw,
  Search,
  Server,
  Trash2,
} from "@lucide/vue";
import { api, auth, errorText, json } from "../api";
import CredentialInput from "../components/CredentialInput.vue";
import Modal from "../components/Modal.vue";
import NacosConfigEditor from "../components/NacosConfigEditor.vue";
import StatusNotice from "../components/StatusNotice.vue";
import {
  confirmDiscardChanges,
  trackUnsavedChanges,
  useFormDraft,
} from "../unsavedChanges";
import { confirmAction, notify } from "../ui";

interface Source {
  id: string;
  name: string;
  address: string;
  username: string;
}
interface Namespace {
  id: string;
  name: string;
}
interface ConfigKey {
  dataId: string;
  group: string;
}
interface ConfigSummary extends ConfigKey {
  type: string;
  appName: string;
}
interface ConfigPage {
  items: ConfigSummary[];
  total: number;
}
interface ConfigDetail {
  type: string;
  content: string;
  revision: string;
}

const root = "/nacos/sources";
const sourcePath = (id: string) => `${root}/${encodeURIComponent(id)}`;
const preference = () => `shipyard.nacos.source:${auth.username}`;
const sources = ref<Source[]>([]);
const activeId = ref("");
const sourceStrip = ref<HTMLElement>();
const active = computed(() =>
  sources.value.find((source) => source.id === activeId.value),
);
const sourceLoading = ref(true);
const sourceError = ref("");
const browserError = ref("");
const namespaceLoading = ref(false);
const namespaces = ref<Namespace[]>([]);
const namespace = ref("");
const currentNamespace = computed(
  () =>
    namespaces.value.find((item) => item.id === namespace.value)?.name ||
    "public",
);
const results = ref<ConfigPage>();
const listLoading = ref(false);
const page = ref(1);
const lastPage = computed(() =>
  Math.max(1, Math.ceil((results.value?.total ?? 0) / 20)),
);
const search = reactive({ dataId: "", group: "" });
let appliedSearch = { ...search };
let navigation = 0;
let listing = 0;

const sourceModal = ref(false);
const editingSource = ref("");
const sourceForm = reactive({
  name: "",
  address: "",
  username: "",
  password: "",
});
const sourceDraft = useFormDraft(() => sourceForm);
const connectionTask = ref<"test" | "save" | "">("");
const connectionError = ref("");
const connectionStatus = ref("");
const removing = ref(false);

const editorOpen = ref(false);
const detailsLoading = ref(false);
const publishing = ref(false);
const editorError = ref("");
const form = reactive({
  dataId: "",
  group: "DEFAULT_GROUP",
  type: "",
  content: "",
});
const editorDraft = useFormDraft(() => form);
const editingConfig = ref(false);
const revision = ref("");
const configFormats = [
  "yaml",
  "properties",
  "json",
  "xml",
  "html",
  "text",
  "toml",
];
const formatAliases = new Map(
  Object.entries({ yml: "yaml", htm: "html", txt: "text" }),
);
function knownFormat(value: string) {
  const key = value.trim().toLowerCase();
  const format = formatAliases.get(key) ?? key;
  return configFormats.includes(format) ? format : "";
}
const inferredFormat = computed(() =>
  knownFormat(/\.([^.]+)$/.exec(form.dataId.trim())?.[1] ?? ""),
);
const publishFormat = computed(
  () => form.type || inferredFormat.value || "yaml",
);
const editorFormat = computed(() => {
  const declared = knownFormat(publishFormat.value);
  // Older Nacos APIs can omit the type or store structured content as text.
  return declared && declared !== "text"
    ? declared
    : inferredFormat.value || "text";
});
const editorFormatLabel = computed(() =>
  editorFormat.value === "text" ? "纯文本" : editorFormat.value.toUpperCase(),
);
const formatOptions = computed(() =>
  form.type && !configFormats.includes(form.type)
    ? [...configFormats, form.type]
    : configFormats,
);
const editorReadonly = computed(
  () =>
    detailsLoading.value ||
    publishing.value ||
    (editingConfig.value && !revision.value),
);
trackUnsavedChanges(
  () =>
    (sourceModal.value && sourceDraft.dirty.value) ||
    (editorOpen.value && editorDraft.dirty.value),
);

function remember(id: string) {
  try {
    if (id) localStorage.setItem(preference(), id);
    else localStorage.removeItem(preference());
  } catch {
    /* 此浏览器可能禁用了本地存储。 */
  }
}

async function loadSources() {
  sourceLoading.value = true;
  sourceError.value = "";
  try {
    sources.value = await api<Source[]>(root);
    let remembered = "";
    try {
      remembered = localStorage.getItem(preference()) || "";
    } catch {
      /* 存储不可用时显示源列表。 */
    }
    if (sources.value.some((source) => source.id === remembered))
      void openSource(remembered);
    else remember("");
  } catch (failure) {
    sourceError.value = errorText(failure);
  } finally {
    sourceLoading.value = false;
  }
}

async function openSource(id: string) {
  const generation = ++navigation;
  ++listing;
  activeId.value = id;
  remember(id);
  namespaces.value = [];
  namespace.value = "";
  results.value = undefined;
  listLoading.value = false;
  browserError.value = "";
  Object.assign(search, { dataId: "", group: "" });
  appliedSearch = { ...search };
  page.value = 1;
  namespaceLoading.value = Boolean(id);
  if (!id) return;
  void nextTick(() => {
    sourceStrip.value
      ?.querySelector('[aria-current="true"]')
      ?.scrollIntoView({ block: "nearest", inline: "nearest" });
  });
  try {
    const loaded = await api<Namespace[]>(`${sourcePath(id)}/namespaces`);
    if (generation !== navigation) return;
    namespaces.value = loaded;
    if (loaded.length) {
      namespace.value = (loaded.find((item) => !item.id) ?? loaded[0]!).id;
      void loadConfigs(1);
    }
  } catch (failure) {
    if (generation === navigation) browserError.value = errorText(failure);
  } finally {
    if (generation === navigation) namespaceLoading.value = false;
  }
}

async function loadConfigs(nextPage = page.value) {
  if (!activeId.value || !namespaces.value.length) return;
  const request = ++listing;
  page.value = nextPage;
  listLoading.value = true;
  results.value = undefined;
  browserError.value = "";
  const query = new URLSearchParams({
    namespace: namespace.value,
    ...appliedSearch,
    page: String(nextPage),
  });
  try {
    const loaded = await api<ConfigPage>(
      `${sourcePath(activeId.value)}/configs?${query}`,
    );
    if (request === listing) results.value = loaded;
  } catch (failure) {
    if (request === listing) browserError.value = errorText(failure);
  } finally {
    if (request === listing) listLoading.value = false;
  }
}

function applySearch() {
  appliedSearch = { dataId: search.dataId.trim(), group: search.group.trim() };
  void loadConfigs(1);
}

function openSourceForm(source?: Source) {
  editingSource.value = source?.id ?? "";
  Object.assign(sourceForm, {
    name: source?.name ?? "",
    address: source?.address ?? "",
    username: source?.username ?? "",
    password: "",
  });
  sourceDraft.reset();
  connectionStatus.value = "";
  connectionError.value = "";
  sourceModal.value = true;
}

async function closeSourceForm() {
  if (
    connectionTask.value ||
    !(await confirmDiscardChanges(sourceDraft.dirty.value))
  )
    return;
  sourceModal.value = false;
  sourceForm.password = "";
}

async function submitSource(test: boolean) {
  if (connectionTask.value) return;
  connectionStatus.value = "";
  connectionError.value = "";
  if (
    !sourceForm.name.trim() ||
    !sourceForm.address.trim() ||
    !sourceForm.username.trim() ||
    (!editingSource.value && !sourceForm.password)
  ) {
    connectionError.value = "请填写源名称、Nacos 地址、账号和密码。";
    return;
  }
  connectionTask.value = test ? "test" : "save";
  const path = editingSource.value ? sourcePath(editingSource.value) : root;
  try {
    if (test) {
      const available = await api<Namespace[]>(
        `${path}/test`,
        json("POST", sourceForm),
      );
      connectionStatus.value = `连接成功，可访问 ${available.length} 个命名空间。`;
    } else {
      const saved = await api<Source>(
        path,
        json(editingSource.value ? "PUT" : "POST", sourceForm),
      );
      const existing = sources.value.findIndex((item) => item.id === saved.id);
      if (existing >= 0) sources.value.splice(existing, 1, saved);
      else sources.value.push(saved);
      sourceModal.value = false;
      sourceForm.password = "";
      notify("Nacos 源已保存");
      void openSource(saved.id);
    }
  } catch (failure) {
    connectionError.value = errorText(failure);
  } finally {
    connectionTask.value = "";
  }
}

async function removeSource(source: Source) {
  if (
    removing.value ||
    !(await confirmAction(
      "移除 Nacos 源",
      `移除「${source.name}」的连接记录？远端配置将保留。`,
      "移除源",
    ))
  )
    return;
  removing.value = true;
  try {
    await api(sourcePath(source.id), json("DELETE"));
    sources.value = sources.value.filter((item) => item.id !== source.id);
    if (source.id === activeId.value) void openSource("");
    notify("Nacos 源已移除");
  } catch (failure) {
    notify(errorText(failure), true);
  } finally {
    removing.value = false;
  }
}

async function openEditor(item?: ConfigSummary) {
  editingConfig.value = Boolean(item);
  revision.value = "";
  editorError.value = "";
  Object.assign(form, {
    dataId: item?.dataId ?? "",
    group: item?.group ?? "DEFAULT_GROUP",
    type: item ? item.type?.trim() || "text" : "",
    content: "",
  });
  editorDraft.reset();
  editorOpen.value = true;
  if (!item) return;
  detailsLoading.value = true;
  try {
    const query = new URLSearchParams({
      namespace: namespace.value,
      dataId: item.dataId,
      group: item.group,
    });
    const detail = await api<ConfigDetail>(
      `${sourcePath(activeId.value)}/config?${query}`,
    );
    form.content = detail.content;
    form.type = detail.type?.trim() || item.type?.trim() || "text";
    revision.value = detail.revision;
    editorDraft.reset();
  } catch (failure) {
    editorError.value = errorText(failure);
  } finally {
    detailsLoading.value = false;
  }
}

async function closeEditor() {
  if (
    publishing.value ||
    detailsLoading.value ||
    !(await confirmDiscardChanges(editorDraft.dirty.value))
  )
    return;
  editorOpen.value = false;
  form.content = "";
}

async function publish() {
  const source = active.value;
  if (
    !source ||
    publishing.value ||
    detailsLoading.value ||
    (editingConfig.value && !revision.value)
  )
    return;
  editorError.value = "";
  if (!form.dataId.trim() || !form.group.trim() || !form.content.trim()) {
    editorError.value = "请填写 Data ID、Group 和配置内容。";
    return;
  }
  publishing.value = true;
  try {
    const confirmed = await confirmAction(
      "发布 Nacos 配置",
      `将 ${form.dataId.trim()} 发布到 ${source.name} / ${currentNamespace.value} / ${form.group.trim()}？`,
      "确认发布",
      false,
    );
    if (!confirmed) return;
    await api(`${sourcePath(source.id)}/configs`, {
      ...json("POST", {
        ...form,
        type: publishFormat.value,
        namespace: namespace.value,
        revision: editingConfig.value ? revision.value : null,
      }),
      signal: AbortSignal.timeout(30000),
    });
    editorOpen.value = false;
    form.content = "";
    notify("Nacos 配置已发布");
    void loadConfigs(editingConfig.value ? page.value : 1);
  } catch (failure) {
    editorError.value = errorText(failure);
  } finally {
    publishing.value = false;
  }
}

onMounted(loadSources);
</script>

<template>
  <div class="nacos-page">
    <div v-if="active" class="source-navigation">
      <button class="button small" type="button" @click="openSource('')">
        <ArrowLeft :size="16" />全部源
      </button>
      <nav ref="sourceStrip" class="source-strip" aria-label="切换 Nacos 源">
        <button
          v-for="source in sources"
          :key="source.id"
          class="button small source-tab"
          type="button"
          :aria-current="source.id === activeId ? 'true' : undefined"
          :title="`${source.name} · ${source.address}`"
          @click="source.id !== activeId && openSource(source.id)"
        >
          <Server :size="15" aria-hidden="true" /><span>{{ source.name }}</span>
        </button>
      </nav>
      <button class="button small" type="button" @click="openSourceForm()">
        <Plus :size="16" />添加源
      </button>
    </div>
    <div v-else class="source-list-header">
      <h2>Nacos 源</h2>
      <button class="button primary" type="button" @click="openSourceForm()">
        <Plus :size="17" />添加 Nacos 源
      </button>
    </div>

    <StatusNotice
      v-if="sourceLoading"
      variant="pending"
      message="正在读取 Nacos 源…"
    />
    <StatusNotice
      v-else-if="sourceError"
      variant="error"
      title="无法读取 Nacos 源"
      :message="sourceError"
    >
      <template #actions
        ><button class="button small" type="button" @click="loadSources">
          重试
        </button></template
      >
    </StatusNotice>
    <template v-else-if="!active">
      <div v-if="sources.length" class="source-grid">
        <button
          v-for="source in sources"
          :key="source.id"
          class="panel source-card"
          type="button"
          @click="openSource(source.id)"
        >
          <Server :size="21" class="source-icon" aria-hidden="true" />
          <span class="source-card-label"
            ><strong>{{ source.name }}</strong
            ><span>{{ source.address }}</span></span
          >
          <ArrowRight :size="18" aria-hidden="true" />
        </button>
      </div>
      <div v-else class="panel nacos-empty">
        <Server :size="24" aria-hidden="true" />
        <strong>暂无 Nacos 源</strong>
        <span>添加实例地址和登录凭据后，即可浏览和编辑配置。</span>
      </div>
    </template>
    <section v-else class="panel config-workspace" aria-label="配置工作区">
      <header class="workspace-heading">
        <div>
          <h2>{{ active.name }}</h2>
          <div class="source-address">{{ active.address }}</div>
        </div>
        <div class="workspace-actions">
          <button
            class="button small"
            type="button"
            @click="openSourceForm(active)"
          >
            <Pencil :size="15" />编辑连接
          </button>
          <button
            class="button icon-only small danger-text"
            type="button"
            aria-label="移除当前 Nacos 源"
            title="移除源"
            :disabled="removing"
            @click="removeSource(active)"
          >
            <Trash2 :size="16" />
          </button>
          <button
            class="button primary small"
            type="button"
            :disabled="namespaceLoading || !namespaces.length"
            @click="openEditor()"
          >
            <Plus :size="17" />新增配置
          </button>
        </div>
      </header>
      <StatusNotice
        v-if="namespaceLoading"
        variant="pending"
        message="正在连接 Nacos 并读取命名空间…"
      />
      <form
        v-if="namespaces.length"
        class="config-filters"
        @submit.prevent="applySearch"
      >
        <label
          >命名空间
          <select v-model="namespace" @change="loadConfigs(1)">
            <option v-for="item in namespaces" :key="item.id" :value="item.id">
              {{ item.name || item.id || "public" }}
            </option>
          </select>
        </label>
        <label
          >Data ID<input
            v-model="search.dataId"
            maxlength="255"
            placeholder="按 Data ID 搜索"
        /></label>
        <label
          >Group<input
            v-model="search.group"
            maxlength="255"
            placeholder="按 Group 搜索"
        /></label>
        <button class="button" type="submit" :disabled="listLoading">
          <Search :size="16" />搜索
        </button>
        <button
          class="button icon-only"
          type="button"
          title="刷新配置"
          aria-label="刷新配置"
          :disabled="listLoading"
          @click="loadConfigs()"
        >
          <RefreshCw :size="16" />
        </button>
      </form>
      <StatusNotice
        v-if="browserError"
        variant="error"
        title="读取失败"
        :message="browserError"
      >
        <template #actions
          ><button
            class="button small"
            type="button"
            @click="namespaces.length ? loadConfigs() : openSource(activeId)"
          >
            重试
          </button></template
        >
      </StatusNotice>
      <StatusNotice
        v-else-if="listLoading"
        variant="pending"
        message="正在读取配置…"
      />
      <div
        v-else-if="!namespaceLoading && !namespaces.length"
        class="nacos-empty"
      >
        <span>当前 Nacos 账号没有可访问的命名空间。</span>
      </div>
      <div v-else-if="results && !results.items.length" class="nacos-empty">
        <FileText :size="22" aria-hidden="true" /><span
          >没有符合条件的配置。</span
        >
      </div>
      <template v-else-if="results">
        <div class="table-scroll">
          <table class="config-table">
            <thead>
              <tr>
                <th scope="col">Data ID</th>
                <th scope="col">Group</th>
                <th scope="col">应用</th>
                <th scope="col">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="item in results.items"
                :key="JSON.stringify([item.dataId, item.group])"
              >
                <td class="identifier">{{ item.dataId }}</td>
                <td class="identifier">{{ item.group }}</td>
                <td>{{ item.appName || "—" }}</td>
                <td>
                  <button
                    class="button small"
                    type="button"
                    :aria-label="`编辑 ${item.dataId}`"
                    @click="openEditor(item)"
                  >
                    <Pencil :size="14" />编辑
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <footer class="config-pager" aria-label="配置分页">
          <span
            >{{ results.total }} 项配置 · 第 {{ page }} /
            {{ lastPage }} 页</span
          >
          <button
            class="button icon-only small"
            type="button"
            aria-label="上一页"
            :disabled="page <= 1"
            @click="loadConfigs(page - 1)"
          >
            <ChevronLeft :size="16" />
          </button>
          <button
            class="button icon-only small"
            type="button"
            aria-label="下一页"
            :disabled="page >= lastPage"
            @click="loadConfigs(page + 1)"
          >
            <ChevronRight :size="16" />
          </button>
        </footer>
      </template>
    </section>
  </div>

  <Modal
    v-if="sourceModal"
    :title="editingSource ? '编辑 Nacos 连接' : '添加 Nacos 源'"
    @close="closeSourceForm"
  >
    <form
      id="nacos-source"
      class="nacos-form"
      @submit.prevent="submitSource(false)"
      @input="
        connectionStatus = '';
        connectionError = '';
      "
    >
      <label
        >源名称<input
          v-model="sourceForm.name"
          maxlength="80"
          :disabled="!!connectionTask"
          required
      /></label>
      <label
        >Nacos 地址<input
          v-model="sourceForm.address"
          maxlength="512"
          placeholder="http://nacos.example.com:8848/nacos"
          :disabled="!!connectionTask"
          required
      /></label>
      <label
        >账号<input
          v-model="sourceForm.username"
          autocomplete="off"
          maxlength="128"
          :disabled="!!connectionTask"
          required
      /></label>
      <label
        >密码<CredentialInput
          v-model="sourceForm.password"
          maxlength="512"
          :placeholder="editingSource ? '留空沿用原密码' : ''"
          :disabled="!!connectionTask"
          :required="!editingSource"
      /></label>
      <StatusNotice
        v-if="connectionError"
        variant="error"
        :message="connectionError"
      />
      <StatusNotice
        v-else-if="connectionStatus"
        variant="success"
        :message="connectionStatus"
      />
    </form>
    <template #footer>
      <button
        class="button"
        type="button"
        :disabled="!!connectionTask"
        @click="submitSource(true)"
      >
        {{ connectionTask === "test" ? "连接中…" : "测试连接" }}
      </button>
      <button
        class="button"
        type="button"
        :disabled="!!connectionTask"
        @click="closeSourceForm"
      >
        取消
      </button>
      <button
        class="button primary"
        type="submit"
        form="nacos-source"
        :disabled="!!connectionTask"
      >
        {{ connectionTask === "save" ? "保存中…" : "保存并打开" }}
      </button>
    </template>
  </Modal>

  <Modal
    v-if="editorOpen"
    :title="editingConfig ? '编辑配置' : '新增配置'"
    wide
    @close="closeEditor"
  >
    <div class="editor-context">
      <Server :size="16" aria-hidden="true" /> {{ active?.name }}
      <span>/</span> {{ currentNamespace }}
    </div>
    <StatusNotice
      v-if="detailsLoading"
      variant="pending"
      message="正在读取配置内容…"
    />
    <form id="nacos-config" class="nacos-form" @submit.prevent="publish">
      <div class="editor-fields">
        <label
          >Data ID<input
            v-model="form.dataId"
            :readonly="editingConfig"
            :disabled="publishing"
            maxlength="255"
            required
        /></label>
        <label
          >Group<input
            v-model="form.group"
            :readonly="editingConfig"
            :disabled="publishing"
            maxlength="255"
            required
        /></label>
        <label
          >发布格式<select
            v-model="form.type"
            :disabled="detailsLoading || publishing"
          >
            <option v-if="!editingConfig" value="">自动识别</option>
            <option
              v-for="format in formatOptions"
              :key="format"
              :value="format"
            >
              {{ format }}
            </option>
          </select></label
        >
      </div>
      <div class="config-content">
        <div class="config-content-heading">
          <strong>配置内容</strong>
          <span>语法模式 · {{ editorFormatLabel }}</span>
        </div>
        <NacosConfigEditor
          v-model="form.content"
          :format="editorFormat"
          :readonly="editorReadonly"
        />
      </div>
      <StatusNotice v-if="editorError" variant="error" :message="editorError" />
    </form>
    <template #footer>
      <button
        class="button"
        type="button"
        :disabled="detailsLoading || publishing"
        @click="closeEditor"
      >
        关闭
      </button>
      <button
        class="button primary"
        type="submit"
        form="nacos-config"
        :disabled="editorReadonly"
      >
        {{ publishing ? "发布中…" : "发布配置" }}
      </button>
    </template>
  </Modal>
</template>

<style scoped>
.nacos-page {
  display: grid;
  gap: 16px;
  min-width: 0;
}
h2 {
  margin: 0;
  font-size: 18px;
  overflow-wrap: anywhere;
}
.source-list-header,
.workspace-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.source-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 270px), 1fr));
  gap: 14px;
}
.source-card {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto;
  align-items: center;
  gap: 14px;
  padding: 18px;
  text-align: left;
  cursor: pointer;
  color: inherit;
}
.source-card:hover {
  border-color: var(--blue);
}
.source-icon {
  color: var(--blue);
}
.source-card-label {
  display: grid;
  gap: 4px;
  overflow-wrap: anywhere;
}
.source-card-label span,
.source-address {
  color: var(--muted);
  font-size: 13px;
  overflow-wrap: anywhere;
}
.source-address {
  margin-top: 4px;
}
.source-navigation {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}
.source-navigation > .button {
  flex: none;
}
.source-strip {
  display: flex;
  flex: 1;
  min-width: 0;
  gap: 6px;
  overflow-x: auto;
  padding: 3px;
  scrollbar-width: thin;
}
.source-tab {
  flex: 0 0 auto;
  max-width: 200px;
}
.source-tab span {
  overflow: hidden;
  text-overflow: ellipsis;
}
.source-tab[aria-current] {
  background: var(--feedback-info-bg);
  border-color: var(--feedback-info-border);
  color: var(--feedback-info);
}
.config-workspace {
  display: grid;
  gap: 16px;
  min-width: 0;
}
.workspace-actions,
.config-pager {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.config-filters {
  display: grid;
  grid-template-columns:
    minmax(130px, 0.8fr) minmax(120px, 1.2fr) minmax(120px, 1fr)
    auto auto;
  align-items: end;
  gap: 10px;
}
.config-filters label,
.nacos-form label {
  display: grid;
  gap: 6px;
  min-width: 0;
  font-size: 13px;
  font-weight: 600;
}
.config-filters :is(select, input),
.nacos-form :is(select, input, textarea) {
  width: 100%;
  min-width: 0;
}
.table-scroll {
  overflow: auto;
}
.config-table {
  width: 100%;
  border-collapse: collapse;
  text-align: left;
}
.config-table :is(th, td) {
  padding: 9px 12px;
  border-bottom: 1px solid var(--line);
}
.config-table th {
  white-space: nowrap;
}
.config-table td.identifier {
  overflow-wrap: anywhere;
  min-width: 125px;
}
.config-pager {
  justify-content: flex-end;
  color: var(--muted);
}
.config-pager span {
  margin-right: auto;
}
.nacos-empty {
  display: grid;
  justify-items: center;
  gap: 9px;
  padding: 34px 16px;
  text-align: center;
  color: var(--muted);
}
.nacos-form {
  display: grid;
  gap: 14px;
}
.editor-context {
  display: flex;
  align-items: center;
  gap: 8px;
  color: var(--muted);
  margin-bottom: 16px;
  overflow-wrap: anywhere;
}
.editor-fields {
  display: grid;
  grid-template-columns: minmax(0, 2fr) minmax(0, 1.5fr) minmax(100px, 1fr);
  gap: 12px;
}
.config-content {
  display: grid;
  gap: 6px;
  min-width: 0;
}
.config-content-heading {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  font-size: 13px;
}
.config-content-heading span {
  color: var(--muted);
  font-size: 12px;
}
@media (max-width: 720px) {
  .config-filters,
  .editor-fields {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .config-filters > label:first-child,
  .editor-fields > label:first-child {
    grid-column: 1 / -1;
  }
}
@media (max-width: 480px) {
  .config-table :is(th, td):nth-child(3) {
    display: none;
  }
  .config-table :is(th, td) {
    padding-inline: 6px;
  }
  .config-table td.identifier {
    min-width: 0;
  }
}
</style>
