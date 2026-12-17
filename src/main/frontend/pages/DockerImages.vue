<!-- @author xiesong @date 2026-11-22 @description 服务器 Docker 镜像列表、归档上传和导入状态 -->
<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { Package, RefreshCw, Search, Trash2, Upload } from "@lucide/vue";
import { RouterLink } from "vue-router";
import Modal from "../components/Modal.vue";
import ImageArchivePicker from "../components/ImageArchivePicker.vue";
import { api, auth, errorText, json } from "../api";
import { confirmAction, notify } from "../ui";
import type { DockerImage } from "../types";
import StatusNotice from "../components/StatusNotice.vue";

type ImportJob = { id: string; archiveName?: string; state: "RUNNING" | "SUCCESS" | "FAILED"; message: string; output: string };
const endpoint = "/docker-images";
const lifecycle = new AbortController();
const images = ref<DockerImage[]>([]);
const jobs = ref<ImportJob[]>([]);
const active = computed(() => jobs.value.some((job) => job.state === "RUNNING"));
const search = ref("");
const importOpen = ref(false);
const selectedArchive = ref<File>();
const loading = ref(true);
const listError = ref("");
const importError = ref("");
const jobsError = ref("");
const uploading = ref(false);
const progress = ref<number>();
const removing = ref("");
const importBusy = computed(() => uploading.value || active.value || Boolean(removing.value));
const filtered = computed(() => {
  const term = search.value.trim().toLowerCase();
  return images.value.filter((row) => `${row.reference} ${row.id}`.toLowerCase().includes(term));
});
function architectureLabel(platforms: string[] = []) {
  if (!platforms.length) return "未识别";
  if (platforms.length === 1 && platforms[0] === "linux/amd64") return "仅 X86_64";
  if (platforms.length === 1 && platforms[0] === "linux/arm64") return "仅 ARM64";
  return platforms.map((platform) => platform === "linux/amd64" ? "X86_64" : platform === "linux/arm64" ? "ARM64" : platform).join(" + ");
}
const shortId = (id: string) => id.replace(/^sha256:/, "").slice(0, 12);
let timer: ReturnType<typeof setTimeout> | undefined;
let request: XMLHttpRequest | undefined;
let loadingJobs = false;

function signal() {
  return AbortSignal.any([lifecycle.signal, AbortSignal.timeout(15000)]);
}

async function loadImages() {
  loading.value = true;
  listError.value = "";
  try { images.value = await api<DockerImage[]>(endpoint, { signal: signal() }); }
  catch (e) { if (!lifecycle.signal.aborted) listError.value = errorText(e); }
  finally { loading.value = false; }
}

function schedule() {
  clearTimeout(timer);
  if (!lifecycle.signal.aborted && active.value) timer = setTimeout(() => void loadJobs(), 2000);
}

async function loadJobs() {
  if (loadingJobs) return;
  loadingJobs = true;
  try {
    const next = await api<ImportJob[]>(endpoint + "/imports", { signal: signal() });
    const finished = next.some((job) => job.state === "SUCCESS" &&
      !jobs.value.some((old) => old.id === job.id && old.state === "SUCCESS"));
    jobs.value = next;
    jobsError.value = "";
    if (finished) void loadImages();
  } catch (e) {
    if (!lifecycle.signal.aborted) jobsError.value = errorText(e);
  } finally { loadingJobs = false; schedule(); }
}

function refresh() { void loadImages(); void loadJobs(); }

function send(file: File): Promise<ImportJob> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    request = xhr;
    xhr.open("POST", `/api/v2${endpoint}/imports`);
    xhr.responseType = "json";
    xhr.timeout = 30 * 60 * 1000;
    if (auth.csrfToken) xhr.setRequestHeader("X-CSRF-Token", auth.csrfToken);
    xhr.upload.onprogress = (event) => {
      if (event.lengthComputable) progress.value = Math.round(event.loaded * 100 / event.total);
    };
    xhr.onload = () => {
      if (xhr.status >= 200 && xhr.status < 300 && xhr.response?.code === 0) resolve(xhr.response.data);
      else reject(new Error(xhr.response?.message || `镜像上传失败（${xhr.status}）`));
    };
    xhr.onerror = () => reject(new Error("上传连接中断，请刷新导入记录后重试。"));
    xhr.ontimeout = () => reject(new Error("镜像上传超时，请刷新导入记录后重试。"));
    xhr.onabort = () => reject(new Error("镜像上传已取消。"));
    const body = new FormData();
    body.append("file", file);
    xhr.send(body);
  });
}

