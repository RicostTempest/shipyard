<script setup lang="ts">
import StatusNotice from "./StatusNotice.vue";
import { ref, computed, watch, onMounted, onBeforeUnmount } from "vue";
import {
  Upload,
  Download,
  Terminal,
  X,
  FileText,
  CheckCircle2,
  AlertCircle,
  Clock3,
  LoaderCircle,
} from "@lucide/vue";
import { api, auth, json, errorText } from "../api";
import { notify, ui } from "../ui";
import {
  deploymentQueue as queue,
  announceDeployment,
  type QueueTask,
  type ArtifactExport,
  dependencyModeName,
  saveArtifactExports,
  isRecentExport,
} from "../deploymentQueue";
import type { Artifact } from "../types";
import Modal from "./Modal.vue";
const root = ref<HTMLElement>();
const picker = ref<HTMLInputElement>();
const dragging = ref(false);
const uploading = ref(false);
const transfer = ref(0);
const uploadName = ref("");
const uploadIssues = ref<{ name: string; message: string }[]>([]);
const queueError = ref("");
const selected = ref<QueueTask>();
const selectedExport = ref<ArtifactExport>();
const now = ref(Date.now());
const recentExports = computed(() =>
  queue.exports.filter((job) => isRecentExport(job, now.value)),
);
const taskTime = (value?: number) =>
  value
    ? new Date(value).toLocaleString("zh-CN", {
        month: "2-digit",
        day: "2-digit",
        hour: "2-digit",
        minute: "2-digit",
        second: "2-digit",
        hour12: false,
      })
    : "时间未记录";
const active = computed(() => queue.tasks.filter((task) => !task.completed));
const history = computed(() => queue.tasks.filter((task) => task.completed));
const activeExports = computed(() =>
  queue.exports.filter((job) => job.state === "RUNNING"),
);
const activeCount = computed(
  () => active.value.length + activeExports.value.length,
);
let refreshingExports = false;
async function refreshExports() {
  if (!alive || refreshingExports || !activeExports.value.length) return;
  refreshingExports = true;
  try {
    await Promise.all(
      activeExports.value.map(async (job) => {
        try {
          const result = await api<ArtifactExport>(
            `/configs/${job.configId}/dependency-exports/${encodeURIComponent(job.id)}`,
          );
          if (!alive) return;
          Object.assign(job, result, { queryError: "" });
          if (result.state !== "RUNNING")
            job.finishedAt = Date.parse(result.updatedAt || "") || Date.now();
          if (result.state !== "RUNNING")
            notify(
              `${job.projectName} ${job.version} · ${result.state === "SUCCESS" ? "制品已准备完成，可下载" : "制品打包失败"}`,
              result.state === "FAILED",
            );
        } catch (error) {
          if (!alive) return;
          if (
            error &&
            typeof error === "object" &&
            "status" in error &&
            (error.status === 400 || error.status === 404)
          ) {
            job.state = "FAILED";
            job.finishedAt = Date.now();
            job.message = errorText(error);
            job.queryError = "";
          } else
            job.queryError = `状态查询失败，后台任务仍可能运行：${errorText(error)}`;
        }
      }),
    );
    if (alive) saveArtifactExports();
  } finally {
    refreshingExports = false;
  }
}
const exportDownloadUrl = (job: ArtifactExport) =>
  `/api/v2/configs/${job.configId}/dependency-exports/${encodeURIComponent(job.id)}/download`;
const logOutput = ref<HTMLElement>();
const followLogs = ref(true);
const logs = ref("");
const logError = ref("");
const loadingLogs = ref(false);
function scrollLogsToLatest() {
  if (logOutput.value) logOutput.value.scrollTop = logOutput.value.scrollHeight;
}
function onLogScroll() {
  const output = logOutput.value;
  if (output)
    followLogs.value =
      output.scrollHeight - output.scrollTop - output.clientHeight < 40;
}
function resumeLogFollow() {
  followLogs.value = true;
  scrollLogsToLatest();
}
watch(
  [logs, loadingLogs, () => selected.value?.taskId],
  ([, , taskId], [, , previousTaskId]) => {
    if (taskId !== previousTaskId) followLogs.value = true;
    if (followLogs.value) scrollLogsToLatest();
  },
  { flush: "post" },
);
let alive = true;
let refreshing = false;
let timer: ReturnType<typeof setTimeout> | undefined;
let stream: EventSource | undefined;
let xhr: XMLHttpRequest | undefined;
let logRequest = 0;
const stateName = (state: string) =>
  ({
    PENDING: "排队中",
    RUNNING: "发布中",
    SUCCESS: "已完成",
    FAILED: "失败",
    INTERRUPTED: "已中断",
  })[state] || state;
