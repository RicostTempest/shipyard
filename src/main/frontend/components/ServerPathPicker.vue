<script setup lang="ts">
import { computed, nextTick, onMounted, ref } from "vue";
import { ArrowUp, ChevronRight, FileText, Folder, FolderPlus, HardDrive } from "@lucide/vue";
import { api, errorText, json } from "../api";
import type { FileEntry } from "../types";
import Modal from "./Modal.vue";
import StatusNotice from "./StatusNotice.vue";

const props = defineProps<{ title: string; initialPath: string; fileMode?: boolean }>();
const emit = defineEmits<{ close: []; select: [path: string]; file: [entry: FileEntry] }>();
const path = ref("");
const entries = ref<FileEntry[]>([]);
const loading = ref(false);
const creating = ref(false);
const newFolder = ref(false);
const folderName = ref("");
const folderInput = ref<HTMLInputElement>();
const error = ref("");
const parent = computed(() => {
  const current = /^(?:[A-Za-z]:[\\/]|\\\\)/.test(path.value)
    ? path.value.replace(/\\/g, "/")
    : path.value;
  const root = current.match(/^(?:[A-Za-z]:\/|\/\/[^/]+\/[^/]+\/?|\/)/)?.[0];
  if (!root || current.length <= root.length) return "";
  const lastSlash = current.lastIndexOf("/");
  return lastSlash < root.length ? root : current.slice(0, lastSlash);
});

async function browse(target = "") {
  loading.value = true;
  error.value = "";
  try {
    const endpoint = target
      ? "/file-manager/entries?path=" + encodeURIComponent(target)
      : "/file-manager/roots";
    const result = await api<FileEntry[]>(endpoint, {}, "files");
    entries.value = result.filter(entry => entry.directory || (props.fileMode && entry.editable));
    path.value = target;
  } catch (e) {
    error.value = errorText(e);
  } finally {
    loading.value = false;
  }
}

function openEntry(entry: FileEntry) {
  if (entry.directory) void browse(entry.path);
  else emit("file", entry);
}

function close() {
  if (!creating.value) emit("close");
}

async function openNewFolder() {
  error.value = "";
  folderName.value = "";
  newFolder.value = true;
  await nextTick();
  folderInput.value?.focus();
}

async function createFolder() {
  if (!path.value || !folderName.value.trim() || creating.value) return;
  creating.value = true;
  error.value = "";
  try {
    const created = await api<FileEntry>("/file-manager/entries", json("POST", {
      path: path.value,
      name: folderName.value.trim(),
      directory: true,
    }), "files");
    newFolder.value = false;
    await browse(created.path);
  } catch (e) {
    error.value = errorText(e);
  } finally {
    creating.value = false;
  }
}

onMounted(async () => {
  const initialPath = props.initialPath.trim();
  if (/^(?:[A-Za-z]:[\\/]|\\\\|\/)/.test(initialPath)) {
    await browse(initialPath);
    if (path.value) return;
  }
  await browse();
  if (initialPath && !error.value) {
    error.value = "无法打开当前填写的路径，请从服务器根目录开始浏览。";
  }
});
</script>

<template>
  <Modal :title="title" @close="close">
    <div class="form-stack directory-picker">
      <div class="directory-picker-toolbar">
        <button type="button" class="button" :disabled="!path || loading || creating || newFolder" @click="browse(parent)">
          <ArrowUp :size="16" aria-hidden="true" />上一级
        </button>
        <button v-if="!fileMode" type="button" class="button" :disabled="!path || loading || creating || newFolder" @click="openNewFolder">
          <FolderPlus :size="16" aria-hidden="true" />新建文件夹
        </button>
      </div>
      <p v-if="fileMode" class="help">选择服务器上的 UTF-8 参数文件，内容将解析到启动参数表。</p>
      <p class="directory-picker-path" aria-live="polite">{{ path || "服务器根目录" }}</p>
      <form v-if="newFolder" class="directory-create" @submit.prevent="createFolder">
        <label for="work-directory-new-folder">文件夹名称</label>
        <div class="directory-picker-toolbar">
          <input id="work-directory-new-folder" ref="folderInput" v-model="folderName" required :disabled="creating" />
          <button type="submit" class="button primary" :disabled="creating || !folderName.trim()">{{ creating ? "正在创建…" : "创建" }}</button>
          <button type="button" class="button" :disabled="creating" @click="newFolder = false; error = ''">取消</button>
        </div>
      </form>
      <StatusNotice v-if="error" variant="error">{{ error }}</StatusNotice>
      <p v-if="loading" class="help" role="status">正在读取目录…</p>
      <p v-else-if="!entries.length && !error" class="help">{{ !path ? "没有可浏览的服务器根目录。" : fileMode ? "当前目录没有可选的文本文件或子文件夹。" : "当前目录没有子文件夹。" }}</p>
      <ul v-else-if="entries.length" class="directory-picker-list" :aria-label="fileMode ? '服务器文件和目录' : '可浏览的目录'">
        <li v-for="entry in entries" :key="entry.path">
          <button type="button" :disabled="creating || newFolder || !entry.readable" @click="openEntry(entry)">
            <component :is="!entry.directory ? FileText : path ? Folder : HardDrive" :size="16" aria-hidden="true" />
            <span>{{ entry.name }}</span>
            <small v-if="!entry.readable">无读取权限</small>
            <ChevronRight v-else :size="15" aria-hidden="true" />
          </button>
        </li>
      </ul>
    </div>
    <template #footer>
      <button type="button" class="button" :disabled="creating" @click="close">取消</button>
      <button v-if="!fileMode" type="button" class="button primary" :disabled="!parent || loading || creating || newFolder" @click="emit('select', path)">选择此目录</button>
    </template>
  </Modal>
</template>

<style scoped>
.directory-picker-toolbar {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.directory-picker-path {
  margin: 0;
  padding: 8px 10px;
  border: 1px solid var(--line);
  border-radius: 8px;
  overflow-wrap: anywhere;
}
.directory-create {
  display: grid;
  gap: 6px;
}
.directory-create input {
  flex: 1 1 12rem;
  min-width: 0;
  width: auto;
}
.directory-picker-list {
  margin: 0;
  padding: 0;
  list-style: none;
  max-height: min(260px, 35vh);
  overflow: auto;
  border: 1px solid var(--line);
  border-radius: 8px;
}
.directory-picker-list li + li {
  border-top: 1px solid var(--line);
}
.directory-picker-list button {
  display: flex;
  align-items: center;
  gap: 10px;
  width: 100%;
  min-height: 44px;
  padding: 8px 10px;
  border: 0;
  background: var(--surface);
  text-align: left;
}
.directory-picker-list button:hover:not(:disabled) {
  background: var(--feedback-info-bg);
}
.directory-picker-list button:focus-visible {
  outline-offset: -3px;
}
.directory-picker-list svg {
  flex: none;
}
.directory-picker-list span {
  flex: 1;
  min-width: 0;
  overflow-wrap: anywhere;
}
.directory-picker-list small {
  flex: none;
}
</style>