function closeImport() {
  if (uploading.value) return;
  importOpen.value = false;
  selectedArchive.value = undefined;
}

async function upload() {
  const file = selectedArchive.value;
  if (!file || importBusy.value || !auth.fullCapabilities) return;
  uploading.value = true;
  progress.value = undefined;
  importError.value = "";
  try {
    const job = await send(file);
    jobs.value = [job, ...jobs.value.filter((item) => item.id !== job.id)].slice(0, 5);
    selectedArchive.value = undefined;
    importOpen.value = false;
    if (job.state === "SUCCESS") void loadImages();
    schedule();
  } catch (e) {
    if (!lifecycle.signal.aborted) {
      importError.value = errorText(e);
      await loadJobs();
    }
  } finally { uploading.value = false; request = undefined; }
}

async function remove(image: DockerImage) {
  if (removing.value || !auth.fullCapabilities || active.value) return;
  removing.value = image.reference;
  try {
    if (!(await confirmAction("删除镜像", `从服务器 Docker 删除 ${image.reference}？`, "删除镜像"))) return;
    await api(endpoint + "/remove", { ...json("POST", { reference: image.reference, id: image.id }), signal: signal() });
    notify("镜像引用已删除");
    await loadImages();
  } catch (e) {
    if (!lifecycle.signal.aborted) {
      notify(errorText(e), true);
      await loadImages();
    }
  } finally { removing.value = ""; }
}

onMounted(refresh);
onBeforeUnmount(() => {
  lifecycle.abort();
  clearTimeout(timer);
  request?.abort();
});
</script>

