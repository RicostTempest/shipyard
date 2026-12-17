<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from "vue";
import { Download, Upload } from "@lucide/vue";
import Modal from "./Modal.vue";
import { confirmDiscardChanges, trackUnsavedChanges, useFormDraft } from "../unsavedChanges";
import StatusNotice from "./StatusNotice.vue";
import { api, auth, errorText, json } from "../api";

export type ComponentId =
  | "docker-installer"
  | "java-image"
  | "python-image"
  | "work-directories"
  | "platform-jar";
export type BundlePart = {
  id: ComponentId;
  image?: string;
  platform?: string;
  state: "PENDING" | "RUNNING" | "SUCCESS" | "FAILED";
  detail?: {
    javaRoot?: string;
    pythonRoot?: string;
    version?: string;
    builtAt?: string;
  };
};
type Job = {
  id: string;
  operation: "EXPORT" | "IMPORT";
  state: "VALIDATING" | "READY" | "PACKING" | "APPLYING" | "SUCCESS" | "FAILED";
  message: string;
  components: BundlePart[];
  platformTaskId?: string;
  importComponent?: "work-directories" | "docker-installer" | null;
};
const props = defineProps<{
  choices: {
    id: ComponentId;
    value: string;
    enabled: boolean;
    note?: string;
  }[];
}>();
const emit = defineEmits<{
  applied: [part: BundlePart];
  platform: [taskId: string];
}>();
const labels: Record<ComponentId, string> = {
  "docker-installer": "Docker 宿主机安装脚本",
  "java-image": "Java 基础镜像",
  "python-image": "Python 基础镜像",
  "work-directories": "发布工作目录",
  "platform-jar": "平台运行 JAR",
};
const labelsByState = {
  PENDING: "等待",
  RUNNING: "进行中",
  SUCCESS: "已完成",
  FAILED: "失败",
};
const endpoint = "/environment-bundles";
const mode = ref<"IMPORT" | "EXPORT">();
const selected = ref<ComponentId[]>([]);
const importComponent = ref<"work-directories" | "docker-installer">();
const job = ref<Job>();
const picker = ref<HTMLInputElement>();
const busy = ref(false);
const uploading = ref(false);
const uploadProgress = ref(0);
const error = ref("");
const roots = ref({ javaRoot: "", pythonRoot: "" });
const rootsDraft = useFormDraft(() => roots.value);
const exportedSelection = ref<ComponentId[]>([]);
const importDirty = () => mode.value === "IMPORT" && job.value?.state === "READY" && importComponent.value !== "docker-installer";
const exportDirty = () => mode.value === "EXPORT" &&
  (selected.value.length !== exportedSelection.value.length ||
    selected.value.some((id) => !exportedSelection.value.includes(id)));
trackUnsavedChanges(() => importDirty() || exportDirty());
const active = computed(() =>
  ["VALIDATING", "PACKING", "APPLYING"].includes(job.value?.state || ""),
);
const hasRoots = computed(() =>
  job.value?.components.some((part) => part.id === "work-directories"),
);
const hasJar = computed(() =>
  job.value?.components.some((part) => part.id === "platform-jar"),
);
const downloadUrl = computed(
  () => `/api/v2${endpoint}/tasks/${job.value?.id}/download`,
);
let timer: ReturnType<typeof setTimeout> | undefined;
let request: XMLHttpRequest | undefined;
let disposed = false;
const applied = new Set<string>();
let platformId = "";

function accept(next: Job, replay = false) {
  const previous = job.value;
  job.value = next;
  if (next.operation === "IMPORT") importComponent.value = next.importComponent ?? undefined;
  if (
    next.state === "READY" &&
    (previous?.id !== next.id || previous.state !== "READY")
  ) {
    const detail = next.components.find(
      (part) => part.id === "work-directories",
    )?.detail;
    roots.value = {
      javaRoot: detail?.javaRoot || "",
      pythonRoot: detail?.pythonRoot || "",
    };
    rootsDraft.reset();
  }
  if (next.operation === "IMPORT") {
    for (const part of next.components.filter(
      (item) => item.state === "SUCCESS",
    )) {
      const key = `${next.id}/${part.id}`;
      if (!applied.has(key)) emit("applied", part);
      applied.add(key);
    }
    if (next.platformTaskId && next.platformTaskId !== platformId) {
      platformId = next.platformTaskId;
      if (!replay) emit("platform", platformId);
    }
  }
  schedule();
}
function schedule() {
  clearTimeout(timer);
  if (!disposed && active.value) timer = setTimeout(poll, 1500);
}
async function poll() {
  if (!job.value || disposed) return;
  try {
    const next = await api<Job>(`${endpoint}/tasks/${job.value.id}`);
    if (disposed) return;
    accept(next);
    error.value = "";
  } catch (cause) {
    if ((cause as { status?: number }).status === 404) {
      job.value = undefined;
      error.value = "环境包任务已结束或服务已重启，请刷新平台版本和更新记录。";
      return;
    }
    error.value = "进度查询失败，正在重试。";
    schedule();
  }
}

