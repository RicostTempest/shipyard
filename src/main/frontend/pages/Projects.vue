<script setup lang="ts">
import { projectText } from "../deliveryPaste";
import { environmentPaste, isEnvironmentZip } from "../environmentPaste";
import {
  loadProjectPreferences,
  saveProjectPreferences,
} from "../project-preferences";
import StatusNotice from "../components/StatusNotice.vue";
import { addNacosParameters } from "../project-parameters";
import {
  ref,
  reactive,
  computed,
  watch,
  onMounted,
  onBeforeUnmount,
  nextTick,
} from "vue";
import { useRoute, useRouter } from "vue-router";
import {
  Plus,
  Search,
  Package,
  Boxes,
  Upload,
  Download,
  RefreshCw,
  Play,
  Settings2,
  Trash2,
  FolderOpen,
  FileText,
  Square,
  Link2,
  Unlink,
  Pin,
  FileJson,
  Terminal,
} from "@lucide/vue";
import { api, json, bytes, errorText, credentials, auth } from "../api";
import { notify, confirmAction } from "../ui";
import { artifactSource } from "../artifact-source";
import { confirmDiscardChanges, trackUnsavedChanges, useFormDraft } from "../unsavedChanges";
import { announceDeployment, deployArtifact, deploymentQueue, type QueueTask } from "../deploymentQueue";
import type { Config, Artifact, DeploymentProject, ProjectReleaseState, Runtime, FileEntry } from "../types";
import Modal from "../components/Modal.vue";
import ParameterTable from "../components/ParameterTable.vue";
import ServerPathPicker from "../components/ServerPathPicker.vue";
import ProjectCommand from "../components/ProjectCommand.vue";
import LogViewer from "../components/LogViewer.vue";
import ProjectDelivery from "../components/ProjectDelivery.vue";
import DeploymentProjects from "../components/DeploymentProjects.vue";
import DockerRunForm from "../components/DockerRunForm.vue";
import DockerLaunchSettings from "../components/DockerLaunchSettings.vue";
const delivery = ref<{
  mode: "import" | "scripts" | "releases";
  project?: Config;
  initialFile?: File;
}>();
const route = useRoute();
const router = useRouter();
const configs = ref<Config[]>([]);
const artifacts = ref<Artifact[]>([]);
const releaseStates = ref<Record<number, ProjectReleaseState>>({});
const loading = ref(false);
const error = ref("");
const search = ref("");
const deploymentProjects = ref<DeploymentProject[]>([]);
const projectEditor = ref<InstanceType<typeof DeploymentProjects>>();
const projectLoading = ref(false);
const projectLoadError = ref("");
const serviceProjects = computed(() => new Map(deploymentProjects.value.flatMap((project) =>
  project.serviceIds.map((id) => [id, project] as const),
)));
// Browser-only display preferences; deployment configuration remains in the database.
const preferences = ref(loadProjectPreferences(auth.username));
watch(
  () => auth.username,
  (username) => {
    preferences.value = loadProjectPreferences(username);
  },
);
let preferenceWarningShown = false;
function persistPreferences() {
  if (
    !saveProjectPreferences(auth.username, preferences.value) &&
    !preferenceWarningShown
  ) {
    preferenceWarningShown = true;
    notify("浏览器无法保存显示偏好，本次选择仍然有效", true);
  }
}
function setOnlyPinned(value: boolean) {
  preferences.value.onlyPinned = value;
  persistPreferences();
}
function isPinned(id: number) {
  return preferences.value.pinnedIds.includes(id);
}
function togglePin(config: Config) {
  preferences.value.pinnedIds = isPinned(config.id)
    ? preferences.value.pinnedIds.filter((id) => id !== config.id)
    : [...preferences.value.pinnedIds, config.id];
  persistPreferences();
}
type Parameter = {
  name: string;
  label: string;
  defaultValue: string;
  value?: string | null;
  secret: boolean;
  required: boolean;
};
type Profile = {
  runtime: string;
  script: string;
  healthUrl: string;
  parameters: Parameter[];
};
const commandRoots = ref({ javaRoot: "", pythonRoot: "" });
const commandProfile = ref<Profile>();
const launchDraft = useFormDraft(() => commandProfile.value);
const showCommandPreview = ref(false);
const envImporting = ref(false);
const envImportError = ref("");
const envImportMode = ref<"file" | "text">();
const envText = ref("");
const maxEnvBytes = 256 * 1024;
function emptyProfile(): Profile {
  return { runtime: "CUSTOM", script: "", healthUrl: "", parameters: [] };
}
const commandLoading = ref(false);
const commandError = ref("");
let commandRequest = 0;
async function loadCommandProfile(id: number) {
  const request = ++commandRequest;
  commandLoading.value = true;
  commandError.value = "";
  commandProfile.value = undefined;
  try {
    const [settings, saved] = await Promise.all([
      api<{ javaRoot: string; pythonRoot: string }>("/project-settings"),
      api<Profile>(`/configs/${id}/parameters`),
    ]);
    if (request !== commandRequest) return;
    commandRoots.value = settings;
    commandProfile.value = saved;
    launchDraft.reset();
  } catch (e) {
    if (request === commandRequest) commandError.value = errorText(e);
  } finally {
    if (request === commandRequest) commandLoading.value = false;
  }
}
const parameterProject = ref<Config>();
const parameterBusy = ref(false);
let originalParameterValues = new Map<string, string | null>();
const profile = ref<Profile>(emptyProfile());
const parameterDraft = useFormDraft(() => profile.value);
async function closeParameters() {
  if (parameterBusy.value || !(await confirmDiscardChanges(parameterDraft.dirty.value))) return;
  parameterProject.value = undefined;
}
async function parameters(c: Config) {
  if (parameterBusy.value) return;
  parameterBusy.value = true;
  try {
    const saved = await api<Profile>(`/configs/${c.id}/parameters`);
    profile.value = saved;
    parameterDraft.reset();
    originalParameterValues = new Map(saved.parameters.map(({ name, value }) => [name, value ?? null]));
    parameterProject.value = c;
  } catch (e) {
    notify(errorText(e), true);
  } finally {
    parameterBusy.value = false;
  }
}
function addNacos() {
  if (commandProfile.value) {
    commandProfile.value.parameters = addNacosParameters(commandProfile.value.parameters, form.code);
  }
}
function addParameter() {
  commandProfile.value?.parameters.push({
    name: "",
    label: "",
    defaultValue: "",
    value: null,
    secret: false,
    required: false,
  });
}
function runtimeDefaults() {
  const draft = commandProfile.value;
  if (!draft) return;
  draft.script =
    draft.runtime === "JAVA"
      ? "shipyard-java-start.sh"
      : draft.runtime === "PYTHON"
        ? "shipyard-python-start.sh"
        : "";
  if (draft.parameters.length) return;
  const values =
    draft.runtime === "JAVA"
      ? [
          ["JAVA_XMX_MB", "最大堆内存（MB）", "512"],
          ["SERVER_PORT", "服务端口", "8080"],
          ["SPRING_PROFILES_ACTIVE", "Spring 环境", "prod"],
          ["JAVA_JVM_ARGS_JSON", "JVM 参数 JSON 数组", "[]"],
          ["JAVA_APP_ARGS_JSON", "应用参数 JSON 数组", "[]"],
        ]
      : draft.runtime === "PYTHON"
        ? [
            [
              "PYTHON_IMAGE",
              "预装运行镜像",
              "pywork/python-runtime:3.11.14-uv0.13.7-bookworm-20261110",
            ],
            ["SERVER_PORT", "主机端口", "18120"],
            ["CONTAINER_PORT", "容器端口", "18120"],
            ["BIND_ADDRESS", "监听地址", "127.0.0.1"],
            ["PYWORK_CONTAINER_NAME", "容器名称（空为 shipyard-服务编码）", ""],
            ["PYTHON_MOUNTS_JSON", "资源挂载 JSON 数组", "[]"],
            ["PYTHON_ONLINE", "允许补齐缺失依赖", "false"],
            [
              "APP_COMMAND_JSON",
              "容器启动参数 JSON 数组",
              '["python","main.py"]',
            ],
          ]
        : [];
  draft.parameters = values.map(([name, label, defaultValue]) => ({
    name,
    label,
    defaultValue,
    value: null,
    secret: false,
    required: false,
  }));
}
async function saveParameters() {
  if (!parameterProject.value) return;
  parameterBusy.value = true;
  try {
    const input = {
      parameters: profile.value.parameters
        .filter(({ name, value }) => (value ?? null) !== originalParameterValues.get(name))
        .map(({ name, value }) => ({ name, value: value ?? null })),
    };
    profile.value = await api(
      `/configs/${parameterProject.value.id}/parameters`,
      json("PUT", input),
    );
    notify("服务参数已保存，下次发布或进程启动时生效");
    parameterProject.value = undefined;
  } catch (e) {
    notify(errorText(e), true);
  } finally {
    parameterBusy.value = false;
  }
}
function openEnvImport(source: "file" | "text") {
  envImportError.value = "";
  envText.value = "";
  envImportMode.value = source;
}
function closeEnvImport() {
  if (envImporting.value) return;
  envImportMode.value = undefined;
  envText.value = "";
  envImportError.value = "";
}
async function importEnv(file?: FileEntry) {
  const draft = commandProfile.value;
  if (!draft || envImporting.value) return;
  envImporting.value = true;
  envImportError.value = "";
  if (file) envImportMode.value = undefined;
  try {
    let text = envText.value;
    if (file) {
      if (!file.size || file.size > maxEnvBytes) throw new Error("参数文件为空或超过 256 KiB");
      const source = await api<{ content: string }>(
        "/file-manager/content?path=" + encodeURIComponent(file.path), {}, "files",
      );
      text = source.content;
    }
    const imported = await api<Parameter[]>("/configs/parameters/preview-env", json("POST", { text }));
    if (!showEditor.value || commandProfile.value !== draft) return;
    if (!imported.length) throw new Error("未找到可导入的参数，请使用 KEY=value 格式");
    for (const item of imported) {
      const existing = draft.parameters.find((parameter) => parameter.name === item.name);
      if (existing) {
        existing.value = item.value;
        existing.secret ||= item.secret;
      } else {
        draft.parameters.push(item);
      }
    }
    envImportMode.value = undefined;
    envText.value = "";
    notify(`已填入 ${imported.length} 项启动参数`);
  } catch (error) {
    envImportError.value = errorText(error);
  } finally {
    envImporting.value = false;
  }
}

