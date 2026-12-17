<script setup lang="ts">
import PythonBaseImages from "../components/PythonBaseImages.vue";
import PlatformUpdateActivity from "../components/PlatformUpdateActivity.vue";
import EnvironmentBundleExchange, {
  type BundlePart,
  type ComponentId,
} from "../components/EnvironmentBundleExchange.vue";
import Modal from "../components/Modal.vue";
import ServerPathPicker from "../components/ServerPathPicker.vue";
import StatusNotice from "../components/StatusNotice.vue";
import { ref, computed, nextTick, onBeforeUnmount, onMounted, watch } from "vue";
import {
  Save,
  FolderOpen,
  Upload,
  ShieldCheck,
  CircleAlert,
  ChevronDown,
  Server,
  RefreshCw,
  LockKeyhole,
} from "@lucide/vue";
import { api, json, auth, errorText } from "../api";
import { notify, confirmAction } from "../ui";
import { confirmDiscardChanges, trackUnsavedChanges } from "../unsavedChanges";
import { environmentPaste } from "../environmentPaste";
type DockerEnvironment = {
  engineVersion: string;
  composeVersion: string;
  images: string[];
  hostOs?: string;
  hostArchitecture?: string;
  dockerPlatform?: string;
  pythonPlatformSupported?: boolean;
};
function architectureLabel(architecture?: string) {
  if (architecture === "arm64") return "ARM64 (aarch64)";
  if (architecture === "amd64") return "X86_64 (amd64)";
  return architecture || "未检测";
}
type Settings = {
  artifactName: string;
  uploadDirectory: string;
  startupCommand: string;
  managed?: boolean;
  workDirectory?: string;
  mode?: "direct" | "nginx";
  accessPort?: number;
  servicePort?: number;
  currentWorkDirectory?: string;
  currentMode?: "direct" | "nginx";
  currentAccessPort?: number;
  currentServicePort?: number;
};
type UpdateStatus = {
  activeCount: number;
  updateAllowed: boolean;
  restarting: boolean;
  configured: boolean;
  message: string;
};
const canUpdate = computed(
  () =>
    auth.enabled &&
    auth.authenticated &&
    auth.username === "admin" &&
    !auth.mustChangePassword,
);
const centerAction = ref<"lock" | "unlock">();
const centerActionLabel = computed(() => auth.fullCapabilities ? "锁定维护能力" : "解锁维护能力");
const centerKeyInput = ref<HTMLInputElement>();
const centerKey = ref("");
const savingCenterState = ref(false);
const centerStateError = ref("");
async function openCenterAction() {
  centerAction.value = auth.fullCapabilities ? "lock" : "unlock";
  await nextTick();
  centerKeyInput.value?.focus();
}
function closeCenterAction() {
  centerAction.value = undefined;
  centerKey.value = "";
  centerStateError.value = "";
}
async function cancelCenterAction() {
  if (savingCenterState.value || !(await confirmDiscardChanges(!!centerKey.value))) return;
  closeCenterAction();
}
async function saveCenterState() {
  const action = centerAction.value;
  if (!action || savingCenterState.value || !centerKey.value) return;
  savingCenterState.value = true;
  centerStateError.value = "";
  try {
    Object.assign(auth, await api(`/auth/center-${action}`, json("POST", { key: centerKey.value })));
    closeCenterAction();
    notify(auth.fullCapabilities ? "本中心已解锁维护能力" : "本中心已锁定维护能力");
  } catch (error) {
    centerStateError.value = errorText(error);
  } finally {
    savingCenterState.value = false;
  }
}
const dockerEnvironment = ref<DockerEnvironment>();
const checkingDocker = ref(false);
const dockerError = ref("");
const baseImages = ref<InstanceType<typeof PythonBaseImages>>();
const javaBaseImages = ref<InstanceType<typeof PythonBaseImages>>();
const exchange = ref<InstanceType<typeof EnvironmentBundleExchange>>();
const platformPanel = ref<HTMLElement>();
const imageChoices = ref({
  java: { name: "", ready: false },
  python: { name: "", ready: false },
});
const currentBuild = ref<{
  version?: string;
  builtAt?: string;
  jarExportable?: boolean;
  dockerInstallerExportable?: boolean;
  startedAt?: number;
}>();
const buildDate = computed(() => {
  const value = currentBuild.value?.builtAt;
  return value && Number.isFinite(Date.parse(value))
    ? new Date(value).toLocaleString("zh-CN", { hour12: false })
    : "未记录";
});
const updatePrimed = ref(false);
const settings = ref<Settings>({
  artifactName: "",
  uploadDirectory: "",
  startupCommand: "",
});
const saved = ref("");
const roots = ref({ javaRoot: "", pythonRoot: "" });
const rootsBusy = ref(false);
const rootsError = ref("");
const directoryField = ref<"javaRoot" | "pythonRoot">();
const directoryFields = [
  { key: "javaRoot", label: "Java 部署目录", placeholder: "例如 /srv/shipyard/java" },
  { key: "pythonRoot", label: "Python 部署目录", placeholder: "例如 /srv/shipyard/python" },
] as const;
function chooseDirectory(path: string) {
  if (!directoryField.value) return;
  roots.value[directoryField.value] = path;
  rootsError.value = "";
  directoryField.value = undefined;
}
const rootsLoaded = ref(false);
const savedRoots = ref({ javaRoot: "", pythonRoot: "" });
const busy = ref(false);
const error = ref("");
const status = ref<UpdateStatus | null>(null);
const statusError = ref("");
const picker = ref<HTMLInputElement>();
const uploadExpanded = ref(false);
const dragging = ref(false);
const uploading = ref(false);
const confirming = ref(false);
const progress = ref(0);
const uploadError = ref("");
const updateActivity = ref<InstanceType<typeof PlatformUpdateActivity>>();
const lastUpdatedAt = ref<number | null>();
const bundleChoices = computed<
  { id: ComponentId; value: string; enabled: boolean; note?: string }[]