function open(next: "IMPORT" | "EXPORT", keepCompleted = true) {
  if (busy.value || active.value || job.value?.state === "READY") {
    mode.value = job.value?.operation || mode.value;
    return false;
  }
  if (job.value?.operation !== next || !keepCompleted) job.value = undefined;
  mode.value = next;
  error.value = "";
  return true;
}
function beginImport(file?: File) {
  if (!open("IMPORT", !file && !importComponent.value)) return;
  importComponent.value = undefined;
  if (file) void preview(file);
}
function beginComponentImport(component: "work-directories" | "docker-installer") {
  if (open("IMPORT", false)) importComponent.value = component;
}
function upload(file: File): Promise<Job> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    request = xhr;
    const scope = importComponent.value;
    xhr.open("POST", `/api/v2${endpoint}/imports${scope ? `?component=${scope}` : ""}`);
    xhr.timeout = 1800000;
    if (auth.csrfToken) xhr.setRequestHeader("X-CSRF-Token", auth.csrfToken);
    xhr.upload.onprogress = (event) => {
      if (event.lengthComputable)
        uploadProgress.value = Math.round((event.loaded / event.total) * 100);
    };
    xhr.onload = () => {
      try {
        const result = JSON.parse(xhr.responseText);
        if (xhr.status < 200 || xhr.status >= 300 || result.code !== 0)
          throw new Error(result.message || `上传失败（${xhr.status}）`);
        resolve(result.data);
      } catch (cause) {
        reject(
          cause instanceof SyntaxError
            ? new Error(`上传失败（${xhr.status}），请检查服务器上传限制。`)
            : cause,
        );
      }
    };
    xhr.onerror =
      xhr.ontimeout =
      xhr.onabort =
        () => reject(new Error("环境包上传中断，可重新打开页面查看最新任务。"));
    const body = new FormData();
    body.append("file", file);
    xhr.send(body);
  });
}
async function preview(file: File) {
  if (active.value || busy.value || job.value?.state === "READY") return;
  if (!/\.zip$/i.test(file.name) || !file.size || file.size > 4 * 1024 ** 3) {
    error.value = "请选择非空的标准环境 ZIP，最大 4 GB。";
    return;
  }
  busy.value = uploading.value = true;
  uploadProgress.value = 0;
  error.value = "";
  job.value = undefined;
  try {
    accept(await upload(file));
  } catch (cause) {
    if (!disposed) error.value = errorText(cause);
  } finally {
    busy.value = uploading.value = false;
    request = undefined;
  }
}
function picked(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = "";
  if (file) void preview(file);
}
function pasted(event: ClipboardEvent) {
  const target = event.target;
  if (
    target instanceof Element &&
    target.closest("input, textarea, [contenteditable]")
  )
    return;
  const files = event.clipboardData?.files;
  if (mode.value !== "IMPORT" || files?.length !== 1) return;
  event.preventDefault();
  void preview(files[0]);
}
async function startExport() {
  const choices = props.choices.filter(
    (item) => item.enabled && selected.value.includes(item.id),
  );
  if (!choices.length || active.value || busy.value) return;
  busy.value = true;
  error.value = "";
  try {
    accept(
      await api<Job>(
        `${endpoint}/exports`,
        json(
          "POST",
          Object.fromEntries(choices.map((item) => [item.id, item.value])),
        ),
      ),
    );
    exportedSelection.value = [...selected.value];
  } catch (cause) {
    error.value = errorText(cause);
  } finally {
    busy.value = false;
  }
}
async function apply() {
  if (job.value?.state !== "READY" || busy.value) return;
  busy.value = true;
  error.value = "";
  try {
    accept(
      await api<Job>(
        `${endpoint}/tasks/${job.value.id}/apply`,
        json("POST", roots.value),
      ),
    );
  } catch (cause) {
    error.value = errorText(cause);
  } finally {
    busy.value = false;
  }
}
async function close() {
  if (busy.value) return;
  if (!(await confirmDiscardChanges(
    importDirty() || exportDirty(),
    importDirty() && !rootsDraft.dirty.value
      ? "关闭后，当前环境包的导入预览将被丢弃。确定要关闭吗？"
      : undefined,
  ))) return;
  if (job.value?.state === "READY") {
    busy.value = true;
    try {
      await api(`${endpoint}/tasks/${job.value.id}/discard`, json("POST"));
      job.value = undefined;
    } catch (cause) {
      error.value = errorText(cause);
      return;
    } finally {
      busy.value = false;
    }
  }
  if (exportDirty()) selected.value = [...exportedSelection.value];
  mode.value = undefined;
}
const canExport = computed(() =>
  props.choices.some(
    (item) => item.enabled && selected.value.includes(item.id),
  ),
);
onMounted(async () => {
  try {
    const latest = await api<Job | null>(`${endpoint}/tasks/latest`);
    if (disposed || !latest || job.value || busy.value) return;
    accept(latest, true);
    if (active.value || latest.state === "READY") mode.value = latest.operation;
  } catch {
    /* opening an explicit action still works when a previous task cannot be read */
  }
});
onBeforeUnmount(() => {
  disposed = true;
  clearTimeout(timer);
  request?.abort();
});
defineExpose({ beginImport, beginComponentImport });
</script>

