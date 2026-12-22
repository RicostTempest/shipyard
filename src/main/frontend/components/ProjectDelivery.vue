<!-- @author xiesong @date 2026-11-18 @description 服务SQL仓库、版本制品及统一发布弹窗 -->
<script setup lang="ts">
import { deliveryKind, projectText } from "../deliveryPaste";
import { RouterLink } from "vue-router";
import {
  computed,
  onBeforeUnmount,
  onMounted,
  nextTick,
  ref,
  watch,
} from "vue";
import {
  Upload,
  CircleHelp,
  Link2,
  ChevronDown,
  ClipboardPaste,
  Eye,
  LoaderCircle,
  Download,
  Trash2,
  RefreshCw,
  FileCode2,
  Package,
  Play,
  Check,
} from "@lucide/vue";
import Modal from "./Modal.vue";
import DatabasePicker from "./DatabasePicker.vue";
import SqlSchemaPicker from "./SqlSchemaPicker.vue";
import CredentialInput from "./CredentialInput.vue";
import StatusNotice from "./StatusNotice.vue";
import { api, auth, bytes, errorText, json, refreshSession } from "../api";
import { confirmAction, notify } from "../ui";
import { artifactSource } from "../artifact-source";
import { confirmDiscardChanges, trackUnsavedChanges } from "../unsavedChanges";
import type { Config, Artifact } from "../types";
import {
  announceArtifactExport,
  announceDeployment,
  deployArtifact,
  type ArtifactExport,
  type DependencyMode,
  type QueueTask,
} from "../deploymentQueue";

const props = defineProps<{
  mode: "import" | "scripts" | "releases";
  project?: Config;
  artifacts: Artifact[];
  initialFile?: File;
}>();
const emit = defineEmits<{ close: []; changed: [] }>();
type Script = {
  script: { id: string; fileName: string; sha256: string; size: number };
  state: string;
  executed: boolean;
  lastExecution?: Execution;
};
type Execution = {
  id: string;
  scriptId: string;
  batchId: string;
  connectionId: string;
  databaseName?: string;
  schemaName?: string;
  state: string;
  error?: string;
};
type Batch = { id: string; state: string; executions: Execution[] };
type Release = {
  id: string;
  version: string;
  fileName: string;
  size: number;
  createTime?: string;
};
type Connection = {
  id: string;
  name: string;
  type: string;
  database: string;
  host: string;
  port: number;
};
type SchemaBinding = {
  id: string;
  connectionId: string;
  connectionName: string;
  endpoint: string;
  database: string;
  schema: string;
  targetKey: string | null;
  total: number;
  completed: number;
};
type WorkspacePathChange = { field: string; label: string; from: string; to: string };
type ImportResult = {
  configId: number;
  code: string;
  updated: boolean;
  addedArtifacts: number;
  addedScripts: number;
  scriptIds: Record<string, string>;
  artifactIds?: Record<string, number>;
  message?: string;
  workspacePathChanges?: WorkspacePathChange[];
};
type PackageScript = { name: string; sha256: string; added: boolean; changed: boolean };
type ReleasePreview = {
  ticket: string;
  configId: string | null;
  code: string;
  name: string;
  releaseVersion: string;
  deployPath: string;
  workingDirectory?: string;
  deployType?: Config["deployType"];
  imageReference?: string;
  workspacePathChanges: WorkspacePathChange[];
  parameters: {
    name: string;
    label: string;
    value: string | null;
    defaultValue: string;
    secret: boolean;
    required: boolean;
  }[];
  scripts: PackageScript[];
  artifacts?: ({ entry: string; name: string; size: number } & Pick<Artifact, "gitBranch" | "gitCommit" | "buildSource">)[];
};
const publishActions = [
  { key: "update", label: "更新服务", accepts: undefined, hint: "支持 ZIP、TAR、JAR 等资源包，按文件名自动匹配服务" },
  { key: "release", label: "发布版本", accepts: ".zip", hint: "Shipyard 版本发布包（ZIP），最大 500 MiB" },
  { key: "create", label: "创建项目", accepts: ".json", hint: "Shipyard 项目配置（JSON），最大 2 MiB" },
] as const;
type PublishAction = (typeof publishActions)[number]["key"];
const publishAction = ref<PublishAction>("update");
const publishOption = computed(() => publishActions.find((item) => item.key === publishAction.value)!);
const uploadedResource = ref<Artifact>();
type ReviewStep = "workspace" | "parameters" | "scripts";
const reviewLabels: Record<ReviewStep, string> = {
  workspace: "工作目录确认",
  parameters: "服务参数确认",
  scripts: "执行脚本确认",
};
const releasePreview = ref<ReleasePreview>();
const published = ref<ImportResult>();
const releaseArtifactEntry = ref("");
const releaseArtifacts = computed(() => releasePreview.value?.artifacts ?? []);
const reviewStep = ref<ReviewStep>("scripts");
const reviewSteps = computed<ReviewStep[]>(() => {
  const review = releasePreview.value;
  if (!review) return [];
  if (review.configId == null || review.imageReference) return ["workspace", "parameters", "scripts"];
  return review.parameters.length ? ["parameters", "scripts"] : ["scripts"];
});
const stepIndex = computed(() => reviewSteps.value.indexOf(reviewStep.value));
const stepPanel = ref<HTMLElement>();
const parameterValues = ref<Record<string, string | null>>({});
const packageSelection = ref<string[]>([]);
const scriptsToExecute = computed(() =>
  releasePreview.value?.scripts.filter((script) => packageSelection.value.includes(script.name)) ?? [],
);
const packageUpload = ref<"checking-session" | "uploading" | "validating">();
const uploadProgress = ref<number>();
const scriptPreviewLoading = ref("");
const packageScriptPreview = ref<HTMLElement>();
let uploadRequest: XMLHttpRequest | undefined;
const importedWorkspace = ref<{ code: string; changes: WorkspacePathChange[] }>();
const busy = ref(false),
  loading = ref(false),
  failure = ref(""),
  loadFailure = ref(""),
  dragging = ref(false);
const uploadExpanded = ref(false);
const sqlUploadPanelId = `project-sql-upload-${props.project?.id ?? "new"}`;
const sqlHelpId = `project-sql-help-${props.project?.id ?? "new"}`;
const sqlHelpOpen = ref(false);
const schemaPickerOpen = ref(false);
const schemaBindings = ref<SchemaBinding[]>([]);
const selectedBinding = ref<SchemaBinding>();
const schemaSearch = ref("");
const schemaPage = ref(1);
const schemaTotal = ref(0);
const schemaPages = ref(0);
const schemaLoading = ref(false);
const schemaFailure = ref("");
const manageSchemas = ref(false);
const bindingsToRemove = ref<string[]>([]);
const content = ref<HTMLElement>();
const sqlTextInput = ref<HTMLTextAreaElement>();
const sqlDraft = ref<{ name: string; content: string }>();
let suggestedSqlName = "";
const sqlDirty = () => !!sqlDraft.value &&
  (!!sqlDraft.value.content || sqlDraft.value.name !== suggestedSqlName);
let dragDepth = 0;
const input = ref<HTMLInputElement>(),
  selectedFile = ref<File>();
const scripts = ref<Script[]>([]),
  selectedScripts = ref<string[]>([]),
  preview = ref<{ name: string; content: string }>();
const deletingScript = ref<string>();
const scriptSearch = ref("");
const scriptStatus = ref("all");
const scriptPage = ref(1);
const scriptsPerPage = 12;
const matchingScripts = computed(() => {
  const search = scriptSearch.value.trim().toLowerCase();
  return scripts.value.filter((row) =>
    row.script.fileName.toLowerCase().includes(search)
    && (scriptStatus.value === "all" || row.state === scriptStatus.value),
  );
});
const scriptPages = computed(() => Math.max(1, Math.ceil(matchingScripts.value.length / scriptsPerPage)));
const visibleScripts = computed(() => matchingScripts.value.slice(
  (scriptPage.value - 1) * scriptsPerPage,
  scriptPage.value * scriptsPerPage,
));
const pageSelected = computed(() => visibleScripts.value.length > 0
  && visibleScripts.value.every((row) => selectedScripts.value.includes(row.script.id)));
const pagePartiallySelected = computed(() => !pageSelected.value
  && visibleScripts.value.some((row) => selectedScripts.value.includes(row.script.id)));
const pendingScripts = computed(() => matchingScripts.value.filter((row) => !row.executed));
const executedScripts = computed(() => scripts.value.filter((row) => row.executed).length);
const failedScripts = computed(() => scripts.value.filter((row) => ["FAILED", "INTERRUPTED"].includes(row.state)).length);
watch([scriptSearch, scriptStatus], () => { scriptPage.value = 1; });
watch(scriptPages, (total) => { scriptPage.value = Math.min(scriptPage.value, total); });
const connections = ref<Connection[]>([]),
  connectionId = ref(""),
  database = ref(""),
  schema = ref("");
const databases = ref<string[]>([]),
  schemas = ref<string[]>([]),
  targetLoading = ref(false);
const batch = ref<Batch>(),
  history = ref<Execution[]>([]),
  releases = ref<Release[]>([]);
const submittedReleaseSql = ref("");
const releaseSqlKey = computed(() => JSON.stringify([
  connectionId.value, database.value, schema.value, scriptsToExecute.value.map((script) => script.name),
]));
const releaseSqlComplete = computed(() =>
  batch.value?.state === "SUCCESS" && submittedReleaseSql.value === releaseSqlKey.value,
);
const releaseCanRun = computed(() =>
  !!releaseArtifactEntry.value && (!scriptsToExecute.value.length || releaseSqlComplete.value),
);
const version = ref(""),
  selectedArtifacts = ref<number[]>([]);
const releaseTab = ref<"create" | "artifacts">(auth.fullCapabilities ? "create" : "artifacts");
const deletingRelease = ref("");
const downloadOpen = ref(false);
const downloadFailure = ref("");
const dependencyMode = ref<DependencyMode>("NONE");
const dependencyPlatform = ref<"linux/amd64" | "linux/arm64">("linux/amd64");
const targetReleaseId = ref("");
const baseReleaseId = ref("");
const exportStarting = ref(false);
const downloadDirty = () => downloadOpen.value && dependencyMode.value !== "NONE";
async function closeDownload() {
  if (exportStarting.value || !(await confirmDiscardChanges(downloadDirty()))) return;
  downloadOpen.value = false;
}
const targetRelease = computed(() =>
  releases.value.find((r) => r.id === targetReleaseId.value),
);
const baseReleases = computed(() =>
  releases.value.filter((r) => r.id !== targetReleaseId.value),
);
const exportReady = computed(
  () =>
    !!targetRelease.value &&
    (dependencyMode.value !== "DELTA" ||
      baseReleases.value.some((r) => r.id === baseReleaseId.value)),
);
function selectDependencyDownload(release: Release) {
  targetReleaseId.value = release.id;
  dependencyMode.value = "NONE";
  dependencyPlatform.value = "linux/amd64";
  baseReleaseId.value = "";
  downloadFailure.value = "";
  downloadOpen.value = true;
}
async function startDependencyDownload() {
  if (!exportReady.value || exportStarting.value) return;
  exportStarting.value = true;
  downloadFailure.value = "";
  try {
    const job = await api<ArtifactExport>(
      `${endpoint.value}/releases/${targetReleaseId.value}/dependency-exports`,
      json("POST", {
        mode: dependencyMode.value,
        ...(dependencyMode.value !== "NONE"
          ? { targetPlatform: dependencyPlatform.value }
          : {}),
        baseReleaseId:
          dependencyMode.value === "DELTA" ? baseReleaseId.value : null,
      }),
    );
    announceArtifactExport({
      ...job,
      configId: props.project!.id,
      projectName: props.project!.name,
      version: targetRelease.value!.version,
      baseVersion:
        dependencyMode.value === "DELTA"
          ? baseReleases.value.find((r) => r.id === baseReleaseId.value)
              ?.version
          : undefined,
    });
    downloadOpen.value = false;
    notify("下载任务已提交，可在后台任务中查看进度和下载结果");
  } catch (e) {
    downloadFailure.value = errorText(e);
  } finally {
    exportStarting.value = false;
  }
}
function switchReleaseTab(tab: "create" | "artifacts", event?: KeyboardEvent) {
  releaseTab.value = tab;
  if (event) {
    event.preventDefault();
    void nextTick(() => document.getElementById(`release-tab-${tab}`)?.focus());
  }
}
const endpoint = computed(() => `/configs/${props.mode === "import" ? published.value?.configId : props.project?.id}`);
const schemaEndpoint = computed(() => `${endpoint.value}/sql-schema-bindings`);
const connection = computed(() =>
  connections.value.find((c) => c.id === connectionId.value),
);
const dockerRelease = computed(() => props.project?.deployType === "DOCKER_COMMAND");
const projectArtifacts = computed(() =>
  props.artifacts.filter((a) => a.configId === props.project?.id),
);
const targetReady = computed(
  () =>
    !!connection.value &&
    !targetLoading.value &&
    !!schema.value &&
    schemas.value.includes(schema.value) &&
    (connection.value.type !== "POSTGRESQL" ||
      databases.value.includes(database.value)),
);
const active = computed(() => batch.value?.state === "RUNNING");
const importDirty = () => !published.value && !importedWorkspace.value &&
  (!!releasePreview.value || !!selectedFile.value);
