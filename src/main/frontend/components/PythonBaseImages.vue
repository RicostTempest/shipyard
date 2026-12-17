<!--
@author xiesong
@date 2026-11-19
@description Python 基础镜像选择、检查与离线传输
-->
<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { Download, Upload, RefreshCw, Container } from "@lucide/vue";
import StatusNotice from "./StatusNotice.vue";
import ImageArchivePicker from "./ImageArchivePicker.vue";
import { api, auth, bytes, errorText, json } from "../api";

type ImageStatus = {
  image: string;
  dockerAvailable: boolean;
  present: boolean;
  ready: boolean;
  message: string;
  architecture?: string;
  os?: string;
  size?: number;
};
type ImageJob = {
  id: string;
  image: string;
  operation: "IMPORT" | "EXPORT";
  state: "RUNNING" | "SUCCESS" | "FAILED";
  message: string;
  output: string;
  archiveSize: number;
  armBuild?: boolean;
};
const endpoint = "/project-settings/python/base-images";
const props = defineProps<{
  images?: string[];
  kind?: "java" | "python";
  managed?: boolean;
}>();
const emit = defineEmits<{
  imported: [];
  selection: [image: string, ready: boolean];
}>();
const javaImage = props.kind === "java";
const kind = javaImage ? "java" : "python";
const defaultImage = javaImage
  ? "eclipse-temurin:8-jre"
  : "pywork/python-runtime:3.11.14-uv0.13.7-bookworm-20261110";
const presets = javaImage
  ? ["eclipse-temurin:17-jre", "eclipse-temurin:21-jre"]
  : [];