async function refresh() {
  if (!alive || refreshing) return;
  refreshing = true;
  try {
    const tasks = await api<QueueTask[]>("/deploy/tasks");
    if (!alive) return;
    const ended = tasks.some(
      (task) =>
        task.completed &&
        queue.tasks.some((old) => old.taskId === task.taskId && !old.completed),
    );
    queue.tasks = tasks;
    queueError.value = "";
    if (selected.value) {
      const taskId = selected.value.taskId;
      const current = tasks.find((task) => task.taskId === taskId);
      if (current) selected.value = current;
      else if (!selected.value.completed) {
        const result = await api<QueueTask>(
          `/deploy/tasks/${encodeURIComponent(taskId)}`,
        );
        if (alive && selected.value?.taskId === taskId) selected.value = result;
      }
    }
    if (ended) window.dispatchEvent(new Event("shipyard:deployment-updated"));
  } catch (error) {
    if (alive) queueError.value = errorText(error);
  } finally {
    refreshing = false;
  }
}
async function readLogs(taskId: string) {
  const request = ++logRequest;
  try {
    const result = await api<{ line: string }[]>(
      `/deploy/tasks/${encodeURIComponent(taskId)}/logs`,
    );
    if (!alive || request !== logRequest || selected.value?.taskId !== taskId)
      return;
    logs.value = result.map((entry) => entry.line).join("\n");
    logError.value = "";
  } catch (error) {
    if (alive && request === logRequest) logError.value = errorText(error);
  } finally {
    if (request === logRequest) loadingLogs.value = false;
  }
}
async function inspect(task: QueueTask) {
  followLogs.value = true;
  selected.value = task;
  queue.open = false;
  logs.value = "";
  logError.value = "";
  loadingLogs.value = true;
  await readLogs(task.taskId);
}
async function tick() {
  now.value = Date.now();
  await Promise.all([refresh(), refreshExports()]);
  if (selected.value) await readLogs(selected.value.taskId);
  clearTimeout(timer);
  if (
    alive &&
    (queue.open ||
      activeCount.value ||
      uploading.value ||
      (selected.value && !selected.value.completed))
  )
    timer = setTimeout(tick, 1500);
}
watch(
  () => queue.open,
  (open) => {
    if (open) void tick();
  },
);
watch(
  () => queue.revision,
  () => void tick(),
);
function outside(event: PointerEvent) {
  if (queue.open && root.value && !root.value.contains(event.target as Node))
    queue.open = false;
}
function escape(event: KeyboardEvent) {
  if (event.target instanceof Element && event.target.closest("select")) return;
  if (event.key === "Escape" && queue.open) {
    queue.open = false;
    root.value?.querySelector<HTMLButtonElement>(".task-orb")?.focus();
  }
}
function send(file: File) {
  return new Promise<Artifact>((resolve, reject) => {
    const request = new XMLHttpRequest();
    xhr = request;
    request.open("POST", "/api/v2/files");
    request.setRequestHeader("X-CSRF-Token", auth.csrfToken);
    request.timeout = 15 * 60 * 1000;
    request.upload.onprogress = (event) => {
      if (event.lengthComputable)
        transfer.value = Math.round((event.loaded / event.total) * 100);
    };
    request.onload = () => {
      try {
        const result = JSON.parse(request.responseText);
        if (request.status === 401) auth.authenticated = false;
        if (request.status < 200 || request.status >= 300 || result.code !== 0)
          throw new Error(result.message || "上传失败，请重试");
        resolve(result.data);
      } catch (error) {
        reject(error);
      }
    };
    request.onerror = () => reject(new Error("网络连接中断，请重试上传"));
    request.ontimeout = () => reject(new Error("上传超时，请重试"));
    request.onabort = () => reject(new Error("上传已取消"));
    const body = new FormData();
    body.append("file", file);
    request.send(body);
  });
}
async function uploadFiles(files: File[]) {
  if (!files.length || uploading.value) return;
  uploading.value = true;
  uploadIssues.value = [];
  let submitted = 0;
  try {
    for (const [index, file] of files.entries()) {
      if (!alive) break;
      uploadName.value = `${index + 1}/${files.length} · ${file.name}`;
      transfer.value = 0;
      let uploaded = false;
      try {
        // 不传 configId：快捷发布仅使用服务端的文件名匹配，未匹配不会落盘或发布。
        const artifact = await send(file);
        uploaded = true;
        window.dispatchEvent(new Event("shipyard:deployment-updated"));
        if (!alive) break;
        if (!artifact.configId) throw new Error("文件未关联服务，未发起发布");
        const task = await api<QueueTask>(
          "/deploy/async",
          json("POST", { fileId: artifact.id, configId: artifact.configId }),
        );
        submitted++;
        if (alive) announceDeployment(task);
      } catch (error) {
        const message = errorText(error);
        uploadIssues.value.push({
          name: file.name,
          message: uploaded
            ? `文件已上传，但发布请求未确认：${message}。请检查任务记录和部署资源，勿重复上传。`
            : /未匹配|不匹配|多个.*匹配/.test(message)
              ? "未匹配到唯一的发布服务，上传已取消。请检查服务的绑定发布包名称，或到部署资源手动选择服务。"
              : `未能确认上传结果：${message}。请先检查部署资源与任务记录，再重试。`,
        });
      }
    }
    if (alive && submitted)
      notify(`${submitted} 个文件已匹配服务，发布任务已按顺序加入队列`);
    await Promise.all([refresh(), refreshExports()]);
  } finally {
    uploading.value = false;
    xhr = undefined;
    if (picker.value) picker.value.value = "";
  }
}
function dropped(event: DragEvent) {
  dragging.value = false;
  if (event.dataTransfer)
    void uploadFiles(Array.from(event.dataTransfer.files));
}
function globalPaste(event: ClipboardEvent) {
  const target = event.target instanceof Element ? event.target : null;
  if (
    ui.confirm ||
    document.querySelector('[role="dialog"]') ||
    target?.closest('input, textarea, [contenteditable="true"]')
  )
    return;
  if (queue.open) pasted(event);
}
function pasted(event: ClipboardEvent) {
  const files = Array.from(event.clipboardData?.files || []);
  if (files.length) {
    event.preventDefault();
    void uploadFiles(files);
  }
}
onMounted(() => {
  void tick();
  stream = new EventSource("/api/releases/events");
  stream.addEventListener("release", () => {
    void tick();
    window.dispatchEvent(new Event("shipyard:deployment-updated"));
  });
  document.addEventListener("pointerdown", outside);
  document.addEventListener("keydown", escape);
  document.addEventListener("paste", globalPaste);
});
onBeforeUnmount(() => {
  alive = false;
  clearTimeout(timer);
  stream?.close();
  xhr?.abort();
  document.removeEventListener("pointerdown", outside);
  document.removeEventListener("keydown", escape);
  document.removeEventListener("paste", globalPaste);
  queue.open = false;
  queue.tasks = [];
});
</script>
<template>
  <div class="deployment-queue" ref="root">
    <button
      class="task-orb"
      :class="{ 'is-active': activeCount || uploading }"
      aria-label="后台任务"
      title="上传、部署与发布包生成任务"
      aria-controls="deployment-queue-panel"
      :aria-expanded="queue.open"
      @click="queue.open = !queue.open"
    >
      <LoaderCircle
        v-if="activeExports.length && !active.length && !uploading"
        :size="16"
        aria-hidden="true"
      /><Terminal v-else :size="16" aria-hidden="true" />
      <span v-if="active.length || uploading" class="task-orb-percent"
        >{{
          uploading
            ? transfer
            : (active.find((task) => task.state === "RUNNING")?.progress ?? 0)
        }}%</span
      >
      <span v-if="activeCount" class="task-count">{{ activeCount }}</span>
      <span
        v-else-if="history.length || recentExports.length"
        class="task-orb-status"
        aria-hidden="true"
      ></span>
    </button>
    <section
      v-if="queue.open"
      id="deployment-queue-panel"
      class="queue-popover"
      aria-label="后台任务面板"
    >
      <header class="queue-heading">
        <div>
          <h2>后台任务</h2>
          <p>{{ auth.fullCapabilities || recentExports.length ? "上传、部署与发布包生成" : "上传与部署" }}</p>
        </div>
        <button
          class="icon-button"
          aria-label="关闭任务面板"
          @click="queue.open = false"
        >
          <X :size="17" />
        </button>
      </header>
      <div class="queue-upload">
        <p class="queue-match-hint">
          <CheckCircle2 :size="15" aria-hidden="true" /><span
            >按文件名自动匹配服务，匹配成功后顺序发布。</span
          >
        </p>
        <input
          ref="picker"
          class="queue-file-input"
          type="file"
          multiple
          aria-label="选择上传文件"
          :disabled="uploading"
          @change="
            uploadFiles(
              Array.from(($event.target as HTMLInputElement).files || []),
            )
          "
        />
        <button
          class="queue-dropzone"
          :class="{ 'is-dragging': dragging }"
          :disabled="uploading"
          @click="picker?.click()"
          @dragover.prevent="dragging = true"
          @dragleave.prevent="dragging = false"
          @drop.prevent="dropped"
        >
          <span class="queue-upload-symbol"
            ><Upload :size="25" :stroke-width="1.6"
          /></span>
          <strong>{{
            uploading ? "正在上传文件…" : "拖拽文件到这里，或点击上传"
          }}</strong><span>支持多文件、Ctrl / ⌘ + V 粘贴文件</span>
        </button>
        <p class="queue-auto-hint">
          未匹配的文件不会上传或发布，可前往<RouterLink
            to="/projects?tab=resources"
            @click="queue.open = false"
            >部署资源</RouterLink
          >手动选择服务。
        </p>
        <div v-if="uploading" class="queue-transfer" role="status">
          <span>{{ uploadName }}</span><progress
            :value="transfer"
            max="100"
            :aria-label="'上传进度 ' + transfer + '%'"
          /><small>{{ transfer }}%</small>
        </div>
        <StatusNotice
          v-if="uploadIssues.length"
          class="queue-upload-issues"
          variant="warning"
          :title="`${uploadIssues.length} 个文件未发布`"
          aria-label="未发布文件"
        >
          <template #detail>
            <ul>
              <li v-for="(issue, index) in uploadIssues" :key="index">
                <strong>{{ issue.name }}</strong>
                <span>{{ issue.message }}</span>
              </li>
            </ul>
          </template>
        </StatusNotice>
      </div>
      <section class="queue-task-list" aria-label="部署任务列表">
        <div v-if="active.length" class="queue-section-title">
          <h3>
            任务队列 <span>{{ active.length }}</span>
          </h3>
          <small>按提交顺序执行</small>
        </div>
        <button
          v-for="(task, index) in active"
          :key="task.taskId"
          class="queue-task"
          @click="inspect(task)"
        >
          <span class="queue-task-icon"
            ><LoaderCircle v-if="task.state === 'RUNNING'" :size="18" /><Clock3
              v-else
              :size="18"
          /></span>
          <span class="queue-task-body"
            ><span class="queue-task-title"
              ><strong>{{ task.fileName }}</strong
              ><small
                >{{ stateName(task.state)
                }}{{
                  task.state === "PENDING" ? " · " + (index + 1) : ""
                }}</small
              ></span
            ><progress
              :value="task.progress"
              max="100"
              :aria-label="task.fileName + ' 部署进度'"
            /><span class="queue-task-message">{{ task.message }}</span
            ><span class="queue-task-time"
              >发布时间
              <time
                :datetime="
                  task.createdAt
                    ? new Date(task.createdAt).toISOString()
                    : undefined
                "
                >{{ taskTime(task.createdAt) }}</time
              ></span
            ></span
          ><span class="queue-task-percent">{{ task.progress }}%</span>
        </button>
        <div
          class="queue-section-title"
          :class="{ 'queue-history-title': active.length }"
        >
          <h3>
            最近部署 <span>{{ history.length }}</span>
          </h3>
          <small>近 30 分钟 · 点击查看日志</small>
        </div>
        <p v-if="!history.length" class="queue-empty">
          近 30 分钟暂无已完成的部署任务
        </p>
        <button
          v-for="task in history"
          :key="task.taskId"
          class="queue-task queue-history"
          @click="inspect(task)"
        >
          <span
            class="queue-task-icon"
            :class="task.state === 'SUCCESS' ? 'success-text' : 'danger-text'"
            ><CheckCircle2
              v-if="task.state === 'SUCCESS'"
              :size="18" /><AlertCircle v-else :size="18"
          /></span>
          <span class="queue-task-body"
            ><span class="queue-task-title"
              ><strong>{{ task.fileName }}</strong
              ><small>{{ stateName(task.state) }}</small></span
            ><progress
              :value="task.progress"
              max="100"
              :aria-label="task.fileName + ' 部署进度'"
            /><span class="queue-task-message">{{ task.message }}</span
            ><span class="queue-task-time"
              >发布时间
              <time
                :datetime="
                  task.createdAt
                    ? new Date(task.createdAt).toISOString()
                    : undefined
                "
                >{{ taskTime(task.createdAt) }}</time
              ></span
            ></span
          ><FileText :size="15" aria-hidden="true" />
        </button>
        <StatusNotice v-if="queueError" variant="error"
          >{{ queueError
          }}<template #actions
            ><button class="text-button" @click="refresh">
              重试
            </button></template
          ></StatusNotice
        >
      </section>
      <section
        class="queue-task-list queue-export-list"
        aria-label="发布包生成列表"
      >
        <div class="queue-section-title">
          <h3>
            发布包生成 <span>{{ recentExports.length }}</span>
          </h3>
          <small>近 30 分钟 · 点击查看详情</small>
        </div>
        <p v-if="!recentExports.length" class="queue-empty">
          近 30 分钟暂无发布包生成任务
        </p>
        <div
          v-for="job in recentExports"
          :key="job.configId + ':' + job.id"
          class="queue-export-row"
        >
          <button
            class="queue-task"
            @click="
              selectedExport = job;
              queue.open = false;
            "
          >
            <span class="queue-task-icon"
              ><LoaderCircle
                v-if="job.state === 'RUNNING'"
                :size="18" /><CheckCircle2
                v-else-if="job.state === 'SUCCESS'"
                :size="18" /><AlertCircle v-else :size="18"
            /></span>
            <span class="queue-task-body">
              <span class="queue-task-title"
                ><strong>{{ job.projectName }} · {{ job.version }}</strong
                ><small>{{
                  job.state === "RUNNING" ? "准备中" : stateName(job.state)
                }}</small></span
              >
              <span class="queue-task-message"
                >{{ dependencyModeName(job.mode)
                }}{{
                  job.baseVersion ? " · 基于 " + job.baseVersion : ""
                }}</span
              >
              <span
                class="queue-task-message"
                :title="job.queryError || job.message"
                >{{ job.queryError || job.message }}</span
              >
              <span class="queue-task-time"
                >打包时间
                <time
                  :datetime="
                    job.createdAt
                      ? new Date(job.createdAt).toISOString()
                      : undefined
                  "
                  >{{ taskTime(job.createdAt) }}</time
                ></span
              >
            </span>
          </button>
          <div
            v-if="job.state === 'SUCCESS' || job.queryError"
            class="queue-export-actions"
          >
            <a
              v-if="job.state === 'SUCCESS'"
              class="queue-download"
              :href="exportDownloadUrl(job)"
              download
              :aria-label="
                '下载 ' +
                job.projectName +
                ' ' +
                job.version +
                ' ' +
                dependencyModeName(job.mode)
              "
              ><Download :size="14" aria-hidden="true" /><span>下载</span
              ><span class="queue-download-format">ZIP</span></a
            >
            <button
              v-if="job.queryError"
              class="text-button"
              @click="refreshExports"
            >
              重试查询
            </button>
          </div>
        </div>
      </section>
    </section>
    <Modal
      v-if="selectedExport"
      :title="`${selectedExport.projectName} ${selectedExport.version} · 制品下载`"
      @close="selectedExport = undefined"
    >
      <p>
        {{ dependencyModeName(selectedExport.mode)
        }}{{
          selectedExport.baseVersion
            ? ` · 前置版本 ${selectedExport.baseVersion}`
            : ""
        }}
      </p>
      <p class="queue-task-time">
        打包时间 {{ taskTime(selectedExport.createdAt) }}
      </p>
      <p role="status">
        {{
          selectedExport.state === "RUNNING"
            ? "正在后台准备制品，关闭此窗口后继续执行。"
            : stateName(selectedExport.state)
        }}
      </p>
      <progress
        v-if="selectedExport.state === 'RUNNING'"
        aria-label="正在准备制品"
      />
      <pre class="queue-log" tabindex="0" aria-label="制品任务详情">{{
        selectedExport.message
      }}</pre>
      <StatusNotice v-if="selectedExport.queryError" variant="warning"
        >{{ selectedExport.queryError }}
        <template #actions
          ><button class="text-button" @click="refreshExports">
            重试查询
          </button></template
        >
      </StatusNotice>
      <template #footer>
        <button class="button" @click="selectedExport = undefined">关闭</button>
        <a
          v-if="selectedExport.state === 'SUCCESS'"
          class="button primary"
          :href="exportDownloadUrl(selectedExport)"
          download
        >
          <Download :size="15" />下载 ZIP</a
        >
      </template>
    </Modal>
    <Modal
      v-if="selected"
      :title="selected.fileName + ' · 部署日志'"
      wide
      @close="
        selected = undefined;
        logRequest++;
      "
    >
      <div class="queue-log-summary">
        <span class="badge">{{ stateName(selected.state) }}</span><strong
          >{{ selected.progress }}%</strong
        ><span>{{ selected.message }}</span
        ><span>发布时间 {{ taskTime(selected.createdAt) }}</span>
      </div>
      <progress :value="selected.progress" max="100" aria-label="部署进度" />
      <StatusNotice v-if="logError" variant="error"
        >{{ logError
        }}<template #actions
          ><button class="text-button" @click="readLogs(selected!.taskId)">
            重试
          </button></template
        ></StatusNotice
      >
      <pre
        ref="logOutput"
        class="queue-log"
        tabindex="0"
        aria-label="部署日志内容"
        @scroll="onLogScroll"
        >{{
          loadingLogs
            ? "正在读取日志…"
            : logs ||
              (selected.completed
                ? "该任务未保存执行输出"
                : "等待任务开始执行…")
        }}</pre>
      <template #footer
        ><button v-if="!followLogs" class="button" @click="resumeLogFollow">
          回到最新</button
        ><RouterLink
          to="/history"
          class="text-button"
          @click="selected = undefined"
          >完整发布记录</RouterLink
        ><button
          class="button"
          @click="
            selected = undefined;
            logRequest++;
          "
        >
          关闭
        </button></template
      >
    </Modal>
  </div>