>(() => {
  const java = imageChoices.value.java;
  const python = imageChoices.value.python;
  const roots = savedRoots.value;
  return [
    {
      id: "docker-installer",
      value: "",
      enabled: Boolean(currentBuild.value?.dockerInstallerExportable),
      note: "Ubuntu / Debian 宿主机安装脚本",
    },
    {
      id: "java-image",
      value: java.name,
      enabled: java.ready,
      note: java.ready ? java.name : "请先检查所选 Java 镜像",
    },
    {
      id: "python-image",
      value: python.name,
      enabled: python.ready,
      note: python.ready ? python.name : "请先检查所选 Python 镜像",
    },
    {
      id: "work-directories",
      value: "",
      enabled: Boolean(roots.javaRoot && roots.pythonRoot),
      note: "使用已保存的 Java 和 Python 路径",
    },
    ...(canUpdate.value
      ? [
          {
            id: "platform-jar" as const,
            value: "",
            enabled: Boolean(currentBuild.value?.jarExportable),
            note: currentBuild.value?.jarExportable
              ? `${currentBuild.value.version || "版本未记录"} · ${buildDate.value}`
              : "当前进程没有可导出的 JAR",
          },
        ]
      : []),
  ];
});
type UpdateTask = { taskId: string };
const dirty = computed(() => saved.value !== JSON.stringify(settings.value));
const nextAccessUrl = computed(() => {
  const { accessPort, currentAccessPort } = settings.value;
  if (!accessPort || currentAccessPort === accessPort || accessPort < 1 || accessPort > 65535) return "";
  const url = new URL(window.location.href);
  url.port = String(accessPort);
  return url.href;
});
const rootsDirty = computed(() =>
  roots.value.javaRoot !== savedRoots.value.javaRoot || roots.value.pythonRoot !== savedRoots.value.pythonRoot,
);
trackUnsavedChanges(() =>
  (canUpdate.value && !!saved.value && dirty.value) ||
  (rootsLoaded.value && rootsDirty.value) ||
  (!!centerAction.value && !!centerKey.value),
);
const unavailable = computed(
  () =>
    !canUpdate.value ||
    uploading.value ||
    busy.value ||
    confirming.value ||
    !status.value?.updateAllowed ||
    !status.value.configured ||
    !!error.value ||
    dirty.value,
);
const unavailableReason = computed(
  () =>
    statusError.value ||
    (!status.value
      ? "正在检查发布任务状态…"
      : !status.value.updateAllowed
        ? status.value.message
        : dirty.value || !status.value.configured
          ? "请先保存更新配置，再上传平台更新包。"
          : "更新期间暂停接收新发布；所有发布任务结束后才能更新。"),
);
let timer: ReturnType<typeof setInterval> | undefined;
let request: XMLHttpRequest | undefined;
let disposed = false;
const lifecycle = new AbortController();
async function loadBuild() {
  try {
    currentBuild.value = await api("/environment-bundles/version", {
      signal: lifecycle.signal,
    });
  } catch {
    /* keep the last observed build during platform restart */
  }
}
function selectBase(kind: "java" | "python", name: string, ready: boolean) {
  imageChoices.value[kind] = { name, ready };
}
function appliedComponent(part: BundlePart) {
  if (part.id === "docker-installer") void refreshDocker();
  if (part.id === "work-directories") void loadRoots();
  if (part.id === "java-image" && part.image)
    void javaBaseImages.value?.selectImage(part.image);
  if (part.id === "python-image" && part.image) {
    void baseImages.value?.selectImage(part.image);
    void refreshDocker();
  }
}
function platformSubmitted(taskId: string) {
  updateActivity.value?.submitted(taskId);
  void refreshStatus();
}
async function refreshDocker() {
  if (checkingDocker.value) return;
  checkingDocker.value = true;
  dockerError.value = "";
  try {
    dockerEnvironment.value = await api<DockerEnvironment>(
      "/project-settings/python/base-images/environment",
      { signal: lifecycle.signal },
    );
  } catch (e) {
    if (!disposed) dockerError.value = errorText(e);
  } finally {
    checkingDocker.value = false;
  }
}
function refreshEnvironment() {
  void refreshDocker();
  void baseImages.value?.inspect();
  void javaBaseImages.value?.inspect();
}
async function load() {
  try {
    settings.value = await api<Settings>("/platform-update/settings", {
      signal: lifecycle.signal,
    });
    saved.value = JSON.stringify(settings.value);
    error.value = "";
    void refreshDirectoryMigration();
  } catch (e) {
    if (!disposed) error.value = errorText(e);
  }
}
type DirectoryMigrationJob = { id: string; target: string; state: "RUNNING" | "SUCCESS" | "FAILED"; message: string };
const directoryMigrationEndpoint = "/platform-update/directory-migration";
const migrationTarget = ref("");
const migrationJob = ref<DirectoryMigrationJob>();
const migrationPending = ref(false);
const migrationError = ref("");
const migratingDirectory = computed(() => migrationPending.value || migrationJob.value?.state === "RUNNING");
async function refreshDirectoryMigration() {
  if (!settings.value?.managed || disposed) return;
  try {
    const result = await api<{ supported: boolean; job?: DirectoryMigrationJob }>(directoryMigrationEndpoint, { signal: lifecycle.signal });
    const previous = migrationJob.value;
    migrationJob.value = result.job;
    if (result.job?.state === "SUCCESS" && previous?.state === "RUNNING") {
      migrationTarget.value = "";
      await load();
    }
  } catch {
    // Keep the accepted task visible while the instance is restarting.
  }
}
async function migrateDirectory() {
  const target = migrationTarget.value.trim();
  if (!target || migratingDirectory.value || !status.value?.updateAllowed) return;
  migrationPending.value = true;
  migrationError.value = "";
  try {
    if (!(await confirmAction("迁移平台工作目录", `将目录复制到 ${target} 并重启平台。访问端口保持不变，原目录保留。`, "迁移并重启", true, { warning: true }))) return;
    migrationJob.value = await api<DirectoryMigrationJob>(directoryMigrationEndpoint, json("POST", { target }));
  } catch (e) {
    migrationError.value = errorText(e);
  } finally {
    migrationPending.value = false;
  }
}
async function refreshStatus() {
  void refreshDirectoryMigration();
  try {
    status.value = await api<UpdateStatus>("/platform-update/status", {
      signal: lifecycle.signal,
    });
    statusError.value = "";
  } catch (e) {
    status.value = null;
    if (!disposed) statusError.value = "无法确认发布任务状态，暂不可更新。";
  }
}
async function loadRoots() {
  try {
    const next = await api<typeof roots.value>("/project-settings", { signal: lifecycle.signal });
    if (!rootsDirty.value) roots.value = { ...next };
    savedRoots.value = next;
    rootsLoaded.value = true;
  } catch (e) {
    if (!disposed) notify(errorText(e), true);
  }
}
type WorkspaceJob = { id: string; runtime: "JAVA" | "PYTHON"; source: string; target: string; state: "RUNNING" | "SUCCESS" | "FAILED"; message: string; cleaned?: boolean; createdAt: number };
const workspaceEndpoint = "/platform-update/workspace-migration";
const workspaceJobs = ref<WorkspaceJob[]>([]);
const workspaceRunning = computed(() => workspaceJobs.value.some(job => job.state === "RUNNING"));
const workspaceDialog = ref(false);
const workspaceRuntime = ref<"JAVA" | "PYTHON">("JAVA");
const workspaceTarget = ref("");
const workspaceSource = computed(() => workspaceRuntime.value === "JAVA" ? savedRoots.value.javaRoot : savedRoots.value.pythonRoot);
const workspaceError = ref("");
const workspaceBusy = ref(false);
const cleanupJob = ref<WorkspaceJob>();
const cleanupConfirmation = ref("");
async function refreshWorkspace() {
  if (!canUpdate.value || disposed) return;
  try {
    const wasRunning = workspaceRunning.value;
    workspaceJobs.value = (await api<WorkspaceJob[]>(workspaceEndpoint, { signal: lifecycle.signal })).sort((a, b) => b.createdAt - a.createdAt);
    if (wasRunning && !workspaceRunning.value) await loadRoots();
  } catch (e) {
    if (workspaceDialog.value || cleanupJob.value) workspaceError.value = errorText(e);
  }
}
function openWorkspaceMigration() {
  workspaceRuntime.value = "JAVA";
  workspaceTarget.value = "";
  workspaceError.value = "";
  workspaceDialog.value = true;
}
async function startWorkspaceMigration() {
  if (!workspaceTarget.value.trim() || workspaceBusy.value || workspaceRunning.value) return;
  workspaceBusy.value = true;
  workspaceError.value = "";
  try {
    if (!(await confirmAction("迁移发布工作目录", `将 ${workspaceSource.value} 复制到 ${workspaceTarget.value.trim()}。受影响的运行服务将暂停，切换后重新启动。`, "开始迁移", true, { warning: true }))) return;
    const job = await api<WorkspaceJob>(workspaceEndpoint, json("POST", { runtime: workspaceRuntime.value, target: workspaceTarget.value.trim() }));
    workspaceJobs.value = [job, ...workspaceJobs.value.filter(item => item.id !== job.id)];
    workspaceDialog.value = false;
  } catch (e) { workspaceError.value = errorText(e); }
  finally { workspaceBusy.value = false; }
}
function openWorkspaceCleanup(job: WorkspaceJob) {
  cleanupJob.value = job;
  cleanupConfirmation.value = "";
  workspaceError.value = "";
}
async function cleanupWorkspace() {
  const job = cleanupJob.value;
  if (!job || cleanupConfirmation.value !== job.source || workspaceBusy.value) return;
  workspaceBusy.value = true;
  workspaceError.value = "";
  try {
    await api(workspaceEndpoint + "/cleanup", json("POST", { id: job.id, source: cleanupConfirmation.value }));
    cleanupJob.value = undefined;
    await refreshWorkspace();
  } catch (e) { workspaceError.value = errorText(e); }
  finally { workspaceBusy.value = false; }
}
async function saveRoots() {
  if (rootsBusy.value || !rootsLoaded.value || workspaceRunning.value) return;
  rootsBusy.value = true;
  rootsError.value = "";
  const draft = { javaRoot: roots.value.javaRoot.trim(), pythonRoot: roots.value.pythonRoot.trim() };
  try {
    const confirmedDirectories = await api<string[]>(
      "/project-settings/check-directories", json("POST", draft),
    );
    if (disposed) return;
    if (confirmedDirectories.length && !(await confirmAction(
      "创建发布工作目录",
      `以下目录尚不存在。确认后将创建这些目录及缺失的上级目录，然后保存配置。\n\n${confirmedDirectories.join("\n")}`,
      "创建并保存",
      false,
    ))) return;
    if (disposed) return;
    roots.value = await api("/project-settings", json("PUT", { ...draft, confirmedDirectories }));
    savedRoots.value = { ...roots.value };
    notify("工作目录已保存，内置脚本已同步为当前中心版本");
  } catch (e) {
    if (!disposed) rootsError.value = errorText(e);
  } finally {
    rootsBusy.value = false;
  }
}
async function save() {
  if (
    !(await confirmAction(
      "保存平台更新配置",
      settings.value.managed
        ? "工作目录、启动模式和端口将在下一次上传 JAR 更新时启用。"
        : "此配置决定平台更新包的上传目录与启动命令，请确认配置正确。保存不会执行更新。",
      "保存",
      false,
    )) ||
    disposed
  )
    return;
  busy.value = true;
  try {
    settings.value = await api(
      "/platform-update/settings",
      json("PUT", settings.value),
    );
    saved.value = JSON.stringify(settings.value);
    notify("平台更新配置已保存");
    await refreshStatus();
  } catch (e) {
    notify(errorText(e), true);
  } finally {
    busy.value = false;
  }
}
function send(file: File): Promise<UpdateTask> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    request = xhr;
    xhr.open("POST", "/api/v2/platform-update/upload");
    xhr.timeout = 600000;
    if (auth.csrfToken) xhr.setRequestHeader("X-CSRF-Token", auth.csrfToken);
    xhr.upload.onprogress = (e) => {
      if (e.lengthComputable)
        progress.value = Math.round((e.loaded / e.total) * 100);
    };
    xhr.onload = () => {
      let result:
        | { code: number; message: string; data: UpdateTask }
        | undefined;
      try {
        result = JSON.parse(xhr.responseText);
      } catch {
        /* 非 JSON 响应由统一失败提示处理。 */
      }
      if (xhr.status === 401) auth.authenticated = false;
      if (xhr.status >= 200 && xhr.status < 300 && result?.code === 0)
        resolve(result.data);
      else
        reject(
          new Error(
            result?.message || "更新请求未确认，请查看任务记录，勿重复提交。",
          ),
        );
    };
    xhr.onerror = () =>
      reject(new Error("连接中断，更新结果尚未确认，请查看任务记录后重试。"));
    xhr.ontimeout = () =>
      reject(new Error("上传超时，请查看任务记录，确认结果后重试。"));
    xhr.onabort = () =>
      reject(new Error("上传已取消；若服务器已接收，请查看任务记录。"));
    const data = new FormData();
    data.append("file", file);
    xhr.send(data);
  });
}
async function selectFiles(files: File[]) {
  if (unavailable.value || !files.length) return;
  uploadError.value = "";
  if (files.length !== 1 || files[0].name !== settings.value.artifactName) {
    uploadError.value = `请仅选择一个名为 ${settings.value.artifactName} 的平台 JAR 包。`;
    return;
  }
  confirming.value = true;
  try {
    if (
      !(await confirmAction(
        "更新并重启平台",
        settings.value.managed
          ? `即将更新到 ${settings.value.workDirectory}。访问端口 ${settings.value.accessPort}，服务端口 ${settings.value.servicePort}。重启时连接会短暂中断。`
          : `即将上传 ${files[0].name} 并更新平台。重启时连接会短暂中断，服务器将再次检查没有排队或运行中的发布任务。`,
        "上传并更新",
        true,
      )) ||
      disposed
    )
      return;
    await refreshStatus();
    if (!status.value?.updateAllowed) {
      uploadError.value = unavailableReason.value;
      return;
    }
    uploading.value = true;
    progress.value = 0;
    const task = await send(files[0]);
    updateActivity.value?.submitted(task.taskId);
  } catch (e) {
    if (!disposed) {
      uploadError.value = errorText(e);
      void updateActivity.value?.refresh();
    }
  } finally {
    confirming.value = false;
    uploading.value = false;
    request = undefined;
    if (!disposed) await refreshStatus();
  }
}
function picked(e: Event) {
  const input = e.target as HTMLInputElement;
  void selectFiles(Array.from(input.files || []));
  input.value = "";
}
function dropped(e: DragEvent) {
  dragging.value = false;
  void selectFiles(Array.from(e.dataTransfer?.files || []));
}
watch(
  [environmentPaste, exchange, updatePrimed],
  ([pending, dialog, primed]) => {
    if (!pending || !dialog || (pending.kind === "jar" && !primed)) return;
    environmentPaste.value = undefined;
    if (pending.kind === "zip") dialog.beginImport(pending.file);
    else {
      platformPanel.value?.scrollIntoView({ block: "start" });
      if (unavailable.value) notify(unavailableReason.value, true);
      else void selectFiles([pending.file]);
    }
  },
  { flush: "post" },
);
onMounted(() => {
  void refreshDocker();
  void loadBuild();
  void loadRoots();
  void refreshWorkspace();
  if (canUpdate.value)
    void Promise.all([load(), refreshStatus()]).finally(() => {
      updatePrimed.value = true;
    });
  else updatePrimed.value = true;
  timer = setInterval(() => {
    if (canUpdate.value && !uploading.value) {
      void refreshStatus();
      void refreshWorkspace();
      void loadBuild();
    }
  }, 6000);
});
onBeforeUnmount(() => {
  disposed = true;
  lifecycle.abort();
  clearInterval(timer);
  request?.abort();
});
</script>
<template>
  <div class="settings-layout platform-settings-layout">
    <div class="environment-toolbar">
      <button
        v-if="auth.centerRole === 'RELEASE_EXECUTION'"
        type="button"
        class="button"
        aria-haspopup="dialog"
        @click="openCenterAction"
      >
        <LockKeyhole :size="16" aria-hidden="true" />{{ centerActionLabel }}
      </button>
      <EnvironmentBundleExchange
        ref="exchange"
        :choices="bundleChoices"
        @applied="appliedComponent"
        @platform="platformSubmitted"
      />
    </div>
    <section
      ref="platformPanel"
      class="panel"
      :class="{ 'settings-update-panel': canUpdate }"
      aria-labelledby="platform-update-title"
    >
      <div class="section-head environment-card-head">
        <h2 id="platform-update-title">
          <ShieldCheck :size="18" aria-hidden="true" />平台自更新
        </h2>
      </div>
      <dl class="platform-build">
        <div>
          <dt>平台版本</dt>
          <dd class="platform-version-mark">
            {{ currentBuild?.version || "未记录" }}
          </dd>
        </div>
        <div>
          <dt>构建时间</dt>
          <dd>{{ buildDate }}</dd>
        </div>
        <div v-if="currentBuild?.startedAt">
          <dt>本次启动</dt>
          <dd>
            {{
              new Date(currentBuild.startedAt).toLocaleString("zh-CN", {
                hour12: false,
              })
            }}
          </dd>
        </div>
        <div v-if="canUpdate" title="最近一次成功处理更新包的完成时间">
          <dt>上次更新时间</dt>
          <dd>
            <time
              v-if="lastUpdatedAt"
              :datetime="new Date(lastUpdatedAt).toISOString()"
              >{{
                new Date(lastUpdatedAt).toLocaleString("zh-CN", {
                  hour12: false,
                })
              }}</time
            >
            <span v-else>{{
              lastUpdatedAt === null ? "暂无成功记录" : "待读取"
            }}</span>
          </dd>
        </div>
      </dl>
      <p v-if="!canUpdate" class="help">平台更新仅限 admin 账号操作。</p>
      <template v-else>
        <StatusNotice v-if="error" variant="error"
          >{{ error
          }}<template #actions
            ><button class="text-button" @click="load">重试</button></template
          ></StatusNotice
        >
        <p v-if="settings.currentMode" class="help">
            当前运行于 <code>{{ settings.currentWorkDirectory }}</code>，{{ settings.currentMode === 'nginx' ? 'Nginx 代理' : '直连' }}，访问端口 {{ settings.currentAccessPort }}，服务端口 {{ settings.currentServicePort }}。
        </p>
        <form v-if="settings.managed" class="form-stack" @submit.prevent="save">
          <div class="form-grid environment-fields">
            <label>目标工作目录<input v-model.trim="settings.workDirectory" required :disabled="uploading || busy || confirming" /></label>
            <label>启动模式
              <select v-model="settings.mode" :disabled="uploading || busy || confirming" @change="settings.mode === 'direct' && (settings.servicePort = settings.accessPort)">
                <option value="direct">直连</option>
                <option value="nginx">Nginx 代理</option>
              </select>
            </label>
            <label>{{ settings.mode === 'nginx' ? '访问端口（代理端口）' : '访问端口' }}
              <input v-model.number="settings.accessPort" type="number" min="1" max="65535" required :disabled="uploading || busy || confirming" @input="settings.mode === 'direct' && (settings.servicePort = Number(($event.target as HTMLInputElement).value))" />
            </label>
            <label>服务端口
              <input v-model.number="settings.servicePort" type="number" min="1" max="65535" required :readonly="settings.mode === 'direct'" :disabled="uploading || busy || confirming" />
            </label>
          </div>
          <p class="help">设置随下一次 JAR 更新生效。更换工作目录时，平台会复制原目录，再从新目录启动，旧目录由运维人员处理。</p>
          <p v-if="nextAccessUrl" class="help">更新完成后，<a class="text-link" :href="nextAccessUrl" target="_blank" rel="noopener">使用新的访问端口打开平台</a>。</p>
          <div>
            <button type="submit" class="button primary" :disabled="busy || uploading || confirming || !status?.updateAllowed || !!error">
              <Save :size="16" />{{ busy ? '正在保存…' : '保存更新配置' }}
            </button>
          </div>
        </form>
        <form v-else class="form-stack" @submit.prevent="save">
          <div class="form-grid environment-fields">
            <label
              >启动包名<input
                v-model="settings.artifactName"
                required
                placeholder="例如 shipyard-server.jar"
                :disabled="!saved || uploading || busy || confirming || !!error"
            /></label>
            <label
              >上传目录<input
                v-model="settings.uploadDirectory"
                required
                placeholder="例如 /home/ktwork/java/sources"
                :disabled="!saved || uploading || busy || confirming || !!error"
            /></label>
          </div>
          <div class="settings-command-row">
            <label>
              启动命令
              <input
                v-model="settings.startupCommand"
                aria-describedby="startup-command-help"
                required
                placeholder="例如 sh /home/ktwork/java/bin/shipyard-java-start.sh shipyard-server"
                :disabled="!saved || uploading || busy || confirming || !!error"
              />
            </label>
            <button
              type="submit"
              class="button primary"
              :disabled="
                busy ||
                uploading ||
                confirming ||
                !status?.updateAllowed ||
                !!error
              "
            >
              <Save :size="16" />{{ busy ? "正在保存…" : "保存更新配置" }}
            </button>
            <p id="startup-command-help" class="help">
              更新后执行完整命令（含参数），相对路径以上传目录为准。
            </p>
          </div>
        </form>
        <form v-if="settings?.managed" class="form-stack platform-directory-migration" @submit.prevent="migrateDirectory">
          <h3>迁移平台工作目录</h3>
          <p class="help">一并迁移平台目录内的依赖仓库和受管 DBX 数据，完成后通过原访问端口恢复服务。</p>
          <label>迁移目标目录<input v-model.trim="migrationTarget" required placeholder="例如 /ktwork/shipyard-server" :disabled="migratingDirectory" /></label>
          <p class="help">请输入服务器上的绝对路径。上级目录须存在且可写，目标目录须尚未创建。</p>
          <StatusNotice v-if="migrationError" variant="error" :message="migrationError" />
          <StatusNotice v-else-if="migrationJob" :variant="migrationJob.state === 'RUNNING' ? 'pending' : migrationJob.state === 'SUCCESS' ? 'success' : 'error'" :message="migrationJob.message" />
          <button class="button" type="submit" :disabled="migratingDirectory || !migrationTarget || !status?.updateAllowed || uploading || busy">
            <FolderOpen :size="16" aria-hidden="true" />{{ migratingDirectory ? '正在迁移…' : '迁移并重启' }}
          </button>
        </form>

        <div class="platform-update-columns">
          <div class="platform-update-upload" aria-label="平台更新上传">
            <div class="settings-upload-head">
              <h3>平台更新包</h3>
              <div class="settings-upload-actions">
                <span
                  class="settings-availability"
                  :class="{ ready: status?.updateAllowed && !statusError }"
                  aria-live="polite"
                >
                  <span class="dot" aria-hidden="true"></span
                  >{{
                    status?.updateAllowed
                      ? "发布空闲"
                      : status?.restarting
                        ? "等待重启"
                        : status?.activeCount
                          ? status.activeCount + " 个任务处理中"
                          : status
                            ? "暂不可更新"
                            : "状态未确认"
                  }}
                </span>
                <button
                  type="button"
                  class="button"
                  :aria-expanded="uploadExpanded"
                  aria-controls="platform-update-upload-panel"
                  @click="uploadExpanded = !uploadExpanded"
                >
                  <Upload :size="16" aria-hidden="true" />上传更新包
                  <ChevronDown
                    :size="15"
                    aria-hidden="true"
                    :class="{ 'upload-chevron-expanded': uploadExpanded }"
                  />
                </button>
              </div>
            </div>
            <div v-show="uploadExpanded" id="platform-update-upload-panel">
              <input
                ref="picker"
                class="queue-file-input"
                type="file"
                accept=".jar"
                aria-label="选择平台更新包"
                :disabled="unavailable"
                @change="picked"
              />
              <button
                type="button"
                class="queue-dropzone platform-update-dropzone"
                :class="{ 'is-dragging': dragging && !unavailable }"
                :disabled="unavailable"
                @click="picker?.click()"
                @dragover.prevent="dragging = true"
                @dragleave.prevent="dragging = false"
                @drop.prevent="dropped"
              >
                <Upload :size="18" aria-hidden="true" />
                <strong>{{
                  uploading
                    ? "正在上传平台更新包…"
                    : "拖拽 JAR 到这里，或点击选择"
                }}</strong>
                <span v-if="settings.artifactName"
                  ><code>{{ settings.artifactName }}</code> · 支持粘贴</span
                >
              </button>
            </div>
            <div v-if="uploading" class="queue-transfer" role="status">
              <span>更新包上传</span
              ><progress
                :value="progress"
                max="100"
                aria-label="平台更新包上传进度"
              /><small>{{ progress }}%</small>
            </div>
            <p
              v-show="unavailable || uploadExpanded"
              class="settings-update-rule"
              :class="{ blocked: unavailable }"
            >
              <ShieldCheck v-if="!unavailable" :size="16" /><CircleAlert
                v-else
                :size="16"
              /><span>{{ unavailableReason }}</span>
            </p>
            <StatusNotice v-if="uploadError" variant="error">{{
              uploadError
            }}</StatusNotice>
          </div>
          <PlatformUpdateActivity
            ref="updateActivity"
            class="platform-update-records"
            @last-updated="lastUpdatedAt = $event"
          />
        </div>
      </template>
    </section>
    <section class="panel" aria-labelledby="docker-environment-title">
      <div class="section-head environment-card-head">
        <h2 id="docker-environment-title">
          <Server :size="18" aria-hidden="true" />Docker 与 Compose
        </h2>
        <div class="environment-toolbar">
          <button type="button" class="button" aria-haspopup="dialog" @click="exchange?.beginComponentImport('docker-installer')">
            <Upload :size="15" aria-hidden="true" />提取安装脚本
          </button>
          <button type="button" class="button" :disabled="checkingDocker" @click="refreshEnvironment">
          <RefreshCw
            :size="15"
            :class="{ spinning: checkingDocker }"
            aria-hidden="true"
          />{{ checkingDocker ? "正在检测…" : "检测环境" }}
          </button>
        </div>
      </div>
      <dl class="environment-checks" aria-live="polite">
        <div>
          <dt>平台进程</dt>
          <dd>
            {{
              [
                dockerEnvironment?.hostOs,
                architectureLabel(dockerEnvironment?.hostArchitecture),
              ]
                .filter(Boolean)
                .join(" · ")
            }}
          </dd>
        </div>
        <div>
          <dt>Docker 运行平台</dt>
          <dd
            :class="{
              'runtime-ready': dockerEnvironment?.pythonPlatformSupported,
            }"
          >
            {{ dockerEnvironment?.dockerPlatform || "未检测" }}
          </dd>
        </div>
        <div>
          <dt>Docker Engine</dt>
          <dd
            :class="{
              'runtime-ready': dockerEnvironment?.engineVersion && !dockerError,
            }"
          >
            {{
              dockerError
                ? "状态未确认"
                : dockerEnvironment
                  ? dockerEnvironment.engineVersion || "平台无法连接"
                  : "检测中…"
            }}
          </dd>
        </div>
        <div>
          <dt>Docker Compose</dt>
          <dd
            :class="{
              'runtime-ready':
                dockerEnvironment?.composeVersion && !dockerError,
            }"
          >
            {{
              dockerError
                ? "状态未确认"
                : dockerEnvironment
                  ? dockerEnvironment.composeVersion || "平台无法调用"
                  : "检测中…"
            }}
          </dd>
        </div>
      </dl>
      <StatusNotice v-if="dockerError" variant="error" :message="dockerError" />
      <StatusNotice
        v-if="dockerEnvironment?.pythonPlatformSupported === false"
        variant="warning"
        message="Python 发布需要 Linux ARM64 或 X86_64 的 Docker 运行环境。"
      />
      <div class="environment-install">
        <div>
          <p class="help">
            Docker 安装脚本按 Ubuntu 或 Debian
            宿主机架构选包。离线安装请使用与目标系统及架构一致的仓库。 Python
            镜像和依赖按上方 Docker
            运行平台准备，依赖版本以服务锁文件和实际运行镜像检测为准。
          </p>
          <details class="environment-install-help">
            <summary>查看安装命令</summary>
            <pre><code># 联网安装