const imageTitle = javaImage ? "Java 基础镜像" : "Python 基础镜像";
const customOption = "_custom";
const selectedOption = ref(defaultImage);
const customImage = ref("");
const image = computed(() =>
  selectedOption.value === customOption
    ? customImage.value
    : selectedOption.value,
);
const imageOptions = computed(() =>
  [
    ...new Set([
      defaultImage,
      ...presets,
      ...(props.images || []).filter((name) => !name.endsWith("-arm64")),
      selectedOption.value,
    ]),
  ].filter((option) => option !== customOption),
);
const status = ref<ImageStatus>();
const armStatus = ref<ImageStatus>();
const armMode = ref(false);
const importStatus = computed(() => armMode.value ? armStatus.value : status.value);
const job = ref<ImageJob>();
const selected = ref<File>();
const transferOpen = ref(!props.managed);
const checking = ref(false);
const starting = ref(false);
const uploading = ref(false);
const loadingJobs = ref(true);
const progress = ref(0);
const error = ref("");
const pollingError = ref("");
const active = computed(() => job.value?.state === "RUNNING");
const busy = computed(
  () => loadingJobs.value || starting.value || uploading.value || active.value,
);
const query = () => "?image=" + encodeURIComponent(image.value.trim());
const importQuery = () => query() + (javaImage ? "&javaImage=true" : armMode.value ? "&armBuild=true" : "");
function toggleImport(arm: boolean) {
  const open = !transferOpen.value || armMode.value !== arm;
  armMode.value = arm;
  selected.value = undefined;
  error.value = "";
  transferOpen.value = open;
  if (open && arm) void inspect();
}
const tasksUrl = endpoint + "/tasks" + (javaImage ? "?javaImage=true" : "");
const validImage = computed(() =>
  /^[A-Za-z0-9][A-Za-z0-9._/:@-]{0,250}$/.test(image.value.trim()),
);
const downloadUrl = computed(
  () =>
    "/api/v2" +
    endpoint +
    "/tasks/" +
    encodeURIComponent(job.value?.id || "") +
    "/download",
);
const lifecycle = new AbortController();
let timer: ReturnType<typeof setTimeout> | undefined;
let request: XMLHttpRequest | undefined;
let disposed = false;
let checkVersion = 0;
watch(image, () => {
  status.value = undefined;
  armStatus.value = undefined;
  checkVersion++;
  checking.value = false;
  selected.value = undefined;
  if (selectedOption.value !== customOption && !loadingJobs.value)
    void inspect();
});
async function inspect() {
  if (checking.value || !validImage.value) return;
  checking.value = true;
  const version = ++checkVersion;
  try {
    const options = { signal: lifecycle.signal };
    const suffix = query();
    const [result, armResult] = await Promise.all([
      api<ImageStatus>(endpoint + (javaImage ? "/java" : "") + suffix, options),
      !javaImage && props.managed && !image.value.includes("@")
        ? api<ImageStatus>(endpoint + "/arm-build" + suffix, options).catch(() => undefined)
        : undefined,
    ]);
    if (version === checkVersion) {
      status.value = result;
      armStatus.value = armResult;
      error.value = "";
    }
  } catch (e) {
    if (!disposed && version === checkVersion) error.value = errorText(e);
  } finally {
    if (version === checkVersion) checking.value = false;
  }
}
watch(
  [image, status],
  ([reference, result]) => {
    emit(
      "selection",
      reference.trim(),
      Boolean(result?.ready && result.image === reference.trim()),
    );
  },
  { immediate: true },
);
async function selectImage(reference: string) {
  if (image.value !== reference) selectedOption.value = reference;
  else await inspect();
}
defineExpose({ inspect, selectImage });
function schedule() {
  clearTimeout(timer);
  if (!disposed && active.value) timer = setTimeout(() => void poll(), 2000);
}
async function poll() {
  if (!job.value || disposed) return;
  try {
    job.value = await api<ImageJob>(
      endpoint + "/tasks/" + encodeURIComponent(job.value.id),
      { signal: lifecycle.signal },
    );
    pollingError.value = "";
    if (!active.value) {
      if (job.value.operation === "IMPORT" && job.value.state === "SUCCESS")
        emit("imported");
      await inspect();
    }
  } catch (e) {
    if (!disposed) {
      const status = (e as { status?: number }).status;
      if (status === 400 || status === 404) {
        job.value = undefined;
        error.value = errorText(e);
      } else
        pollingError.value =
          "进度查询失败：" + errorText(e) + "。正在重试，可刷新页面恢复任务。";
    }
  }
  schedule();
}
async function loadJobs() {
  try {
    const jobs = await api<ImageJob[]>(tasksUrl, {
      signal: lifecycle.signal,
    });
    job.value = jobs[0];
    if (active.value && job.value) {
      selectedOption.value = job.value.image;
      armMode.value = Boolean(job.value.armBuild);
      transferOpen.value = true;
    }
    schedule();
  } catch (e) {
    if (!disposed) error.value = errorText(e);
  } finally {
    loadingJobs.value = false;
  }
}
function send(file: File): Promise<ImageJob> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    request = xhr;
    xhr.open("POST", "/api/v2" + endpoint + "/imports" + importQuery());
    xhr.timeout = 1800000;
    if (auth.csrfToken) xhr.setRequestHeader("X-CSRF-Token", auth.csrfToken);
    xhr.upload.onprogress = (event) => {
      if (event.lengthComputable)
        progress.value = Math.round((event.loaded / event.total) * 100);
    };
    xhr.onload = () => {
      try {
        const result = JSON.parse(xhr.responseText);
        if (xhr.status < 200 || xhr.status >= 300 || result.code !== 0)
          throw new Error(result.message || `上传失败（${xhr.status}）`);
        resolve(result.data);
      } catch (e) {
        reject(
          e instanceof SyntaxError
            ? new Error(
                `上传失败（${xhr.status}），请检查反向代理的上传大小限制。`,
              )
            : e,
        );
      }
    };
    xhr.onerror = () =>
      reject(new Error("上传连接中断，请检查网络后刷新任务状态。"));
    xhr.ontimeout = () =>
      reject(new Error("镜像上传超时，请刷新任务状态后重试。"));
    xhr.onabort = () => reject(new Error("镜像上传已取消"));
    const form = new FormData();
    form.append("file", file);
    xhr.send(form);
  });
}
async function importImage() {
  if (busy.value || !selected.value || !validImage.value) return;
  uploading.value = true;
  progress.value = 0;
  error.value = "";
  try {
    job.value = await send(selected.value);
    selected.value = undefined;
    if (!active.value) {
      if (job.value.state === "SUCCESS") emit("imported");
      await inspect();
    }
    schedule();
  } catch (e) {
    if (!disposed) {
      error.value = errorText(e);
      await loadJobs();
    }
  } finally {
    uploading.value = false;
    request = undefined;
  }
}
async function exportImage() {
  if (busy.value || !validImage.value || !status.value?.present) return;
  starting.value = true;
  error.value = "";
  try {
    job.value = await api<ImageJob>(
      endpoint + "/exports" + query(),
      json("POST"),
    );
    schedule();
  } catch (e) {
    if (!disposed) {
      error.value = errorText(e);
      await loadJobs();
    }
  } finally {
    starting.value = false;
  }
}
onMounted(async () => {
  await loadJobs();
  if (!disposed) await inspect();
});
onBeforeUnmount(() => {
  disposed = true;
  lifecycle.abort();
  clearTimeout(timer);
  request?.abort();
});
</script>