</template>

<style scoped>
.queue-export-row {
  border-bottom: 1px solid var(--line);
}
.queue-export-row:last-child {
  border-bottom: 0;
}
.queue-export-row .queue-task {
  min-width: 0;
  padding-bottom: 10px;
}
.queue-task-time {
  display: flex;
  flex-wrap: wrap;
  gap: 4px 8px;
  color: var(--muted);
  font-size: 11px;
  line-height: 1.5;
  font-variant-numeric: tabular-nums;
}
.queue-export-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 12px;
  padding: 0 8px 12px 40px;
}
.queue-download {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  min-height: 32px;
  padding: 5px 10px;
  border: 1px solid #d7e1f5;
  border-radius: 6px;
  background: #f4f7fd;
  color: #3455ad;
  font-size: 12px;
  font-weight: 550;
  line-height: 1.5;
  text-decoration: none;
  white-space: nowrap;
  transition:
    background-color 150ms,
    border-color 150ms;
}
.queue-download:hover {
  background: #e9effc;
  border-color: #aebfe8;
}
.queue-download:focus-visible {
  outline: 2px solid var(--blue);
  outline-offset: 3px;
}
.queue-download-format {
  padding-left: 6px;
  border-left: 1px solid #c8d5f0;
  font-size: 10px;
  letter-spacing: 0.02em;
}
</style>