const deliveryDirty = () => {
  if (props.mode === "import") return importDirty();
  if (props.mode === "releases") return !!version.value || selectedArtifacts.value.length > 0;
  return sqlDirty() || !active.value && (bindingsToRemove.value.length > 0 || selectedScripts.value.length > 0);
};
trackUnsavedChanges(() => deliveryDirty() || downloadDirty());
const title = computed(() =>
  props.mode === "import"
    ? "发布"
    : `${props.project?.name} · ${props.mode === "scripts" ? "SQL 脚本仓库" : "版本制品"}`,
);
const labels: Record<string, string> = {
  NOT_EXECUTED: "未执行",
  PENDING: "等待执行",
  RUNNING: "执行中",
  SUCCESS: "执行成功",
  FAILED: "失败",
  INTERRUPTED: "已中断，待核查",
  NOT_RUN: "未执行（前序失败）",
  SKIPPED: "已执行，跳过",
  CANCELLED: "已取消",
};
const label = (state: string) => labels[state] || state;
let timer: ReturnType<typeof setTimeout> | undefined,
  alive = true,
  targetRevision = 0,
  scriptRevision = 0,
  schemaRevision = 0;
const loadedScriptTarget = ref<string | null>();
const repositoryTargetReady = computed(() => Boolean(selectedBinding.value?.targetKey)
  && loadedScriptTarget.value === selectedBinding.value?.targetKey);
const targetQuery = () => new URLSearchParams(props.mode === "scripts" ? {
  connectionId: selectedBinding.value?.targetKey ? selectedBinding.value.connectionId : "",
  database: selectedBinding.value?.targetKey ? selectedBinding.value.database : "",
  schema: selectedBinding.value?.targetKey ? selectedBinding.value.schema : "",
} : {
  connectionId: connectionId.value,
  database: database.value,
  schema: schema.value,
}).toString();