<template>
  <section class="panel image-panel" aria-labelledby="docker-image-title">
    <div class="image-heading">
      <div>
        <h2 id="docker-image-title">服务器镜像</h2>
        <p v-if="!auth.fullCapabilities" class="help">导入与删除镜像需要在<RouterLink class="text-link" to="/settings">环境准备</RouterLink>解锁维护能力。</p>
      </div>
      <div class="actions">
        <button class="button secondary" :disabled="loading" @click="refresh"><RefreshCw :size="15" />刷新</button>
        <button type="button" class="button primary" aria-haspopup="dialog" :disabled="!auth.fullCapabilities || importBusy" @click="importError = ''; importOpen = true">
          <Upload :size="15" aria-hidden="true" />导入镜像
        </button>
      </div>
    </div>

    <StatusNotice v-if="listError" variant="error" :message="listError" />
    <Modal v-if="importOpen" title="导入 Docker 镜像" @close="closeImport">
      <div class="image-import-form">
        <p class="help">使用 <code>docker save</code> 生成的归档。导入可能更新服务器上的同名标签。</p>
        <ImageArchivePicker v-model="selectedArchive" :disabled="importBusy || !auth.fullCapabilities" @picked="importError = ''" />
        <StatusNotice v-if="importError" variant="error" :message="importError" />
        <StatusNotice v-if="uploading" variant="pending" :message="progress === 100 ? '服务器正在暂存归档…' : '正在上传镜像归档…'">
          <template #detail>
            <progress :value="progress" max="100" aria-label="镜像上传进度" />
            <span v-if="progress !== undefined"> {{ progress }}%</span>
          </template>
        </StatusNotice>
      </div>
      <template #footer>
        <button type="button" class="button" :disabled="uploading" @click="closeImport">取消</button>
        <button type="button" class="button primary" :disabled="!selectedArchive || importBusy || !auth.fullCapabilities" @click="upload">确认导入</button>
      </template>
    </Modal>

    <div v-if="images.length && !listError" class="image-toolbar">
      <label class="image-search"><Search :size="16" aria-hidden="true" /><input v-model="search" type="search" placeholder="搜索镜像、标签或 ID" aria-label="搜索镜像、标签或 ID" /></label>
      <span class="help">{{ filtered.length }} 条镜像记录</span>
    </div>
    <div v-if="filtered.length && !listError" class="table-wrap">
      <table aria-label="Docker 镜像列表">
        <thead><tr><th>镜像仓库</th><th class="image-desktop-meta">标签</th><th class="image-desktop-meta">架构覆盖</th><th class="image-desktop-meta">镜像 ID</th><th class="image-desktop-meta">大小</th><th class="image-desktop-meta">创建时间</th><th v-if="auth.fullCapabilities" class="right">操作</th></tr></thead>
        <tbody>
          <tr v-for="image in filtered" :key="`${image.reference}/${image.id}`">
            <td>
              <strong>{{ image.repository === "<none>" ? "未标记镜像" : image.repository }}</strong>
              <div class="image-mobile-meta help">
                <span>{{ image.tag === "<none>" ? "无标签" : image.tag }}</span>
                <span> · {{ architectureLabel(image.platforms) }}</span>
                <span v-if="image.size"> · {{ image.size }}</span>
                <div><code :title="image.id">{{ shortId(image.id) }}</code><span v-if="image.createdAt"> · {{ image.createdAt.slice(0, 10) }}</span></div>
              </div>
            </td>
            <td class="image-desktop-meta">{{ image.tag === "<none>" ? "—" : image.tag }}</td>
            <td class="image-desktop-meta">{{ architectureLabel(image.platforms) }}</td>
            <td class="image-desktop-meta"><code :title="image.id">{{ shortId(image.id) }}</code></td>
            <td class="image-desktop-meta">{{ image.size || "—" }}</td>
            <td class="image-desktop-meta image-created">{{ image.createdAt || "—" }}</td>
            <td v-if="auth.fullCapabilities"><div class="row-actions"><button class="icon-button" :disabled="uploading || active || Boolean(removing)" :aria-label="`删除 ${image.reference}`" title="删除镜像" @click="remove(image)"><Trash2 :size="16" /></button></div></td>
          </tr>
        </tbody>
      </table>
    </div>
    <div v-else-if="loading && !listError" class="empty-state" role="status">正在读取 Docker 镜像…</div>
    <div v-else-if="!listError" class="empty-state">
      <Package :size="28" aria-hidden="true" />
      <h3>{{ search.trim() ? "没有匹配的镜像" : "服务器上还没有镜像" }}</h3>
      <p v-if="search.trim()">试试其他仓库名、标签或镜像 ID。</p>
      <p v-else-if="auth.fullCapabilities">导入镜像归档后，镜像会出现在列表中。</p>
    </div>
  </section>

  <section v-if="jobs.length || jobsError" class="panel image-panel" aria-labelledby="docker-import-title">
    <h2 id="docker-import-title">最近导入</h2>
    <StatusNotice v-if="jobsError" variant="error" :message="jobsError" />
    <StatusNotice v-for="job in jobs" :key="job.id" :variant="job.state === 'RUNNING' ? 'pending' : job.state === 'SUCCESS' ? 'success' : 'error'" :title="job.archiveName" :message="job.message">
      <template v-if="job.output" #detail><details><summary>查看 Docker 输出</summary><pre class="image-output">{{ job.output }}</pre></details></template>
    </StatusNotice>
  </section>
</template>

<style scoped>
.image-import-form { display: grid; gap: 14px; }

.image-panel { display: grid; gap: 16px; padding: 20px; min-width: 0; }
.image-panel + .image-panel { margin-top: 20px; }
.image-heading, .image-toolbar, .image-search { display: flex; align-items: center; gap: 12px; }
.image-heading, .image-toolbar { justify-content: space-between; flex-wrap: wrap; }
.image-heading { align-items: flex-start; }
.image-heading .help { margin: 6px 0 0; }
.image-panel h2 { margin: 0; }
.image-search { flex-direction: row; flex: 0 1 22rem; }
.image-search svg { flex: none; color: var(--muted); }
.image-created { white-space: nowrap; }
.image-mobile-meta { display: none; }
.image-output { margin: 8px 0 0; white-space: pre-wrap; overflow-wrap: anywhere; }
td:first-child { overflow-wrap: anywhere; }
@media (max-width: 550px) {
  .image-panel { padding: 14px; }
  .image-search { flex-basis: 100%; }
  .image-panel .table-wrap table { min-width: 0; }
  .image-desktop-meta { display: none; }
  .image-mobile-meta { display: block; margin-top: 4px; }
}
</style>