<template>
  <section
    class="panel python-base-images"
    :aria-labelledby="`${kind}-base-images-title`"
  >
    <div class="section-head base-image-heading">
      <h2 :id="`${kind}-base-images-title`">
        <Container :size="18" aria-hidden="true" />{{ imageTitle }}
      </h2>
      <div class="base-image-header-actions">
        <button
          v-if="managed"
          class="button"
          type="button"
          :disabled="busy || !validImage"
          :aria-expanded="transferOpen && !armMode"
          :aria-controls="`${kind}-base-image-transfer`"
          @click="toggleImport(false)"
        >
          <Upload :size="15" aria-hidden="true" />导入{{ javaImage ? ' Java' : ' Python' }} 镜像
        </button>
        <button
          class="button"
          type="button"
          :disabled="checking || busy || !validImage"
          @click="inspect"
        >
        <RefreshCw
          :size="15"
          :class="{ spinning: checking }"
          aria-hidden="true"
        />{{ checking ? "正在检查…" : "检查镜像" }}
        </button>
      </div>
    </div>
    <p v-if="!javaImage" class="help">
      选择与服务
      <code>PYTHON_IMAGE</code> 一致的镜像。服务版本包不包含基础镜像。
    </p>
    <p v-else class="help">
      按服务要求选择 Java 8、17 或 21 运行镜像，也可以检查自定义镜像。
    </p>
    <fieldset class="base-image-options" :disabled="busy">
      <legend>选择基础镜像</legend>
      <label
        v-for="option in imageOptions"
        :key="option"
        class="base-image-option"
      >
        <input
          v-model="selectedOption"
          type="radio"
          :name="`${kind}-base-image`"
          :value="option"
        />
        <span>
          <span v-if="option === defaultImage" class="base-image-option-label"
            >平台默认镜像</span
          >
          <code>{{ option }}</code>
        </span>
      </label>
      <label class="base-image-option">
        <input
          v-model="selectedOption"
          type="radio"
          :name="`${kind}-base-image`"
          :value="customOption"
        />
        自定义镜像
      </label>
    </fieldset>
    <label v-if="selectedOption === customOption"
      >基础镜像名称
      <input
        v-model="customImage"
        :disabled="busy"
        autocomplete="off"
        spellcheck="false"
        placeholder="仓库/镜像:标签"
        @keydown.enter.prevent="inspect"
      />
    </label>
    <div v-if="status" class="base-image-status-line" aria-live="polite">
      <span
        class="badge"
        :class="status.ready ? 'good' : 'base-image-warning'"
        >{{
          status.ready
            ? "镜像已就绪"
            : status.present
              ? "版本待核对"
              : status.dockerAvailable
                ? "缺少基础镜像"
                : "Docker 不可用"
        }}</span
      >
      <span v-if="status?.present" class="help"
        >{{ status.os }}/{{ status.architecture }} ·
        {{ bytes(status.size) }}</span
      >
      <p class="help base-image-message">{{ status.message }}</p>
    </div>
    <p
      v-if="customImage.trim() && !validImage"
      class="base-image-error"
      role="alert"
    >
      请填写有效的基础镜像名称。
    </p>
    <div v-if="!javaImage && managed" class="arm-build-row">
      <div>
        <h3>ARM64 依赖导出</h3>
        <p class="help">复用当前 Python 版本的 ARM64 基础镜像，导入后自动使用独立标签。</p>
        <p v-if="armStatus" class="help" aria-live="polite">
          <span class="badge" :class="armStatus.ready ? 'good' : 'base-image-warning'">{{ armStatus.ready ? '已导入' : '待导入' }}</span>
          <code>{{ armStatus.image }}</code>
        </p>
      </div>
      <button type="button" class="button" :disabled="busy || !validImage || image.includes('@')"
        :aria-expanded="transferOpen && armMode" :aria-controls="`${kind}-base-image-transfer`" @click="toggleImport(true)">
        <Upload :size="15" aria-hidden="true" />导入 ARM64 镜像
      </button>
    </div>
    <div
      v-show="transferOpen"
      :id="`${kind}-base-image-transfer`"
      class="base-image-transfer"
      :aria-labelledby="`${kind}-base-image-transfer-title`"
    >
      <h3 :id="`${kind}-base-image-transfer-title`">{{ armMode ? '导入 ARM64 Python 基础镜像' : managed ? '导入基础镜像' : '镜像导入与导出' }}</h3>
      <ImageArchivePicker
        :key="armMode ? 'arm64' : 'native'"
        v-model="selected"
        :active="transferOpen"
        :disabled="busy"
        @picked="error = ''"
      />
      <div class="base-image-actions">
        <button
          type="button"
          class="button primary"
          :disabled="
            busy ||
            checking ||
            !selected ||
            !validImage ||
            !importStatus?.dockerAvailable
          "
          @click="importImage"
        >
          <Upload :size="16" />{{
            uploading
              ? `正在上传 ${progress}%`
              : active && job?.operation === "IMPORT"
                ? "正在导入…"
                : "导入基础镜像"
          }}
        </button>
        <button
          v-if="!managed"
          type="button"
          class="button"
          :disabled="busy || checking || !validImage || !status?.present"
          @click="exportImage"
        >
          <Download :size="16" />{{
            starting || (active && job?.operation === "EXPORT")
              ? "正在导出…"
              : "导出基础镜像"
          }}
        </button>
      </div>
      <p class="help">
        {{ armMode ? '请选择 Linux ARM64 归档。导入后创建或更新独立的 -arm64 标签。' : '运行镜像的架构须与服务器一致。导入可能更新服务器上的同名标签。' }}
      </p>
    </div>
    <StatusNotice
      v-if="uploading"
      variant="pending"
      :message="
        progress < 100
          ? `正在上传镜像包 ${progress}%`
          : '上传完成，正在创建导入任务…'
      "
    />
    <StatusNotice v-if="error" variant="error" :message="error" />
    <StatusNotice
      v-if="pollingError"
      variant="warning"
      :message="pollingError"
    />
    <StatusNotice
      v-if="job"
      :variant="
        job.state === 'RUNNING'
          ? 'pending'
          : job.state === 'SUCCESS'
            ? 'success'
            : 'error'
      "
      :title="job.armBuild ? 'ARM64 产出镜像导入' : job.operation === 'IMPORT' ? `${imageTitle}导入` : `${imageTitle}导出`"
      :message="job.message"
    >
      <template #detail>
        <span class="base-image-task-image">{{ job.image }}</span>
        <a
          v-if="job.operation === 'EXPORT' && job.state === 'SUCCESS'"
          class="text-link base-image-download"
          :href="downloadUrl"
          download="python-base-image.tar"
          >下载镜像包（{{ bytes(job.archiveSize) }}）</a
        >
        <details v-if="job.output">
          <summary>查看 Docker 输出</summary>
          <pre>{{ job.output }}</pre>
        </details>
      </template>
    </StatusNotice>
  </section>