async function loadScripts() {
  const revision = ++scriptRevision;
  const target = selectedBinding.value?.targetKey ?? null;
  const result = await api<Script[]>(
    `${endpoint.value}/sql-scripts?${targetQuery()}`,
  );
  if (alive && revision === scriptRevision) {
    scripts.value = result;
    loadedScriptTarget.value = target;
  }
}
async function loadBindings(selectFirst = false) {
  const revision = ++schemaRevision;
  schemaLoading.value = true;
  schemaFailure.value = "";
  try {
    const result = await api<{ items: SchemaBinding[]; pages: number; total: number }>(
      `${schemaEndpoint.value}/page`,
      json("POST", { current: schemaPage.value, size: 6, name: schemaSearch.value.trim() }),
    );
    if (!alive || revision !== schemaRevision) return;
    schemaTotal.value = result.total ?? 0;
    schemaPages.value = result.pages ?? 0;
    if (schemaPage.value > Math.max(1, schemaPages.value)) {
      schemaPage.value = Math.max(1, schemaPages.value);
      return;
    }
    schemaBindings.value = result.items ?? [];
    const refreshed = schemaBindings.value.find((binding) => binding.id === selectedBinding.value?.id);
    if (refreshed) selectedBinding.value = refreshed;
    else if (selectFirst && !selectedBinding.value) {
      selectedBinding.value = schemaBindings.value.find((binding) => !!binding.targetKey);
    }
  } finally {
    if (alive && revision === schemaRevision) schemaLoading.value = false;
  }
}
watch([schemaSearch, schemaPage], () => {
  void loadBindings().catch((failure) => { schemaFailure.value = errorText(failure); });
});
async function bindingsSaved() {
  schemaPickerOpen.value = false;
  try {
    await loadBindings(true);
    await loadScripts();
  } catch (failure) {
    loadFailure.value = errorText(failure);
  }
}
function toggleSchemaManagement() {
  manageSchemas.value = !manageSchemas.value;
  bindingsToRemove.value = [];
}
async function removeBindings() {
  const ids = [...bindingsToRemove.value];
  if (!ids.length || ids.length > 100 || busy.value || active.value) return;
  busy.value = true;
  failure.value = "";
  try {
    if (!await confirmAction("解除 Schema 关联", `将解除所选 ${ids.length} 项关联。脚本和已有执行记录保留。`, "解除关联")) return;
    await api(`${schemaEndpoint.value}/unbind`, json("POST", { ids }));
    if (ids.includes(selectedBinding.value?.id ?? "")) selectedBinding.value = undefined;
    toggleSchemaManagement();
    await loadBindings(true);
    await loadScripts();
    notify("已解除所选 Schema 关联");
  } catch (error) {
    failure.value = errorText(error);
  } finally {
    busy.value = false;
  }
}
async function refresh() {
  loading.value = true;
  loadFailure.value = "";
  try {
    if (props.mode === "scripts") {
      const [sources, previous] = await Promise.all([
        api<Connection[]>("/databases"),
        api<Execution[]>(`${endpoint.value}/sql-executions`),
        loadBindings(true).catch((error) => { schemaFailure.value = errorText(error); }),
      ]);
      connections.value = sources;
      history.value = previous;
      await loadScripts();
      const running = previous.find(
        (e) => e.state === "RUNNING" || e.state === "PENDING",
      );
      if (running) {
        batch.value = await api<Batch>(
          `${endpoint.value}/sql-executions/${running.batchId}`,
        );
        schedule();
      }
    } else if (props.mode === "import" && releasePreview.value) {
      connections.value = await api<Connection[]>("/databases");
    } else if (props.mode === "releases")
      releases.value = await api<Release[]>(`${endpoint.value}/releases`);
  } catch (e) {
    loadFailure.value = errorText(e);
  } finally {
    loading.value = false;
  }
}
function pick(files?: FileList | File[] | null) {
  pasteSequence++;
  if (
    !files?.length ||
    busy.value ||
    releasePreview.value ||
    (props.mode === "scripts" && active.value)
  )
    return;
  if (props.mode === "scripts") {
    void uploadScripts(Array.from(files));
    return;
  }
  selectedFile.value = undefined;
  uploadedResource.value = undefined;
  const file = files[0]!;
  const option = publishOption.value;
  if (option.accepts && !file.name.toLowerCase().endsWith(option.accepts)) {
    failure.value = option.key === "release" ? "请选择 Shipyard 版本发布 ZIP" : "请选择 Shipyard 项目配置 JSON";
    return;
  }
  if (!file.size) {
    failure.value = "请选择非空文件";
    return;
  }
  if (option.key === "release" && file.size > 500 * 1024 * 1024) {
    failure.value = "版本 ZIP 不可超过 500 MiB";
    return;
  }
  if (option.key === "create" && file.size > 2 * 1024 * 1024) {
    failure.value = "项目配置 JSON 不可超过 2 MiB";
    return;
  }
  selectedFile.value = file;
  failure.value = "";
}
function selectPublishAction(action: PublishAction) {
  pasteSequence++;
  if (publishAction.value === action) return;
  publishAction.value = action;
  selectedFile.value = undefined;
  uploadedResource.value = undefined;
  failure.value = "";
}
watch(() => auth.fullCapabilities, (fullCapabilities) => {
  if (fullCapabilities) return;
  releaseTab.value = "artifacts";
  downloadOpen.value = false;
  uploadExpanded.value = false;
  sqlDraft.value = undefined;
});
function inputChanged(event: Event) {
  const element = event.target as HTMLInputElement;
  pick(element.files);
  element.value = "";
}
function dragEnter() {
  if (busy.value || (props.mode === "scripts" && active.value)) return;
  dragDepth++;
  dragging.value = true;
}
function dragLeave() {
  dragDepth = Math.max(0, dragDepth - 1);
  if (!dragDepth) dragging.value = false;
}
function drop(event: DragEvent) {
  dragDepth = 0;
  dragging.value = false;
  pick(event.dataTransfer?.files);
}
async function editSqlText(text = "") {
  if (!auth.fullCapabilities || busy.value || active.value) return;
  if (sqlDraft.value && !text) {
    uploadExpanded.value = true;
    await nextTick();
    sqlTextInput.value?.focus();
    return;
  }
  if (sqlDirty() && !(await confirmDiscardChanges(true, "粘贴会替换当前未保存的 SQL。确定要替换吗？"))) return;
  uploadExpanded.value = true;
  suggestedSqlName = `pasted-${Date.now()}.sql`;
  sqlDraft.value = { name: suggestedSqlName, content: text };
  failure.value = "";
  await nextTick();
  sqlTextInput.value?.focus();
}
async function closeSqlDraft() {
  if (busy.value || !(await confirmDiscardChanges(sqlDirty()))) return;
  sqlDraft.value = undefined;
}
let pasteSequence = 0;
async function stagePaste(file: File) {
  const sequence = ++pasteSequence;
  selectedFile.value = undefined;
  uploadedResource.value = undefined;
  try {
    const action = await deliveryKind(file);
    if (!alive || sequence !== pasteSequence || busy.value || releasePreview.value) return;
    if (action === "environment") throw new Error("请到环境准备导入环境 ZIP");
    selectPublishAction(action);
    pick([file]);
  } catch (error) {
    if (alive && sequence === pasteSequence) failure.value = errorText(error);
  }
}
function paste(event: ClipboardEvent) {
  if (event.defaultPrevented || busy.value || props.mode === "releases" || releasePreview.value || importedWorkspace.value) return;
  if (props.mode === "scripts" && (!auth.fullCapabilities || active.value)) return;
  // Only the topmost dialog handles clipboard input; preserve normal field editing.
  const dialogs = document.querySelectorAll('[role="dialog"]');
  if (
    dialogs.length &&
    !dialogs[dialogs.length - 1]?.contains(content.value ?? null)
  )
    return;
  if (
    event.target instanceof Element &&
    event.target.closest(
      'input, textarea, [contenteditable]:not([contenteditable="false"])',
    )
  )
    return;
  if (event.clipboardData?.files.length) {
    event.preventDefault();
    if (props.mode === "scripts") pick(event.clipboardData.files);
    else if (event.clipboardData.files.length === 1) void stagePaste(event.clipboardData.files[0]!);
    else failure.value = "请每次粘贴一个发布文件";
    return;
  }
  const text = event.clipboardData?.getData("text/plain");
  if (!text?.trim()) return;
  if (props.mode === "scripts") {
    event.preventDefault();
    void editSqlText(text);
  } else {
    const file = projectText(text);
    if (!file) return;
    event.preventDefault();
    selectPublishAction("create");
    pick([file]);
  }
}
async function saveSqlText() {
  if (!sqlDraft.value || busy.value || active.value) return;
  const { name, content: text } = sqlDraft.value;
  const fileName = name.trim();
  if (!/\.sql$/i.test(fileName) || /[\\/:*?"<>|\u0000-\u001f]/.test(fileName)) {
    failure.value = "请输入有效的 .sql 文件名，不能包含路径或特殊字符";
    return;
  }
  if (!text.trim()) {
    failure.value = "SQL 内容不能为空";
    return;
  }
  const saved = await uploadScripts([
    new File([text], fileName, { type: "application/sql" }),
  ]);
  if (saved) sqlDraft.value = undefined;
}
async function submitPackage() {
  if (!selectedFile.value || busy.value) return;
  if (publishAction.value === "release") {
    await prepareRelease(selectedFile.value);
    return;
  }
  if (publishAction.value === "update") {
    await updateService(selectedFile.value);
    return;
  }
  busy.value = true;
  failure.value = "";
  try {
    const form = new FormData();
    form.append("file", selectedFile.value);
    const result = await api<ImportResult>("/projects/import/config", {
      method: "POST",
      body: form,
      signal: AbortSignal.timeout(300000),
    });
    notify(`已从 JSON 创建项目 ${result.code}`);
    emit("changed");
    if (result.workspacePathChanges?.length) {
      importedWorkspace.value = { code: result.code, changes: result.workspacePathChanges };
    } else {
      emit("close");
    }
  } catch (e) {
    failure.value = errorText(e);
  } finally {
    busy.value = false;
  }
}
async function uploadPackage<T>(path: string, file: File): Promise<T> {
  packageUpload.value = "checking-session";
  uploadProgress.value = undefined;
  // A remembered login can restore a new session after a restart. Check before sending the file,
  // because the browser may never receive an early CSRF rejection while uploading a large body.
  await refreshSession();
  if (!alive) throw new Error("已取消上传");
  if (auth.enabled && !auth.authenticated) throw new Error("登录会话已失效，请重新登录后上传");
  if (auth.mustChangePassword) throw new Error("请先修改初始密码");

  packageUpload.value = "uploading";
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    uploadRequest = xhr;
    xhr.open("POST", "/api/v2" + path);
    xhr.responseType = "json";
    xhr.timeout = 1800000;
    if (auth.csrfToken) xhr.setRequestHeader("X-CSRF-Token", auth.csrfToken);
    xhr.upload.onprogress = (event) => {
      if (event.lengthComputable) uploadProgress.value = Math.round(event.loaded / event.total * 100);
    };
    xhr.upload.onload = () => {
      packageUpload.value = "validating";
      uploadProgress.value = undefined;
    };
    xhr.onload = () => {
      const result = xhr.response;
      if (xhr.status >= 200 && xhr.status < 300 && result?.code === 0 && result.data) {
        resolve(result.data);
      } else {
        reject(new Error(result?.message || `上传失败（${xhr.status}），请检查网络与上传大小限制`));
      }
    };
    xhr.onerror = () => reject(new Error("上传连接中断，请重新上传"));
    xhr.ontimeout = () => reject(new Error("上传或校验超时，请重新上传"));
    xhr.onabort = () => reject(new Error("已取消上传"));
    const form = new FormData();
    form.append("file", file);
    xhr.send(form);
  });
}
async function prepareRelease(file: File) {
  busy.value = true;
  failure.value = "";
  try {
    const result = await uploadPackage<ReleasePreview>("/projects/import/previews", file);
    if (!alive) {
      discardReview(result.ticket);
      return;
    }
    releasePreview.value = result;
    releaseArtifactEntry.value = releaseArtifacts.value.length === 1 ? releaseArtifacts.value[0]!.entry : "";
    goToReviewStep(0);
  } catch (e) {
    if (alive && packageUpload.value) failure.value = errorText(e);
  } finally {
    uploadRequest = undefined;
    packageUpload.value = undefined;
    busy.value = false;
  }
}
async function updateService(file: File) {
  busy.value = true;
  failure.value = "";
  try {
    let artifact = uploadedResource.value;
    if (!artifact) {
      artifact = await uploadPackage<Artifact>("/files", file);
      if (!artifact.id || !artifact.configId) throw new Error("资源包未关联服务，未提交更新");
      uploadedResource.value = artifact;
      packageUpload.value = undefined;
      uploadRequest = undefined;
      emit("changed");
    }
    if (!alive) return;
    const task = await api<QueueTask>("/deploy/async", json("POST", {
      fileId: artifact.id,
      configId: artifact.configId,
    }));
    emit("close");
    announceDeployment(task);
  } catch (e) {
    if (alive && (packageUpload.value || !uploadRequest)) failure.value = errorText(e);
  } finally {
    uploadRequest = undefined;
    packageUpload.value = undefined;
    busy.value = false;
  }
}
function cancelReleaseUpload() {
  packageUpload.value = undefined;
  uploadRequest?.abort();
}
function goToReviewStep(index: number) {
  const step = reviewSteps.value[index];
  if (!step) return;
  reviewStep.value = step;
  failure.value = "";
  preview.value = undefined;
  if (step === "scripts" && !connections.value.length && !loading.value && releasePreview.value?.scripts.length) void refresh();
  void nextTick(() => stepPanel.value?.focus());
}
function discardReview(ticket: string) {
  void api(`/projects/import/previews/${ticket}`, { method: "DELETE" }).catch(() => {});
}
async function restartReview() {
  if (!releasePreview.value || busy.value || published.value) return;
  if (!(await confirmDiscardChanges(importDirty(), "返回上传后，当前发布预览及修改将丢失。确定要返回吗？"))) return;
  discardReview(releasePreview.value.ticket);
  releasePreview.value = undefined;
  releaseArtifactEntry.value = "";
  parameterValues.value = {};
  packageSelection.value = [];
  preview.value = undefined;
  failure.value = "";
  loadFailure.value = "";
}
async function previewPackageScript(script: PackageScript) {
  const review = releasePreview.value;
  if (!review || scriptPreviewLoading.value) return;
  scriptPreviewLoading.value = script.name;
  failure.value = "";
  try {
    if (published.value) {
      const id = published.value.scriptIds[script.name];
      preview.value = await api(`${endpoint.value}/sql-scripts/${id}/preview`);
    } else {
      const query = new URLSearchParams({ name: script.name });
      const text = await api<string>(`/projects/import/previews/${review.ticket}/scripts?${query}`);
      if (releasePreview.value === review && reviewStep.value === "scripts") preview.value = { name: script.name, content: text };
    }
    await nextTick();
    packageScriptPreview.value?.focus();
  } catch (e) {
    if (releasePreview.value === review) failure.value = errorText(e);
  } finally {
    scriptPreviewLoading.value = "";
  }
}
async function applyRelease() {
  const review = releasePreview.value;
  if (!review || published.value) return;
  published.value = await api<ImportResult>(`/projects/import/previews/${review.ticket}/confirm`, {
    ...json("POST", { parameterValues: parameterValues.value }),
    signal: AbortSignal.timeout(300000),
  });
  parameterValues.value = {};
  emit("changed");
}
async function publishOnly() {
  if (busy.value || published.value || reviewStep.value !== "scripts") return;
  busy.value = true;
  failure.value = "";
  try {
    await applyRelease();
  } catch (e) {
    failure.value = errorText(e);
  } finally {
    busy.value = false;
  }
}
async function runRelease() {
  const review = releasePreview.value;
  if (!review || busy.value || active.value || !releaseCanRun.value) return;
  busy.value = true;
  failure.value = "";
  try {
    await applyRelease();
    const result = published.value!;
    const fileId = result.artifactIds?.[releaseArtifactEntry.value];
    if (!fileId) throw new Error("未找到选定的版本资源，请重新发布");
    const task = await deployArtifact({
      id: result.configId,
      code: result.code,
      deployType: review.deployType ?? "BACKEND",
    }, fileId);
    emit("close");
    announceDeployment(task);
  } catch (e) {
    failure.value = errorText(e);
  } finally {
    busy.value = false;
  }
}
async function uploadScripts(files: File[]) {
  if (!auth.fullCapabilities || busy.value || active.value || !files.length) return false;
  if (
    files.some(
      (f) => !/\.sql$/i.test(f.name) || !f.size || f.size > 2 * 1024 * 1024,
    )
  ) {
    failure.value = "仅支持非空 UTF-8 .sql 文件，每个不超过 2 MiB";
    return false;
  }
  busy.value = true;
  failure.value = "";
  let count = 0;
  try {
    for (const file of files.sort((a, b) => a.name.localeCompare(b.name))) {
      const form = new FormData();
      form.append("file", file);
      await api(`${endpoint.value}/sql-scripts`, {
        method: "POST",
        body: form,
      });
      count++;
    }
    notify(`已登记 ${count} 个脚本，未执行 SQL`);
    return true;
  } catch (e) {
    failure.value = `已登记 ${count} 个，后续上传停止：${errorText(e)}`;
    return false;
  } finally {
    busy.value = false;
    try {
      await loadScripts();
    } catch (e) {
      loadFailure.value = errorText(e);
    }
  }
}
async function deleteScript(row: Script) {
  if (!auth.fullCapabilities || loading.value || busy.value || active.value || deletingScript.value) return;
  const { id, fileName } = row.script;
  deletingScript.value = id;
  try {
    const confirmed = await confirmAction(
      "删除 SQL 脚本",
      `确定从当前服务的仓库永久删除 ${fileName}？已有执行记录的脚本无法删除。`,
      "确认删除",
    );
    if (!confirmed || !alive || !auth.fullCapabilities || busy.value || active.value) return;
    busy.value = true;
    failure.value = "";
    try {
      await api(`${endpoint.value}/sql-scripts/${id}`, { method: "DELETE" });
      scripts.value = scripts.value.filter((item) => item.script.id !== id);
      selectedScripts.value = selectedScripts.value.filter((selectedId) => selectedId !== id);
      if (preview.value?.name === fileName) preview.value = undefined;
      notify(`已删除 SQL 脚本 ${fileName}`);
      try {
        await updateRepositoryResults();
      } catch (e) {
        loadFailure.value = errorText(e);
      }
    } finally {
      busy.value = false;
    }
  } catch (e) {
    failure.value = errorText(e);
  } finally {
    deletingScript.value = undefined;
  }
}
async function chooseConnection() {
  const revision = ++targetRevision;
  database.value = "";
  schema.value = "";
  databases.value = [];
  schemas.value = [];
  failure.value = "";
  if (!connection.value) {
    targetLoading.value = false;
    if (props.mode === "scripts") await loadScripts();
    return;
  }
  targetLoading.value = true;
  try {
    if (connection.value.type === "POSTGRESQL") {
      const result = await api<{
        databases: string[];
        defaultDatabase: string;
      }>(`/databases/${encodeURIComponent(connectionId.value)}/databases`);
      if (revision !== targetRevision) return;
      databases.value = result.databases;
      database.value = result.defaultDatabase;
    }
    await loadSchemas(revision);
  } catch (e) {
    if (revision === targetRevision) failure.value = errorText(e);
  } finally {
    if (revision === targetRevision) targetLoading.value = false;
  }
}
async function loadSchemas(revision = ++targetRevision) {
  targetLoading.value = true;
  schema.value = "";
  try {
    const result = await api<{ schemas: string[]; defaultSchema: string }>(
      `/databases/${encodeURIComponent(connectionId.value)}/schemas?${new URLSearchParams({ database: database.value })}`,
    );
    if (revision !== targetRevision) return;
    schemas.value = result.schemas;
    schema.value = result.defaultSchema || "";
  } catch (e) {
    if (revision === targetRevision) failure.value = errorText(e);
  } finally {
    if (revision === targetRevision) targetLoading.value = false;
  }
}
watch(connectionId, () => {
  selectedScripts.value = [];
  void chooseConnection().catch((e) => (failure.value = errorText(e)));
});
watch([database, schema], () => {
  selectedScripts.value = [];
  failure.value = "";
  if (props.mode === "scripts")
    void loadScripts().catch((e) => (loadFailure.value = errorText(e)));
});
function selectPending() {
  selectedScripts.value = pendingScripts.value.map((row) => row.script.id);
}
function toggleVisibleScripts(event: Event) {
  const checked = (event.target as HTMLInputElement).checked;
  const ids = new Set(visibleScripts.value.map((row) => row.script.id));
  selectedScripts.value = checked
    ? Array.from(new Set([...selectedScripts.value, ...ids]))
    : selectedScripts.value.filter((id) => !ids.has(id));
}
function leaveSqlHelp(event: FocusEvent) {
  if (!(event.currentTarget as HTMLElement).contains(event.relatedTarget as Node | null)) sqlHelpOpen.value = false;
}
function dismissSqlHelp(event: KeyboardEvent) {
  if (!sqlHelpOpen.value) return;
  event.stopPropagation();
  sqlHelpOpen.value = false;
}
async function openSchema(binding: SchemaBinding) {
  if (!binding.targetKey || busy.value || active.value || selectedScripts.value.length > 100) return;
  const selected = new Set(selectedScripts.value);
  const chosen = scripts.value.filter((row) => selected.has(row.script.id))
    .sort((a, b) => a.script.fileName.localeCompare(b.script.fileName));
  selectedBinding.value = binding;
  scriptStatus.value = "all";
  scriptPage.value = 1;
  failure.value = "";
  busy.value = true;
  try {
    await loadScripts();
    if (!chosen.length) return;
    const target = [binding.connectionName + " (" + binding.endpoint + ")", binding.database, binding.schema]
      .filter(Boolean).join(" / ");
    if (!await confirmAction("批量执行 SQL",
      `目标：${target}。将按文件名顺序执行 ${chosen.length} 个脚本，已成功脚本会跳过，失败立即停止。SQL 可能自动提交，请先备份。`,
      "确认执行")) return;
    const scriptIds = chosen.map((row) => row.script.id);
    batch.value = await api<Batch>(`${schemaEndpoint.value}/${binding.id}/executions`, json("POST", {
      targetKey: binding.targetKey,
      scriptIds,
      expectedHashes: Object.fromEntries(chosen.map((row) => [row.script.id, row.script.sha256])),
      confirmed: true,
    }));
    selectedScripts.value = [];
    if (active.value) schedule();
    else await updateRepositoryResults();
  } catch (error) {
    failure.value = errorText(error);
  } finally {
    busy.value = false;
  }
}
async function showPreview(script: Script) {
  try {
    preview.value = await api(
      `${endpoint.value}/sql-scripts/${script.script.id}/preview`,
    );
  } catch (e) {
    failure.value = errorText(e);
  }
}
async function execute() {
  const releaseSql = releaseSqlKey.value;
  const releaseScripts = scriptsToExecute.value;
  const count = releaseScripts.length;
  if (busy.value || active.value || !connection.value || !targetReady.value || !count || count > 100)
    return;
  const target = `${connection.value.name} (${connection.value.host}:${connection.value.port}) / ${database.value || connection.value.database || "默认数据库"} / ${schema.value || "默认 Schema"}`;
  if (
    !(await confirmAction(
      "批量执行 SQL",
      `目标：${target}。${!published.value ? "将先登记版本，再执行所选 SQL。" : ""}将按文件名顺序执行 ${count} 个脚本，已成功脚本自动跳过，失败立即停止。SQL 可能自动提交，请先备份。`,
      "确认执行",
    ))
  )
    return;
  busy.value = true;
  failure.value = "";
  try {
    await applyRelease();
    const expectedHashes = Object.fromEntries(
      releaseScripts.map((script) => {
        const id = published.value?.scriptIds[script.name];
        if (!id) throw new Error(`未找到已发布的脚本 ${script.name}`);
        return [id, script.sha256];
      }),
    );
    batch.value = await api<Batch>(
      `${endpoint.value}/sql-executions`,
      json("POST", {
        connectionId: connectionId.value,
        database: database.value,
        schema: schema.value,
        scriptIds: releaseScripts.map((script) => published.value!.scriptIds[script.name]!),
        expectedHashes,
        confirmed: true,
      }),
    );
    submittedReleaseSql.value = releaseSql;
    schedule();
  } catch (e) {
    failure.value = errorText(e);
  } finally {
    busy.value = false;
  }
}
function schedule() {
  clearTimeout(timer);
  if (alive && active.value) timer = setTimeout(() => void poll(), 800);
}
async function updateRepositoryResults() {
  const [, , previous] = await Promise.all([
    loadBindings(), loadScripts(), api<Execution[]>(`${endpoint.value}/sql-executions`),
  ]);
  if (alive) history.value = previous;
}
async function poll() {
  if (!alive || !batch.value) return;
  try {
    batch.value = await api<Batch>(
      `${endpoint.value}/sql-executions/${batch.value.id}`,
    );
    if (props.mode === "scripts") {
      if (active.value) await loadScripts();
      else await updateRepositoryResults();
    }
    if (!active.value) {
      notify(
        batch.value.state === "SUCCESS"
          ? "SQL 批次已完成"
          : "批次已停止，请核查失败脚本及数据库状态",
        batch.value.state !== "SUCCESS",
      );
    }
  } catch (e) {
    loadFailure.value = `状态刷新失败，服务端任务仍可能运行：${errorText(e)}`;
  } finally {
    schedule();
  }
}
async function createRelease() {
  if (!auth.fullCapabilities || busy.value) return;
  busy.value = true;
  failure.value = "";
  try {
    await api(`${endpoint.value}/releases`, {
      ...json("POST", {
        version: version.value.trim(),
        artifactIds: dockerRelease.value ? [] : selectedArtifacts.value,
      }),
      signal: AbortSignal.timeout(300000),
    });
    version.value = "";
    selectedArtifacts.value = [];
    await refresh();
    releaseTab.value = "artifacts";
    notify("版本 ZIP 已生成，可在版本列表下载");
  } catch (e) {
    failure.value = errorText(e);
  } finally {
    busy.value = false;
  }
}
async function deleteRelease(release: Release) {
  if (busy.value || loading.value || deletingRelease.value) return;
  deletingRelease.value = release.id;
  try {
    if (!(await confirmAction(
      "删除版本制品",
      `确定删除版本 ${release.version} 的制品 ${release.fileName}？将永久删除该版本 ZIP 和版本记录，无法恢复。原始部署资源、SQL 脚本和发布历史会保留。`,
      "确认删除",
    ))) return;
    busy.value = true;
    failure.value = "";
    await api(`${endpoint.value}/releases/${release.id}`, { method: "DELETE" });
    releases.value = releases.value.filter((item) => item.id !== release.id);
    if (targetReleaseId.value === release.id) {
      targetReleaseId.value = "";
      downloadOpen.value = false;
    }
    if (baseReleaseId.value === release.id) baseReleaseId.value = "";
    notify(`版本 ${release.version} 的制品已删除`);
    emit("changed");
  } catch (e) {
    failure.value = errorText(e);
  } finally {
    busy.value = false;
    deletingRelease.value = "";
  }
}
const scriptName = (id: string) =>
  scripts.value.find((s) => s.script.id === id)?.script.fileName ||
  Object.entries(published.value?.scriptIds ?? {}).find(([, scriptId]) => scriptId === id)?.[0] || id;