<template>
  <div class="environment-exchange-actions">
    <button type="button" class="button" @click="beginImport()">
      <Upload :size="16" aria-hidden="true" />导入环境
    </button>
    <button type="button" class="button primary" @click="open('EXPORT')">
      <Download :size="16" aria-hidden="true" />导出环境
    </button>
  </div>
  <Modal
    v-if="mode"
    :title="mode === 'EXPORT' ? '导出环境 ZIP' : importComponent === 'docker-installer' ? '提取 Docker 安装脚本' : importComponent === 'work-directories' ? '导入发布工作目录' : '导入环境 ZIP'"
    @close="close"
  >
    <div class="environment-exchange-body" @paste="pasted">
      <fieldset
        v-if="mode === 'EXPORT' && !active"
        :disabled="busy"
        class="environment-export-choices"
      >
        <legend>勾选要打包的组件</legend>
        <label
          v-for="item in choices"
          :key="item.id"
          class="environment-component-choice"
        >
          <input
            v-model="selected"
            type="checkbox"
            :value="item.id"
            :disabled="!item.enabled"
          />
          <span
            ><strong>{{ labels[item.id] }}</strong
            ><small v-if="item.note">{{ item.note }}</small></span
          >
        </label>
      </fieldset>
      <div
        v-if="mode === 'IMPORT' && !active && job?.state !== 'READY'"
        class="environment-import-picker"
      >
        <input
          ref="picker"
          type="file"
          class="queue-file-input"
          accept=".zip"
          aria-label="选择环境 ZIP"
          @change="picked"
        />
        <button
          type="button"
          class="button"
          :disabled="busy"
          @click="picker?.click()"
        >
          选择环境 ZIP
        </button>
        <p class="help">也可以粘贴标准环境 ZIP。校验通过后会显示包内组件。</p>
      </div>
      <div v-if="uploading" class="queue-transfer" role="status">
        <span>上传环境 ZIP</span
        ><progress
          :value="uploadProgress"
          max="100"
          aria-label="环境包上传进度"
        />{{ uploadProgress }}%
      </div>
      <StatusNotice v-if="error" variant="error" :message="error" />
      <StatusNotice
        v-if="job"
        :variant="
          active ? 'pending' : job.state === 'FAILED' ? 'error' : 'success'
        "
        :message="job.message"
      />
      <ol v-if="job?.components.length" class="environment-bundle-stages">
        <li v-for="part in job.components" :key="part.id">
          <div>
            <strong>{{ labels[part.id] }}</strong>
            <small v-if="part.image"
              >{{ part.image
              }}<template v-if="part.platform">
                · {{ part.platform }}</template
              ></small
            >
            <a
              v-if="
                part.id === 'docker-installer' &&
                job.operation === 'IMPORT' &&
                ['READY', 'APPLYING', 'SUCCESS'].includes(job.state)
              "
              :href="`/api/v2${endpoint}/tasks/${job.id}/docker-installer`"
              class="text-link"
              download="shipyard-docker.sh"
            >
              下载到宿主机执行
            </a>
            <small v-if="part.id === 'platform-jar' && part.detail"
              >版本 {{ part.detail.version || "未记录" }} ·
              {{
                part.detail.builtAt
                  ? new Date(part.detail.builtAt).toLocaleString("zh-CN", {
                      hour12: false,
                    })
                  : "构建时间未记录"
              }}</small
            >
          </div>
          <span v-if="job.state !== 'READY'">{{
            part.id === "docker-installer" &&
            job.operation === "IMPORT" &&
            part.state === "SUCCESS"
              ? "脚本已校验"
              : labelsByState[part.state]
          }}</span>
        </li>
      </ol>
      <form
        v-if="job?.state === 'READY' && hasRoots"
        class="form-stack"
        @submit.prevent="apply"
      >
        <label
          >目标 Java 部署目录<input
            v-model="roots.javaRoot"
            required
            :disabled="busy"
        /></label>
        <label
          >目标 Python 部署目录<input
            v-model="roots.pythonRoot"
            required
            :disabled="busy"
        /></label>
      </form>
      <p v-if="job?.state === 'READY'" class="help">
        {{ importComponent === 'work-directories' ? '确认本服务器的 Java 和 Python 工作目录后保存。' : importComponent === 'docker-installer' ? '下载安装脚本后，在目标宿主机执行。' : '按上方顺序导入。镜像导入可能更新同名标签。' }}{{
          hasJar ? "平台 JAR 最后进入自更新队列，平台会重启。" : ""
        }}
      </p>
      <p
        v-if="
          job?.state === 'FAILED' &&
          job.operation === 'IMPORT' &&
          job.components.some((part) => part.state === 'SUCCESS')
        "
        class="help"
      >
        已完成的组件会保留。请核对失败项后再导入。
      </p>
    </div>
    <template #footer>
      <button type="button" class="button" :disabled="busy" @click="close">
        {{ job?.state === "READY" ? "取消导入" : "关闭" }}
      </button>
      <button
        v-if="mode === 'EXPORT' && !active"
        type="button"
        class="button primary"
        :disabled="busy || !canExport"
        @click="startExport"
      >
        生成 ZIP
      </button>
      <a
        v-if="mode === 'EXPORT' && job?.state === 'SUCCESS'"
        class="button primary"
        :href="downloadUrl"
        :download="`shipyard-environment-${job.id}.zip`"
        >下载 ZIP</a
      >
      <button
        v-if="job?.state === 'READY' && importComponent !== 'docker-installer'"
        type="button"
        class="button primary"
        :disabled="
          busy ||
          (hasRoots && (!roots.javaRoot.trim() || !roots.pythonRoot.trim()))
        "
        @click="apply"
      >
        {{ importComponent === 'work-directories' ? '保存工作目录' : '确认导入' }}
      </button>
    </template>
  </Modal>
</template>

<style scoped>
.environment-exchange-actions {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
.environment-exchange-body {
  display: grid;
  gap: 16px;
  min-width: 0;
}
.environment-exchange-body p {
  margin: 0;
}
.environment-export-choices {
  border: 0;
  margin: 0;
  padding: 0;
  min-width: 0;
}
.environment-export-choices legend {
  font-weight: 600;
  margin-bottom: 6px;
  padding: 0;
}
.environment-component-choice {
  display: flex;
  flex-direction: row;
  align-items: start;
  gap: 10px;
  padding: 10px 0;
}
.environment-component-choice input {
  margin: 2px 0 0;
  flex: none;
}
.environment-component-choice span,
.environment-bundle-stages li > div {
  display: grid;
  gap: 4px;
  overflow-wrap: anywhere;
}
.environment-import-picker {
  display: grid;
  justify-items: start;
  gap: 8px;
}
.environment-bundle-stages {
  padding: 0;
  margin: 0;
  list-style: none;
}
.environment-bundle-stages li {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  padding: 10px 0;
  border-bottom: 1px solid var(--line);
}
.environment-bundle-stages li > span {
  flex-shrink: 0;
  color: var(--muted);
}
</style>
