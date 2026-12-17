<script setup lang="ts">
import StatusNotice from "../components/StatusNotice.vue";
import { ref, computed, watch, onMounted } from "vue";
import { useRoute } from "vue-router";
import {
  Folder,
  FileText,
  Upload,
  RefreshCw,
  ArrowUp,
  ArrowLeft,
  ArrowRight,
  Search,
  Download,
  Pencil,
  Trash2,
  HardDrive,
  Save,
  FolderOpen,
} from "@lucide/vue";
import { api, json, bytes, errorText, credentials, download } from "../api";
import { notify, confirmAction } from "../ui";
import { confirmDiscardChanges, trackUnsavedChanges } from "../unsavedChanges";
import type { FileEntry } from "../types";
import Modal from "../components/Modal.vue";
import LogViewer from "../components/LogViewer.vue";
const route = useRoute();
const entries = ref<FileEntry[]>([]);
const roots = ref<FileEntry[]>([]);
const path = ref(typeof route.query.path === "string" ? route.query.path : "");
const loadedPath = ref("");
const history = ref<string[]>([]);
const historyIndex = ref(-1);
const canGoBack = computed(() => historyIndex.value > 0);
const canGoForward = computed(
  () => historyIndex.value < history.value.length - 1,
);
function normalizePath(value: string) {
  const normalized = value.trim().replace(/\\/g, "/");
  const drive = normalized.match(/^[A-Za-z]:(?:\/|$)/)?.[0];
  if (!drive && !normalized.startsWith("/"))
    throw new Error("请输入服务器绝对路径，例如 /srv/app 或 C:/app");
  const unc = !drive && normalized.startsWith("//");
  const prefix = drive ? normalized.slice(0, 2) + "/" : unc ? "//" : "/";
  const segments: string[] = [];
  for (const segment of normalized
    .slice(drive ? drive.length : prefix.length)
    .split("/")) {
    if (!segment || segment === ".") continue;
    if (segment === "..") {
      if (segments.length > (unc ? 2 : 0)) segments.pop();
    } else segments.push(segment);
  }
  if (unc && segments.length < 2)
    throw new Error("请输入完整的网络共享路径，例如 \\\\server\\share");
  return prefix + segments.join("/");
}
const parentPath = computed(() => {
  if (!loadedPath.value) return "";
  const current = loadedPath.value;
  const root =
    current.match(/^[A-Za-z]:\//)?.[0] ||
    current.match(/^\/\/[^/]+\/[^/]+/)?.[0] ||
    "/";
  if (current === root) return "";
  const index = current.lastIndexOf("/");
  return index < root.length ? root : current.slice(0, index);
});
const search = ref("");
const loading = ref(false);
const error = ref("");
const upload = ref<HTMLInputElement>();
const busy = ref(false);
const logFile = ref<FileEntry>();
const editor = ref<{ name: string; path: string; content: string }>();
const original = ref("");
const rename = ref<FileEntry>();
const newName = ref("");
const create = ref(false);
const createName = ref("");
const createDirectory = ref(false);
const filtered = computed(() =>
  entries.value
    .filter((e) => e.name.toLowerCase().includes(search.value.toLowerCase()))
    .sort(
      (a, b) =>
        Number(b.directory) - Number(a.directory) ||
        a.name.localeCompare(b.name),
    ),
);
const dirty = computed(
  () => !!editor.value && editor.value.content !== original.value,
);
const renameDirty = () => !!rename.value && newName.value !== rename.value.name;
const createDirty = () => create.value && (!!createName.value || createDirectory.value);
trackUnsavedChanges(() => dirty.value || renameDirty() || createDirty());

async function closeRename() {
  if (busy.value || !(await confirmDiscardChanges(renameDirty()))) return;
  rename.value = undefined;
}
async function closeCreate() {
  if (busy.value || !(await confirmDiscardChanges(createDirty()))) return;
  create.value = false;
}
async function load(target = path.value, historyTarget?: number) {
  if (loading.value) return;
  loading.value = true;
  error.value = "";
  try {
    target = normalizePath(target);
    const result = await api<FileEntry[]>(
      "/file-manager/entries?path=" + encodeURIComponent(target),
      {},
      "files",
    );
    if (historyTarget !== undefined) {
      historyIndex.value = historyTarget;
    } else if (history.value[historyIndex.value] !== target) {
      history.value = history.value.slice(0, historyIndex.value + 1);
      history.value.push(target);
      historyIndex.value = history.value.length - 1;
    }
    entries.value = result;
    loadedPath.value = target;
    path.value = target;
    search.value = "";
    error.value = "";
  } catch (e) {
    error.value = errorText(e);
  } finally {
    loading.value = false;
  }
}
async function connect() {
  try {
    roots.value = await api<FileEntry[]>("/file-manager/roots", {}, "files");
    await load(path.value || roots.value[0]?.path || "");
  } catch (e) {
    error.value = errorText(e);
  }
}
function parent() {
  if (parentPath.value) void load(parentPath.value);
}
function goHistory(offset: number) {
  const index = historyIndex.value + offset;
  const target = history.value[index];
  if (target !== undefined) void load(target, index);
}
function pathKeydown(event: KeyboardEvent) {
  if (
    (event.ctrlKey || event.metaKey) &&
    !event.altKey &&
    event.key.toLowerCase() === "a"
  ) {
    event.preventDefault();
    event.stopPropagation();
    (event.currentTarget as HTMLInputElement).select();
  } else if (event.key === "Escape") {
    event.preventDefault();
    event.stopPropagation();
    path.value = loadedPath.value;
  }
}
async function open(entry: FileEntry) {
  if (entry.directory) {
    void load(entry.path);
    return;
  }
  if (/\.log$/i.test(entry.name)) {
    logFile.value = entry;
    return;
  }
  if (!entry.editable) {
    notify("此文件不支持在线文本编辑，可下载后查看");
    return;
  }
  try {
    editor.value = await api(
      "/file-manager/content?path=" + encodeURIComponent(entry.path),
      {},
      "files",
    );
    original.value = editor.value!.content;
  } catch (e) {
    notify(errorText(e), true);
  }
}
async function closeEditor() {
  if (busy.value || !(await confirmDiscardChanges(dirty.value))) return;
  editor.value = undefined;
}
async function save() {
  if (!editor.value) return;
  if (
    !(await confirmAction(
      "覆盖保存文件",
      `保存会覆盖 ${editor.value.path} 的文本内容，请确认没有其他人同时修改。`,
      "保存文件",
    ))
  )
    return;
  busy.value = true;
  try {
    await api(
      "/file-manager/content",
      json("PUT", { path: editor.value.path, content: editor.value.content }),
      "files",
    );
    original.value = editor.value.content;
    notify("文件已保存");
    void load(loadedPath.value);
  } catch (e) {
    notify(errorText(e), true);
  } finally {
    busy.value = false;
  }
}
async function remove(e: FileEntry) {
  if (
    !(await confirmAction(
      "删除文件",
      `确认删除 ${e.path}？仅允许删除文件或空目录，无法撤销。`,
      "删除",
    ))
  )
    return;
  busy.value = true;
  try {
    await api(
      "/file-manager/entry?path=" + encodeURIComponent(e.path),
      json("DELETE"),
      "files",
    );
    notify("已删除");
    await load(loadedPath.value);
  } catch (e) {
    notify(errorText(e), true);
  } finally {
    busy.value = false;
  }
}
async function renameEntry() {
  if (!rename.value) return;
  busy.value = true;
  try {
    await api(
      "/file-manager/rename",
      json("POST", { path: rename.value.path, newName: newName.value }),
      "files",
    );
    rename.value = undefined;
    notify("已重命名");
    void load(loadedPath.value);
  } catch (e) {
    notify(errorText(e), true);
  } finally {
    busy.value = false;
  }
}
async function uploadFile(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  if (!file) return;
  const form = new FormData();
  form.append("file", file);
  busy.value = true;
  try {
    await api(
      "/file-manager/upload?path=" + encodeURIComponent(loadedPath.value),
      { method: "POST", body: form, signal: AbortSignal.timeout(600000) },
      "files",
    );
    notify("上传完成");
    await load(loadedPath.value);
  } catch (e) {
    notify(errorText(e), true);
  } finally {
    busy.value = false;
    input.value = "";
  }
}
async function createEntry() {
  busy.value = true;
  try {
    await api(
      "/file-manager/entries",
      json("POST", {
        path: loadedPath.value,
        name: createName.value,
        directory: createDirectory.value,
      }),
      "files",
    );
    create.value = false;
    notify("创建成功");
    await load(loadedPath.value);
  } catch (e) {
    notify(errorText(e), true);
  } finally {
    busy.value = false;
  }
}
async function getFile(e: FileEntry) {
  try {
    await download(e.path);
  } catch (error) {
    notify(errorText(error), true);
  }
}
watch(
  () => route.query.path,
  (value) => {
    if (typeof value === "string" && value !== loadedPath.value)
      void load(value);
  },
);
onMounted(connect);
</script>
<template>
  <Teleport to="#page-actions"
    ><div class="actions">
      <button class="button" :disabled="loading" @click="load(loadedPath)">
        <RefreshCw :size="15" />刷新</button
      ><input ref="upload" hidden type="file" @change="uploadFile" /><button
        class="button"
        :disabled="busy || !loadedPath"
        @click="
          create = true;
          createName = '';
          createDirectory = false;
        "
      >
        <FolderOpen :size="16" />新建</button
      ><button
        class="button primary"
        :disabled="busy || !loadedPath"
        @click="upload?.click()"
      >
        <Upload :size="16" />上传文件
      </button>
    </div></Teleport
  >
  <StatusNotice v-if="error" variant="error"
    >{{ error
    }}<template #actions
      ><button class="text-button" @click="connect">重试</button></template
    ></StatusNotice
  >
  <section class="panel">
    <div class="file-toolbar">
      <div class="file-navigation" role="group" aria-label="目录导航">
        <button
          class="icon-button"
          aria-label="后退"
          title="后退"
          :disabled="loading || !canGoBack"
          @click="goHistory(-1)"
        >
          <ArrowLeft :size="19" />
        </button>
        <button
          class="icon-button"
          aria-label="前进"
          title="前进"
          :disabled="loading || !canGoForward"
          @click="goHistory(1)"
        >
          <ArrowRight :size="19" />
        </button>
        <button
          class="icon-button"
          aria-label="返回上级目录"
          :title="parentPath ? '返回上级目录：' + parentPath : '已在根目录'"
          :disabled="loading || !parentPath"
          @click="parent"
        >
          <ArrowUp :size="19" />
        </button>
      </div>
      <form class="path-form" @submit.prevent="load()">
        <Folder :size="17" /><input
          v-model="path"
          placeholder="输入服务器绝对路径并回车"
          aria-label="目录路径"
          autocomplete="off"
          spellcheck="false"
          @keydown="pathKeydown"
        /><button class="button small" :disabled="loading || !path.trim()">
          前往
        </button>
      </form>
    </div>
    <div class="file-roots">
      <button
        v-for="root in roots"
        :key="root.path"
        class="text-button"
        :disabled="loading"
        @click="load(root.path)"
      >
        <HardDrive :size="14" />{{ root.path }}
      </button>
      <div class="search-box small">
        <Search :size="15" /><input
          v-model="search"
          placeholder="搜索当前目录"
          aria-label="搜索当前目录"
        />
      </div>
    </div>
    <div v-if="loading" class="loading-panel">正在读取目录…</div>
    <div class="table-wrap" v-else-if="filtered.length">
      <table>
        <thead>
          <tr>
            <th>名称</th>
            <th>大小</th>
            <th>修改时间</th>
            <th>权限</th>
            <th class="right">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="e in filtered" :key="e.path">
            <td>
              <button
                class="file-name"
                :disabled="!e.readable"
                @click="open(e)"
              >
                <Folder
                  v-if="e.directory"
                  :size="22"
                  class="folder-color"
                /><FileText v-else :size="21" class="muted" /><span>{{
                  e.name
                }}</span>
              </button>
            </td>
            <td>{{ e.directory ? "—" : bytes(e.size) }}</td>
            <td>
              {{
                new Date(e.modifiedTime).toLocaleString("zh-CN", {
                  hour12: false,
                })
              }}
            </td>
            <td>
              <span class="badge" :class="e.writable ? 'good' : ''">{{
                e.writable ? "读写" : e.readable ? "只读" : "不可读"
              }}</span>
            </td>
            <td>
              <div class="row-actions">
                <button
                  v-if="!e.directory"
                  class="icon-button"
                  :aria-label="'下载 ' + e.name"
                  :disabled="busy || !e.readable"
                  @click="getFile(e)"
                >
                  <Download :size="16" /></button
                ><button
                  class="icon-button"
                  :aria-label="'重命名 ' + e.name"
                  :disabled="busy || !e.writable"
                  @click="
                    rename = e;
                    newName = e.name;
                  "
                >
                  <Pencil :size="16" /></button
                ><button
                  class="icon-button danger-text"
                  :aria-label="'删除 ' + e.name"
                  :disabled="busy || !e.writable"
                  @click="remove(e)"
                >
                  <Trash2 :size="16" />
                </button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <div v-else-if="!error" class="empty">
      <FolderOpen :size="38" /><strong>{{
        search ? "没有找到匹配文件" : "此目录为空"
      }}</strong>
      <p>可上传文件，或创建文件与目录</p>
    </div>
    <div class="table-footer">
      <span
        >{{ filtered.length }} 项 ·
        {{ entries.filter((e) => e.directory).length }} 个目录</span
      ><code>{{ loadedPath || "尚未连接" }}</code>
    </div>
  </section>
  <LogViewer
    v-if="logFile"
    :key="logFile.path"
    :title="logFile.name"
    :endpoint="'/file-manager/tail?path=' + encodeURIComponent(logFile.path)"
    @close="logFile = undefined"
  />
  <Modal
    v-if="editor"
    :title="editor.name + ' · 文本编辑' + (dirty ? '（未保存）' : '')"
    wide
    @close="closeEditor"
    ><code class="editor-path">{{ editor.path }}</code
    ><textarea
      v-model="editor.content"
      class="code-editor"
      spellcheck="false"
      aria-label="文件内容"
    ></textarea
    ><template #footer
      ><button class="button" :disabled="busy" @click="closeEditor">关闭</button
      ><button class="button primary" :disabled="busy || !dirty" @click="save">
        <Save :size="15" />保存修改
      </button></template
    ></Modal
  ><Modal v-if="rename" title="重命名" @close="closeRename"
    ><form id="rename-form" @submit.prevent="renameEntry">
      <label
        >新名称<input v-model="newName" required pattern="[^/\\]+"
      /></label>
    </form>
    <template #footer
      ><button class="button" :disabled="busy" @click="closeRename">取消</button
      ><button class="button primary" form="rename-form" :disabled="busy">
        保存名称
      </button></template
    ></Modal
  ><Modal v-if="create" title="新建文件或目录" @close="closeCreate"
    ><form id="create-file" @submit.prevent="createEntry" class="form-stack">
      <label
        >类型<select v-model="createDirectory">
          <option :value="false">空文件</option>
          <option :value="true">目录</option>
        </select></label
      ><label
        >名称<input
          v-model="createName"
          required
          pattern="[^/\\]+"
          placeholder="单个文件或目录名称"
      /></label>
      <p class="help">创建于 {{ loadedPath }}；已存在的条目不会被覆盖。</p>
    </form>
    <template #footer
      ><button class="button" :disabled="busy" @click="closeCreate">取消</button
      ><button class="button primary" form="create-file" :disabled="busy">
        创建
      </button></template
    ></Modal
  >
</template>