async function exportProject(c: Config) {
  try {
    const data = await api(`/configs/${c.id}/export`);
    const url = URL.createObjectURL(
      new Blob([JSON.stringify(data, null, 2)], { type: "application/json" }),
    );
    const a = document.createElement("a");
    a.href = url;
    a.download = c.code + ".json";
    a.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
    notify("服务配置 JSON 已导出。全托管服务导入目标平台时会调整工作空间路径。密码类参数值已排除");
  } catch (e) {
    notify(errorText(e), true);
  }
}

const tab = computed(() =>
  route.query.tab === "resources" || route.query.tab === "projects" ? route.query.tab : "apps",
);
watch(tab, () => { search.value = ""; });
const selected = ref<number | null>(null);
const saving = ref(false);
const showEditor = ref(false);
const editing = ref<number | null>(null);
const upload = ref<HTMLInputElement>();
const uploadProject = ref("");
let alive = true;
const form = reactive({
  code: "",
  name: "",
  deployType: "JAVA_SCRIPT" as Config["deployType"],
  deployPath: "",
  filePattern: ".*",
  artifactName: "",
  command: "",
  commandExecutor: "AUTO",
  workingDirectory: "",
  preserve: "",
});
const settingsDraft = useFormDraft(() => form);
const filtered = computed(() =>
  configs.value
    .filter(
      (c) =>
        (!preferences.value.onlyPinned || isPinned(c.id)) &&
        (c.name + " " + c.code)
          .toLowerCase()
          .includes(search.value.toLowerCase()),
    )
    .sort((a, b) => Number(isPinned(b.id)) - Number(isPinned(a.id))),
);
const resources = computed(() =>
  artifacts.value.filter(
    (a) =>
      (selected.value == null || a.configId === selected.value) &&
      [a.name, a.gitBranch, a.gitCommit].filter(Boolean).join(" ").toLowerCase().includes(search.value.toLowerCase()),
  ),
);
const runtimeProject = ref<Config>();
const runtime = ref<Runtime>();
const runtimeError = ref("");
const runtimeBusy = ref(false);
const healthUrl = ref("");
const logPath = ref("");
const logProject = ref<Config>();
const healthBusy = ref(false);
const healthDraft = useFormDraft(() => [healthUrl.value, logPath.value]);
const dockerRunForm = ref<InstanceType<typeof DockerRunForm>>();
const dockerUploadOpen = ref(false);
const dockerLaunchBusy = ref(false);
const dockerImageImported = ref(false);
type RuntimeAction = "start" | "stop" | "restart";
const deployModeLabels: Record<Config["deployType"], string> = {
  BACKEND: "脚本驱动",
  FRONTEND: "兼容静态发布",
  DOCKER_COMMAND: "Docker 镜像启动",
  JAVA_SCRIPT: "Java 启动",
  PYTHON_SCRIPT: "Python 启动",
  FREE_SCRIPT: "自由脚本启动",
};
const dockerMode = computed(() => form.deployType === "DOCKER_COMMAND");
const builtinMode = computed(() => form.deployType === "JAVA_SCRIPT" || form.deployType === "PYTHON_SCRIPT");
const builtinRoot = computed(() => form.deployType === "JAVA_SCRIPT" ? commandRoots.value.javaRoot : commandRoots.value.pythonRoot);
function serverPath(root: string, ...parts: string[]) {
  return [root.replace(/[\\/]+$/, ""), ...parts].join(root.includes("\\") ? "\\" : "/");
}
const monitorsRuntime = (config: Pick<Config, "deployType">) => config.deployType !== "FRONTEND" && config.deployType !== "FREE_SCRIPT";
const previewProfile = computed(() => {
  const draft = commandProfile.value ?? emptyProfile();
  if (!builtinMode.value) return draft;
  const java = form.deployType === "JAVA_SCRIPT";
  return { ...draft, runtime: java ? "JAVA" : "PYTHON", script: java ? "shipyard-java-start.sh" : "shipyard-python-start.sh" };
});
const scriptedPreview = computed(() => builtinMode.value || (form.deployType === "BACKEND" && !!previewProfile.value.script));
const javaArtifactPattern = ".*\\.jar$";
const pythonArtifactPattern = ".*\\.(whl|tar|tar\\.gz|tgz)$";
const exactArtifactPrefix = "^\\Q";
const exactArtifactSuffix = "\\E$";
function boundArtifactName(rule: string) {
  return rule.startsWith(exactArtifactPrefix) && rule.endsWith(exactArtifactSuffix)
    ? rule.slice(exactArtifactPrefix.length, -exactArtifactSuffix.length)
    : "";
}
function selectLaunchMode() {
  dockerLaunchBusy.value = false;
  dockerImageImported.value = false;
  dockerUploadOpen.value = false;
  projectErrors.deployType = "";
  projectErrors.artifactName = "";
  form.artifactName = "";
  form.command = "";
  form.workingDirectory = "";
  form.commandExecutor = dockerMode.value ? "DIRECT" : "AUTO";
  if (!editing.value || builtinMode.value || dockerMode.value) {
    form.filePattern = form.deployType === "JAVA_SCRIPT" ? javaArtifactPattern
      : form.deployType === "PYTHON_SCRIPT" ? pythonArtifactPattern
        : form.deployType === "FRONTEND" ? ".*\\.zip$" : ".*";
  }
  if (builtinMode.value) void loadCreationRoots();
}
async function loadCreationRoots() {
  try {
    const roots = await api<{ javaRoot: string; pythonRoot: string }>("/project-settings");
    if (roots && typeof roots.javaRoot === "string") commandRoots.value = roots;
  } catch (error) {
    if (builtinMode.value && showEditor.value) notify(errorText(error), true);
  }
}
const runtimeActionLabels: Record<RuntimeAction, string> = { start: "启动", stop: "停止", restart: "重启" };
const cardActions = reactive<Record<number, string>>({});
const activeDeployments = computed(() => new Set(
  deploymentQueue.tasks.filter((task) => !task.completed).map((task) => task.configId),
));
const artifactPicker = ref<Config>();
const launchChoices = ref<Artifact[]>([]);
const launchFileId = ref<number>();
const launchLoading = ref(false);
const launchError = ref("");
let launchQuery = 0;

async function showLaunchChoices(config: Config) {
  const query = ++launchQuery;
  artifactPicker.value = config;
  launchChoices.value = [];
  launchFileId.value = undefined;
  launchError.value = "";
  launchLoading.value = true;
  try {
    const choices = await api<Artifact[]>(`/configs/${config.id}/runtime/artifacts`, {}, "runtime");
    if (query !== launchQuery) return;
    launchChoices.value = choices;
    const current = cardRuntimes[config.id]?.artifactFileId;
    launchFileId.value = choices.find((artifact) => artifact.id === current)?.id
      ?? (choices.length === 1 ? choices[0]?.id : undefined);
  } catch (e) {
    if (query === launchQuery) launchError.value = errorText(e);
  } finally {
    if (query === launchQuery) launchLoading.value = false;
  }
}

function closeLaunchChoices() {
  launchQuery++;
  artifactPicker.value = undefined;
}

async function launchChosenArtifact() {
  const config = artifactPicker.value;
  const fileId = launchFileId.value;
  if (!config || fileId == null || activeDeployments.value.has(config.id)) return;
  closeLaunchChoices();
  await controlService(config, "start", true, fileId);
}

function startService(config: Config) {
  if (config.deployType !== "DOCKER_COMMAND" && cardRuntimes[config.id]?.canSelectArtifact) {
    void showLaunchChoices(config);
  } else {
    void controlService(config, "start");
  }
}