</template>

<style scoped>
.arm-build-row {
  display: flex;
  align-items: start;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px 16px;
  border-top: 1px solid var(--line);
  padding-top: 14px;
}
.arm-build-row .help { margin: 5px 0 0; overflow-wrap: anywhere; }
.arm-build-row .badge { margin-right: 6px; }
.base-image-header-actions {
  display: flex;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 8px;
}
.python-base-images {
  display: flex;
  flex-direction: column;
  gap: 16px;
  min-width: 0;
}
.base-image-heading {
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  margin: 0;
}
.base-image-heading h2 {
  display: flex;
  align-items: center;
  gap: 8px;
}
.base-image-heading h2 svg {
  color: var(--blue);
  flex-shrink: 0;
}
h3 {
  font-size: 14px;
  margin: 0;
}
p {
  margin: 0;
}
.base-image-status-line,
.base-image-actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
}
.base-image-options {
  border: 0;
  margin: 0;
  padding: 0;
  min-width: 0;
}
.base-image-options legend {
  font-size: 13px;
  font-weight: 600;
  padding: 0 0 4px;
}
.base-image-option {
  flex-direction: row;
  align-items: center;
  gap: 10px;
  padding: 8px 0;
  min-height: 36px;
  overflow-wrap: anywhere;
  cursor: pointer;
}
.base-image-option input {
  min-height: 0;
  width: 16px;
  height: 16px;
  margin: 0;
  padding: 0;
  flex: none;
  accent-color: var(--blue);
}
.base-image-option-label {
  margin-right: 8px;
  font-weight: 600;
}
.base-image-transfer {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  gap: 12px 20px;
  padding-top: 16px;
  border-top: 1px solid var(--line);
}
.base-image-transfer > h3,
.base-image-transfer > p {
  grid-column: 1 / -1;
}
.base-image-message,
.base-image-task-image {
  overflow-wrap: anywhere;
  white-space: pre-wrap;
}
.base-image-warning {
  color: #805014;
  background: #fff4d9;
}
.base-image-error {
  color: var(--danger);
}
.base-image-download {
  display: block;
  margin-top: 8px;
}
details {
  margin-top: 8px;
}
summary {
  cursor: pointer;
}
pre {
  max-height: 200px;
  white-space: pre-wrap;
  overflow: auto;
  overflow-wrap: anywhere;
  font-size: 12px;
}
.visually-hidden {
  position: absolute;
  width: 1px;
  height: 1px;
  padding: 0;
  margin: -1px;
  overflow: hidden;
  clip-path: inset(50%);
  border: 0;
}
@media (max-width: 850px) {
  .base-image-transfer {
    grid-template-columns: minmax(0, 1fr);
  }
}
@media (max-width: 520px) {
  .base-image-actions > .button {
    flex: 1;
  }
}
</style>