sudo bash shipyard-docker.sh install

# 在同系统、同架构的联网环境制作离线仓库
sudo apt-get update
sudo apt-get install -y ca-certificates curl dpkg-dev
mkdir repository
sudo bash shipyard-docker.sh pack ./repository

# 将脚本和 repository 复制到目标宿主机，再执行
sudo bash shipyard-docker.sh install --offline ./repository</code></pre>
            <p class="help">
              需要兼容 <code>docker-compose</code> 命令时，在安装命令后加上
              <code>--legacy-command</code>。
            </p>
          </details>
        </div>
      </div>
    </section>
    <PythonBaseImages
      ref="javaBaseImages"
      kind="java"
      managed
      @selection="(name, ready) => selectBase('java', name, ready)"
    />
    <PythonBaseImages
      ref="baseImages"
      managed
      :images="dockerEnvironment?.images"
      @imported="refreshDocker"
      @selection="(name, ready) => selectBase('python', name, ready)"
    />
    <section class="panel settings-roots-panel">
      <div class="section-head environment-card-head">
        <h2><FolderOpen :size="18" aria-hidden="true" />发布工作目录</h2>
        <div class="workspace-actions">
          <button v-if="canUpdate && auth.fullCapabilities" type="button" class="button" :disabled="!rootsLoaded || rootsBusy || rootsDirty || workspaceRunning" @click="openWorkspaceMigration"><FolderOpen :size="15" aria-hidden="true" />迁移工作目录</button>
        <button
          type="button"
          class="button"
          aria-haspopup="dialog"
           :disabled="workspaceRunning"
          @click="exchange?.beginComponentImport('work-directories')"
        ><Upload :size="15" aria-hidden="true" />导入工作目录</button>
        </div>
      </div>
      <form class="form-stack" @submit.prevent="saveRoots">
        <p class="help">Java 与 Python 使用独立的部署目录。可输入服务器上的绝对路径，也可浏览并新建文件夹。</p>
        <div class="form-grid environment-fields">
          <div v-for="field in directoryFields" :key="field.key" class="work-directory-field">
            <label :for="field.key">{{ field.label }}</label>
            <div class="work-directory-input">
              <input
                :id="field.key"
                v-model="roots[field.key]"
                required
                :placeholder="field.placeholder"
                :disabled="!rootsLoaded || rootsBusy || workspaceRunning"
                @input="rootsError = ''"
              />
              <button
                type="button"
                class="button"
                aria-haspopup="dialog"
                :aria-label="'浏览' + field.label"
                :disabled="!rootsLoaded || rootsBusy || workspaceRunning"
                @click="directoryField = field.key"
              ><FolderOpen :size="16" aria-hidden="true" />浏览</button>
            </div>
          </div>
        </div>
        <StatusNotice v-if="rootsError" variant="error">{{ rootsError }}</StatusNotice>
        <button class="button primary" :disabled="rootsBusy || !rootsLoaded || workspaceRunning">
          <Save :size="16" />{{ rootsBusy ? "正在保存…" : "保存工作目录" }}
        </button>
      </form>
      <div v-if="workspaceJobs.length" class="workspace-history">
        <h3>工作目录迁移记录</h3>
        <div v-for="job in workspaceJobs" :key="job.id" class="workspace-record">
          <div class="workspace-record-detail">
            <strong>{{ job.runtime === 'JAVA' ? 'Java' : 'Python' }} · {{ job.state === 'RUNNING' ? '迁移中' : job.state === 'SUCCESS' ? '迁移成功' : '迁移失败' }}</strong>
            <div class="help"><code>{{ job.source }}</code> → <code>{{ job.target }}</code></div>
            <StatusNotice :variant="job.state === 'RUNNING' ? 'pending' : job.state === 'SUCCESS' ? 'success' : 'error'" :message="job.message" />
          </div>
          <button v-if="job.state === 'SUCCESS' && !job.cleaned" type="button" class="button danger-text" :disabled="workspaceRunning || workspaceBusy" @click="openWorkspaceCleanup(job)">删除源目录</button>
          <span v-else-if="job.cleaned" class="help">已清理</span>
        </div>
      </div>
      <div class="settings-note">
        <FolderOpen :size="18" />
        <div>
          <strong>脚本由平台内置</strong>
          <p>
            保存时自动创建工作子目录并同步内置脚本；中心启动和发布前也会自动同步。同名旧脚本备份到
            scripts/.shipyard-backups；定制脚本请使用其他文件名并在服务设置中选择。
          </p>
          <RouterLink to="/system/files" class="text-link"
            >打开文件管理</RouterLink
          >
        </div>
      </div>
    </section>
  </div>
  <ServerPathPicker
    v-if="directoryField"
    :title="directoryField === 'javaRoot' ? '选择 Java 部署目录' : '选择 Python 部署目录'"
    :initial-path="roots[directoryField]"
    @close="directoryField = undefined"
    @select="chooseDirectory"
  />
  <Modal v-if="workspaceDialog" title="迁移发布工作目录" @close="!workspaceBusy && (workspaceDialog = false)">
    <div class="form-stack">
      <label>运行环境<select v-model="workspaceRuntime" :disabled="workspaceBusy"><option value="JAVA">Java</option><option value="PYTHON">Python</option></select></label>
      <label>源目录<input :value="workspaceSource" readonly /></label>
      <label>目标目录<input v-model.trim="workspaceTarget" placeholder="例如 /home/ktwork/java" :disabled="workspaceBusy" data-modal-initial-focus /></label>
      <p class="help">目标目录须尚未创建，上级目录须存在。迁移期间相关服务会短暂停止，成功后原目录保留。</p>
      <StatusNotice v-if="workspaceError" variant="error" :message="workspaceError" />
    </div>
    <template #footer><button class="button" :disabled="workspaceBusy" @click="workspaceDialog = false">取消</button><button class="button primary" :disabled="workspaceBusy || !workspaceTarget || !workspaceSource" @click="startWorkspaceMigration">开始迁移</button></template>
  </Modal>
  <Modal v-if="cleanupJob" title="删除迁移源目录" warning @close="!workspaceBusy && (cleanupJob = undefined)">
    <div class="form-stack">
      <p>将永久删除 <code>{{ cleanupJob.source }}</code> 及其所有内容。</p>
      <p class="help">请先确认迁移后的项目、数据与服务运行正常，再输入完整源目录确认删除。</p>
      <label>确认源目录<input v-model="cleanupConfirmation" data-modal-initial-focus :disabled="workspaceBusy" /></label>
      <StatusNotice v-if="workspaceError" variant="error" :message="workspaceError" />
    </div>
    <template #footer><button class="button" :disabled="workspaceBusy" @click="cleanupJob = undefined">取消</button><button class="button danger-text" :disabled="workspaceBusy || cleanupConfirmation !== cleanupJob.source" @click="cleanupWorkspace">永久删除</button></template>
  </Modal>
  <Modal
    v-if="centerAction"
    :title="centerAction === 'unlock' ? '解锁维护能力' : '锁定维护能力'"
    @close="cancelCenterAction"
  >
    <form id="center-state-form" class="form-stack" @submit.prevent="saveCenterState">
      <p class="help">此设置对本中心的所有会话生效，重启后继续生效。</p>
      <StatusNotice v-if="centerStateError" variant="error">{{ centerStateError }}</StatusNotice>
      <label>
        维护密钥
        <input
          ref="centerKeyInput"
          v-model="centerKey"
          type="password"
          autocomplete="off"
          required
          :disabled="savingCenterState"
        />
      </label>
    </form>
    <template #footer>
      <button type="button" class="button" :disabled="savingCenterState" @click="cancelCenterAction">取消</button>
      <button
        type="submit"
        form="center-state-form"
        class="button primary"
        :disabled="savingCenterState || !centerKey"
      >
        {{ savingCenterState ? "正在保存…" : centerAction === "unlock" ? "解锁" : "锁定" }}
      </button>
    </template>
  </Modal>