async function controlService(config: Config, action: RuntimeAction, confirmed = false, fileId?: number) {
  if (cardActions[config.id]) return;
  const label = runtimeActionLabels[action];
  const artifact = action !== "stop" ? cardRuntimes[config.id]?.artifactName : undefined;
  const dockerUpdate = config.deployType === "DOCKER_COMMAND" && action === "restart";
  cardActions[config.id] = action;
  try {
    if (
      !confirmed && !(await confirmAction(
        `${label}服务`,
        dockerUpdate ? `使用当前镜像与配置重启「${config.name}」？镜像或参数变化时会重建容器。`
          : artifact ? `使用资源包 ${artifact} ${label}「${config.name}」？` : `确认${label}「${config.name}」？`,
        "确认",
        action !== "start",
      ))
    )
      return;
    const endpoint = `/configs/${config.id}/runtime/${action}` + (fileId == null ? "" : `?fileId=${fileId}`);
    const result = await api<QueueTask | (Runtime & { launchTask?: QueueTask }) | null>(endpoint, json("POST"), "runtime");
    const task = result && ("taskId" in result ? result : "launchTask" in result ? result.launchTask : undefined);
    if (task) {
      announceDeployment(task);
      return;
    }
    await readRuntime(config.id);
    notify(`服务${label}操作已完成`);
  } catch (e) {
    notify(errorText(e), true);
    await readRuntime(config.id).catch(() => undefined);
  } finally {
    delete cardActions[config.id];
  }
}
async function openWorkspace(config: Config) {
  try {
    const target = await api<string>(`/configs/${config.id}/workspace`);
    await router.push({ path: "/system/files", query: { path: target } });
  } catch (e) {
    notify(errorText(e), true);
  }
}
async function saveHealthCheck() {
  const config = runtimeProject.value;
  if (!config) return;
  healthBusy.value = true;
  try {
    await api(
      `/configs/${config.id}/runtime/health`,
      json("PUT", {
        healthUrl: healthUrl.value.trim(),
        logPath: logPath.value.trim(),
      }),
      "runtime",
    );
    healthDraft.reset();
    notify("检测与日志配置已保存，不会重启或重新关联实例");
    if (alive && runtimeProject.value?.id === config.id) await inspect();
  } catch (e) {
    notify(errorText(e), true);
  } finally {
    healthBusy.value = false;
  }
}
const cardRuntimes = reactive<Record<number, Runtime>>({});
const cardRuntimeErrors = reactive<Record<number, string>>({});
const runtimeVersions = new Map<number, number>();
const runtimeAbort = new AbortController();
let refreshingRuntimes = false;
let runtimeTimer: ReturnType<typeof setInterval> | undefined;

async function readRuntime(id: number) {
  const version = (runtimeVersions.get(id) ?? 0) + 1;
  runtimeVersions.set(id, version);
  try {
    const value = await api<Runtime>(
      `/configs/${id}/runtime`,
      {
        signal: AbortSignal.any([
          runtimeAbort.signal,
          AbortSignal.timeout(15000),
        ]),
      },
      "runtime",
    );
    if (alive && runtimeVersions.get(id) === version) {
      cardRuntimes[id] = value;
      delete cardRuntimeErrors[id];
    }
    return value;
  } catch (e) {
    if (alive && runtimeVersions.get(id) === version) {
      cardRuntimeErrors[id] = errorText(e);
    }
    throw e;
  }
}
async function refreshRuntimes() {
  if (!alive || refreshingRuntimes || document.visibilityState === "hidden")
    return;
  refreshingRuntimes = true;
  try {
    // The server verifies native instance identity; avoid flooding its serialized probes.
    for (const config of configs.value) {
      if (!alive) break;
      if (!monitorsRuntime(config)) continue;
      try {
        await readRuntime(config.id);
      } catch {
        /* Each card shows its own retryable error. */
      }
    }
  } finally {
    refreshingRuntimes = false;
  }
}
function runtimeSummary(id: number) {
  if (cardRuntimeErrors[id])
    return {
      label: "读取失败",
      tone: "bad",
      detail: cardRuntimeErrors[id] + "；点击重试",
    };
  const value = cardRuntimes[id];
  if (!value)
    return {
      label: "读取中…",
      tone: "pending",
      detail: "正在读取实际运行实例",
    };
  const states: Record<string, string> = {
    RUNNING: "运行中",
    STOPPED: "已停止",
    UNBOUND: "未关联实例",
    DISABLED: "待重新关联",
    IDENTITY_MISMATCH: "实例已变更",
    UNKNOWN: "状态未知",
    PAUSED: "已暂停",
    RESTARTING: "重启中",
    CREATED: "未启动",
    EXITED: "已停止",
    DEAD: "实例异常",
  };
  return {
    label: states[value.state] ?? "状态未知",
    tone:
      value.state === "IDENTITY_MISMATCH" || value.state === "DEAD"
        ? "bad"
        : value.state === "RUNNING"
          ? "good"
          : "neutral",
    detail: value.message || "点击查看运行详情",
  };
}
function businessSummary(id: number) {
  if (cardRuntimeErrors[id])
    return {
      label: "业务状态未知",
      tone: "neutral",
      detail: "状态读取失败，不能确认业务是否可用；点击重新读取",
    };
  const value = cardRuntimes[id];
  if (!value)
    return {
      label: "业务检测中…",
      tone: "neutral",
      detail: "正在读取业务健康状态",
    };
  if (["STOPPED", "EXITED", "CREATED", "DEAD"].includes(value.state))
    return {
      label: "业务未运行",
      tone: "bad",
      detail: "运行实例未启动，业务不可用；点击查看运行详情",
    };
  if (value.state !== "RUNNING")
    return {
      label: "业务状态未知",
      tone: "neutral",
      detail: value.message || "尚未确认运行实例状态，不能判断业务健康",
    };
  const source = value.healthUrl ? "配置的 HTTP 健康检查" : "容器 HEALTHCHECK";
  if (value.health === "HEALTHY")
    return {
      label: "业务正常",
      tone: "good",
      detail: `${source}通过；不代表全部业务功能已验证`,
    };
  if (value.health === "UNHEALTHY")
    return {
      label: "业务异常",
      tone: "bad",
      detail: `${source}未通过；实例仍在运行，点击查看详情`,
    };
  if (value.health === "STARTING")
    return {
      label: "业务就绪中",
      tone: "pending",
      detail: "健康探针尚在启动检测阶段，业务可用性待确认",
    };
  return {
    label: value.healthUrl ? "业务状态未知" : "业务未检测",
    tone: "neutral",
    detail: value.healthUrl
      ? "暂未取得有效的健康检测结果"
      : "未取得健康探针结果；点击在服务配置中设置健康检查 URL",
  };
}
function refreshVisibleRuntimes() {
  if (document.visibilityState !== "hidden") void refreshRuntimes();
}
const binding = reactive({
  type: "PROCESS",
  runtimeId: "",
  startCommand: "",
  healthUrl: "",
});
const bindingDraft = useFormDraft(() => [binding.type, binding.runtimeId, binding.startCommand]);
const runtimeDirty = () => !!runtimeProject.value && auth.fullCapabilities &&
  (healthDraft.dirty.value || bindingDraft.dirty.value || !!dockerRunForm.value?.dirty);
const settingsDirty = () => showEditor.value &&
  (runtimeDirty() || ((!editing.value || auth.fullCapabilities) && (settingsDraft.dirty.value || launchDraft.dirty.value)));