async function close() {
  if (busy.value || !(await confirmDiscardChanges(deliveryDirty()))) return;
  emit("close");
}
onMounted(() => {
  if (props.mode !== "import") void refresh();
  else if (props.initialFile) void stagePaste(props.initialFile);
  document.addEventListener("paste", paste);
});
onBeforeUnmount(() => {
  alive = false;
  uploadRequest?.abort();
  if (releasePreview.value && !published.value) discardReview(releasePreview.value.ticket);
  clearTimeout(timer);
  document.removeEventListener("paste", paste);
});
</script>

<template>
  <Modal :title="title" :wide="mode !== 'import' || !!releasePreview" @close="close">
    <template v-if="mode === 'scripts'" #header-actions>
      <div class="repository-help" @focusout="leaveSqlHelp" @keydown.esc="dismissSqlHelp">
        <button
          type="button"
          class="icon-button"
          aria-label="SQL 仓库帮助"
          :aria-expanded="sqlHelpOpen"
          :aria-controls="sqlHelpId"
          @click="sqlHelpOpen = !sqlHelpOpen"
        >
          <CircleHelp :size="18" aria-hidden="true" />
        </button>
        <section v-if="sqlHelpOpen" :id="sqlHelpId" class="repository-help-panel" aria-label="SQL 仓库说明">
          <strong>SQL 仓库说明</strong>
          <template v-if="auth.fullCapabilities">
            <p>可拖拽、粘贴或批量上传 UTF-8 SQL 文件，单个文件最大 2 MiB。</p>
            <p>脚本存于 <code>db/lib/{{ project?.code }}/</code>。上传只登记文件，同名同内容会去重，同名内容不同时需改名。</p>
          </template>
          <p>点击已关联的 Schema 查看执行状态。勾选脚本后，点击目标 Schema 可确认执行。每批最多 100 个，按文件名顺序执行，已成功的脚本会跳过，遇到失败即停止。</p>
          <p>在「环境准备」解锁维护能力后，可删除尚无执行记录的脚本。</p>
          <p>版本包携带脚本文件。数据库目标和执行记录保存在当前平台。</p>
        </section>
      </div>
    </template>
    <div ref="content" class="delivery-content" :class="{ 'repository-content': mode === 'scripts' }" :aria-busy="busy || loading">
      <StatusNotice v-if="failure" variant="error">{{ failure }}</StatusNotice>
      <StatusNotice v-if="loadFailure" variant="error"
        >{{ loadFailure
        }}<template #actions
          ><button class="text-button" @click="refresh">
            重新加载
          </button></template
        ></StatusNotice
      >
      <template v-if="mode === 'import' && releasePreview">
        <div class="release-heading">
          <strong>{{ releasePreview.name }}</strong>
          <span class="muted"><code>{{ releasePreview.code }}</code> · {{ releasePreview.releaseVersion }}</span>
        </div>
        <ol class="release-steps" aria-label="发布步骤">
          <li
            v-for="(step, index) in reviewSteps"
            :key="step"
            :class="{ done: index < stepIndex || !!published }"
            :aria-current="step === reviewStep && !published ? 'step' : undefined"
          >
            <span class="release-step-marker" aria-hidden="true">
              <Check v-if="index < stepIndex || published" :size="15" />
              <template v-else>{{ index + 1 }}</template>
            </span>
            {{ step === 'workspace' && releasePreview.imageReference ? '镜像确认' : reviewLabels[step] }}
          </li>
        </ol>

        <section
          ref="stepPanel"
          class="release-review"
          tabindex="-1"
          :aria-label="reviewStep === 'workspace' && releasePreview.imageReference ? '镜像确认' : reviewLabels[reviewStep]"
        >
          <template v-if="reviewStep === 'workspace'">
            <dl v-if="releasePreview.imageReference" class="release-workspace">
              <div><dt>导入镜像</dt><dd><code>{{ releasePreview.imageReference }}</code></dd></div>
              <div><dt>服务</dt><dd>{{ releasePreview.configId ? "更新同编码服务" : "创建服务" }}</dd></div>
            </dl>
            <dl v-else class="release-workspace">
              <div><dt>部署路径</dt><dd><code>{{ releasePreview.deployPath || "未配置" }}</code></dd></div>
              <div><dt>命令工作目录</dt><dd><code>{{ releasePreview.workingDirectory || "使用部署路径" }}</code></dd></div>
            </dl>
            <div
              v-for="change in releasePreview.workspacePathChanges.filter((item) => ['/deployPath', '/workingDirectory'].includes(item.field))"
              :key="change.field"
              class="release-original-path muted"
            >
              {{ change.label }}原值 <code>{{ change.from }}</code>
            </div>
          </template>
          <template v-else-if="reviewStep === 'parameters'">
            <StatusNotice v-if="releasePreview.parameters.length && releasePreview.configId != null" variant="warning">
              新增 {{ releasePreview.parameters.length }} 项参数。请核对默认值，按需填写当前环境的服务值。
            </StatusNotice>
            <div v-if="releasePreview.parameters.length" class="release-parameter-list">
              <label v-for="parameter in releasePreview.parameters" :key="parameter.name" class="release-parameter">
                <span>
                  <code>{{ parameter.name }}</code>
                  <span v-if="releasePreview.configId != null" class="release-change">新增</span>
                  <small v-if="parameter.required" class="muted">启动必填</small>
                  <small v-if="parameter.label" class="muted release-parameter-label">{{ parameter.label }}</small>
                </span>
                <CredentialInput
                  :model-value="parameter.name in parameterValues ? parameterValues[parameter.name] ?? '' : parameter.value ?? ''"
                  :masked="parameter.secret"
                  :aria-label="'服务值 ' + parameter.name"
                  :placeholder="parameter.secret ? '填写目标环境的敏感值' : parameter.defaultValue || '填写服务值'"
                  @update:model-value="parameterValues[parameter.name] = $event || null"
                />
              </label>
            </div>
            <p v-else class="muted">此版本没有服务参数。</p>
          </template>
          <template v-else>
            <StatusNotice v-if="published" variant="success">
              <template v-if="releasePreview.imageReference">{{ published.message || "服务配置和镜像已导入，可在服务页面启动或更新容器。" }}</template>
              <template v-else>版本已登记。新增 {{ published.addedArtifacts }} 个资源包、{{ published.addedScripts }} 个脚本。</template>
            </StatusNotice>
            <label v-if="releaseArtifacts.length > 1" class="release-run-target">
              运行资源
              <select v-model="releaseArtifactEntry" :disabled="busy || active">
                <option value="" disabled>选择本次运行的资源</option>
                <option v-for="artifact in releaseArtifacts" :key="artifact.entry" :value="artifact.entry">
                  {{ artifact.name }} · {{ artifactSource(artifact) }} · {{ bytes(artifact.size) }}
                </option>
              </select>
            </label>
            <p v-else-if="releaseArtifacts.length" class="release-run-target">
              <span class="muted">运行资源</span>
              <code>{{ releaseArtifacts[0]?.name }}</code>
              <span v-if="releaseArtifacts[0]" class="muted">{{ artifactSource(releaseArtifacts[0]) }}</span>
            </p>
            <template v-if="releasePreview.scripts.length">
              <div class="delivery-targets release-targets">
                <DatabasePicker
                  v-model="connectionId"
                  label="执行数据源"
                  show-label
                  :disabled="active || busy || loading"
                  :options="connections.map((c) => ({ value: c.id, label: c.name, type: c.type, description: `${c.host}:${c.port}` }))"
                />
                <DatabasePicker
                  v-if="connection?.type === 'POSTGRESQL'"
                  v-model="database"
                  label="目标数据库"
                  show-label
                  :disabled="active || busy || targetLoading"
                  :options="databases.map((d) => ({ value: d, label: d }))"
                  @update:model-value="loadSchemas()"
                />
                <DatabasePicker
                  v-if="connection"
                  v-model="schema"
                  :label="connection.type === 'MYSQL' ? '目标数据库' : 'Schema'"
                  show-label
                  :disabled="active || busy || targetLoading"
                  :options="schemas.map((s) => ({ value: s, label: s }))"
                  schema
                />
              </div>
              <p v-if="loading || targetLoading" class="muted" role="status">正在读取数据库目标…</p>
              <p v-else-if="!connections.length && !loadFailure" class="muted">请先在数据库管理中配置数据源，也可以仅发布版本。</p>
              <div class="release-script-summary">
                <span>{{ releasePreview.scripts.length }} 个脚本<template v-if="releasePreview.scripts.some((row) => row.added)">，{{ releasePreview.scripts.filter((row) => row.added).length }} 个新增</template></span>
                <span class="muted">已选 {{ scriptsToExecute.length }}<template v-if="releasePreview.scripts.length > 100"> / 100</template></span>
              </div>
              <div class="table-wrap">
                <table class="release-script-table" aria-label="版本 SQL 脚本">
                  <thead><tr><th scope="col">执行</th><th scope="col">脚本</th><th scope="col">变更</th><th scope="col">操作</th></tr></thead>
                  <tbody>
                    <tr v-for="script in releasePreview.scripts" :key="script.name">
                      <td>
                        <input
                          v-model="packageSelection"
                          type="checkbox"
                          :value="script.name"
                          :aria-label="'选择执行 ' + script.name"
                          :disabled="active || busy || (scriptsToExecute.length >= 100 && !packageSelection.includes(script.name))"
                        />
                      </td>
                      <td><code>{{ script.name }}</code></td>
                      <td>
                        <span v-if="script.added || script.changed" class="release-change">{{ script.added ? "新增" : "已修改" }}</span>
                        <span v-else class="muted">无变更</span>
                      </td>
                      <td>
                        <button class="text-button" :disabled="!!scriptPreviewLoading" :aria-label="'查看 ' + script.name" @click="previewPackageScript(script)">
                          {{ scriptPreviewLoading === script.name ? "读取中…" : "查看" }}
                        </button>
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </template>
            <p v-else class="muted">此版本没有 SQL 脚本。</p>
          </template>
        </section>
      </template>
      <template v-else-if="mode === 'import' && importedWorkspace">
        <StatusNotice variant="success" role="status">
          {{ importedWorkspace.code }} 已导入，已按当前平台工作目录调整
          {{ importedWorkspace.changes.length }} 项路径配置。未启动服务，未执行 SQL。
        </StatusNotice>
        <details open class="delivery-workspace-changes">
          <summary>查看路径调整记录</summary>
          <ul class="delivery-results">
            <li v-for="change in importedWorkspace.changes" :key="change.field">
              <strong>{{ change.label }}</strong>
              <p class="muted">原路径：<code>{{ change.from }}</code></p>
              <p>当前路径：<code>{{ change.to }}</code></p>
            </li>
          </ul>
        </details>
      </template>
      <template v-else-if="mode === 'import'">
        <div class="publish-actions" role="group" aria-label="发布操作">
          <button
            v-for="item in publishActions"
            :key="item.key"
            type="button"
            :aria-pressed="publishAction === item.key"
            :disabled="busy"
            @click="selectPublishAction(item.key)"
          >
            {{ item.label }}
          </button>
        </div>
        <div
          class="delivery-drop"
          :class="{ dragging }"
          @dragenter.prevent="dragEnter"
          @dragover.prevent
          @dragleave.prevent="dragLeave"
          @drop.prevent="drop"
        >
          <Upload :size="28" aria-hidden="true" />
          <span class="muted">Ctrl+V 自动识别项目 JSON、代码包和版本 ZIP，确认后再提交</span>
          <strong>{{
            selectedFile?.name ?? (publishAction === "update" ? "拖拽或粘贴资源包到此处" : "拖拽文件到此处")
          }}</strong>
          <span class="muted">{{
            selectedFile ? bytes(selectedFile.size) : publishOption.hint
          }}</span>
          <button class="button" :disabled="busy" @click="input?.click()">
            {{ selectedFile ? "重新选择文件" : "选择文件" }}
          </button>
          <input
            ref="input"
            type="file"
            :accept="publishOption.accepts"
            hidden
            aria-label="选择发布文件"
            @change="inputChanged"
          />
        </div>
        <div v-if="packageUpload" class="release-upload-progress">
          <div role="status">
            <span>{{
              packageUpload === "checking-session" ? "正在检查登录会话"
                : packageUpload === "uploading" ? "正在上传"
                : publishAction === "update" ? "正在匹配服务并保存资源包" : "正在校验版本包"
            }}</span>
            <strong v-if="uploadProgress !== undefined">{{ uploadProgress }}%</strong>
          </div>
          <progress :value="uploadProgress" max="100" :aria-label="packageUpload === 'checking-session' ? '正在检查登录会话' : packageUpload === 'uploading' ? '文件上传进度' : '服务器正在处理文件'" />
        </div>
      </template>
      <template v-else-if="mode === 'scripts'">
        <section class="repository-schemas" aria-label="已关联 Schema" :aria-busy="schemaLoading">
          <div class="delivery-toolbar repository-toolbar">
            <button class="button" :disabled="busy || active" @click="schemaPickerOpen = true">
              <Link2 :size="15" aria-hidden="true" />关联 Schema
            </button>
            <input v-model="schemaSearch" type="search" aria-label="搜索已关联 Schema"
              placeholder="搜索 Schema 名称" @input="schemaPage = 1" />
            <button v-if="schemaBindings.length || manageSchemas" class="button" :disabled="busy || active"
              :aria-pressed="manageSchemas" @click="toggleSchemaManagement">
              {{ manageSchemas ? "完成管理" : "管理关联" }}
            </button>
            <button v-if="manageSchemas" class="button danger-text"
              :disabled="!bindingsToRemove.length || bindingsToRemove.length > 100 || busy || active" @click="removeBindings">
              解除关联（{{ bindingsToRemove.length }}）
            </button>
          </div>
          <StatusNotice v-if="schemaFailure" variant="error">{{ schemaFailure }}</StatusNotice>
          <div v-if="schemaBindings.length" class="repository-schema-grid">
            <template v-for="binding in schemaBindings" :key="binding.id">
              <label v-if="manageSchemas" class="repository-schema-button">
                <span class="repository-schema-name"><strong>{{ binding.schema }}</strong><small>{{ [binding.connectionName, binding.database].filter(Boolean).join(" / ") }}</small></span>
                <input v-model="bindingsToRemove" type="checkbox" :value="binding.id" :disabled="busy || active"
                  :aria-label="`选择关联 ${binding.schema} · ${binding.connectionName}`" />
              </label>
              <button v-else type="button" class="repository-schema-button"
                :aria-pressed="selectedBinding?.id === binding.id"
                :aria-label="`${selectedScripts.length ? '在 Schema 执行所选脚本' : '查看 Schema'} ${binding.schema} · ${binding.connectionName}`"
                :disabled="!binding.targetKey || schemaLoading || active || busy || selectedScripts.length > 100"
                :title="[binding.connectionName, binding.endpoint, binding.database, binding.schema].filter(Boolean).join(' / ')"
                @click="openSchema(binding)">
                <span class="repository-schema-name"><strong>{{ binding.schema }}</strong><small>{{ [binding.connectionName, binding.database].filter(Boolean).join(" / ") }}</small></span>
                <span v-if="binding.targetKey" class="repository-schema-progress" :aria-label="`已成功 ${binding.completed} / ${binding.total}`">
                  成功 {{ binding.completed }}/{{ binding.total }}
                  <Play v-if="selectedScripts.length" :size="13" aria-hidden="true" />
                </span>
                <span v-else class="repository-schema-progress">不可用</span>
              </button>
            </template>
          </div>
          <p v-else class="muted repository-schema-empty" :role="schemaLoading ? 'status' : undefined">
            {{ schemaLoading ? "正在加载 Schema…" : schemaSearch.trim() ? "没有匹配的 Schema" : "暂无关联 Schema" }}
          </p>
          <nav v-if="schemaPages > 1" class="repository-pagination" aria-label="已关联 Schema 分页">
            <span>共 {{ schemaTotal }} 项</span>
            <button class="button small" :disabled="schemaPage <= 1 || schemaLoading" @click="schemaPage--">上一页</button>
            <span>第 {{ schemaPage }} / {{ schemaPages }} 页</span>
            <button class="button small" :disabled="schemaPage >= schemaPages || schemaLoading" @click="schemaPage++">下一页</button>
          </nav>
        </section>
        <div class="delivery-toolbar repository-toolbar">
          <input v-model="scriptSearch" type="search" aria-label="搜索脚本名称" placeholder="搜索脚本名称" />
          <select v-if="repositoryTargetReady" v-model="scriptStatus" aria-label="筛选脚本执行状态">
            <option value="all">全部状态</option>
            <option v-for="state in ['NOT_EXECUTED', 'SUCCESS', 'FAILED', 'INTERRUPTED', 'NOT_RUN', 'PENDING', 'RUNNING']" :key="state" :value="state">
              {{ label(state) }}
            </option>
          </select>
          <button class="icon-button" aria-label="刷新脚本状态" title="刷新脚本状态" @click="refresh" :disabled="loading">
            <RefreshCw :size="16" aria-hidden="true" />
          </button>
          <button
            v-if="auth.fullCapabilities"
            class="button delivery-upload-toggle"
            :aria-expanded="uploadExpanded"
            :aria-controls="sqlUploadPanelId"
            :aria-label="uploadExpanded ? '收起 SQL 上传区' : '展开 SQL 上传区'"
            @click="uploadExpanded = !uploadExpanded"
            @dragenter.prevent="uploadExpanded = true"
          >
            <Upload :size="15" aria-hidden="true" />上传脚本
            <ChevronDown
              :size="15"
              :class="{ expanded: uploadExpanded }"
              aria-hidden="true"
            />
          </button>
        </div>
        <section
          v-if="auth.fullCapabilities"
          v-show="uploadExpanded"
          :id="sqlUploadPanelId"
          class="delivery-upload-panel"
          aria-label="SQL 上传面板"
        >
          <div
            class="delivery-drop delivery-sql-drop"
            :class="{ dragging, 'is-disabled': busy || active }"
            role="group"
            aria-label="SQL 脚本上传区"
            @dragenter.prevent="dragEnter"
            @dragover.prevent
            @dragleave.prevent="dragLeave"
            @drop.prevent="drop"
          >
            <LoaderCircle
              v-if="busy"
              class="sql-upload-spinner"
              :size="26"
              aria-hidden="true"
            />
            <Upload v-else :size="26" aria-hidden="true" />
            <strong role="status">{{
              busy
                ? "正在上传 SQL…"
                : dragging
                  ? "松开以上传 SQL 文件"
                  : "拖拽 SQL 文件到此处，或直接粘贴"
            }}</strong>
            <div class="delivery-upload-actions">
              <button
                class="button"
                :disabled="busy || active"
                @click="input?.click()"
              >
                <Upload :size="15" aria-hidden="true" />上传 SQL
              </button>
              <button
                class="button"
                :disabled="busy || active"
                @click="editSqlText()"
              >
                <ClipboardPaste :size="15" aria-hidden="true" />粘贴 SQL 文本
              </button>
            </div>
            <input
              ref="input"
              type="file"
              accept=".sql"
              multiple
              hidden
              aria-label="上传仓库 SQL"
              @change="inputChanged"
            />
          </div>
          <form
            v-if="sqlDraft"
            class="delivery-sql-draft"
            aria-label="保存 SQL 文本"
            @submit.prevent="saveSqlText"
          >
            <label
              >脚本文件名<input
                v-model="sqlDraft.name"
                aria-label="脚本文件名"
                placeholder="例如 001-init.sql"
                :disabled="busy || active"
                required
            /></label>
            <label
              >SQL 内容<textarea
                ref="sqlTextInput"
                v-model="sqlDraft.content"
                aria-label="SQL 内容"
                rows="7"
                placeholder="在此粘贴 SQL 文本，确认文件名后上传到仓库"
                :disabled="busy || active"
                spellcheck="false"
                required
              />
            </label>
            <div class="delivery-upload-actions">
              <button
                type="button"
                class="button"
                :disabled="busy || active"
                @click="closeSqlDraft"
              >
                取消
              </button>
              <button
                type="submit"
                class="button primary"
                :disabled="
                  busy ||
                  active ||
                  !sqlDraft.name.trim() ||
                  !sqlDraft.content.trim()
                "
              >
                {{ busy ? "正在保存…" : "保存到仓库" }}
              </button>
            </div>
          </form>
        </section>
        <div class="delivery-toolbar repository-selection">
          <button
            class="button"
            :disabled="active || busy || !repositoryTargetReady || !pendingScripts.length"
            @click="selectPending"
          >
            选择未执行脚本</button
          ><span :class="selectedScripts.length > 100 ? 'danger-text' : 'muted'">
            已选 {{ selectedScripts.length }} 项<template v-if="selectedScripts.length > 100"> · 每批最多 100 项</template>
          </span>
          <span v-if="repositoryTargetReady" class="repository-stats muted" aria-label="目标执行统计">
            <strong>{{ selectedBinding?.schema }}</strong> · 成功 {{ executedScripts }} / {{ scripts.length
            }}<template v-if="failedScripts"> · 异常 {{ failedScripts }}</template>
          </span>
        </div>
        <div v-if="loading && !scripts.length" role="status">正在加载仓库…</div>
        <div v-else-if="visibleScripts.length" class="table-wrap repository-table">
          <table>
            <thead>
              <tr>
                <th>
                  <input
                    type="checkbox"
                    aria-label="选择本页脚本"
                    :checked="pageSelected"
                    :indeterminate="pagePartiallySelected"
                    :disabled="active || busy"
                    @change="toggleVisibleScripts"
                  />
                </th>
                <th>SQL 脚本</th>
                <th>大小</th>
                <th>选定目标状态</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in visibleScripts" :key="row.script.id">
                <td>
                  <input
                    v-model="selectedScripts"
                    type="checkbox"
                    :value="row.script.id"
                    :aria-label="'选择 ' + row.script.fileName"
                    :disabled="active || busy"
                  />
                </td>
                <td>
                  <code>{{ row.script.fileName }}</code>
                </td>
                <td>{{ bytes(row.script.size) }}</td>
                <td>
                  <span v-if="repositoryTargetReady"
                    :class="{
                      'danger-text': ['FAILED', 'INTERRUPTED'].includes(
                        row.state,
                      ),
                    }"
                    >{{ label(row.state) }}</span><span v-else class="muted">—</span><small
                    v-if="repositoryTargetReady && row.executed && row.state !== 'SUCCESS'"
                    class="muted"
                  >
                    / 曾成功执行</small
                  >
                </td>
                <td>
                  <div class="delivery-script-actions">
                    <button
                      class="icon-button"
                      :aria-label="`预览 ${row.script.fileName}`"
                      title="预览 SQL"
                      @click="showPreview(row)"
                    >
                      <Eye :size="17" aria-hidden="true" />
                    </button>
                    <a
                      class="icon-button"
                      :href="`/api/v2${endpoint}/sql-scripts/${row.script.id}/download`"
                      :aria-label="`下载 ${row.script.fileName}`"
                      title="下载 SQL"
                      :download="row.script.fileName"
                    >
                      <Download :size="17" aria-hidden="true" />
                    </a>
                    <button
                      v-if="auth.fullCapabilities"
                      type="button"
                      class="icon-button danger-text"
                      :aria-label="`删除 ${row.script.fileName}`"
                      title="删除 SQL"
                      :disabled="loading || busy || active || !!deletingScript"
                      :aria-busy="deletingScript === row.script.id && busy"
                      @click="deleteScript(row)"
                    >
                      <LoaderCircle v-if="deletingScript === row.script.id && busy" :size="17" class="spin" aria-hidden="true" />
                      <Trash2 v-else :size="17" aria-hidden="true" />
                    </button>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <p v-else-if="scripts.length" class="delivery-empty">没有匹配的脚本</p>
        <p v-else class="delivery-empty">
          <FileCode2 :size="20" />仓库暂无脚本
        </p>
        <nav v-if="scriptPages > 1" class="repository-pagination" aria-label="脚本分页">
          <button class="button small" :disabled="scriptPage <= 1" @click="scriptPage--">上一页</button>
          <span>第 {{ scriptPage }} / {{ scriptPages }} 页</span>
          <button class="button small" :disabled="scriptPage >= scriptPages" @click="scriptPage++">下一页</button>
        </nav>
        <details v-if="batch" :open="active || batch.state === 'FAILED'" aria-live="polite">
          <summary>最近批次 · {{ label(batch.state) }}</summary>
          <ul class="delivery-results">
            <li v-for="row in batch.executions" :key="row.id">
              <code>{{ scriptName(row.scriptId) }}</code><span>{{
                label(row.state)
              }}</span>
              <p v-if="row.error" class="danger-text">{{ row.error }}</p>
            </li>
          </ul>
        </details>
        <details v-if="history.length">
          <summary>执行历史（最近 {{ history.length }} 条）</summary>
          <ul class="delivery-results">
            <li v-for="row in history" :key="row.id">
              <code>{{ scriptName(row.scriptId) }}</code><span>{{
                label(row.state)
              }}</span
              ><small class="muted"
                >{{
                  connections.find((c) => c.id === row.connectionId)?.name ||
                  row.connectionId
                }}
                / {{ row.databaseName || "默认数据库" }} /
                {{ row.schemaName || "默认 Schema" }}</small
              >
              <p v-if="row.error" class="danger-text">{{ row.error }}</p>
            </li>
          </ul>
        </details>
        <section v-if="preview">
          <div class="delivery-toolbar">
            <h3>{{ preview.name }}</h3>
            <button class="text-button" @click="preview = undefined">
              关闭预览
            </button>
          </div>
          <pre class="delivery-preview">{{ preview.content }}</pre>
        </section>
      </template>
      <template v-else>
        <div
          v-if="auth.fullCapabilities"
          class="page-tabs delivery-tabs"
          role="tablist"
          aria-label="版本管理"
          @keydown.right="
            switchReleaseTab(
              releaseTab === 'create' ? 'artifacts' : 'create',
              $event,
            )
          "
          @keydown.left="
            switchReleaseTab(
              releaseTab === 'create' ? 'artifacts' : 'create',
              $event,
            )
          "
          @keydown.home="switchReleaseTab('create', $event)"
          @keydown.end="switchReleaseTab('artifacts', $event)"
        >
          <button
            id="release-tab-create"
            role="tab"
            type="button"
            :class="{ active: releaseTab === 'create' }"
            :aria-selected="releaseTab === 'create'"
            :tabindex="releaseTab === 'create' ? 0 : -1"
            aria-controls="release-panel-create"
            @click="switchReleaseTab('create')"
          >
            创建版本
          </button>
          <button
            id="release-tab-artifacts"
            role="tab"
            type="button"
            :class="{ active: releaseTab === 'artifacts' }"
            :aria-selected="releaseTab === 'artifacts'"
            :tabindex="releaseTab === 'artifacts' ? 0 : -1"
            aria-controls="release-panel-artifacts"
            @click="switchReleaseTab('artifacts')"
          >
            制品管理
          </button>
        </div>
        <section
          v-if="auth.fullCapabilities"
          v-show="releaseTab === 'create'"
          id="release-panel-create"
          role="tabpanel"
          aria-labelledby="release-tab-create"
          class="delivery-release-panel"
        >
          <p class="muted">
            <template v-if="dockerRelease">将当前配置引用的本地镜像、服务配置和仓库 SQL 打包为 ZIP。镜像归档上限为 500 MiB。</template>
            <template v-else>选取本服务资源包，连同脱敏服务配置 JSON 和全部 SQL 仓库脚本打包。制品存于 artifact/{{ project?.code }}/，不会触发部署。</template>
          </p>
          <form
            id="project-release-form"
            class="delivery-release-form"
            @submit.prevent="createRelease"
          >
            <label
              >版本号<input
                v-model="version"
                required
                maxlength="64"
                pattern="[A-Za-z0-9][A-Za-z0-9._-]{0,63}"
                placeholder="例如 1.0.0"
                :disabled="busy"
            /></label>
            <fieldset v-if="!dockerRelease">
              <legend>选择版本资源包</legend>
              <div
                v-if="projectArtifacts.length"
                class="table-wrap release-artifact-list"
              >
                <table aria-label="选择版本资源包">
                  <thead>
                    <tr>
                      <th scope="col">资源包名称</th>
                      <th scope="col" class="release-artifact-size">大小</th>
                      <th scope="col" class="release-artifact-time">
                        上传时间
                      </th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="artifact in projectArtifacts" :key="artifact.id">
                      <td>
                        <label class="checkbox-label">
                          <input
                            v-model="selectedArtifacts"
                            type="checkbox"
                            :value="artifact.id"
                            :disabled="busy"
                            :aria-label="
                              [artifact.name, artifactSource(artifact), artifact.uploadTimeText]
                                .filter(Boolean)
                                .join(' · ')
                            "
                          />
                          <span class="release-artifact-name">
                            {{ artifact.name }}
                            <small class="muted" :title="artifact.gitCommit || undefined">{{ artifactSource(artifact) }}</small>
                          </span>
                        </label>
                      </td>
                      <td class="release-artifact-size">
                        {{ bytes(artifact.size) }}
                      </td>
                      <td class="release-artifact-time">
                        {{ artifact.uploadTimeText || "—" }}
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
              <p v-if="!projectArtifacts.length" class="muted">
                还没有资源包，请先到部署资源上传并关联当前服务。
              </p>
            </fieldset>
          </form>
        </section>
        <section
          v-show="releaseTab === 'artifacts'"
          id="release-panel-artifacts"
          :role="auth.fullCapabilities ? 'tabpanel' : undefined"
          :aria-labelledby="auth.fullCapabilities ? 'release-tab-artifacts' : undefined"
          class="delivery-release-panel"
        >
          <p v-if="auth.fullCapabilities" class="muted">
            下载时选择依赖打包方式，进度和结果可在后台任务中查看。
          </p>
          <div v-if="loading && !releases.length" role="status">
            正在加载版本…
          </div>
          <div v-else-if="releases.length" class="table-wrap delivery-release-table">
            <table>
              <thead>
                <tr>
                  <th>版本</th>
                  <th>ZIP 文件</th>
                  <th>大小</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="release in releases" :key="release.id">
                  <td>
                    <strong>{{ release.version }}</strong>
                  </td>
                  <td>
                    <code>{{ release.fileName }}</code>
                  </td>
                  <td>{{ bytes(release.size) }}</td>
                  <td>
                    <div class="delivery-release-actions">
                      <button
                        v-if="auth.fullCapabilities"
                        class="icon-button"
                        :disabled="busy || loading || !!deletingRelease"
                        @click="selectDependencyDownload(release)"
                        :aria-label="`下载 ${release.version}`"
                        :title="`下载 ${release.version}`"
                      >
                        <Download :size="16" />
                      </button>
                      <a
                        v-else
                        class="icon-button"
                        :href="`/api/v2${endpoint}/releases/${release.id}/download`"
                        :aria-label="`下载 ${release.version}`"
                        :title="`下载 ${release.version}`"
                        :download="release.fileName"
                      >
                        <Download :size="16" />
                      </a>
                      <button
                        class="icon-button danger-text"
                        :disabled="busy || loading || !!deletingRelease"
                        @click="deleteRelease(release)"
                        :aria-label="`删除 ${release.version}`"
                        :title="`删除 ${release.version}`"
                        :aria-busy="deletingRelease === release.id && busy"
                      >
                        <LoaderCircle v-if="deletingRelease === release.id && busy" :size="16" class="spin" />
                        <Trash2 v-else :size="16" />
                      </button>
                    </div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else class="delivery-empty">
            <Package :size="26" />尚未创建版本；创建后可随时下载 ZIP。
          </p>
        </section>
      </template>
      <template v-if="mode === 'import' && releasePreview">
        <section v-if="preview" ref="packageScriptPreview" tabindex="-1" :aria-label="'查看 ' + preview.name">
          <div class="delivery-toolbar">
            <h3>{{ preview.name }}</h3>
            <button class="text-button" @click="preview = undefined">关闭预览</button>
          </div>
          <pre class="delivery-preview">{{ preview.content }}</pre>
        </section>
        <section v-if="batch" aria-live="polite">
          <h3>执行结果 · {{ label(batch.state) }}</h3>
          <ul class="delivery-results">
            <li v-for="row in batch.executions" :key="row.id">
              <code>{{ scriptName(row.scriptId) }}</code><span>{{ label(row.state) }}</span>
              <p v-if="row.error" class="danger-text">{{ row.error }}</p>
            </li>
          </ul>
        </section>
      </template>
    </div>
    <template #footer>
      <button v-if="packageUpload === 'uploading'" class="button" @click="cancelReleaseUpload">取消上传</button>
      <button v-else class="button" :disabled="busy" @click="close">
        {{ active ? "关闭（后台继续执行）" : importedWorkspace || published ? "完成" : "关闭" }}
      </button>
      <template v-if="mode === 'import' && releasePreview">
        <button v-if="!published" class="button" :disabled="busy" @click="stepIndex > 0 ? goToReviewStep(stepIndex - 1) : restartReview()">
          {{ stepIndex > 0 ? "上一步" : "返回上传" }}
        </button>
        <button v-if="reviewStep !== 'scripts'" class="button primary" @click="goToReviewStep(stepIndex + 1)">
          确认并继续
        </button>
        <template v-else>
          <button
            v-if="!published"
            class="button"
            :class="{ primary: !scriptsToExecute.length && !releaseCanRun }"
            :disabled="busy"
            @click="publishOnly"
          >
            {{ busy ? "正在登记…" : releasePreview.imageReference ? "导入项目和镜像" : releaseArtifacts.length ? "仅登记" : scriptsToExecute.length ? "仅发布" : "确认发布" }}
          </button>
          <button
            v-if="releasePreview.scripts.length && (published || scriptsToExecute.length) && !(releaseSqlComplete && releaseArtifacts.length)"
            class="button primary"
            :disabled="!targetReady || !scriptsToExecute.length || busy || active"
            @click="execute"
          >
            <Play :size="15" aria-hidden="true" />{{ active ? "正在执行…" : published ? "执行所选脚本" : "登记并执行 SQL" }}
          </button>
          <button
            v-if="releaseArtifacts.length && (!scriptsToExecute.length || releaseSqlComplete)"
            class="button primary"
            :disabled="!releaseCanRun || busy || active"
            @click="runRelease"
          >
            <Play :size="15" aria-hidden="true" />{{ busy ? "正在提交…" : published ? "运行版本" : "发布并运行" }}
          </button>
        </template>
      </template>
      <button
        v-else-if="mode === 'import' && !importedWorkspace"
        class="button primary"
        :disabled="!selectedFile || busy"
        @click="submitPackage"
      >
        <Upload :size="15" />{{
          busy
            ? packageUpload ? "正在处理…" : publishAction === "update" ? "正在提交更新…" : "正在创建…"
            : publishAction === "release" ? "上传并检查"
              : publishAction === "update" ? uploadedResource ? "重新提交更新" : "上传并更新"
                : "从 JSON 创建项目"
        }}
      </button>
      <button
        v-else-if="mode === 'releases' && auth.fullCapabilities && releaseTab === 'create'"
        class="button primary"
        type="submit"
        form="project-release-form"
        :disabled="!version.trim() || (!dockerRelease && !selectedArtifacts.length) || busy"
      >
        <Package :size="15" />{{ busy ? "正在打包…" : "创建版本 ZIP" }}
      </button>
    </template>
  </Modal>
  <SqlSchemaPicker
    v-if="schemaPickerOpen"
    :endpoint="schemaEndpoint"
    :connections="connections"
    @close="schemaPickerOpen = false"
    @saved="bindingsSaved"
  />
  <Modal
    v-if="downloadOpen"
    :title="`下载制品 · ${targetRelease?.version}`"
    @close="closeDownload"
  >
    <div class="dependency-download-dialog" :aria-busy="exportStarting">
      <StatusNotice v-if="downloadFailure" variant="error">{{
        downloadFailure
      }}</StatusNotice>
      <fieldset class="dependency-options" :disabled="exportStarting">
        <legend>依赖打包方式</legend>
        <label
          ><input
            v-model="dependencyMode"
            type="radio"
            value="NONE"
            name="dependency-mode"
          />
          <span
            ><strong>不带依赖</strong
            ><small>业务资源、服务配置和 SQL；接收端自行准备依赖。</small></span
          ></label
        >
        <label
          ><input
            v-model="dependencyMode"
            type="radio"
            value="FULL"
            name="dependency-mode"
          />
          <span
            ><strong>带完整依赖</strong
            ><small
              >包含运行镜像所需的全部依赖，适合首次部署或离线迁移。</small
            ></span
          ></label
        >
        <label
          ><input
            v-model="dependencyMode"
            type="radio"
            value="DELTA"
            name="dependency-mode"
            :disabled="baseReleases.length === 0"
          />
          <span
            ><strong>带增量依赖</strong
            ><small>{{
              baseReleases.length
                ? "包含完整业务资源和新增依赖，接收端须已部署所选前置版本。"
                : "至少创建两个版本后可用。"
            }}</small></span
          ></label
        >
      </fieldset>
      <label v-if="dependencyMode === 'DELTA'" class="dependency-base"
        >前置版本
        <select v-model="baseReleaseId" :disabled="exportStarting">
          <option value="" disabled>请选择已部署的前置版本</option>
          <option v-for="item in baseReleases" :key="item.id" :value="item.id">
            {{ item.version }}
          </option>
        </select>
      </label>
      <label v-if="dependencyMode !== 'NONE'" class="dependency-base">
        目标架构
        <select v-model="dependencyPlatform" :disabled="exportStarting">
          <option value="linux/amd64">X86</option>
          <option value="linux/arm64">ARM</option>
        </select>
      </label>
      <p v-if="dependencyMode !== 'NONE' && dependencyPlatform === 'linux/arm64'" class="muted">
        可在<RouterLink class="text-link" to="/settings">环境准备</RouterLink>导入对应的 ARM64 Python 基础镜像。
      </p>
      <p v-if="dependencyMode !== 'NONE'" class="muted">
        依赖打包适用于包含 pyproject.toml 与 uv.lock 的单个 Python TAR
        资源包，使用服务配置的运行镜像。
      </p>
      <p class="muted">
        提交后在后台准备，关闭弹窗后任务继续执行。完成后从后台任务下载 ZIP。
      </p>
    </div>
    <template #footer>
      <button
        class="button"
        :disabled="exportStarting"
        @click="closeDownload"
      >
        取消
      </button>
      <button
        class="button primary"
        :disabled="!exportReady || exportStarting"
        @click="startDependencyDownload"
      >
        {{ exportStarting ? "正在提交…" : "确认下载" }}
      </button>
    </template>
  </Modal>