</template>
<style scoped>
.platform-settings-layout {
  grid-template-columns: minmax(0, 1fr);
  max-width: none;
}
.environment-toolbar {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 12px 24px;
}
.platform-build {
  display: flex;
  gap: 12px 24px;
  flex-wrap: wrap;
  margin: 0 0 20px;
  padding: 0 0 16px;
  border-bottom: 1px solid var(--line);
}
.platform-build > div {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 8px;
}
.platform-build dt {
  color: var(--muted);
}
.platform-build dd {
  margin: 0;
  font-weight: 600;
  overflow-wrap: anywhere;
}
.platform-build .platform-version-mark {
  padding: 2px 7px;
  border-radius: 4px;
  color: var(--feedback-info);
  background: var(--feedback-info-bg);
}
.environment-card-head {
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 16px;
}
.environment-card-head h2 {
  display: flex;
  align-items: center;
  gap: 8px;
}
.environment-card-head h2 svg {
  color: var(--blue);
  flex-shrink: 0;
}
.environment-checks {
  display: grid;
  gap: 0 24px;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  margin: 0;
}
.environment-checks > div {
  display: flex;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 6px 12px;
  padding: 12px 0;
  border-bottom: 1px solid var(--line);
}
.environment-checks dt {
  font-weight: 600;
}
.environment-checks dd {
  margin: 0;
  overflow-wrap: anywhere;
  color: #805014;
}
.environment-checks dd.runtime-ready {
  color: #276a53;
}
.environment-install {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px 24px;
  margin-top: 16px;
}
.environment-install p {
  margin: 0;
  max-width: 70ch;
}
.environment-install-help {
  margin-top: 8px;
}
.environment-install-help summary {
  cursor: pointer;
  color: var(--blue);
  width: fit-content;
}
.environment-install-help pre {
  font-size: 12px;
  padding: 10px 12px;
  margin: 8px 0;
  background: var(--feedback-info-bg);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.settings-update-panel {
  padding: 18px 20px;
}
.settings-update-panel .environment-card-head {
  margin-bottom: 8px;
}
.settings-update-panel .platform-build {
  gap: 6px 20px;
  padding-bottom: 10px;
  margin-bottom: 12px;
}
.settings-update-panel .form-stack {
  gap: 10px;
}
.settings-update-panel .environment-fields {
  gap: 8px 14px;
}
.settings-command-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  align-items: end;
  gap: 8px 12px;
}
.settings-command-row > .button {
  justify-self: start;
  white-space: nowrap;
}
.settings-command-row > .help {
  grid-column: 1 / -1;
  margin: 0;
}
.settings-note {
  display: flex;
  gap: 12px;
  padding: 20px 0 0;
  margin-top: 24px;
  border-top: 1px solid #e8edf4;
  color: #63748c;
}
.settings-note > svg {
  flex-shrink: 0;
  margin-top: 2px;
  color: #315efb;
}
.settings-note strong {
  font-size: 13px;
  color: #35445b;
}
.settings-note p {
  font-size: 12px;
  line-height: 1.8;
  margin: 8px 0 12px;
}
.platform-directory-migration { border-top: 1px solid var(--line); margin: 20px 0; padding: 18px 0 0; }
.platform-directory-migration h3 { margin: 0; }
.platform-directory-migration label { max-width: 620px; }
.platform-directory-migration .button { justify-self: start; align-self: start; }
.platform-update-columns {
  display: grid;
  grid-template-columns: minmax(0, 2fr) minmax(0, 3fr);
  column-gap: 16px;
  margin-top: 12px;
  padding-top: 10px;
  border-top: 1px solid var(--line);
}
.platform-update-upload {
  min-width: 0;
}
.platform-update-records {
  border-inline-start: 1px solid var(--line);
  padding-inline-start: 16px;
}
.settings-upload-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.settings-upload-actions {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 8px 12px;
  margin-inline-start: auto;
}
.upload-chevron-expanded {
  transform: rotate(180deg);
}
.settings-upload-head h3 {
  margin: 0;
  font-size: 14px;
}
.settings-availability {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: #7a6b51;
}
.settings-availability .dot {
  width: 6px;
  height: 6px;
  background: #a28a60;
}
.settings-availability.ready {
  color: #328166;
}
.settings-availability.ready .dot {
  background: #328166;
}
.platform-update-dropzone {
  width: 100%;
  min-height: 0;
  margin-top: 12px;
  padding: 12px;
  gap: 4px;
}
.platform-update-dropzone:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}
.platform-update-dropzone code {
  max-width: 100%;
  overflow-wrap: anywhere;
  font-size: 12px;
  color: #64748b;
}
.settings-update-rule {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  font-size: 12px;
  line-height: 1.7;
  color: #63748c;
  margin: 14px 0 0;
}
.settings-update-rule > svg {
  flex-shrink: 0;
  margin-top: 2px;
}
.settings-update-rule.blocked {
  color: #8c6a3c;
}
.work-directory-field {
  display: grid;
  gap: 6px;
  min-width: 0;
}
.work-directory-input {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  gap: 8px;
}
.workspace-actions { display: flex; flex-wrap: wrap; gap: 8px; }
.workspace-history { margin-top: 18px; display: grid; gap: 10px; }
.workspace-history h3 { font-size: 14px; margin: 0; }
.workspace-record { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: center; gap: 12px; border: 1px solid var(--line); border-radius: 8px; padding: 12px; }
.workspace-record-detail { min-width: 0; flex: 1 1 300px; overflow-wrap: anywhere; display: grid; gap: 5px; }
@media (max-width: 820px) {
  .platform-update-columns {
    grid-template-columns: minmax(0, 1fr);
    row-gap: 10px;
  }
  .platform-update-records {
    border-inline-start: 0;
    border-top: 1px solid var(--line);
    padding: 10px 0 0;
  }
}
@media (max-width: 700px) {
  .environment-fields,
  .environment-checks {
    grid-template-columns: minmax(0, 1fr);
  }
  .environment-install {
    flex-direction: column;
  }
}
@media (max-width: 560px) {
  .settings-command-row {
    grid-template-columns: minmax(0, 1fr);
  }
  .settings-command-row > .help {
    grid-row: 2;
  }
}
</style>