trackUnsavedChanges(() => settingsDirty() || (!!parameterProject.value && parameterDraft.dirty.value));
let releaseStateRevision = 0;
async function refreshReleaseStates() {
  const revision = ++releaseStateRevision;
  try {
    const states = await api<ProjectReleaseState[]>("/projects/release-state");
    if (alive && revision === releaseStateRevision && Array.isArray(states))
      releaseStates.value = Object.fromEntries(states.map((state) => [state.configId, state]));
  } catch {
    // A failed status refresh leaves the last confirmed baseline visible.
  }
}
async function load() {
  void refreshReleaseStates();
  void loadDeploymentProjects();
  if (loading.value) return;
  loading.value = true;
  try {
    const [c, a] = await Promise.all([
      api<Config[]>("/configs"),
      api<Artifact[]>("/files"),
    ]);
    if (!alive) return;
    configs.value = c;
    artifacts.value = a;
    error.value = "";
    void refreshRuntimes();
  } catch (e) {
    error.value = errorText(e);
  } finally {
    loading.value = false;
  }
}
async function loadDeploymentProjects() {
  if (projectLoading.value) return;
  projectLoading.value = true;
  try {
    const projects = await api<DeploymentProject[]>("/deployment-projects");
    if (alive) deploymentProjects.value = projects;
    projectLoadError.value = "";
  } catch (e) {
    projectLoadError.value = errorText(e);
  } finally {
    projectLoading.value = false;
  }
}
const projectErrors = reactive({ deployPath: "", deployType: "", artifactName: "" });
const artifactNameInput = ref<HTMLInputElement>();
const deployPathInput = ref<HTMLInputElement>();
const deployTypeInput = ref<HTMLSelectElement>();
function clearProjectErrors() {
  projectErrors.deployPath = "";
  projectErrors.deployType = "";
  projectErrors.artifactName = "";
}
function edit(config?: Config, uploadImage = false) {
  dockerUploadOpen.value = uploadImage;
  dockerLaunchBusy.value = false;
  dockerImageImported.value = false;
  clearProjectErrors();
  editing.value = config?.id ?? null;
  commandProfile.value = config ? undefined : emptyProfile();
  launchDraft.reset();
  commandError.value = "";
  closeEnvImport();
  showCommandPreview.value = false;
  if (config) void loadCommandProfile(config.id);
  else { ++commandRequest; commandLoading.value = false; void loadCreationRoots(); }
  Object.assign(
    form,
    config ?? {
      code: "",
      name: "",
      deployType: "JAVA_SCRIPT",
      deployPath: "",
      filePattern: ".*\\.jar$",
      command: "",
      commandExecutor: "AUTO",
      workingDirectory: "",
    },
    {
      preserve: config?.frontendPreservePaths?.join("\n") ?? "",
      artifactName: boundArtifactName(config?.filePattern ?? ""),
    },
  );
  settingsDraft.reset();
  showEditor.value = true;
  settingsTab.value = "general";
  runtimeProject.value = undefined;
}
const settingsTab = ref<"general" | "runtime">("general");
async function closeSettings() {
  if (saving.value || dockerLaunchBusy.value || envImporting.value || healthBusy.value || dockerRunForm.value?.running ||
      !(await confirmDiscardChanges(settingsDirty()))) return;
  showEditor.value = false;
  runtimeProject.value = undefined;
  runtime.value = undefined;
}
const imageUpdateAction = computed<"restart" | "start" | undefined>(() => {
  if (!dockerMode.value || !editing.value || !dockerImageImported.value || cardActions[editing.value]) return;
  const current = cardRuntimes[editing.value];
  if (current?.canRestart && current.canStop) return "restart";
  if (current?.canStart) return "start";
});
async function save(updateAction?: "restart" | "start") {
  if ((editing.value && !auth.fullCapabilities) || commandLoading.value || commandError.value || dockerLaunchBusy.value || envImporting.value || saving.value) return;
  clearProjectErrors();
  saving.value = true;
  try {
    const { preserve, artifactName, ...data } = form;
    if (builtinMode.value) {
      const name = artifactName.trim();
      const allowedPattern = form.deployType === "JAVA_SCRIPT" ? javaArtifactPattern : pythonArtifactPattern;
      if (name && (/[\\/<>:"|?*\u0000-\u001f]/.test(name) || !new RegExp(allowedPattern).test(name))) {
        projectErrors.artifactName = form.deployType === "JAVA_SCRIPT"
          ? "请输入完整的 .jar 文件名，不要包含目录。"
          : "请输入完整的 .whl、.tar、.tar.gz 或 .tgz 文件名，不要包含目录。";
        artifactNameInput.value?.focus();
        return;
      }
      if (name) data.filePattern = exactArtifactPrefix + name + exactArtifactSuffix;
      else if (boundArtifactName(data.filePattern)) data.filePattern = allowedPattern;
    }
    if (dockerMode.value && !data.command) {
      notify("请配置有效的 Docker 镜像与启动参数", true);
      return;
    }
    if (updateAction && !(await confirmAction(
      updateAction === "restart" ? "保存并更新镜像" : "保存并启动服务",
      updateAction === "restart" ? "使用已上传的镜像重建容器并启动服务？" : "使用已上传的镜像创建容器并启动服务？",
      "确认", updateAction === "restart",
    ))) return;
    const saved = await api<Config>(
      editing.value ? `/configs/${editing.value}` : "/configs",
      json(editing.value ? "PUT" : "POST", {
        ...data,
        commandExecutor: dockerMode.value ? "DIRECT" : data.commandExecutor,
        ...(form.deployType !== "FRONTEND" && launchDraft.dirty.value ? { profile: commandProfile.value } : {}),
        frontendPreservePaths: preserve
          .split("\n")
          .map((s) => s.trim())
          .filter(Boolean),
      }),
    );
    settingsDraft.reset();
    launchDraft.reset();
    if (!runtimeDirty()) showEditor.value = false;
    notify("服务配置已保存");
    if (updateAction && saved?.id) await controlService(saved, updateAction, true);
    await load();
  } catch (e) {
    const message = errorText(e);
    let invalidControl: HTMLInputElement | HTMLSelectElement | undefined;
    if (message.startsWith("服务部署目标须")) {
      projectErrors.deployPath = message;
      invalidControl = deployPathInput.value;
    } else if (message === "请将服务发布机制切换为资源包 + 启动脚本") {
      projectErrors.deployType = message;
      invalidControl = deployTypeInput.value;
    }
    notify(message, true);
    if (invalidControl) {
      settingsTab.value = "general";
      await nextTick();
      invalidControl.focus();
      invalidControl.scrollIntoView?.({ block: "center", behavior: "smooth" });
    }
  } finally {
    saving.value = false;
  }
}
async function remove(config: Config) {
  if (
    !(await confirmAction(
      "删除服务",
      `确认删除「${config.name}」的配置？此操作无法撤销。`,
      "删除服务",
    ))
  )
    return;
  try {
    await api(`/configs/${config.id}`, json("DELETE"));
    notify("服务已删除");
    void load();
  } catch (e) {
    notify(errorText(e), true);
  }
}
function seeResources(config: Config) {
  selected.value = config.id;
  search.value = "";
  void router.push({ path: "/projects", query: { tab: "resources" } });
}
const uploadPending = ref<{ file: File; configId: string }>();
const uploadBranch = ref("");
function uploadFile(event: Event) {
  const input = event.target as HTMLInputElement;
  const file = input.files?.[0];
  if (!file) return;
  uploadPending.value = { file, configId: uploadProject.value };
  uploadBranch.value = "";
  input.value = "";
}
async function submitUpload() {
  const pending = uploadPending.value;
  if (!pending || saving.value) return;
  const form = new FormData();
  form.append("file", pending.file);
  if (pending.configId) form.append("configId", pending.configId);
  if (uploadBranch.value.trim()) form.append("gitBranch", uploadBranch.value.trim());
  saving.value = true;
  try {
    await api<Artifact>("/files", {
      method: "POST",
      body: form,
      signal: AbortSignal.timeout(600000),
    });
    uploadPending.value = undefined;
    notify("部署资源上传成功");
    await load();
  } catch (e) {
    notify(errorText(e), true);
  } finally {
    saving.value = false;
  }
}
async function deploy(file: Artifact) {
  const config = configs.value.find((c) => c.id === file.configId);
  if (!config) {
    notify("该资源未关联服务，请重新上传并选择服务", true);
    return;
  }
  if (
    !(await confirmAction(
      "确认发布",
      `将 ${file.name} 发布到「${config.name}」，目标 ${config.deployPath}。发布会修改服务器文件并执行服务命令。`,
      "开始发布",
    ))
  )
    return;
  saving.value = true;
  try {
    const task = await deployArtifact(config, file.id);
    announceDeployment(task);
  } catch (e) {
    notify(errorText(e), true);
  } finally {
    saving.value = false;
  }
}
async function deleteArtifact(file: Artifact) {
  if (
    !(await confirmAction(
      "删除部署资源",
      `删除 ${file.name}，不会停止当前应用，但无法再用此资源发布。`,
      "删除资源",
    ))
  )
    return;
  try {
    await api(`/files/${file.id}`, json("DELETE"));
    notify("资源已删除");
    void load();
  } catch (e) {
    notify(errorText(e), true);
  }
}
async function inspect(config?: Config) {
  if (config) {
    if (showEditor.value && runtimeProject.value?.id === config.id) {
      settingsTab.value = "runtime";
      return;
    }
    if (!showEditor.value || editing.value !== config.id) {
      if (auth.fullCapabilities) edit(config);
      else {
        editing.value = config.id;
        showEditor.value = true;
      }
    }
    settingsTab.value = "runtime";
    runtimeProject.value = config;
    runtime.value = undefined;
    healthUrl.value = "";
    logPath.value = "";
    Object.assign(binding, {
      type: "PROCESS",
      runtimeId: "",
      startCommand: "",
      healthUrl: "",
    });
    healthDraft.reset();
    bindingDraft.reset();
  }
  if (!runtimeProject.value) return;
  const id = runtimeProject.value.id;
  runtimeBusy.value = true;
  runtimeError.value = "";
  try {
    const value = await readRuntime(id);
    if (!alive || runtimeProject.value?.id !== id) return;
    runtime.value = value;
    if (!healthDraft.dirty.value) {
      healthUrl.value = value.healthUrl || "";
      logPath.value = value.logPath || "";
      healthDraft.reset();
    }
    if (!bindingDraft.dirty.value) {
      Object.assign(binding, {
        type: value.type || "PROCESS",
        runtimeId: value.runtimeReference || value.runtimeId || "",
        startCommand: value.startCommand || "",
        healthUrl: value.healthUrl || "",
      });
      bindingDraft.reset();
    }
  } catch (e) {
    if (alive && runtimeProject.value?.id === id)
      runtimeError.value = errorText(e);
  } finally {
    if (alive && runtimeProject.value?.id === id) runtimeBusy.value = false;
  }
}
async function runtimeAction(action: "bind" | "start" | "stop" | "unbind") {
  if (!runtimeProject.value) return;
  if (
    !(await confirmAction(
      "确认运行操作",
      `${action === "stop" ? "停止" : action === "start" ? "启动" : action === "unbind" ? "解除关联" : "保存实例关联"}「${runtimeProject.value.name}」？`,
      "确认",
      action === "stop" || action === "unbind",
    ))
  )
    return;
  runtimeBusy.value = true;
  try {
    const base = `/configs/${runtimeProject.value.id}/runtime`;
    await api(
      base + (action === "start" || action === "stop" ? "/" + action : ""),
      json(
        action === "bind" ? "PUT" : action === "unbind" ? "DELETE" : "POST",
        action === "bind"
          ? {
              type: binding.type,
              runtimeId: binding.runtimeId,
              startCommand: binding.startCommand,
            }
          : undefined,
      ),
      "runtime",
    );
    if (action === "bind") bindingDraft.reset();
    notify("操作已提交");
    await inspect();
  } catch (e) {
    notify(errorText(e), true);
  } finally {
    runtimeBusy.value = false;
  }
}
async function pasteServiceResource(event: ClipboardEvent) {
  const target = event.target instanceof Element ? event.target : null;
  if (
    event.defaultPrevented || delivery.value || deploymentQueue.open ||
    document.querySelector('[role="dialog"]') ||
    target?.closest('input, textarea, [contenteditable]:not([contenteditable="false"])')
  ) return;
  const data = event.clipboardData;
  if (!data || data.files.length > 1) return;
  const file = data.files[0] || projectText(data.getData("text/plain"));
  if (!file) return;
  event.preventDefault();
  if (/\.zip$/i.test(file.name) && file.size >= 30 && await isEnvironmentZip(file).catch(() => false)) {
    if (!delivery.value && !(await router.push("/settings"))) environmentPaste.value = { file, kind: "zip" };
    return;
  }
  if (!delivery.value && !document.querySelector('[role="dialog"]')) delivery.value = { mode: "import", initialFile: file };
}
onMounted(() => {
  void load();
  document.addEventListener("paste", pasteServiceResource);
  window.addEventListener("shipyard:deployment-updated", load);
  runtimeTimer = setInterval(() => void refreshRuntimes(), 30_000);
  document.addEventListener("visibilitychange", refreshVisibleRuntimes);
});
onBeforeUnmount(() => {
  alive = false;
  runtimeAbort.abort();
  if (runtimeTimer !== undefined) clearInterval(runtimeTimer);
  document.removeEventListener("visibilitychange", refreshVisibleRuntimes);
  document.removeEventListener("paste", pasteServiceResource);
  window.removeEventListener("shipyard:deployment-updated", load);
});
</script>
<template>
  <StatusNotice v-if="error" variant="error"
    >{{ error
    }}<template #actions
      ><button class="text-button" @click="load">重试</button></template
    ></StatusNotice
  >
  <div class="projects-toolbar">
    <div class="page-tabs projects-tabs">
      <button
        :class="{ active: tab === 'projects' }"
        @click="router.push('/projects?tab=projects')"
      >
        <Boxes :size="17" />项目 <span>{{ deploymentProjects.length }}</span>
      </button>
      <button
        :class="{ active: tab === 'apps' }"
        @click="router.push('/projects')"
      >
        <Square :size="17" />服务 <span>{{ configs.length }}</span></button
      ><button
        :class="{ active: tab === 'resources' }"
        @click="router.push('/projects?tab=resources')"
      >
        <Package :size="17" />部署资源 <span>{{ artifacts.length }}</span>
      </button>
    </div>
    <div class="actions projects-toolbar-actions">
      <button class="button" @click="load" :disabled="loading || projectLoading">
        <RefreshCw :size="15" aria-hidden="true" />刷新
      </button>
      <button v-if="tab === 'projects'" class="button primary" :disabled="loading || projectLoading || Boolean(projectLoadError || error)" @click="projectEditor?.open()">
        <Plus :size="16" aria-hidden="true" />创建项目
      </button>
      <button v-if="tab === 'apps'" class="button" @click="edit()">
        <Plus :size="16" aria-hidden="true" />创建服务
      </button>
      <button v-if="tab !== 'projects'" class="button primary" @click="delivery = { mode: 'import' }">
        <Upload :size="15" aria-hidden="true" />发布
      </button>
    </div>
  </div>
  <section class="panel">
    <div class="table-toolbar">
      <div class="projects-filters">
        <div class="search-box">
          <Search :size="17" aria-hidden="true" /><input
            v-model="search"
            :placeholder="
              tab === 'projects' ? '搜索项目名称或编码' : tab === 'apps' ? '搜索服务名称或编码' : '搜索资源文件名'
            "
            aria-label="搜索项目、服务或资源"
          />
        </div>
        <label v-if="tab === 'apps'" class="projects-pinned-filter">
          <input
            type="checkbox"
            :checked="preferences.onlyPinned"
            @change="setOnlyPinned(($event.target as HTMLInputElement).checked)"
          />
          <Pin :size="14" aria-hidden="true" />只看置顶
        </label>
      </div>
      <div class="actions" v-if="tab === 'resources'">
        <select v-model="selected" aria-label="筛选所属服务">
          <option :value="null">全部服务</option>
          <option v-for="c in configs" :key="c.id" :value="c.id">
            {{ c.name }}
          </option></select
        ><select v-model="uploadProject" aria-label="上传资源关联服务">
          <option value="">上传时自动匹配</option>
          <option v-for="c in configs" :key="c.id" :value="String(c.id)">
            {{ c.name }}
          </option></select
        ><input ref="upload" type="file" hidden @change="uploadFile" /><button
          class="button primary"
          :disabled="saving"
          @click="upload?.click()"
        >
          <Upload :size="16" />上传资源
        </button>
      </div>
    </div>
    <DeploymentProjects v-if="tab === 'projects'" ref="projectEditor" :projects="deploymentProjects" :services="configs"
      :search="search" :loading="projectLoading || loading" :error="projectLoadError || error"
      :read-only="!auth.fullCapabilities"
      @retry="load" @saved="load" @open-service="auth.fullCapabilities ? edit($event) : parameters($event)" />
    <div v-else-if="loading && !configs.length" class="loading-panel">
      正在加载服务…
    </div>
    <div class="project-grid" v-else-if="tab === 'apps' && filtered.length">
      <article class="project-card" v-for="c in filtered" :key="c.id">
        <button
          v-if="monitorsRuntime(c)"
          class="project-business project-monitor"
          :class="businessSummary(c.id).tone"
          :title="businessSummary(c.id).detail"
          :aria-label="
            c.name + '：' + businessSummary(c.id).label + '，查看运行详情'
          "
          @click="inspect(c)"
        >
          <span class="runtime-dot" aria-hidden="true"></span>
          {{ businessSummary(c.id).label }}
        </button>
        <header>
          <span class="app-icon project-icon" aria-hidden="true">
            <Boxes :size="28" :stroke-width="1.6" />
          </span>
          <div class="project-summary">
            <div class="project-title-row">
              <h2 :title="c.name">{{ c.name }}</h2>
              <span class="project-kind">{{
                deployModeLabels[c.deployType]
              }}</span>
            </div>
            <div class="project-code-row">
              <code class="project-code" :title="c.code">{{ c.code }}</code>
              <button v-if="serviceProjects.has(c.id)" class="text-button" @click="router.push('/projects?tab=projects')">
                {{ serviceProjects.get(c.id)?.name }}
              </button>
              <button
                v-if="monitorsRuntime(c)"
                class="project-runtime"
                :class="runtimeSummary(c.id).tone"
                :title="runtimeSummary(c.id).detail"
                :aria-label="
                  c.name + '：' + runtimeSummary(c.id).label + '，查看运行详情'
                "
                @click="inspect(c)"
              >
                <span class="runtime-dot" aria-hidden="true"></span>
                {{ runtimeSummary(c.id).label }}
              </button>
              <div v-if="releaseStates[c.id]?.baselineVersion" class="project-release-state">
                <span class="project-baseline" :title="`版本基线 ${releaseStates[c.id]?.baselineVersion}`">
                  <span>基线</span> <code>{{ releaseStates[c.id]?.baselineVersion }}</code>
                </span>
                <span
                  v-if="releaseStates[c.id]?.independentUpdate"
                  class="project-independent-update"
                  title="此基线运行后，服务已成功更新独立代码包"
                >独立包更新</span>
              </div>
            </div>
            <div v-if="cardRuntimes[c.id]?.artifactName" class="project-runtime-artifact" :title="cardRuntimes[c.id]?.artifactName">
              <Package :size="13" aria-hidden="true" />
              <span>当前资源包</span>
              <code>{{ cardRuntimes[c.id]?.artifactName }}</code>
              <span v-if="cardRuntimes[c.id]?.artifactAvailable === false" class="danger-text">不可读取</span>
            </div>
          </div>
        </header>
        <div class="project-meta">
          <div
            class="project-shortcuts"
            role="group"
            :aria-label="c.name + '快捷操作'"
          >
            <button
              v-if="c.deployType !== 'DOCKER_COMMAND'"
              class="project-shortcut project-resources"
              :aria-label="
                '查看资源包：' +
                c.name +
                '，' +
                artifacts.filter((a) => a.configId === c.id).length +
                ' 个资源包'
              "
              :aria-describedby="'project-resources-tip-' + c.id"
              @click="seeResources(c)"
            >
              <Package :size="16" aria-hidden="true" />
              <span role="tooltip" :id="'project-resources-tip-' + c.id"
                >资源包 ·
                {{ artifacts.filter((a) => a.configId === c.id).length }}
                个</span
              >
            </button>
            <button
              v-if="monitorsRuntime(c)"
              class="project-shortcut project-logs"
              :aria-label="'查看日志：' + c.name"
              :aria-describedby="'project-logs-tip-' + c.id"
              @click="logProject = c"
            >
              <FileText :size="16" aria-hidden="true" /><span
                role="tooltip"
                :id="'project-logs-tip-' + c.id"
                >查看日志</span
              >
            </button>
            <button
              class="project-shortcut project-workspace"
              :aria-label="'打开工作目录：' + c.name"
              :aria-describedby="'project-workspace-tip-' + c.id"
              @click="openWorkspace(c)"
            >
              <FolderOpen :size="16" aria-hidden="true" /><span
                role="tooltip"
                :id="'project-workspace-tip-' + c.id"
                >工作目录</span
              >
            </button>
            <button
              class="project-shortcut project-export"
              :aria-label="'导出 JSON：' + c.name"
              :aria-describedby="'project-export-tip-' + c.id"
              @click="exportProject(c)"
            >
              <FileJson :size="16" aria-hidden="true" /><span
                role="tooltip"
                :id="'project-export-tip-' + c.id"
                >导出 JSON</span
              >
            </button>
            <button
              class="project-shortcut project-pin"
              :class="{ 'is-pinned': isPinned(c.id) }"
              :aria-pressed="isPinned(c.id)"
              :aria-label="
                (isPinned(c.id) ? '取消置顶：' : '置顶服务：') + c.name
              "
              :aria-describedby="'project-pin-tip-' + c.id"
              @click="togglePin(c)"
            >
              <Pin :size="16" aria-hidden="true" /><span
                role="tooltip"
                :id="'project-pin-tip-' + c.id"
                >{{ isPinned(c.id) ? "取消置顶" : "置顶服务" }}</span
              >
            </button>
          </div>
        </div>
        <footer>
          <template v-if="monitorsRuntime(c)">
            <button
              class="project-action project-action-run"
              :disabled="
                !(cardRuntimes[c.id]?.canSelectArtifact || cardRuntimes[c.id]?.canStart) ||
                !!cardRuntimeErrors[c.id] ||
                !!cardActions[c.id] ||
                activeDeployments.has(c.id)
              "
              @click="startService(c)"
            >
              <Play :size="14" aria-hidden="true" />{{ cardActions[c.id] === "start" ? "启动中…" : "启动" }}
            </button>
            <button
              v-if="cardRuntimes[c.id]?.canRestart || cardActions[c.id] === 'restart'"
              class="project-action"
              :disabled="!!cardRuntimeErrors[c.id] || !!cardActions[c.id] || activeDeployments.has(c.id)"
              @click="controlService(c, 'restart')"
            >
              <RefreshCw :size="14" aria-hidden="true" />{{ cardActions[c.id] === "restart" ? "重启中…" : "重启" }}
            </button>
            <button
              class="project-action"
              :disabled="
                !cardRuntimes[c.id]?.canStop ||
                !!cardRuntimeErrors[c.id] ||
                !!cardActions[c.id] ||
                activeDeployments.has(c.id)
              "
              @click="controlService(c, 'stop')"
            >
              <Square :size="13" aria-hidden="true" />{{
                cardActions[c.id] === "stop" ? "停止中…" : "停止"
              }}
            </button>
          </template>
          <button
            class="project-action"
            @click="delivery = { mode: 'scripts', project: c }"
          >
            SQL 仓库
          </button>
          <button v-if="c.deployType === 'DOCKER_COMMAND' && auth.fullCapabilities" class="project-action" @click="edit(c, true)">
            <Upload :size="13" aria-hidden="true" />更新镜像
          </button>
          <button class="project-action" @click="delivery = { mode: 'releases', project: c }">
            版本发版
          </button>
          <button v-if="auth.fullCapabilities" class="project-action" @click="edit(c)">服务配置</button>
          <button v-else class="project-action" :disabled="parameterBusy" @click="parameters(c)">服务参数</button>
          <button
            class="icon-button project-delete danger-text"
            :aria-label="'删除服务 ' + c.name"
            :title="'删除服务 ' + c.name"
            @click="remove(c)"
          >
            <Trash2 :size="16" />
          </button>
        </footer>
      </article>
    </div>
    <div class="table-wrap" v-else-if="tab === 'resources' && resources.length">
      <table>
        <thead>
          <tr>
            <th>资源名称</th>
            <th>所属服务</th>
            <th>打包来源</th>
            <th>大小</th>
            <th>上传时间</th>
            <th>状态</th>
            <th class="right">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="a in resources" :key="a.id">
            <td>
              <div class="name-cell">
                <Package :size="21" class="blue" /><strong>{{ a.name }}</strong>
              </div>
            </td>
            <td>
              {{
                configs.find((c) => c.id === a.configId)?.name ?? "未匹配服务"
              }}
            </td>
            <td class="artifact-source" :title="a.gitCommit || undefined">{{ artifactSource(a) }}</td>
            <td>{{ bytes(a.size) }}</td>
            <td>{{ a.uploadTimeText }}</td>
            <td>
              <span class="badge">{{ a.status }}</span>
            </td>
            <td>
              <div class="row-actions">
                <button
                  class="text-button"
                  :disabled="saving"
                  @click="deploy(a)"
                >
                  <Play :size="14" />发布
                </button>
                <a
                  class="icon-button"
                  :href="`/api/v2/files/${a.id}/download`"
                  :aria-label="'下载资源 ' + a.name"
                  title="下载资源"
                  :download="a.name"
                >
                  <Download :size="16" aria-hidden="true" />
                </a>
                <button
                  class="icon-button danger-text"
                  :aria-label="'删除资源 ' + a.name"
                  @click="deleteArtifact(a)"
                >
                  <Trash2 :size="16" />
                </button>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <div class="empty" v-else>
      <Package :size="38" /><strong>{{
        tab === "apps" && preferences.onlyPinned && configs.length
          ? search
            ? "没有匹配的置顶服务"
            : "还没有置顶服务"
          : search
            ? "没有找到匹配内容"
            : tab === "apps"
              ? "创建你的第一个服务"
              : "还没有部署资源"
      }}</strong>
      <p>
        {{
          tab === "apps"
            ? preferences.onlyPinned && configs.length
              ? "查看全部服务，点击资源包旁的图钉即可置顶。"
              : "创建服务后，上传制品即可发布。"
            : "上传 JAR、ZIP 等制品，并关联对应服务。"
        }}
      </p>
      <button
        v-if="tab === 'apps' && preferences.onlyPinned && configs.length"
        class="button primary"
        @click="setOnlyPinned(false)"
      >
        查看全部服务
      </button>
      <button v-else-if="tab === 'apps'" class="button primary" @click="edit()">
        <Plus :size="16" />创建服务</button
      ><button v-else-if="tab === 'resources'" class="button primary" @click="upload?.click()">
        <Upload :size="16" />上传资源
      </button>
    </div>
    <div v-if="tab !== 'projects'" class="table-footer">
      共 {{ tab === "apps" ? filtered.length : resources.length }} 项
    </div>
  </section>
  <Modal
    v-if="showEditor"
    :title="settingsTab === 'runtime' && !auth.fullCapabilities ? '运行详情' : editing ? '服务配置' : '创建服务'"
    wide
    @close="closeSettings"
    ><div
      v-if="auth.fullCapabilities && editing && monitorsRuntime(form)"
      class="page-tabs project-settings-tabs"
    >
      <button
        type="button"
        :class="{ active: settingsTab === 'general' }"
        @click="settingsTab = 'general'"
      >
        服务配置
      </button>
      <button
        type="button"
        :class="{ active: settingsTab === 'runtime' }"
        @click="inspect(configs.find((c) => c.id === editing))"
      >
        运行与检测
      </button>
    </div>
    <form
      v-if="!editing || auth.fullCapabilities"
      v-show="settingsTab === 'general'"
      id="project-form"
      :inert="saving"
      @submit.prevent="save()"
      class="form-grid"
    >
      <label
        >服务名称<input
          v-model="form.name"
          required
          maxlength="100"
          placeholder="例如：订单服务" /></label
      ><label
        >配置编码<input
          v-model="form.code"
          required
          maxlength="64"
          pattern="(?![0-9]+$)[A-Za-z0-9][A-Za-z0-9._\-]{0,63}"
          placeholder="例如：order-service" /></label
      ><label
        >发布机制<select
          ref="deployTypeInput"
          v-model="form.deployType"
          :aria-invalid="projectErrors.deployType ? true : undefined"
          :aria-describedby="projectErrors.deployType ? 'project-deploy-type-error' : undefined"
          @change="selectLaunchMode"
        >
          <option value="JAVA_SCRIPT">Java 启动</option>
          <option value="PYTHON_SCRIPT">Python 启动</option>
          <option value="DOCKER_COMMAND">Docker 镜像启动</option>
          <option value="FREE_SCRIPT">自由脚本启动</option>
          <option v-if="form.deployType === 'BACKEND'" value="BACKEND">资源包 + 启动脚本</option>
          <option v-if="form.deployType === 'FRONTEND'" value="FRONTEND">兼容静态目录发布</option>
        </select>
        <span v-if="projectErrors.deployType" id="project-deploy-type-error" class="project-field-error" role="alert">{{ projectErrors.deployType }}</span>
      </label>
      <label v-if="!builtinMode && !dockerMode">
        文件匹配规则<input v-model="form.filePattern" required placeholder=".*\.jar$" />
      </label>
      <template v-if="builtinMode">
        <label>统一启动脚本<input :value="form.deployType === 'JAVA_SCRIPT' ? 'shipyard-java-start.sh' : 'shipyard-python-start.sh'" readonly /></label>
        <label>资源上传目录<input :value="builtinRoot ? serverPath(builtinRoot, 'sources') : '请先在环境准备中设置工作目录'" readonly /></label>
        <label>服务运行目录<input :value="builtinRoot && form.code ? serverPath(builtinRoot, 'run', form.code) : '按服务编码自动生成'" readonly /></label>
        <label>
          绑定发布包名称
          <input
            ref="artifactNameInput"
            v-model="form.artifactName"
            maxlength="255"
            :aria-invalid="projectErrors.artifactName ? true : undefined"
            :aria-describedby="projectErrors.artifactName ? 'project-artifact-name-error' : undefined"
            @input="projectErrors.artifactName = ''"
          />
          <span v-if="projectErrors.artifactName" id="project-artifact-name-error" class="project-field-error" role="alert">{{ projectErrors.artifactName }}</span>
        </label>
      </template>
      <DockerLaunchSettings
        v-else-if="dockerMode" :key="editing ?? 'new'" v-model="form.command"
        :show-upload="dockerUploadOpen" :allow-upload="auth.fullCapabilities"
        @image-imported="dockerImageImported = $event" @busy="dockerLaunchBusy = $event"
      >
        <details v-if="commandProfile" class="docker-service-vars">
          <summary>服务变量<template v-if="commandProfile.parameters.length">（{{ commandProfile.parameters.length }}）</template></summary>
          <p class="help">可从服务器文件或粘贴的文本导入变量。容器配置中的同名环境变量优先。</p>
          <ParameterTable
            :parameters="commandProfile.parameters" :importing="envImporting"
            @add="addParameter" @nacos="addNacos"
            @remove="commandProfile.parameters.splice($event, 1)" @import-env="openEnvImport"
          />
          <p v-if="envImportError && envImportMode !== 'text'" class="project-field-error" role="alert">{{ envImportError }}</p>
        </details>
      </DockerLaunchSettings>
      <template v-else>
        <label class="full">
          部署路径<input
            ref="deployPathInput"
            v-model="form.deployPath"
            :aria-invalid="projectErrors.deployPath ? true : undefined"
            :aria-describedby="projectErrors.deployPath ? 'project-deploy-path-error' : undefined"
            @input="projectErrors.deployPath = ''"
            required
            placeholder="服务器绝对路径，例如 /srv/apps/order" />
          <span v-if="projectErrors.deployPath" id="project-deploy-path-error" class="project-field-error" role="alert">{{ projectErrors.deployPath }}</span>
        </label>
        <label>命令执行器<select v-model="form.commandExecutor">
          <option v-for="e in ['AUTO', 'BASH', 'POWERSHELL', 'CMD', 'DIRECT']" :key="e">{{ e }}</option>
        </select></label>
        <label>命令工作目录<input v-model="form.workingDirectory" :placeholder="form.deployType === 'FREE_SCRIPT' ? '留空使用部署路径' : '可选'" /></label>
        <label v-if="!scriptedPreview" class="full">发布命令<textarea
          :required="form.deployType !== 'FRONTEND'" v-model="form.command" rows="4"
          placeholder="资源包上传后执行的服务器命令" /></label>
      </template>
      <p v-if="form.deployType === 'FREE_SCRIPT'" class="help full">平台上传资源并执行命令。请自行维护脚本、运行状态、停止和重启。</p>
      <label v-if="form.deployType === 'FRONTEND'" class="full"
        >前端保留路径<textarea
          v-model="form.preserve"
          rows="3"
          placeholder="每行一个相对路径，例如 config.js"
        ></textarea>
      </label>
      <section v-if="(!dockerMode && form.deployType !== 'FRONTEND') || commandLoading || commandError" class="full service-parameters">
        <p v-if="commandLoading" class="help" role="status">正在加载启动参数…</p>
        <div v-else-if="commandError" class="service-parameter-actions">
          <p class="project-field-error" role="alert">{{ commandError }}</p>
          <button type="button" class="button" @click="editing && loadCommandProfile(editing)">重试</button>
        </div>
        <template v-else-if="commandProfile">
          <div v-if="form.deployType === 'BACKEND'" class="parameter-runtime-grid">
            <label>运行环境<select v-model="commandProfile.runtime" @change="runtimeDefaults">
              <option value="CUSTOM">自定义脚本 / 现有命令</option>
              <option value="JAVA">Java</option>
              <option value="PYTHON">Python 容器</option>
            </select></label>
            <label v-if="commandProfile.runtime !== 'CUSTOM'">启动脚本<select v-model="commandProfile.script">
              <option value="">使用发布命令</option>
              <option v-if="commandProfile.runtime === 'JAVA'" value="shipyard-java-start.sh">shipyard-java-start.sh</option>
              <option v-else value="shipyard-python-start.sh">shipyard-python-start.sh</option>
            </select></label>
          </div>
          <p class="help" v-if="!editing">启动参数可选，可创建后再补充。手动填写或导入后，随服务一起保存。</p>
          <p class="help" v-else>参数将在下次发布或启动时生效。</p>
          <ParameterTable
            :parameters="commandProfile.parameters"
            :importing="envImporting"
            @add="addParameter"
            @nacos="addNacos"
            @remove="commandProfile.parameters.splice($event, 1)"
            @import-env="openEnvImport"
          />
          <p v-if="envImportError && envImportMode !== 'text'" class="project-field-error" role="alert">{{ envImportError }}</p>
        </template>
      </section>
    </form>
    <section
      v-if="runtimeProject"
      v-show="settingsTab === 'runtime'"
      class="project-runtime-settings"
    >
      <StatusNotice v-if="runtimeError" variant="error">{{
        runtimeError
      }}</StatusNotice>
      <p v-if="runtimeBusy && !runtime" class="help" role="status">
        正在读取运行状态…
      </p>
      <button
        v-if="runtimeError"
        class="button"
        :disabled="runtimeBusy"
        @click="inspect()"
      >
        <RefreshCw :size="15" />重新读取
      </button>
      <div v-if="runtime" class="runtime-status">
        <span class="badge" :class="businessSummary(runtimeProject.id).tone">{{
          businessSummary(runtimeProject.id).label
        }}</span>
        <span
          class="badge"
          :class="runtime.state === 'RUNNING' ? 'good' : ''"
          >{{ runtimeSummary(runtimeProject.id).label }}</span
        >
        <p>{{ runtime.message }}</p>
      </div>
      <dl v-if="runtime?.bound" class="runtime-identity-summary">
        <div>
          <dt>{{ runtime.type === "CONTAINER" ? "跟踪容器" : "当前进程" }}</dt>
          <dd>{{ runtime.runtimeReference || runtime.runtimeId }}</dd>
        </div>
        <div v-if="runtime.type === 'CONTAINER'">
          <dt>当前容器 ID</dt>
          <dd :title="runtime.runtimeId">{{ runtime.runtimeId }}</dd>
        </div>
      </dl>
      <DockerRunForm v-if="auth.fullCapabilities && form.deployType === 'BACKEND'" ref="dockerRunForm" :key="runtimeProject.id" :config-id="runtimeProject.id"
        :disabled="runtimeBusy || healthBusy || !runtime || activeDeployments.has(runtimeProject.id)"
        :linked="Boolean(runtime?.bound)" @changed="inspect()" />
      <form
        v-if="auth.fullCapabilities"
        class="form-stack runtime-health-form"
        @submit.prevent="saveHealthCheck"
      >
        <label
          >健康检查 URL
          <input
            v-model="healthUrl"
            type="url"
            maxlength="2048"
            placeholder="例如 http://127.0.0.1:18120/ready"
            :disabled="runtimeBusy || healthBusy"
          />
          <span class="help"
            >由发布服务器访问，仅支持本机 HTTP(S) 地址。留空使用 Docker
            HEALTHCHECK；没有探针则显示业务未检测。</span
          >
        </label>
        <label
          >运行日志文件<input
            v-model="logPath"
            maxlength="2048"
            placeholder="服务器绝对路径，例如 /ktwork/java/logs/order-service.log"
            :disabled="runtimeBusy || healthBusy"
        /></label>
        <p class="help">
          绑定后优先查看该文件；留空时容器服务自动读取容器日志。文件暂未生成也可先保存。
        </p>
        <div class="actions">
          <button
            class="button primary"
            :disabled="runtimeBusy || healthBusy || !runtime"
          >
            {{ healthBusy ? "保存中…" : "保存检测与日志" }}</button
          ><span class="help">无需填写容器 ID，不会重启应用</span>
        </div>
      </form>
      <details v-if="auth.fullCapabilities" class="runtime-advanced">
        <summary>高级：手动关联运行目标</summary>
        <p class="help">
          发布时自动关联运行实例。容器使用稳定名称跟踪，重新发布重建后自动解析当前
          ID；同名实例只有通过当前服务的受管标签校验后才允许自动接管。自定义系统进程由启动脚本输出
          PID 自动更新。
        </p>
        <form class="form-grid" @submit.prevent="runtimeAction('bind')">
          <label
            >实例类型<select v-model="binding.type" :disabled="runtimeBusy || healthBusy">
              <option value="PROCESS">系统进程</option>
              <option value="CONTAINER">Docker 容器</option>
            </select></label
          ><label
            >{{
              binding.type === "CONTAINER"
                ? "容器名称"
                : "进程 PID（仅手动关联时填写）"
            }}<input
              v-model="binding.runtimeId"
              :disabled="runtimeBusy || healthBusy"
              required
              :placeholder="
                binding.type === 'CONTAINER'
                  ? '例如 pywork-omni-knowledge'
                  : '由脚本自动回传，无需日常维护'
              " /></label
          ><label class="full"
            >独立启动命令<textarea
              v-model="binding.startCommand"
              :disabled="runtimeBusy || healthBusy"
              rows="3"
              placeholder="可选；与部署命令分离"
            ></textarea>
          </label>
          <div class="full actions">
            <button class="button" :disabled="runtimeBusy || healthBusy">
              保存运行关联
            </button>
            <button
              type="button"
              class="button danger-outline"
              :disabled="!runtime?.bound || runtimeBusy"
              @click="runtimeAction('unbind')"
            >
              解除关联
            </button>
          </div>
        </form>
      </details>
    </section>
    <template #footer
      ><button
        v-if="settingsTab === 'general' && form.deployType !== 'FRONTEND' && (scriptedPreview || form.command)"
        type="button" class="button" :disabled="saving || commandLoading || !!commandError"
        @click="showCommandPreview = true"
      ><Terminal :size="15" />预览启动指令</button>
      <button class="button" @click="closeSettings">关闭</button>
      <button
        v-if="settingsTab === 'general'"
        form="project-form"
        type="submit"
        class="button"
        :class="{ primary: !imageUpdateAction }"
        :disabled="saving || dockerLaunchBusy || envImporting || commandLoading || !!commandError"
      >
        {{ saving ? "保存中…" : editing ? "保存服务" : "创建服务" }}
      </button>
      <button
        v-if="settingsTab === 'general' && imageUpdateAction"
        type="button" class="button primary service-config-update"
        :disabled="saving || dockerLaunchBusy || envImporting || commandLoading || !!commandError || !form.command"
        @click="save(imageUpdateAction)"
      >{{ imageUpdateAction === 'restart' ? '保存并更新' : '保存并启动' }}</button>
    </template>
  </Modal>
  <ServerPathPicker
    v-if="showEditor && envImportMode === 'file'"
    title="选择服务器参数文件"
    :initial-path="form.workingDirectory || form.deployPath || (builtinMode ? builtinRoot : '')"
    file-mode
    @file="importEnv"
    @close="closeEnvImport"
  />
  <Modal v-if="showEditor && envImportMode === 'text'" title="粘贴参数文本" @close="closeEnvImport">
    <form id="parameter-text-import" class="form-stack" @submit.prevent="importEnv()">
      <p class="help">每行填写一个 KEY=value，支持 .env 的引号和注释。导入后，同名参数的服务值会更新。</p>
      <label for="parameter-text-source">参数文本</label>
      <textarea
        id="parameter-text-source"
        v-model="envText"
        data-modal-initial-focus
        class="parameter-text-source"
        rows="7"
        spellcheck="false"
        :placeholder="'SERVER_PORT=8080\nAPP_MODE=production'"
        :disabled="envImporting"
        @input="envImportError = ''"
      />
      <StatusNotice v-if="envImportError" variant="error">{{ envImportError }}</StatusNotice>
    </form>
    <template #footer>
      <button type="button" class="button" :disabled="envImporting" @click="closeEnvImport">取消</button>
      <button type="submit" form="parameter-text-import" class="button primary" :disabled="envImporting || !envText.trim()">
        {{ envImporting ? "解析中…" : "解析并填入" }}
      </button>
    </template>
  </Modal>
  <Modal v-if="showEditor && showCommandPreview" title="启动指令预览" wide @close="showCommandPreview = false">
    <ProjectCommand
      :profile="previewProfile" :code="form.code" :roots="commandRoots"
      :artifacts="artifacts.filter(a => a.configId === editing)"
      :raw-command="scriptedPreview ? undefined : form.command"
      :raw-hint="dockerMode ? '预览为当前 Docker 启动配置生成的命令。启动参数表中的环境变量由平台在启动时注入。' : '预览为当前配置的发布命令。平台发布时会提供配置的工作目录和环境变量。'"
    />
    <template #footer><button class="button" @click="showCommandPreview = false">关闭</button>
    </template>
  </Modal>
  <ProjectDelivery
    v-if="delivery"
    :mode="delivery.mode"
    :project="delivery.project"
    :artifacts="artifacts"
    :initial-file="delivery.initialFile"
    @close="delivery = undefined"
    @changed="load"
  />
  <LogViewer
    v-if="logProject"
    :key="logProject.id"
    :title="logProject.name"
    :endpoint="`/configs/${logProject.id}/runtime/logs`"
    @close="logProject = undefined"
  />
  <Modal
      v-if="artifactPicker"
      :title="'启动 ' + artifactPicker.name"
      @close="closeLaunchChoices"
    >
      <p v-if="launchLoading" role="status">正在读取资源包…</p>
      <StatusNotice v-else-if="launchError" variant="error">{{ launchError }}</StatusNotice>
      <p v-else-if="!launchChoices.length">没有可用的资源包，请先上传部署资源。</p>
      <form v-else id="launch-artifact" @submit.prevent="launchChosenArtifact">
        <fieldset class="launch-artifact-list">
          <legend>选择启动资源包</legend>
          <label v-for="artifact in launchChoices" :key="artifact.id" class="launch-artifact-option">
            <input v-model="launchFileId" type="radio" name="launch-artifact" :value="artifact.id" />
            <span>
              <strong>{{ artifact.name }}</strong>
              <span v-if="artifact.id === cardRuntimes[artifactPicker.id]?.artifactFileId" class="muted"> · 当前包</span>
              <small :title="artifact.gitCommit || undefined">{{ artifactSource(artifact) }} · {{ bytes(artifact.size) }} · {{ artifact.uploadTimeText }}</small>
            </span>
          </label>
        </fieldset>
        <p v-if="cardRuntimes[artifactPicker.id]?.state === 'RUNNING'" class="help">启动所选资源包会替换当前实例。</p>
      </form>
      <template #footer>
        <button class="button" @click="closeLaunchChoices">取消</button>
        <button class="button primary" form="launch-artifact" :disabled="launchFileId == null || activeDeployments.has(artifactPicker.id)">启动</button>
      </template>
    </Modal>
    <Modal v-if="uploadPending" title="上传资源包" @close="!saving && (uploadPending = undefined)">
      <form id="upload-artifact" class="form-stack" @submit.prevent="submitUpload">
        <strong class="artifact-source">{{ uploadPending.file.name }}</strong>
        <label>
          打包分支（选填）
          <input v-model="uploadBranch" maxlength="255" :disabled="saving" data-modal-initial-focus />
        </label>
      </form>
      <template #footer>
        <button class="button" :disabled="saving" @click="uploadPending = undefined">取消</button>
        <button class="button primary" form="upload-artifact" :disabled="saving">{{ saving ? "上传中…" : "上传" }}</button>
      </template>
    </Modal>
  <div v-if="parameterProject" class="parameter-drawer">
    <Modal
      :title="parameterProject.name + ' · 服务参数'"
      wide
      drawer
      @close="closeParameters"
    >
      <form
        id="project-parameters"
        :inert="parameterBusy"
        class="form-stack"
        @submit.prevent="saveParameters"
      >
        <p class="help parameter-hint">
          服务值优先于默认值，保存后在下次发布或进程启动时生效。
        </p>
        <ParameterTable :parameters="profile.parameters" values-only />
      </form>
      <template #footer
        ><button class="button" :disabled="parameterBusy" @click="closeParameters">
          取消</button
        ><button
          class="button primary"
          form="project-parameters"
          :disabled="parameterBusy || !profile.parameters.length"
        >
          保存参数
        </button></template
      >
    </Modal>
  </div>
</template>

<style scoped>
.artifact-source, .launch-artifact-option > span { overflow-wrap: anywhere; }
.launch-artifact-list {
  display: grid;
  gap: 4px;
  margin: 0;
  padding: 0;
  border: 0;
  min-width: 0;
  max-height: 45vh;
  overflow-y: auto;
}
.launch-artifact-list legend { margin-bottom: 8px; }
.launch-artifact-option {
  display: flex;
  flex-direction: row;
  align-items: flex-start;
  gap: 10px;
  padding: 8px;
  cursor: pointer;
}
.launch-artifact-option input[type="radio"] {
  flex: 0 0 16px;
  width: 16px;
  height: 16px;
  min-height: 0;
  margin: 2px 0 0;
  padding: 0;
  accent-color: var(--blue);
}
.launch-artifact-option small { display: block; color: var(--muted); }
.parameter-text-source {
  font-family: "IBM Plex Mono", monospace;
  resize: vertical;
}

.service-parameters {
  display: grid;
  gap: 12px;
  min-width: 0;
  padding-top: 16px;
  border-top: 1px solid var(--line);
}
.service-parameters p { margin: 0; }
.docker-service-vars {
  min-width: 0;
  padding: 12px 16px;
  border: 1px solid var(--line);
  border-radius: 8px;
}
@media (max-width: 520px) {
  :global(.modal-footer:has(.service-config-update)) {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
.docker-service-vars summary { cursor: pointer; font-size: 13px; }
.docker-service-vars .help { margin: 8px 0; }
.service-parameter-actions {
  display: flex;
  align-items: center;
  gap: 12px;
}
</style>