</template>

<style scoped>
.release-artifact-name { overflow-wrap: anywhere; }
.release-artifact-name small { display: block; }
</style>

<style scoped>
.delivery-tabs {
  margin: 0;
}
.delivery-release-panel,
.dependency-download-dialog {
  display: grid;
  gap: 18px;
  min-width: 0;
}
.dependency-options {
  border: 0;
  padding: 0;
  margin: 0;
  display: grid;
  gap: 4px;
}
.dependency-options legend {
  margin-bottom: 12px;
  font-weight: 600;
}
.dependency-options label {
  display: flex;
  flex-direction: row;
  gap: 12px;
  padding: 12px 0;
  align-items: flex-start;
  cursor: pointer;
}
.dependency-options input {
  width: 16px;
  height: 16px;
  min-height: 0;
  padding: 0;
  margin: 3px 0 0;
  flex-shrink: 0;
  accent-color: var(--blue);
}
.dependency-options strong {
  font-size: 14px;
}
.dependency-options span {
  min-width: 0;
  display: grid;
  gap: 4px;
}
.dependency-options small {
  color: var(--muted);
  line-height: 1.6;
}
.dependency-options label:has(input:disabled) {
  opacity: 0.6;
  cursor: default;
}
.dependency-base {
  display: grid;
  gap: 8px;
}
.dependency-download-dialog p {
  margin: 0;
  line-height: 1.7;
}
.delivery-content {
  display: grid;
  gap: 18px;
  min-width: 0;
}
.delivery-content p {
  margin: 0;
  line-height: 1.7;
  overflow-wrap: anywhere;
}
.delivery-toolbar {
  display: flex;
  gap: 12px;
  align-items: center;
  flex-wrap: wrap;
}
.delivery-toolbar > p {
  flex: 1;
  min-width: 220px;
}
.repository-help {
  position: relative;
}
.repository-help-panel {
  position: absolute;
  z-index: 2;
  inset-block-start: calc(100% + 8px);
  inset-inline-end: 0;
  inline-size: min(320px, calc(100vw - 108px));
  max-block-size: calc(100dvh - 130px);
  overflow: auto;
  padding: 12px 14px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--surface);
  box-shadow: 0 8px 20px #17274924;
}
.repository-help-panel p {
  margin: 8px 0 0;
  font-size: 12px;
  line-height: 1.55;
  overflow-wrap: anywhere;
}
.repository-content {
  gap: 12px;
}
.repository-schemas {
  display: grid;
  gap: 8px;
  min-width: 0;
  padding-block-end: 12px;
  border-block-end: 1px solid var(--line);
}
.repository-schema-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(min(100%, 220px), 1fr));
  gap: 8px;
}
.repository-schema-button {
  display: flex;
  flex-direction: row;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  min-width: 0;
  padding: 8px 10px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--surface);
  text-align: start;
}
.repository-schema-button:hover:not(:disabled),
.repository-schema-button:has(input:checked) {
  border-color: #a8bafa;
}
.repository-schema-button[aria-pressed="true"],
.repository-schema-button:has(input:checked) {
  background: var(--feedback-info-bg);
  border-color: var(--blue);
}
.repository-schema-button input {
  flex: none;
}
.repository-schema-name {
  display: grid;
  gap: 2px;
  min-width: 0;
  overflow-wrap: anywhere;
  line-height: 1.3;
}
.repository-schema-name strong {
  color: #243047;
  font-size: 13px;
}
.repository-schema-name small,
.repository-schema-progress,
.repository-schema-empty {
  font-size: 12px;
  color: var(--muted);
}
.repository-schema-progress {
  display: flex;
  flex: none;
  align-items: center;
  white-space: nowrap;
  gap: 5px;
}
.repository-toolbar,
.repository-selection {
  gap: 8px;
}
.repository-toolbar input {
  flex: 1 1 180px;
}
.repository-table th,
.repository-table td {
  padding: 6px 12px;
}
.repository-stats {
  margin-inline-start: auto;
}
.repository-pagination {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
  color: var(--muted);
  font-size: 12px;
}
@media (max-width: 520px) {
  .repository-schemas > .repository-toolbar {
    display: grid;
    grid-template-columns: auto minmax(0, 1fr) auto;
  }
  .repository-schema-grid {
    grid-template-columns: repeat(auto-fill, minmax(min(100%, 136px), 1fr));
  }
  .repository-schema-button {
    padding: 6px 8px;
  }
}
.delivery-targets {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(180px, 1fr));
  gap: 12px;
}
.release-heading {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 4px 12px;
  overflow-wrap: anywhere;
}
.release-heading strong {
  font-size: 17px;
}
.publish-actions {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
}
.publish-actions button {
  padding: 10px 6px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--surface);
  font-weight: 600;
  text-align: center;
}
.publish-actions button[aria-pressed="true"] {
  color: var(--blue);
  border-color: var(--blue);
  background: var(--feedback-info-bg);
}
.release-run-target {
  display: flex;
  flex-flow: row wrap;
  align-items: center;
  gap: 8px 12px;
  min-width: 0;
}
.release-run-target select {
  flex: 1 1 200px;
  min-width: 0;
  width: auto;
}
.release-run-target code {
  overflow-wrap: anywhere;
}
.release-steps {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin: 0;
  padding: 0 0 16px;
  border-bottom: 1px solid var(--line);
  list-style: none;
}
.release-steps > li {
  display: flex;
  flex: 1 1 auto;
  align-items: center;
  gap: 8px;
  padding: 8px 10px;
  border-radius: 8px;
  color: var(--muted);
  white-space: nowrap;
}
.release-steps > li[aria-current] {
  color: var(--blue);
  background: var(--feedback-info-bg);
  font-weight: 650;
}
.release-step-marker {
  display: grid;
  width: 24px;
  height: 24px;
  place-items: center;
  border: 1px solid var(--line);
  border-radius: 50%;
  font-size: 12px;
}
[aria-current] .release-step-marker {
  color: white;
  background: var(--blue);
  border-color: var(--blue);
}
.done .release-step-marker {
  color: var(--success);
  background: var(--feedback-success-bg);
  border-color: var(--feedback-success-border);
}
.release-review {
  display: grid;
  gap: 14px;
  min-width: 0;
}
.release-workspace {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(240px, 100%), 1fr));
  gap: 12px;
  margin: 0;
}
.release-workspace > div {
  padding: 12px;
  border: 1px solid var(--line);
  border-radius: 8px;
}
.release-workspace dt {
  margin-bottom: 6px;
  font-weight: 600;
}
.release-workspace dd {
  margin: 0;
}
.release-workspace dd,
.release-original-path {
  overflow-wrap: anywhere;
}
.release-parameter-list {
  display: grid;
}
.release-parameter-list .release-parameter {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  align-items: center;
  gap: 6px 16px;
  min-width: 0;
  padding-block: 10px;
  border-bottom: 1px solid var(--line);
}
.release-parameter > span {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 8px;
  overflow-wrap: anywhere;
}
.release-parameter-label {
  flex-basis: 100%;
}
.release-parameter input {
  min-width: 0;
}
.release-change {
  display: inline-block;
  padding: 2px 6px;
  border-radius: 4px;
  color: var(--feedback-warning);
  background: var(--feedback-warning-bg);
  font-size: 12px;
  font-weight: 600;
  white-space: nowrap;
}
.release-targets {
  padding: 12px;
  border: 1px solid var(--line);
  border-radius: 8px;
}
.release-targets :deep(.database-picker-trigger) {
  width: 100%;
  min-width: 0;
}
.release-script-summary,
.release-upload-progress > div {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.release-script-summary {
  font-size: 13px;
}
.release-script-table th:first-child,
.release-script-table td:first-child,
.release-script-table th:nth-child(n + 3),
.release-script-table td:nth-child(n + 3) {
  width: 1%;
  white-space: nowrap;
}
.release-script-table td:nth-child(2) {
  overflow-wrap: anywhere;
}
.release-script-table input {
  accent-color: var(--blue);
}
.release-upload-progress {
  display: grid;
  gap: 8px;
}
.release-upload-progress progress {
  width: 100%;
  height: 8px;
  accent-color: var(--blue);
}
@media (max-width: 520px) {
  :global(.modal:has(.release-review) .modal-footer) {
    flex-wrap: wrap;
  }
  .release-steps {
    gap: 4px;
  }
  .release-steps > li {
    flex: 0 0 auto;
    padding: 4px 6px;
    font-size: 12px;
  }
  .release-parameter-list .release-parameter {
    grid-template-columns: minmax(0, 1fr);
  }
  .release-script-table :is(th, td) {
    padding-inline: 8px;
  }
}
.delivery-drop {
  display: grid;
  justify-items: center;
  gap: 12px;
  padding: 32px 16px;
  border: 1px dashed var(--line);
  border-radius: 12px;
  text-align: center;
  overflow-wrap: anywhere;
}
.delivery-upload-panel {
  display: grid;
  gap: 18px;
}
.delivery-upload-toggle .expanded {
  transform: rotate(180deg);
}
.delivery-sql-drop {
  gap: 10px;
  padding: 22px 16px;
}
.delivery-sql-drop.is-disabled {
  color: var(--muted);
  border-style: solid;
}
.delivery-upload-actions,
.delivery-script-actions,
.delivery-release-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.delivery-upload-actions {
  justify-content: center;
}
.delivery-script-actions,
.delivery-release-actions {
  flex-wrap: nowrap;
}
.delivery-release-table th:last-child,
.delivery-release-table td:last-child {
  position: sticky;
  right: 0;
  background: var(--surface);
  box-shadow: -1px 0 var(--line);
}
.delivery-release-table th:last-child {
  background: #f8faff;
}
.delivery-script-actions .icon-button {
  min-width: 34px;
  min-height: 34px;
}
.delivery-sql-draft,
.delivery-sql-draft > label {
  display: grid;
  gap: 8px;
  min-width: 0;
}
.delivery-sql-draft {
  gap: 14px;
}
.delivery-sql-draft textarea {
  min-width: 0;
  max-width: 100%;
  resize: vertical;
  font-family: "IBM Plex Mono", monospace;
}
.delivery-sql-draft .delivery-upload-actions {
  justify-content: flex-end;
}
.delivery-sql-draft .delivery-upload-actions > span {
  flex: 1 1 220px;
}
.sql-upload-spinner {
  animation: sql-upload-spin 1s linear infinite;
}
@keyframes sql-upload-spin {
  to {
    transform: rotate(360deg);
  }
}
@media (prefers-reduced-motion: reduce) {
  .sql-upload-spinner {
    animation: none;
  }
}
.delivery-drop.dragging {
  background: var(--feedback-info-bg);
  border-color: var(--blue);
}
.delivery-empty {
  display: flex;
  gap: 12px;
  align-items: center;
  padding: 24px 0;
  color: var(--muted);
}
.delivery-release-form {
  display: grid;
  gap: 16px;
}
.delivery-release-form > label {
  display: grid;
  gap: 8px;
}
.delivery-release-form fieldset {
  min-width: 0;
  margin: 0;
  border: 1px solid var(--line);
  border-radius: 10px;
  padding: 14px;
}
.delivery-release-form .checkbox-label {
  padding: 8px 0;
  overflow-wrap: anywhere;
}
.delivery-release-form > fieldset {
  min-width: 0;
}
.release-artifact-list {
  margin: 0;
  min-width: 0;
  max-height: 280px;
  overflow: auto;
}
.release-artifact-list table {
  min-width: 560px;
  table-layout: fixed;
}
.release-artifact-list .checkbox-label {
  display: flex;
  width: 100%;
  min-width: 0;
}
.release-artifact-list .checkbox-label span {
  min-width: 0;
  white-space: normal;
  overflow-wrap: anywhere;
}
.release-artifact-size {
  width: 96px;
  white-space: nowrap;
}
.release-artifact-time {
  width: 176px;
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}
.delivery-preview {
  margin: 0;
  max-height: 340px;
  overflow: auto;
  padding: 16px;
  border: 1px solid var(--line);
  border-radius: 10px;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  font-size: 12px;
}
.delivery-workspace-changes {
  margin-top: 16px;
}
.delivery-workspace-changes summary {
  cursor: pointer;
}
.delivery-workspace-changes code {
  overflow-wrap: anywhere;
}
.delivery-results {
  margin: 12px 0 0;
  padding: 0;
  list-style: none;
  max-height: 300px;
  overflow: auto;
}
.delivery-results li {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
  padding: 10px 0;
  border-bottom: 1px solid var(--line);
}
.delivery-results li > p {
  width: 100%;
}
.delivery-content td code {
  overflow-wrap: anywhere;
  word-break: break-word;
}
</style>
