import { renderProjectCommand, type CommandProfile } from "../../src/main/frontend/project-command";
import { invoke, isTauri } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { open } from "@tauri-apps/plugin-dialog";
import {
  createIcons,
  Folder,
  Package,
  Server,
  FileCode,
  FileText,
  Plus,
  RefreshCw,
  ArrowDownToLine,
  ArrowUpFromLine,
  Pencil,
  X,
  ArrowRight,
  Trash2,
  ExternalLink,
  Settings,
  SlidersHorizontal,
  ArrowLeft,
  Check,
  CircleAlert,
  Send,
  Monitor,
  GitBranch,
  FolderTree,
} from "lucide";
import type {
  McpStatus,
  SharedReleaseJob,
  Project,
  ProjectBinding,
  ScriptPreset,
  DeploymentCenter,
  ReleaseRecord,
  WorkbenchState,
  ArtifactInfo,
  DeployConfig,
  TaskStatus,
  BuildLog,
  View,
  Editor,
} from "./types";
import "@fontsource/geist/latin-400.css";
import "@fontsource/geist/latin-600.css";
import "@fontsource/ibm-plex-mono/latin-400.css";
import "./styles.css";
import {
  projectBindings,
} from "./parameters";

const root = document.querySelector<HTMLDivElement>("#app")!;
const icon = (name: string) =>
  `<i data-lucide="${name}" aria-hidden="true"></i>`;
const escape = (value: unknown = "") =>
  String(value ?? "").replace(
    /[&<>"']/g,
    (character) =>
      ({
        "&": "&amp;",
        "<": "&lt;",
        ">": "&gt;",
        '"': "&quot;",
        "'": "&#039;",
      })[character]!,
  );
const bytes = (value: number) =>
  value < 1048576
    ? `${Math.max(1, Math.round(value / 1024))} KB`
    : `${(value / 1048576).toFixed(1)} MB`;
const statusLabels: Record<string, string> = {
  PENDING: "等待发布",
  RUNNING: "发布中",
  SUCCESS: "发布成功",
  FAILED: "发布失败",
  INTERRUPTED: "已中断",
  TRACKING_ERROR: "正在重连",
  UNKNOWN: "结果待核实",
  AUTH_REQUIRED: "等待登录",
};
const terminal = (state: string) =>
  ["SUCCESS", "FAILED", "INTERRUPTED", "AUTH_REQUIRED"].includes(state);
let state: WorkbenchState = {
  projects: [],
  scripts: [],
  centers: [],
  releases: [],
};
let view: View = "workspace";
let centerId = "";
let projectId = "";
let cloudProjects: DeployConfig[] = [];
let cloudLoaded = false;
let cloudBusy = false;
let cloudError = "";
let editor: Editor | null = null;
let branchPicker: { projectId: string; centerId: string; branch: string; branches: string[]; loading: boolean; error: string } | null = null;
let worktreeDirectory = "";
let mcpStatus: McpStatus | null = null;
let mcpError = "";
type PlatformContext = {
  settings: { artifactName: string; uploadDirectory: string; startupCommand: string };
  status: { updateAllowed: boolean; configured: boolean; message: string };
  activity: { startedAt: number; records: { id: string; state: string; progress: number; message: string; createdAt: number; finishedAt?: number }[] };
};
let platformContext: PlatformContext | null = null;
let platformError = "";
let platformSubmission = "";
let platformBusy = false;
let platformUploading = false;
let platformArtifact = "";
let platformLogs = "";
let platformRecord = "";
let platformTimer: number | undefined;
let platformGeneration = 0;
let pendingPush: number | undefined;
const hasWorktree = (item: Project) => item.worktreeEnabled ?? item.sourceMode === "branch";
const isWorktree = (item: Project) => hasWorktree(item) && item.sourceMode === "branch";
function cancelPendingPush() { window.clearTimeout(pendingPush); pendingPush = undefined; }
let saving = false;
let busy = false;
let notificationTimer: number | undefined;
let notification: { message: string; error: boolean } | null = null;
let saveQueue = Promise.resolve();
const artifacts = new Map<string, ArtifactInfo>();
const catalogs = new Map<
  string,
  { baseUrl: string; projects: DeployConfig[] }
>();
let projectDraft: Project | null = null;
let applyToProjectId = "";
let busyProjectId = "";
const releaseStages = [
  ["prepare", "准备代码"], ["build", "执行打包"], ["verify", "校验制品"],
  ["upload", "上传制品"], ["deploy", "服务端部署"],
] as const;
type ReleaseStage = typeof releaseStages[number][0];
type ReleaseProgress = {
  id: string; projectId: string; projectName: string; centerId: string; centerName: string;
  phase: ReleaseStage; state: "idle" | "running" | "success" | "failed" | "tracking-error";
  message: string; logs: string[]; releaseId?: string; serverProgress?: number;
  createdAt?: string; artifact?: ArtifactInfo; requiresLogin?: boolean; lastServerMessage?: string; streamWarning?: string; historical?: boolean;
};
const releaseProgress = new Map<string, ReleaseProgress>();
let visibleProgressId = "";
const streamingReleases = new Set<string>();
const resumingReleases = new Set<string>();

const bindingsFor = projectBindings;
const bindingFor = (item: Project, target: string) =>
  bindingsFor(item).find((binding) => binding.centerId === target);
const configCache = (id: string) => {
  const selected = state.centers.find((item) => item.id === id);
  const entry = catalogs.get(id);
  return entry && entry.baseUrl === selected?.baseUrl ? entry.projects : [];
};
const readyProject = (item: Project) =>
  Boolean(item.root && item.outputDir && item.artifactName && projectBuildCommand(item).trim());
const activeProjectRelease = (id: string) => state.releases.find(record => record.projectId === id && !terminal(record.state));
const activeCenterRelease = (id: string) => state.releases.find(record => record.centerId === id && !terminal(record.state));
function projectEditRestriction(id?: string) {
  if (!id) return "";
  const record = activeProjectRelease(id);
  if (record) return "此项目仍有发布任务（" + (statusLabels[record.state] ?? record.state) + "），配置暂时只读；任务结束后恢复编辑，结果待核实时请先确认原任务状态。";
  return busy && busyProjectId === id ? "此项目正在提交发布，配置暂时只读。" : "";
}
function editorRestriction(current: Editor | null = editor) {
  if (current?.kind === "project") return projectEditRestriction(current.id);
  if (current?.kind === "script" && current.id && state.projects.some(item => typeof item.buildCommand !== "string" && item.scriptId === current.id && projectEditRestriction(item.id)))
    return "此脚本正被发布中的项目使用，暂时只读；任务结束后恢复编辑。";
  return "";
}
function configurationNotice() {
  return '<p class="field-note" data-edit-scope>发布期间可新建项目、编辑其他项目，以及修改发布中心名称、生产环境标记和登录信息。发布中的项目配置、所用脚本及对应中心地址暂时只读；任务结束后恢复编辑，结果待核实时请先确认原任务状态。</p>';
}
const logs = new Map<string, BuildLog[]>();
const buildMessages = new Map<string, { text: string; error: boolean }>();
const monitoring = new Set<string>();
const center = () => state.centers.find((item) => item.id === centerId);
const localProjects = () => state.projects;
const project = () => localProjects().find((item) => item.id === projectId);
const projectBuildCommand = (item: Project): string => {
  if (typeof item.buildCommand === "string") return item.buildCommand;
  const legacy = state.scripts.find((script) => script.id === item.scriptId);
  if (legacy?.filePath?.trim()) {
    const quotedPath = legacy.filePath.replaceAll("'", "''");
    return `& '${quotedPath}' "{projectDir}" "{artifactPath}" "{artifactPath}"`;
  }
  return legacy?.command ?? "";
};
const scriptFor = (item: Project): ScriptPreset | undefined => {
  if (typeof item.buildCommand !== "string")
    return state.scripts.find((script) => script.id === item.scriptId);
  return item.buildCommand.trim() ? {
    id: item.id, name: "项目打包命令", command: item.buildCommand, description: "",
  } : undefined;
};

async function call<T>(
  command: string,
  args?: Record<string, unknown>,
): Promise<T> {
  if (!isTauri()) throw new Error("请在桌面应用中执行此操作");
  try {
    return await invoke<T>(command, args);
  } catch (error) {
    throw new Error(String(error));
  }
}
function errorText(error: unknown) {
  return error instanceof Error ? error.message : String(error);
}
function notify(message: string, error = false) {
  notification = { message, error };
  window.clearTimeout(notificationTimer);
  const toast = document.querySelector<HTMLDivElement>("#notification")!;
  toast.textContent = message;
  toast.className = `notification visible ${error ? "error" : ""}`;
  notificationTimer = window.setTimeout(() => {
    notification = null;
    root.querySelector("#notification")?.classList.remove("visible");
  }, 5000);
}
async function persist(update: (current: WorkbenchState) => WorkbenchState) {
  const pending = saveQueue.then(async () => {
    const releasesAtStart = state.releases;
    const snapshot = structuredClone(update(state));
    await call("save_state", { state: snapshot });
    // Release events may arrive while the configuration write is pending.
    state = { ...snapshot, releases: state.releases === releasesAtStart ? snapshot.releases : state.releases };
  });
  saveQueue = pending.catch(() => undefined);
  await pending;
}
function navigate(next: View) {
  if (platformUploading) { notify("平台更新正在上传，请等待提交结果", true); return; }
  if (editor && saving) return;
  cancelPendingPush();
  branchPicker = null;
  editor = null;
  window.clearTimeout(platformTimer);
  platformGeneration++;
  platformBusy = false;
  if (next === "platform-update") { platformContext = null; platformArtifact = ""; platformError = ""; platformRecord = ""; platformLogs = ""; platformSubmission = ""; }
  view = next;
  render();
  if (next === "platform-update") void refreshPlatform();
  if (next === "mcp") void refreshMcpStatus();
  if (next === "worktrees") void call<string>("get_worktree_directory").then((path) => { worktreeDirectory = path; if (view === "worktrees") render(); }).catch((error) => notify(errorText(error), true));
  if (view === "cloud" && !cloudLoaded && !cloudBusy && center())
    void loadCloud();
}
function selectCenter(id: string) {
  if (id === centerId || platformUploading) return;
  centerId = id;
  projectId = localProjects()[0]?.id ?? "";
  cloudProjects = [];
  cloudLoaded = false;
  cloudError = "";
  if (view === "platform-update") {
    platformGeneration++; platformContext = null; platformError = ""; platformArtifact = ""; platformLogs = ""; platformRecord = ""; platformSubmission = ""; platformBusy = false;
    window.clearTimeout(platformTimer);
  }
  render();
  if (view === "cloud") void loadCloud();
  if (view === "platform-update") void refreshPlatform();
}
function render() {
  const previousLog = root.querySelector<HTMLPreElement>("[data-progress-log]");
  const logPosition = previousLog ? { id: previousLog.dataset.progressLog, top: previousLog.scrollTop, follow: previousLog.scrollHeight - previousLog.scrollTop - previousLog.clientHeight < 60 } : undefined;
  const targetPositions = new Map([...root.querySelectorAll<HTMLElement>("[data-target-project]")].map((element) => [element.dataset.targetProject, element.scrollTop]));
  const focusedProgress = (document.activeElement as HTMLElement | null)?.dataset.progressProject;
  const settings = view !== "workspace";
  root.innerHTML = `<div class="app-frame ${settings ? "settings-mode" : "home-mode"}">
    ${
      settings
        ? `<aside class="settings-sidebar"><button class="settings-back" data-view="workspace">${icon("arrow-left")}<strong>设置</strong></button>
      <nav aria-label="设置导航">${(
        [
          ["projects", "folder", "项目配置"],
          ["centers", "server", "发布中心"],
          ["scripts", "file-code", "打包脚本"],
          ["cloud", "package", "云端项目"],
          ["worktrees", "folder-tree", "工作目录"],
          ["mcp", "monitor", "Codex / MCP"],
          ["platform-update", "arrow-up-from-line", "研发中心更新"],
        ] as const
      )
        .map(
          ([id, symbol, label]) =>
            `<button class="nav ${view === id ? "active" : ""}" data-view="${id}">${icon(symbol)}${label}</button>`,
        )
        .join("")}</nav>
      <div class="settings-caption">Shipyard · 0.3.0</div></aside>`
        : ""
    }
    <main class="app-main">${settings ? (view === "projects" ? projectsSettingsView() : view === "cloud" ? cloudView() : view === "scripts" ? scriptsView() : view === "worktrees" ? worktreesView() : view === "mcp" ? mcpView() : view === "platform-update" ? platformUpdateView() : centersView()) : workspaceView()}</main>
    <footer class="app-footer"><div class="footer-brand"><span>${icon("package")}</span><strong>Shipyard</strong><span>本地发布工作台</span></div><div class="footer-actions"><span>${state.projects.length} 个本机项目</span><button data-view="projects" aria-label="打开设置">${icon("settings")}设置</button></div></footer>
    <div id="notification" class="notification ${notification ? "visible" : ""} ${notification?.error ? "error" : ""}" role="status" aria-live="polite">${escape(notification?.message)}</div>
    ${editor ? editorView() : branchPicker ? branchPickerView() : visibleProgressId ? progressView() : ""}
  </div>`;
  createIcons({
    icons: {
      Folder,
      Package,
      Server,
      FileCode,
      FileText,
      Plus,
      RefreshCw,
      ArrowDownToLine,
      ArrowUpFromLine,
      Pencil,
      X,
      ArrowRight,
      Trash2,
      ExternalLink,
      Settings,
      SlidersHorizontal,
      ArrowLeft,
      Check,
      CircleAlert,
      Send,
  Monitor,
  GitBranch,
  FolderTree,
    },
  });
  bindEvents();
  root.querySelectorAll<HTMLElement>("[data-target-project]").forEach((element) => { element.scrollTop = targetPositions.get(element.dataset.targetProject) ?? 0; });
  if (!editor && !visibleProgressId && focusedProgress) [...root.querySelectorAll<HTMLButtonElement>("[data-progress-project]")].find((button) => button.dataset.progressProject === focusedProgress)?.focus({ preventScroll: true });
  if (editor || branchPicker || visibleProgressId) {
    const dialog = root.querySelector<HTMLDialogElement>("dialog")!;
    dialog.showModal();
    dialog.addEventListener("cancel", (event) => {
      event.preventDefault();
      if (branchPicker) closeBranchPicker();
      else if (editor) { if (!saving) closeEditor(); }
      else if (visibleProgressId) closeProgress();
    });
  }
  renderLog();
  const nextLog = root.querySelector<HTMLPreElement>("[data-progress-log]");
  if (nextLog && logPosition && logPosition.id === nextLog.dataset.progressLog && !logPosition.follow) nextLog.scrollTop = logPosition.top;
}
function pageHeader(title: string, subtitle: string, action = "") {
  return `<header class="page-header"><div><h1>${title}</h1><p>${subtitle}</p></div><div class="header-actions">${action}</div></header>`;
}
function empty(
  title: string,
  description: string,
  action: string,
  symbol = "folder",
) {
  return `<section class="empty"><div class="empty-symbol">${icon(symbol)}</div><h2>${title}</h2><p>${description}</p>${action}</section>`;
}
function projectCard(item: Project) {
  const tree = isWorktree(item);
  const mode = tree ? "工作区打包发布" : "本地打包发布";
  return `<article class="project-card compact-project ${tree ? "worktree-mode" : "local-mode"}" data-project-card="${escape(item.id)}" title="双击卡片打开项目配置" aria-label="项目 ${escape(item.name)}">
    <header class="card-heading"><span class="card-symbol">${icon("folder")}</span><h2><button class="project-name" data-edit-project="${escape(item.id)}" aria-label="配置 ${escape(item.name)}">${escape(item.name)}</button></h2>${hasWorktree(item) ? `<button class="source-toggle" data-toggle-source="${escape(item.id)}" aria-label="当前${mode}，切换为${tree ? "本地" : "工作区"}打包发布" aria-pressed="${tree}" title="${escape(projectEditRestriction(item.id) || `当前：${mode} · 点击切换`)}" ${projectEditRestriction(item.id) || saving ? "disabled" : ""}>${icon(tree ? "git-branch" : "monitor")}</button>` : ""}</header>
    <div class="target-buttons" data-target-project="${escape(item.id)}" role="group" aria-label="${escape(item.name)} 的发布中心">${bindingsFor(item).map((binding) => {
      const target = state.centers.find((center) => center.id === binding.centerId);
      const name = target?.name ?? "中心不可用";
      return `<button data-release-project="${escape(item.id)}" data-release-center="${escape(binding.centerId)}" ${!target || busy || saving || activeProjectRelease(item.id) || !readyProject(item) || !binding.deployConfigCode ? "disabled" : ""} aria-label="${mode}到 ${escape(name)}" title="${escape(projectEditRestriction(item.id) || (busy ? "其他项目正在打包或上传，请等待该阶段结束后再发布；仍可新建项目和编辑其他配置。" : !readyProject(item) || !binding.deployConfigCode ? "请先完整配置项目和云端项目绑定。" : `${tree ? "单击选择分支；双击使用上次分支，打包并发布" : "先打包并校验，再推送"}到 ${name}`))}"><span class="push-symbol">${icon("send")}${tree ? `<span class="tree-badge">${icon("git-branch")}</span>` : ""}</span><span>${escape(name)}</span></button>`;
    }).join("") || `<button data-edit-project="${escape(item.id)}">配置推送</button>`}</div>
    ${bindingsFor(item).some(binding => binding.logObservationEnabled) ? `<p class="field-note">${icon("file-text")}MCP 日志观察已启用</p>` : ""}
    ${cardReleaseStatus(item)}
  </article>`;
}
function worktreesView() {
  return `${pageHeader("工作目录", "为每个项目保留独立的构建工作区，切换分支时复用。")}
    <form id="worktree-settings-form" class="worktree-settings"><label>工作区管理目录<div class="field-action"><input name="worktreeRoot" value="${escape(state.worktreeRoot)}" placeholder="留空使用应用默认目录"/><button type="button" data-action="choose-worktree-root">${icon("folder")}选择</button></div></label>
    <p class="field-note">当前目录：<code>${escape(worktreeDirectory || state.worktreeRoot || "应用数据目录 / worktrees")}</code></p>
    <p class="field-note">按项目隔离，使用远端分支最新提交构建。修改此设置后使用新目录，已有工作区保留。</p>
    <p class="field-note">已跟踪源码设为只读，工作区启用 Git 提交／推送保护，构建前后检查源码。构建产物和缓存须在项目 .gitignore 中忽略；保护用于避免误操作，本机其他程序仍可修改文件。</p>
    <div><button class="primary" type="submit" ${saving ? "disabled" : ""}>保存</button></div></form>`;
}
function branchPickerView() {
  const picker = branchPicker!;
  const item = state.projects.find((item) => item.id === picker.projectId);
  const target = state.centers.find((item) => item.id === picker.centerId);
  return `<dialog class="branch-dialog" aria-labelledby="branch-title"><form id="branch-form"><div class="dialog-header"><h2 id="branch-title">工作区打包发布</h2><button type="button" data-close-branch aria-label="关闭">${icon("x")}</button></div><div class="editor-fields"><p class="branch-target">${escape(item?.name)} → ${escape(target?.name)}</p><label>选择分支<input name="branch" list="remote-branches" required autocomplete="off" value="${escape(picker.branch)}" placeholder="选择或输入远端分支名称"/><datalist id="remote-branches">${picker.branches.map((branch) => `<option value="${escape(branch)}"></option>`).join("")}</datalist></label><div class="branch-fetch"><small role="status">${picker.loading ? "正在获取远端分支…" : `${picker.branches.length} 个远端分支 · ${escape(item?.gitRemote || "origin")}`}</small><button type="button" data-refresh-branches ${picker.loading ? "disabled" : ""}>${icon("refresh-cw")}刷新</button></div><p class="form-error" role="alert">${escape(picker.error)}</p><p class="field-note">获取分支最新提交，在项目专属受保护工作区中打包，不带入本机未提交的修改。确认后记住此分支，后续可双击发布按钮直接推送。</p></div><div class="dialog-footer"><button type="button" data-close-branch>取消</button><button type="submit" class="primary worktree-primary">打包并发布</button></div></form></dialog>`;
}
function closeBranchPicker() { branchPicker = null; render(); }
async function refreshBranches() {
  const picker = branchPicker;
  if (!picker) return;
  const item = state.projects.find((item) => item.id === picker.projectId);
  if (!item) return;
  picker.loading = true; picker.error = ""; render();
  try { picker.branches = await call<string[]>("list_git_branches", { projectRoot: item.root, remote: item.gitRemote || "origin" }); }
  catch (error) { picker.error = `分支读取失败，可重试或输入分支名称。${errorText(error)}`; }
  finally { picker.loading = false; if (branchPicker === picker) render(); }
}
function openBranchPicker(id: string, target: string) {
  cancelPendingPush();
  const item = state.projects.find((item) => item.id === id);
  if (!item || busy || !isWorktree(item)) return;
  visibleProgressId = ""; editor = null;
  branchPicker = { projectId: id, centerId: target, branch: item.gitBranch ?? "", branches: [], loading: true, error: "" };
  void refreshBranches();
}
async function pushWorktree(id: string, target: string, branch: string) {
  cancelPendingPush();
  const item = state.projects.find((item) => item.id === id);
  if (!item || busy || saving || !isWorktree(item)) return;
  if (!branch.trim()) { openBranchPicker(id, target); return; }
  // Reserve this interaction while persisting the selected branch; double clicks cannot queue another run.
  saving = true;
  try {
    await persist((current) => ({ ...current, projects: current.projects.map((item) => item.id === id ? { ...item, gitBranch: branch.trim(), worktreeEnabled: true } : item) }));
    branchPicker = null; projectId = id;
    await releaseProject(target);
  } finally { saving = false; render(); }
}
function latestProgress(id: string) {
  const entries = [...releaseProgress.values()].reverse().filter((progress) => progress.projectId === id)
    .sort((a, b) => (Date.parse(b.createdAt ?? "") || 0) - (Date.parse(a.createdAt ?? "") || 0));
  return entries.find((progress) => progress.state === "running" || progress.state === "tracking-error") ?? entries[0];
}
function projectProgress(item: Project): ReleaseProgress | undefined {
  const current = latestProgress(item.id);
  if (current) return current;
  const record = state.releases.find((entry) => entry.projectId === item.id);
  if (!record) return;
  const progress: ReleaseProgress = {
    id: `history-${record.id}`, projectId: item.id, projectName: record.projectName,
    centerId: record.centerId ?? "", centerName: record.centerName, phase: "deploy",
    state: record.state === "SUCCESS" ? "success" : ["FAILED", "INTERRUPTED", "AUTH_REQUIRED"].includes(record.state) ? "failed" : ["UNKNOWN", "TRACKING_ERROR"].includes(record.state) ? "tracking-error" : "running",
    requiresLogin: record.state === "AUTH_REQUIRED",
    message: record.message || statusLabels[record.state] || record.state,
    releaseId: record.id, createdAt: record.createdAt, historical: true,
    logs: [`[历史记录] ${formatDate(record.createdAt)} · ${record.centerName}`, `[制品] ${record.artifactName}`, `[任务] ${record.taskId ?? "未记录"}`, `[结果] ${record.message || statusLabels[record.state] || record.state}`, "历史记录不包含上次应用会话的详细日志，可前往发布中心查看。"],
  };
  releaseProgress.set(progress.id, progress);
  return progress;
}
function cardReleaseStatus(item: Project) {
  const progress = projectProgress(item);
  const status = progress?.state ?? "idle";
  const stage = progress ? releaseStages.findIndex(([id]) => id === progress.phase) : 0;
  const percent = status === "success" ? 100 : status === "idle" ? 0 : stage * 20 + (progress?.phase === "deploy" ? (progress.serverProgress ?? 0) / 5 : 0);
  const label = status === "idle" ? "尚未推送" : status === "success" ? "5/5 发布成功" : status === "failed" ? `${stage + 1}/5 ${progress?.requiresLogin ? "等待登录" : "发布失败"}` : status === "tracking-error" ? `${stage + 1}/5 结果待确认` : `${stage + 1}/5 ${releaseStages[stage][1]}`;
  const problem = status === "failed" || status === "tracking-error";
  const tooltipId = `release-hint-${item.id}`;
  return `<div class="card-release-status ${progress?.requiresLogin ? "tracking-error" : status}" data-project-status="${escape(item.id)}">
    <button class="release-status-button" data-open-progress="${escape(progress?.id ?? "")}" data-progress-project="${escape(item.id)}" title="${problem ? "" : "查看推送详情"}" aria-label="查看 ${escape(item.name)} 的推送详情：${escape(label)}" ${problem ? `aria-describedby="${escape(tooltipId)}"` : ""}>
      <span class="release-status-dot" aria-hidden="true"></span><span class="release-status-label">${label}</span>
      <span class="release-status-track" role="progressbar" aria-label="发布阶段进度" aria-valuemin="0" aria-valuemax="100" aria-valuenow="${percent}" aria-valuetext="${escape(label)}${progress?.serverProgress !== undefined ? `，服务端进度 ${progress.serverProgress}%` : ""}"><span class="release-status-fill" style="width:${percent}%"></span></span>
    </button>
    ${problem ? `<span class="release-status-tooltip" role="tooltip" id="${escape(tooltipId)}"><strong>${progress?.requiresLogin ? "等待登录" : status === "failed" ? "推送失败" : "结果待确认"}${progress?.centerName ? ` · ${escape(progress.centerName)}` : ""}</strong><span>${escape(progress?.message)}</span><small>点击查看详情${status === "tracking-error" ? "并重新跟踪" : "与执行日志"}</small></span>` : ""}
  </div>`;
}
function progressForRelease(id: string) {
  return [...releaseProgress.values()].find((progress) => progress.releaseId === id);
}
function progressLog(progress: ReleaseProgress, text: string, source = "流程") {
  const time = new Date().toLocaleTimeString("zh-CN", { hour12: false });
  progress.logs.push(`[${time}] [${source}] ${text}`);
  if (progress.logs.length > 2000) progress.logs.splice(0, progress.logs.length - 2000);
  renderLog();
}
function setProgressStage(progress: ReleaseProgress, phase: ReleaseStage, message: string) {
  if (progress.state !== "running") return;
  progress.phase = phase;
  progress.message = message;
  progressLog(progress, message);
  if (!editor) render();
}
function closeProgress() {
  visibleProgressId = "";
  render();
}
function progressView() {
  const progress = releaseProgress.get(visibleProgressId);
  if (!progress) return "";
  if (progress.state === "idle") return `<dialog class="release-dialog" aria-labelledby="release-title"><div class="dialog-header"><div><h2 id="release-title">推送详情</h2><p class="release-target">${escape(progress.projectName)}</p></div><button data-action="close-progress" aria-label="关闭发布进度">${icon("x")}</button></div><div class="release-empty"><span class="release-status-dot" aria-hidden="true"></span><h3>尚无推送记录</h3><p>选择卡片上的发布中心，工作台会先打包并校验制品，再推送发布。阶段进度与执行日志会显示在这里。</p></div><div class="dialog-footer"><button class="primary" data-action="close-progress">关闭</button></div></dialog>`;
  const current = releaseStages.findIndex(([id]) => id === progress.phase);
  const completed = progress.state === "success";
  const failed = progress.state === "failed";
  const tracking = progress.state === "tracking-error";
  const login = Boolean(progress.requiresLogin);
  return `<dialog class="release-dialog" aria-labelledby="release-title">
    <div class="dialog-header"><div><h2 id="release-title">发布进度</h2><p class="release-target">${escape(progress.projectName)}<span>→</span>${escape(progress.centerName)}</p></div><button data-action="close-progress" aria-label="关闭发布进度">${icon("x")}</button></div>
    <ol class="release-stages" aria-label="发布阶段">${releaseStages.map(([id, name], index) => {
      const done = completed || index < current;
      const active = !completed && index === current;
      const status = done ? "已完成" : active ? login ? "等待登录" : failed ? "失败" : tracking ? "状态待确认" : "进行中" : "等待中";
      return `<li class="${done ? "done" : active ? login ? "uncertain" : failed ? "failed" : tracking ? "uncertain" : "active" : "pending"}" ${active ? 'aria-current="step"' : ""} data-release-stage="${id}"><span class="stage-symbol">${done ? icon("check") : active && (failed || tracking) ? icon("circle-alert") : index + 1}</span><span>${name}<small>${status}</small></span></li>`;
    }).join("")}</ol>
    <div class="release-summary ${login ? "uncertain" : failed ? "error" : tracking ? "uncertain" : completed ? "complete" : ""}" role="status" aria-live="polite"><strong>${completed ? "发布成功" : login ? "等待登录发布中心" : failed ? "发布失败" : tracking ? "状态跟踪中断" : releaseStages[current][1]}</strong><p>${escape(progress.message)}</p></div>
    ${progress.phase === "deploy" && progress.serverProgress !== undefined ? `<div class="server-progress"><label for="server-progress">发布中心进度 <span>${progress.serverProgress}%</span></label><progress id="server-progress" max="100" value="${progress.serverProgress}">${progress.serverProgress}%</progress></div>` : ""}
    ${progress.artifact ? `<details class="release-artifact"><summary>制品信息 · ${bytes(progress.artifact.zipBytes)}</summary><p>${escape(progress.artifact.artifactPath)}</p><code>SHA-256 ${escape(progress.artifact.sha256)}</code>${progress.artifact.gitCommit ? `<p>分支 ${escape(progress.artifact.gitBranch)} · 提交 ${escape(progress.artifact.gitCommit)}</p>` : ""}</details>` : ""}
    <div class="release-log-heading"><h3>执行日志</h3><span>本机脚本 · 发布流程 · 服务端输出</span></div>
    <pre class="release-console" data-progress-log="${escape(progress.id)}" tabindex="0" aria-label="发布执行日志"></pre>
    <p class="field-note release-log-note">${progress.streamWarning ? escape(progress.streamWarning) : "本机输出实时显示；服务端日志由发布中心提供。日志最多保留最近 2000 行。"}</p>
    <div class="dialog-footer"><span>${login ? "制品已保留，登录后可继续发布，也可关闭后重新发布。" : tracking ? "结果尚未确认，请先在发布中心核实。" : progress.state === "running" ? "关闭窗口后任务继续，可从卡片重新查看。" : "本次执行已结束，可关闭窗口查看项目。"}</span>${login ? `<button data-action="login-release" ${saving || resumingReleases.has(progress.releaseId ?? "") ? "disabled" : ""}>登录发布中心</button><button data-action="continue-release" ${saving || resumingReleases.has(progress.releaseId ?? "") ? "disabled" : ""}>继续发布</button>` : failed ? '<button data-action="retry-release">重新发布</button>' : tracking ? '<button data-action="retry-tracking">重新跟踪</button>' : ""}<button class="primary" data-action="close-progress">${progress.state === "running" ? "后台继续" : "关闭"}</button></div>
  </dialog>`;
}
function applyServerProgress(id: string, status: TaskStatus) {
  const progress = progressForRelease(id);
  if (!progress || progress.state === "success" || progress.state === "failed") return;
  progress.phase = "deploy";
  if (typeof status.progress === "number" && Number.isFinite(status.progress))
    progress.serverProgress = Math.min(100, Math.max(0, status.progress));
  const message = status.error || status.message || statusLabels[status.state] || status.state;
  const signature = `${status.state}:${status.progress}:${message}`;
  if (progress.lastServerMessage !== signature) {
    progressLog(progress, message, "发布中心");
    progress.lastServerMessage = signature;
  }
  if (terminal(status.state)) progress.streamWarning = undefined;
  progress.message = message;
  progress.state = status.state === "SUCCESS" ? "success" : status.state === "FAILED" || status.state === "INTERRUPTED" ? "failed" : "running";
}
type DeploymentEvent = { releaseId: string; kind: string; data: { line?: string } & Partial<TaskStatus> };
function receiveDeploymentEvent(event: DeploymentEvent) {
  const progress = progressForRelease(event.releaseId);
  if (!progress) return;
  if (event.kind === "log" && typeof event.data.line === "string") progressLog(progress, event.data.line, "服务端");
  if (event.kind === "progress" && event.data.state) {
    applyServerProgress(event.releaseId, event.data as TaskStatus);
    if (!editor) render(); else syncEditorRestrictions();
  }
}
async function streamDeployment(id: string) {
  const release = state.releases.find((entry) => entry.id === id);
  if (!release?.taskId || !release.baseUrl || streamingReleases.has(id)) return;
  streamingReleases.add(id);
  try {
    await call("stream_deployment_events", { baseUrl: release.baseUrl, taskId: release.taskId, releaseId: id });
  } catch (error) {
    const progress = progressForRelease(id);
    if (progress && progress.state !== "success" && progress.state !== "failed") {
      progress.streamWarning = "服务端日志连接中断；继续通过任务接口查询发布状态。";
      progressLog(progress, `${progress.streamWarning} ${errorText(error)}`, "提示");
      if (visibleProgressId === progress.id && !editor) render();
    }
  } finally {
    streamingReleases.delete(id);
  }
}
function projectRunDetails(item: Project) {
  const artifact = artifacts.get(item.id);
  const records = state.releases.filter((record) => record.projectId === item.id).slice(0, 8);
  return `<section class="project-run-details"><h3>最近执行</h3>
  ${artifact ? `<p class="field-note">${escape(artifact.artifactPath)}<br/>${bytes(artifact.zipBytes)} · SHA-256 ${escape(artifact.sha256)}${artifact.gitCommit ? `<br/>分支 ${escape(artifact.gitBranch)} · 提交 ${escape(artifact.gitCommit)}` : ""}</p><button type="button" data-show-project="${escape(item.id)}">${icon("external-link")}打开制品位置</button>` : '<p class="field-note">点击卡片上的推送按钮后，先打包并校验制品。</p>'}
  ${logs.has(item.id) ? `<details class="build-log"><summary>构建日志</summary><pre data-log-project="${escape(item.id)}"></pre></details>` : ""}
  ${records.length ? `<div class="release-list">${records.map((record) => `<article><span class="state ${escape(record.state.toLowerCase())}">${escape(statusLabels[record.state] ?? record.state)}</span><div><strong>${escape(record.centerName)}</strong><small>${escape(record.message)}</small>${record.gitCommit ? `<small>${escape(record.gitBranch)} · ${escape(record.gitCommit)}</small>` : ""}<time>${escape(formatDate(record.createdAt))}</time></div>${record.taskId && !terminal(record.state) ? `<button type="button" data-monitor="${escape(record.id)}">刷新</button>` : ""}</article>`).join("")}</div>` : ""}</section>`;
}
function workspaceView() {
  return (
    pageHeader("项目", "选择发布中心推送，每次都会先打包并校验制品。", "") +
    configurationNotice() +
    `<section class="project-grid" aria-label="项目卡片">${state.projects.map(projectCard).join("")}<button class="add-project-card" data-action="new-project"><span>${icon("plus")}</span><strong>添加项目</strong></button></section>`
  );
}
function projectsSettingsView() {
  return (
    pageHeader(
      "项目配置",
      "管理本机目录、打包命令，以及各发布中心的云端项目绑定。",
      `<button class="primary" data-action="new-project">${icon("plus")}添加项目</button>`,
    ) +
    configurationNotice() +
    (state.projects.length
      ? `<div class="settings-project-list">${state.projects.map((item) => `<article class="surface settings-project-row"><span class="card-symbol">${icon("folder")}</span><div><h2>${escape(item.name)}</h2><p>${escape(item.root || "尚未配置目录")}</p><small>${bindingsFor(item).length} 个发布中心 · ${escape(scriptFor(item)?.name ?? "未配置打包命令")}</small></div><button data-edit-project="${escape(item.id)}" title="${escape(projectEditRestriction(item.id) || "编辑项目配置")}">${icon("pencil")}${projectEditRestriction(item.id) ? "查看配置（只读）" : "配置"}</button></article>`).join("")}</div>`
      : empty(
          "还没有本机项目",
          "添加一个项目，配置本机目录和打包方式。",
          `<button data-action="new-project">${icon("plus")}添加项目</button>`,
        ))
  );
}
function cloudView() {
  const current = center();
  const header =
    `<div class="cloud-context"><label>发布中心<select id="center-select">${state.centers.map((item) => `<option value="${escape(item.id)}" ${item.id === centerId ? "selected" : ""}>${escape(item.name)}</option>`).join("")}</select></label><label>应用到本机<select id="apply-project-select"><option value="">创建新的本机项目</option>${state.projects.map((item) => `<option value="${escape(item.id)}" ${item.id === applyToProjectId ? "selected" : ""}>${escape(item.name)}</option>`).join("")}</select></label></div>` +
    pageHeader(
      "云端项目",
      current
        ? `读取并配置 ${escape(current.name)} 上的项目`
        : "请先配置一个发布中心。",
      current
        ? `<button data-action="load-cloud" ${cloudBusy ? "disabled" : ""}>${icon("refresh-cw")}${cloudBusy ? "读取中…" : "刷新项目"}</button><button class="primary" data-action="new-cloud">${icon("plus")}新增云端项目</button>`
        : `<button class="primary" data-view="centers">配置发布中心</button>`,
    );
  if (!current)
    return (
      header +
      empty(
        "尚未配置发布中心",
        "添加发布中心地址后读取云端项目。",
        "",
        "server",
      )
    );
  if (cloudError)
    return (
      header +
      `<div class="inline-error" role="alert">${escape(cloudError)}<button data-action="load-cloud">重试</button></div>`
    );
  if (cloudBusy && !cloudLoaded)
    return (
      header + `<div class="loading" role="status">正在获取云端项目…</div>`
    );
  if (!cloudProjects.length)
    return (
      header +
      empty(
        "该中心还没有云端项目",
        "新增一个项目，配置服务器发布目录和发布命令。",
        `<button data-action="new-cloud">${icon("plus")}新增云端项目</button>`,
        "server",
      )
    );
  return (
    header +
    `<section class="cloud-table"><div class="table-heading"><span>云端项目</span><span>类型</span><span>服务器部署目录</span><span>本机</span><span></span></div>
    ${cloudProjects
      .map((item) => {
        const local = state.projects.find((local) =>
          bindingsFor(local).some(
            (binding) =>
              binding.centerId === centerId &&
              binding.deployConfigCode === item.code,
          ),
        );
        return `<article class="cloud-row"><div><strong>${escape(item.name)}</strong><code>${escape(item.code)}</code></div><span class="type-label">${item.deployType === "FRONTEND" ? "前端" : "后端"}</span><code class="deploy-path">${escape(item.deployPath)}</code><span class="applied-label">${local ? "已应用" : "未应用"}</span><div class="row-actions"><button data-edit-cloud="${escape(item.code)}" aria-label="编辑 ${escape(item.name)}">${icon("pencil")}</button><button class="${local ? "" : "primary"}" data-apply="${escape(item.code)}">${local ? "打开本机项目" : "应用到本机"}${icon("arrow-right")}</button></div></article>`;
      })
      .join("")}</section>`
  );
}
function scriptsView() {
  const header = pageHeader(
    "打包脚本",
    "导入自己的脚本，或配置在项目目录执行的 PowerShell 命令。",
    `<button class="primary" data-action="new-script">${icon("plus")}添加脚本</button>`,
  );
  if (!state.scripts.length)
    return (
      header +
      empty(
        "脚本库为空",
        "添加脚本后，可以在本机项目中完成绑定。",
        `<button data-action="new-script">${icon("plus")}添加脚本</button>`,
        "file-code",
      )
    );
  return (
    header +
    configurationNotice() +
    `<div class="script-list">${state.scripts.map((item) => `<article class="surface script-row"><span class="script-symbol">${icon("file-code")}</span><div><h2>${escape(item.name)}</h2>${item.description ? `<p>${escape(item.description)}</p>` : ""}<code>${escape(item.filePath ? `已导入 · ${item.filePath.split(/[\\/]/).pop()}` : item.command)}</code></div><div class="row-actions"><button data-edit-script="${escape(item.id)}" aria-label="编辑 ${escape(item.name)}">${icon("pencil")}</button><button data-delete-script="${escape(item.id)}" aria-label="删除 ${escape(item.name)}" title="${escape(state.projects.some(project => typeof project.buildCommand !== "string" && project.scriptId === item.id) ? "此脚本已绑定项目，请先在项目中更换脚本" : "删除脚本")}" ${state.projects.some(project => typeof project.buildCommand !== "string" && project.scriptId === item.id) ? "disabled" : ""}>${icon("trash-2")}</button></div></article>`).join("")}</div>`
  );
}
function platformRecordLabel(record: NonNullable<PlatformContext>["activity"]["records"][number], startedAt: number) {
  if (record.state === "SUCCESS") {
    return startedAt > (record.finishedAt ?? record.createdAt) ? "服务已恢复" : "等待平台重启";
  }
  return statusLabels[record.state] || record.state;
}
function platformUpdateView() {
  const target = center();
  const data = platformContext;
  const blocked = platformBusy || platformUploading;
  return `${pageHeader("研发中心更新", "使用研发中心已保存的配置更新远端平台，需要 admin 登录。")}
  <section class="worktree-settings platform-update-panel">
    <label>目标研发中心<select id="platform-center" ${blocked ? "disabled" : ""}><option value="">请选择研发中心</option>${state.centers.map(item => `<option value="${escape(item.id)}" ${item.id === centerId ? "selected" : ""}>${escape(item.name)} · ${escape(item.baseUrl)}</option>`).join("")}</select></label>
    <div class="platform-update-toolbar">
      ${data ? `<input aria-label="平台 JAR 路径" readonly value="${escape(platformArtifact)}" title="${escape(platformArtifact)}" placeholder="选择已打包的平台 JAR"/>
      <button data-action="choose-platform-jar" ${blocked ? "disabled" : ""}>${icon("folder")}选择 JAR</button>
      <button class="primary" data-action="upload-platform" ${blocked || !platformArtifact || !data.status.updateAllowed || !data.status.configured ? "disabled" : ""}>${icon("arrow-up-from-line")}${platformUploading ? "正在上传…" : "上传并更新"}</button>` : ""}
      <button data-action="refresh-platform" ${blocked || !target ? "disabled" : ""}>${icon("refresh-cw")}刷新状态</button>
    </div>
    ${platformError ? `<p class="form-error" role="alert">${escape(platformError)}</p>` : ""}
    ${platformSubmission ? `<p class="field-note" data-platform-submission role="status">${escape(platformSubmission)}</p>` : ""}
    ${data ? `<dl class="platform-update-details"><dt>更新包</dt><dd>${escape(data.settings.artifactName)}</dd><dt>服务器上传目录</dt><dd><code>${escape(data.settings.uploadDirectory)}</code></dd><dt>启动命令</dt><dd><code>${escape(data.settings.startupCommand)}</code></dd><dt>本次平台启动</dt><dd>${escape(formatDate(new Date(data.activity.startedAt).toISOString()))}</dd></dl>
      <p class="field-note" role="status">${escape(data.status.message)}${!data.status.configured ? "；请先在云端环境准备中保存平台更新配置" : ""}</p>
      <div class="platform-update-records" aria-label="平台更新记录">${data.activity.records.map(record => `<button data-platform-record="${escape(record.id)}" ${blocked ? "disabled" : ""} aria-pressed="${platformRecord === record.id}" class="platform-update-record ${platformRecord === record.id ? "active" : ""}"><strong>${escape(platformRecordLabel(record, data.activity.startedAt))}</strong><span>${escape(formatDate(new Date(record.createdAt).toISOString()))}</span><small title="${escape(record.message)}">${escape(record.message)}</small>${["PENDING", "RUNNING"].includes(record.state) ? `<progress aria-label="更新进度" max="100" value="${Math.max(0, Math.min(100, Number(record.progress) || 0))}"></progress>` : ""}</button>`).join("") || '<p class="field-note">暂无平台更新记录</p>'}</div>
      ${platformRecord ? `<pre class="platform-update-logs" aria-label="平台更新日志">${escape(platformLogs || "暂无日志输出")}</pre>` : ""}` : ""}
  </section>`;
}
async function refreshPlatform() {
  const target = center();
  if (!target || platformBusy || platformUploading || view !== "platform-update") return;
  const generation = platformGeneration;
  window.clearTimeout(platformTimer);
  platformBusy = true;
  if (view === "platform-update") render();
  try {
    const data = await call<PlatformContext>("platform_update_context", { baseUrl: target.baseUrl });
    if (generation !== platformGeneration || view !== "platform-update") return;
    platformContext = data; platformError = "";
    if (!platformRecord && data.activity.records[0]) platformRecord = data.activity.records[0].id;
    if (platformRecord) {
      const logs = await call<string>("platform_update_logs", { baseUrl: target.baseUrl, recordId: platformRecord });
      if (generation === platformGeneration) platformLogs = logs;
    }
  } catch (error) {
    if (generation === platformGeneration) { platformError = errorText(error); platformContext = null; }
  } finally {
    if (generation === platformGeneration) platformBusy = false;
    if (generation === platformGeneration && view === "platform-update") {
      render(); platformTimer = window.setTimeout(() => void refreshPlatform(), 6000);
    }
  }
}
async function uploadPlatform() {
  const target = center(); const context = platformContext;
  if (!target || !context || platformUploading || platformBusy || !platformArtifact || !context.status.updateAllowed || !context.status.configured) return;
  if (!window.confirm(`确认更新研发中心「${target.name}」？\n${target.baseUrl}\n上传包：${platformArtifact}\n服务器目录：${context.settings.uploadDirectory}\n启动命令：${context.settings.startupCommand}\n远端平台会重启，本地工作台不会更新。`)) return;
  window.clearTimeout(platformTimer); platformUploading = true; platformError = ""; render();
  try {
    const task = await call<{ taskId: string }>("platform_update_upload", { baseUrl: target.baseUrl, artifactPath: platformArtifact });
    platformRecord = `task:${task.taskId}`; platformArtifact = "";
    platformSubmission = "平台更新已提交，请查看独立更新记录。平台重启期间会自动重连，不会重复上传。";
    notify("平台更新已提交，请在当前页面查看进度和日志");
  } catch (error) { platformError = errorText(error); platformSubmission = `提交未得到完成确认：${platformError}。请先核实更新记录，再重新选择包。`; }
  finally { platformUploading = false; platformArtifact = ""; render(); }
  // 不自动重试上传；后续只读取独立更新记录。
  platformTimer = window.setTimeout(() => void refreshPlatform(), 1500);
}
function centersView() {
  const header = pageHeader(
    "发布中心",
    "配置服务地址，再将云端项目绑定到本机项目卡片。",
    `<button class="primary" data-action="new-center">${icon("plus")}添加发布中心</button>`,
  );
  if (!state.centers.length)
    return (
      header +
      empty(
        "添加你的第一个发布中心",
        "使用简易发布中心的服务地址，例如 http://localhost:8210。",
        `<button data-action="new-center">${icon("plus")}添加发布中心</button>`,
        "server",
      )
    );
  return (
    header +
    configurationNotice() +
    `<div class="center-list">${state.centers.map((item) => `<article class="surface center-row"><div class="center-symbol">${icon("server")}</div><div class="center-info"><h2>${escape(item.name)} ${item.production ? '<span class="environment production">生产</span>' : ""}</h2><code>${escape(item.baseUrl)}</code><small>${state.projects.filter((project) => bindingsFor(project).some((binding) => binding.centerId === item.id)).length} 个本机项目</small></div><div class="row-actions"><button data-test-center="${escape(item.id)}">测试连接</button><button data-edit-center="${escape(item.id)}" aria-label="编辑 ${escape(item.name)}">${icon("pencil")}</button><button class="primary" data-open-center="${escape(item.id)}">云端项目${icon("arrow-right")}</button></div></article>`).join("")}</div>`
  );
}
type LaunchContext = {
  config: DeployConfig;
  profile: CommandProfile;
  roots: { javaRoot: string; pythonRoot: string };
  artifacts: { id: number; name: string }[];
};
function launchControls(targetId = "") {
  return `<section class="launch-context" data-launch-context="${escape(targetId)}"><div class="launch-heading"><strong>云端启动配置</strong>${targetId ? "" : '<button type="button" data-read-launch="">读取云端配置</button>'}</div><div data-launch-content><p class="field-note">启动参数统一保存在云端，本机仅负责打包和推送；修改后保存到对应发布中心。</p></div></section>`;
}
async function readLaunchContext(targetId: string, trigger: HTMLButtonElement, discardConfirmed = false) {
  const container = trigger.closest<HTMLElement>("[data-launch-context]") ?? trigger.closest(".binding-row")!.querySelector<HTMLElement>("[data-launch-context]")!;
  if (container.dataset.saving === "true") return;
  if (!discardConfirmed && container.dataset.dirty === "true" && !window.confirm("重新读取会放弃尚未保存的云端参数修改，是否继续？")) return;
  const form = root.querySelector<HTMLFormElement>("#editor-form")!;
  const selected = targetId ? state.centers.find(c => c.id === targetId) : center();
  const codeField = form.elements.namedItem(targetId ? `code-${targetId}` : "code") as HTMLInputElement | null;
  const code = codeField?.value.trim();
  if (!selected || !code) throw new Error("请先选择发布中心并填写云端项目编码");
  const baseUrl = selected.baseUrl;
  const content = container.querySelector<HTMLElement>("[data-launch-content]")!;
  const version = String(Number(container.dataset.request || 0) + 1);
  container.dataset.request = version;
  container.dataset.dirty = "false";
  trigger.disabled = true;
  container.setAttribute("aria-busy", "true");
  if (!targetId) content.textContent = "正在读取云端启动配置…";
  try {
    const context = await call<LaunchContext>("get_project_launch_context", { baseUrl, configCode: code });
    if (context.config.code !== code) throw new Error("返回的云端项目与当前关联不一致，请重新读取");
    if (!container.isConnected || container.dataset.request !== version) return;
    if (codeField?.value.trim() !== code || (!targetId && center()?.baseUrl !== baseUrl)) { content.textContent = "项目关联已变化，请重新读取云端配置。"; return; }
    if (!context.profile.script || !["JAVA", "PYTHON"].includes(context.profile.runtime)) {
      content.innerHTML = `<p class="field-note">此项目使用云端自定义命令，本机不追加参数。请在云端项目设置中维护命令。</p><pre class="cloud-custom-command">${escape(context.config.command || "未配置启动命令")}</pre>`;
      cloudParameterEditor(content, container, context, selected, code, trigger);
      container.dataset.loadedCode = code;
      container.dataset.loadedArtifact = (form.elements.namedItem("artifactName") as HTMLInputElement | null)?.value.trim() || "";
      trigger.textContent = "刷新云端配置";
      return;
    }
    const workRoot = context.profile.runtime === "JAVA" ? context.roots.javaRoot : context.roots.pythonRoot;
    const localName = (form.elements.namedItem("artifactName") as HTMLInputElement | null)?.value.trim();
    const compatible = context.artifacts.filter(a => context.profile.runtime === "JAVA" ? /\.jar$/i.test(a.name) : /\.(tar|tar\.gz|tgz)$/i.test(a.name)).sort((a,b) => b.id-a.id);
    const artifact = (localName || compatible[0]?.name) ? `${workRoot.replace(/\/+$/, "")}/sources/${localName || compatible[0]?.name}` : "";
    content.innerHTML = `<label>资源包绝对路径<input data-launch-artifact value="${escape(artifact)}" placeholder="服务器 sources 下的资源包完整路径"/></label><textarea data-launch-command readonly rows="9" spellcheck="false" aria-label="完整服务器启动命令"></textarea><p class="field-note" data-launch-error role="status"></p><button type="button" data-copy-launch>复制命令</button><p class="field-note">由云端已保存参数生成，执行会重新部署并启动所选资源包；本次产物须先推送到服务器。敏感参数在服务器执行时输入，不存入本机配置。</p>`;
    cloudParameterEditor(content, container, context, selected, code, trigger);
    const pathField = content.querySelector<HTMLInputElement>("[data-launch-artifact]")!;
    const preview = content.querySelector<HTMLTextAreaElement>("[data-launch-command]")!;
    const message = content.querySelector<HTMLElement>("[data-launch-error]")!;
    const copy = content.querySelector<HTMLButtonElement>("[data-copy-launch]")!;
    let current = "";
    const update = () => {
      const result = renderProjectCommand(context.profile, { code, ...context.roots, artifact: pathField.value });
      current = result.command; preview.value = current;
      message.textContent = result.error;
      copy.disabled = !current; copy.textContent = "复制命令";
    };
    pathField.addEventListener("input", update);
    copy.addEventListener("click", async () => {
      try {
        if (navigator.clipboard?.writeText) await navigator.clipboard.writeText(current);
        else { preview.focus(); preview.select(); if (!document.execCommand("copy")) throw new Error("copy unavailable"); }
        copy.textContent = "已复制";
      } catch { preview.focus(); preview.select(); message.textContent = "已选中命令，请按 Ctrl+C 复制。"; }
    });
    update();
    if (!targetId) {
      const legacy = form.querySelector<HTMLElement>("[data-cloud-command]");
      if (legacy) legacy.hidden = true;
      container.dataset.standard = "true";
    }
    container.dataset.loadedCode = code;
    container.dataset.loadedArtifact = localName || "";
    trigger.textContent = "刷新云端配置";
  } catch (error) {
    if (container.isConnected && container.dataset.request === version) {
      const message = errorText(error);
      content.textContent = /Command .* not found/i.test(message)
        ? "当前工作台程序版本过旧，请关闭后启动新版工作台，再读取云端配置。" : message;
    }
  } finally {
    if (container.isConnected && container.dataset.request === version) {
      container.removeAttribute("aria-busy");
      if (!trigger.closest(".binding-row")?.hasAttribute("data-reading")) trigger.disabled = false;
    }
  }
}
/** Edit cloud project values in memory; only an explicit cloud save sends them to the center. */
function cloudParameterEditor(content: HTMLElement, container: HTMLElement, context: LaunchContext, selected: DeploymentCenter, code: string, refresh: HTMLButtonElement) {
  const panel = document.createElement("section");
  panel.className = "cloud-parameter-editor";
  panel.setAttribute("aria-label", "云端项目参数");
  panel.innerHTML = `<div class="launch-heading"><strong>云端项目参数 <span>${context.profile.parameters.length}</span></strong><button type="button" data-save-cloud-parameters disabled>保存到云端</button></div><p class="field-note">直接修改 ${escape(selected.name)} / ${escape(code)} 的项目值，下次发布或启动生效；本机不保存副本。</p>${context.profile.parameters.length ? `<div class="cloud-parameter-scroll"><table><thead><tr><th scope="col">参数</th><th scope="col">项目值</th><th scope="col">默认值</th></tr></thead><tbody>${context.profile.parameters.map((p,i)=>`<tr><th scope="row"><code>${escape(p.name)}</code><small>${escape(p.label)}</small></th><td><input data-cloud-parameter="${i}" aria-label="${escape(p.name)}云端项目值" type="text" autocomplete="off" ${p.secret ? 'class="masked-input" autocapitalize="none" autocorrect="off" spellcheck="false"' : ""} value="${p.secret ? "" : escape(p.value ?? "")}" placeholder="${p.secret ? "留空保留云端已保存值" : "留空使用云端默认值"}"/></td><td class="cloud-default">${p.secret ? "不回显" : escape(p.defaultValue || "—")}</td></tr>`).join("")}</tbody></table></div>` : '<p class="field-note">该项目没有启动参数，可在云端项目设置中添加。</p>'}<p class="field-note" data-cloud-save-status role="status"></p>`;
  content.prepend(panel);
  const save = panel.querySelector<HTMLButtonElement>("[data-save-cloud-parameters]")!;
  const status = panel.querySelector<HTMLElement>("[data-cloud-save-status]")!;
  panel.addEventListener("input", () => { container.dataset.dirty = "true"; save.disabled = false; status.textContent = "尚未保存到云端"; });
  save.addEventListener("click", async () => {
    if (container.dataset.saving === "true" || container.inert) return;
    const form = root.querySelector<HTMLFormElement>("#editor-form");
    const field = form?.elements.namedItem(container.dataset.launchContext ? `code-${container.dataset.launchContext}` : "code") as HTMLInputElement | null;
    if (!container.isConnected || field?.value.trim() !== code) return;
    if (!window.confirm(`确认修改「${selected.name} / ${code}」的云端启动参数？这会影响该项目后续发布和启动，不会立即重启服务。`)) return;
    const expectedProfile = context.profile;
    const profile: CommandProfile = { ...context.profile, parameters: context.profile.parameters.map((p,i) => {
      const value = panel.querySelector<HTMLInputElement>(`[data-cloud-parameter="${i}"]`)!.value;
      const original = p.secret ? "" : (p.value ?? "");
      return { ...p, value: value === original ? p.value : (value || null) };
    }) };
    container.dataset.saving = "true"; save.disabled = true; refresh.disabled = true;
    panel.querySelectorAll<HTMLInputElement>("input").forEach(field => field.disabled = true);
    const bindingFields = form?.querySelectorAll<HTMLInputElement>('[name^="code-"], [name^="bind-"], [name="artifactName"]');
    bindingFields?.forEach(field => field.disabled = true);
    status.textContent = "正在保存到云端…";
    try {
      await call<CommandProfile>("save_project_parameters", { baseUrl: selected.baseUrl, configCode: code, profile, expectedProfile });
      if (!container.isConnected) return;
      container.dataset.dirty = "false";
      container.dataset.saving = "false";
      await readLaunchContext(container.dataset.launchContext || "", refresh);
      const resultStatus = container.querySelector<HTMLElement>("[data-cloud-save-status]");
      if (resultStatus) resultStatus.textContent = "已保存到云端，下次发布或启动生效";
    } catch (error) { if (panel.isConnected) { status.textContent = "保存失败：" + errorText(error); save.disabled = false; } }
    finally {
      container.dataset.saving = "false"; refresh.disabled = false;
      panel.querySelectorAll<HTMLInputElement>("input").forEach(field => field.disabled = false);
      bindingFields?.forEach(field => field.disabled = false);
    }
  });
}
function projectBindingCard(target: DeploymentCenter, binding?: ProjectBinding) {
  const id = escape(target.id);
  return `<details class="binding-row binding-card" data-binding-center="${id}">
    <summary><span class="binding-card-name"><strong>${escape(target.name)}</strong>${target.production ? '<span class="production-dot">生产</span>' : ""}<small>${escape(target.baseUrl)}</small></span><span class="binding-card-code" data-binding-summary>${escape(binding?.deployConfigCode || "待选择云端项目")}</span></summary>
    <div class="binding-card-body"><input type="hidden" name="bind-${id}" value="on"/>
      <label>云端项目编码<div class="field-action"><input name="code-${id}" aria-label="${escape(target.name)} 的项目编码" value="${escape(binding?.deployConfigCode)}" list="catalog-${id}" placeholder="选择或输入云端项目编码"/><datalist id="catalog-${id}">${configCache(target.id).map(config => `<option value="${escape(config.code)}">${escape(config.name)}</option>`).join("")}</datalist><button type="button" data-read-launch="${id}">读取云端配置</button></div></label>
      <p class="field-note" data-binding-read-status role="status">统一读取此中心的项目列表与所选项目的云端启动配置。</p>
      <div class="binding-parameters" data-binding-parameters="${id}">${launchControls(target.id)}</div>
      <label class="checkbox"><input type="checkbox" name="observe-${id}" ${binding?.logObservationEnabled ? "checked" : ""}/>允许 MCP 只读观察此中心的项目运行日志</label>
      <label>日志时区<input name="log-zone-${id}" value="${escape(binding?.logTimezone || "Asia/Shanghai")}" placeholder="Asia/Shanghai"/><small>仅用于解析未含时区的日志时间；日志来源沿用云端项目设置，不执行命令。</small></label>
      <div class="binding-card-actions"><button type="button" data-remove-binding="${id}">移除此研发中心</button></div>
    </div></details>`;
}
function projectBindingsSection(item: Project) {
  const selected = state.centers.filter(target => bindingFor(item, target.id));
  return `<section class="binding-section"><div class="binding-section-heading"><div><h3>研发中心项目绑定</h3><p>按需添加研发中心，展开卡片后配置云端项目。</p></div><button type="button" data-add-binding ${!state.centers.length || selected.length === state.centers.length ? "disabled" : ""}>添加研发中心</button></div>
    <div class="binding-picker" data-binding-picker hidden><label>选择研发中心<select data-binding-select aria-label="选择要添加的研发中心"></select></label><div><button type="button" class="primary" data-confirm-add-binding>添加</button><button type="button" data-cancel-add-binding>取消</button></div></div>
    <div class="binding-cards" data-binding-cards>${selected.map(target => projectBindingCard(target, bindingFor(item, target.id))).join("")}</div>
    <p class="field-note" data-binding-empty ${selected.length ? "hidden" : ""}>${state.centers.length ? "尚未添加研发中心，点击右上角按钮选择。" : "尚未配置研发中心，可以先保存项目，再到设置中添加中心。"}</p>
  </section>`;
}
function updateBindingPicker() {
  const section = root.querySelector<HTMLElement>(".binding-section");
  if (!section) return;
  const available = state.centers.filter(target => ![...section.querySelectorAll<HTMLElement>("[data-binding-center]")].some(card => card.dataset.bindingCenter === target.id));
  section.querySelector<HTMLButtonElement>("[data-add-binding]")!.disabled = !available.length;
  section.querySelector<HTMLSelectElement>("[data-binding-select]")!.innerHTML = available.map(target => `<option value="${escape(target.id)}">${escape(target.name)} · ${escape(target.baseUrl)}</option>`).join("");
  section.querySelector<HTMLElement>("[data-binding-empty]")!.hidden = Boolean(section.querySelector("[data-binding-center]"));
  if (!available.length) section.querySelector<HTMLElement>("[data-binding-picker]")!.hidden = true;
}
function bindingSectionClick(event: MouseEvent) {
  const button = (event.target as Element).closest<HTMLButtonElement>("button");
  if (!button || button.disabled || saving || editorRestriction()) return;
  const section = button.closest<HTMLElement>(".binding-section")!;
  const picker = section.querySelector<HTMLElement>("[data-binding-picker]")!;
  if (button.hasAttribute("data-add-binding")) {
    updateBindingPicker(); picker.hidden = false;
    section.querySelector<HTMLSelectElement>("[data-binding-select]")!.focus({ preventScroll: true });
  } else if (button.hasAttribute("data-cancel-add-binding")) {
    picker.hidden = true;
  } else if (button.hasAttribute("data-confirm-add-binding")) {
    const target = state.centers.find(target => target.id === section.querySelector<HTMLSelectElement>("[data-binding-select]")!.value);
    if (!target || [...section.querySelectorAll<HTMLElement>("[data-binding-center]")].some(card => card.dataset.bindingCenter === target.id)) return;
    section.querySelector<HTMLElement>("[data-binding-cards]")!.insertAdjacentHTML("beforeend", projectBindingCard(target));
    picker.hidden = true; updateBindingPicker();
    section.querySelector<HTMLElement>("[data-binding-cards]")!.lastElementChild?.querySelector("summary")?.focus({ preventScroll: true });
  } else if (button.hasAttribute("data-remove-binding")) {
    const card = button.closest<HTMLElement>("[data-binding-center]")!;
    const context = card.querySelector<HTMLElement>("[data-launch-context]")!;
    if (context.dataset.saving === "true") { notify("此中心正在保存云端参数，请等待保存完成。", true); return; }
    if (context.dataset.dirty === "true" && !window.confirm("此中心有未保存的云端参数，移除会放弃这些修改，是否继续？")) return;
    card.remove(); updateBindingPicker();
  } else if (button.hasAttribute("data-read-launch")) {
    void readBindingConfiguration(button.dataset.readLaunch!, button).catch(error => notify(errorText(error), true));
  }
}
function projectFields() {
  const item = projectDraft!;
  return `<label>项目名称<input name="name" required value="${escape(item.name)}" placeholder="例如 研发门户"/></label>
    <label>项目目录<div class="field-action"><input name="root" required value="${escape(item.root)}" placeholder="选择本机项目文件夹"/><button type="button" data-action="choose-folder">${icon("folder")}选择</button></div></label>
    <section class="source-section"><h3>代码来源</h3><label class="checkbox"><input type="checkbox" name="worktreeEnabled" ${hasWorktree(item) ? "checked" : ""}/>开启工作树版本构建</label>
    <div data-branch-fields ${hasWorktree(item) ? "" : "hidden"}><div class="form-grid"><label>Git 远端<input name="gitRemote" value="${escape(item.gitRemote ?? "origin")}" placeholder="origin"/></label><label>上次使用的分支<input name="gitBranch" value="${escape(item.gitBranch)}" placeholder="首次发布时选择"/></label></div>
    <label>工作区环境准备命令<textarea name="gitPrepareCommand" rows="2" placeholder="可选，在独立工作区中安装构建依赖">${escape(item.gitPrepareCommand)}</textarea></label><small>卡片右上角切换本地／工作区模式。工作区模式单击选择分支，双击使用上次分支。工作台拉取远端最新提交并复用项目独立工作区；已跟踪源码只读，构建前后校验源码，拦截 Git 提交和推送。产物和依赖缓存须由项目 .gitignore 忽略。QD_SOURCE_PROJECT_DIR 指向原项目目录。</small></div></section>
    <label>打包命令 · PowerShell<textarea name="buildCommand" class="build-command" rows="4" required spellcheck="false" aria-describedby="build-command-help" placeholder="例如 &amp; &quot;{projectDir}/scripts/package.ps1&quot; -OutputDirectory &quot;{artifactDir}&quot; -ArtifactName &quot;{artifactName}&quot;">${escape(projectBuildCommand(item))}</textarea><small id="build-command-help">直接填写脚本命令与参数，在项目目录中执行。路径占位符请使用双引号包裹。</small></label>
    <p class="field-note build-command-hints"><code>{projectDir}</code> 本次代码目录 · <code>{artifactPath}</code> 最终制品路径<br/><code>{artifactDir}</code> 制品所在目录 · <code>{artifactName}</code> 制品文件名。脚本负责创建目录并输出制品。</p>
    <div class="form-grid"><label>产物位置<input name="outputDir" required value="${escape(item.outputDir)}" placeholder="例如 D:/releases/app.tar 或 target/app.jar"/><small>脚本最终输出的制品文件，可填绝对路径或相对于原项目目录的路径</small></label><label>制品文件名<input name="artifactName" required value="${escape(item.artifactName)}" placeholder="web.zip 或 app.jar"/></label></div>
    ${projectBindingsSection(item)}<p class="field-note">脚本完成后必须输出一行 QD_ARTIFACT={"path":"完整制品路径","size":字节数,"sha256":"文件哈希"}。工作台核对声明、配置路径和实际文件，任何不一致都会拒绝推送。</p>${projectRunDetails(item)}`;
}
function readProjectForm(values: FormData): Project {
  const original = projectDraft!;
  const bindings: ProjectBinding[] = state.centers
    .filter((target) => values.has(`bind-${target.id}`))
    .map((target) => ({
      centerId: target.id,
      logObservationEnabled: values.has(`observe-${target.id}`),
      logTimezone: String(values.get(`log-zone-${target.id}`) ?? "Asia/Shanghai").trim() || "Asia/Shanghai",
      deployConfigCode: String(values.get(`code-${target.id}`) ?? "").trim(),
      baseCommand: bindingFor(original, target.id)?.baseCommand ?? "",
      arguments: bindingFor(original, target.id)?.arguments ?? "",
      // Preserve imported legacy data without exposing or applying a second parameter source.
      deploymentArgumentTemplate: bindingFor(original, target.id)?.deploymentArgumentTemplate ?? "",
      deploymentParameterValues: bindingFor(original, target.id)?.deploymentParameterValues ?? {},
    }));
  return {
    ...original,
    name: String(values.get("name") ?? "").trim(),
    root: String(values.get("root") ?? "").trim(),
    worktreeEnabled: values.has("worktreeEnabled"),
    sourceMode: values.has("worktreeEnabled") ? original.sourceMode ?? "local" : "local",
    gitRemote: String(values.get("gitRemote") ?? "origin").trim(),
    gitBranch: String(values.get("gitBranch") ?? "").trim(),
    gitPrepareCommand: String(values.get("gitPrepareCommand") ?? ""),
    buildCommand: String(values.get("buildCommand") ?? ""),
    outputDir: String(values.get("outputDir") ?? "").trim(),
    artifactName: String(values.get("artifactName") ?? "").trim(),
    bindings,
    centerId: bindings[0]?.centerId ?? "",
    deployConfigCode: bindings[0]?.deployConfigCode ?? "",
  };
}
async function readBindingConfiguration(id: string, button: HTMLButtonElement) {
  const card = button.closest<HTMLElement>("[data-binding-center]");
  const selected = state.centers.find(target => target.id === id);
  if (!card || !selected || saving || editorRestriction() || card.hasAttribute("data-reading")) return;
  const container = card.querySelector<HTMLElement>("[data-launch-context]")!;
  if (container.dataset.saving === "true") return;
  if (container.dataset.dirty === "true" && !window.confirm("重新读取会放弃尚未保存的云端参数修改，是否继续？")) return;
  const code = card.querySelector<HTMLInputElement>('[name^="code-"]')!.value.trim();
  const status = card.querySelector<HTMLElement>("[data-binding-read-status]")!;
  card.setAttribute("data-reading", "true"); container.inert = true; button.disabled = true; button.textContent = "读取中…";
  status.textContent = "正在读取项目列表" + (code ? "与云端启动配置…" : "…");
  try {
    const results = await Promise.allSettled([
      call<DeployConfig[]>("get_deploy_configs", { baseUrl: selected.baseUrl }),
      code ? readLaunchContext(id, button, true) : Promise.resolve(),
    ]);
    if (!card.isConnected || state.centers.find(target => target.id === id)?.baseUrl !== selected.baseUrl) return;
    const catalog = results[0];
    if (catalog.status === "fulfilled") {
      const projects = catalog.value as DeployConfig[];
      catalogs.set(id, { baseUrl: selected.baseUrl, projects });
      card.querySelector<HTMLDataListElement>("datalist")!.innerHTML = projects.map(config => `<option value="${escape(config.code)}">${escape(config.name)}</option>`).join("");
      status.textContent = code ? "项目列表已更新，云端启动配置读取结果见下方。" : "项目列表已更新，选择或输入项目编码后可读取对应启动配置。";
    } else {
      status.textContent = "项目列表读取失败：" + errorText(catalog.reason) + "。可重新读取，或直接填写项目编码。";
    }
  } finally {
    card.removeAttribute("data-reading"); container.inert = false; container.removeAttribute("aria-busy");
    button.disabled = false; button.textContent = "读取云端配置";
  }
}
function editorView() {
  let title = "";
  let fields = "";
  if (editor?.kind === "project") {
    title = editor.id ? "配置项目" : "添加本机项目";
    fields = projectFields();
  } else if (editor?.kind === "release-login") {
    const progress = releaseProgress.get(editor.id ?? "");
    title = "登录并继续发布";
    fields = `<p class="field-note">登录 ${escape(progress?.centerName)} 后，将重新校验并上传本次已打包的制品。</p><label>登录账号<input name="loginUsername" autocomplete="username" value="admin" required /></label><label>登录密码<input name="loginPassword" type="password" autocomplete="current-password" required /></label><p class="field-note">密码仅用于本次登录，不写入项目配置。初始密码需先在云端修改。</p>`;
  } else if (editor?.kind === "center") {
    const item = state.centers.find((item) => item.id === editor?.id);
    title = item ? "编辑发布中心" : "添加发布中心";
    fields = `<label>名称<input name="name" required value="${escape(item?.name)}" placeholder="例如 测试环境" /></label><label>服务地址<input name="baseUrl" required value="${escape(item?.baseUrl ?? "http://localhost:8210")}" ${item && activeCenterRelease(item.id) ? "readonly" : ""} aria-describedby="center-address-note" /></label><p id="center-address-note" class="field-note" data-center-address-note>${item && activeCenterRelease(item.id) ? "此中心仍有发布任务，服务地址暂时只读，避免切换正在使用的目标；任务结束后恢复编辑。名称、生产环境标记和登录信息仍可修改。" : "服务地址可编辑；此中心有发布任务时，仅服务地址暂时只读，其他信息仍可修改。"}</p><div class="form-grid"><label>登录账号<input name="loginUsername" autocomplete="off" value="admin" /></label><label>登录密码<input name="centerCredential" type="text" class="masked-input" autocomplete="off" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="填写后保存并登录；留空保留现有登录" /></label></div><p class="field-note">支持工作台令牌的中心会保持登录，密码仅用于本次登录。初始密码需先在云端修改。</p>${item ? '<button type="button" data-action="logout-center">退出此中心登录</button>' : ""}<label class="checkbox"><input name="production" type="checkbox" ${item?.production ? "checked" : ""}/>标记为生产环境</label>`;
  } else if (editor?.kind === "script") {
    const item = state.scripts.find((item) => item.id === editor?.id);
    title = item ? "编辑打包脚本" : "添加打包脚本";
    fields = `<label>脚本名称<input name="name" required value="${escape(item?.name)}" /></label><label>说明<input name="description" value="${escape(item?.description)}" /></label><label>PowerShell 命令<textarea name="command" rows="4" placeholder="输入自己的构建命令">${escape(item?.command)}</textarea><small>可使用 $env:QD_PROJECT_DIR、$env:QD_OUTPUT_DIR、$env:QD_ARTIFACT_PATH</small></label><div class="import-script"><button type="button" data-action="import-script">${icon("arrow-down-to-line")}导入 .ps1 / .cmd / .bat</button><span id="script-file-label">${item?.filePath ? escape(item.filePath.split(/[\\/]/).pop()) : "未选择文件"}</span><button type="button" data-action="clear-script-file">清除文件</button></div><input type="hidden" name="filePath" value="${escape(item?.filePath)}"/><p class="field-note">导入时保存脚本副本。文件脚本依次接收项目目录、产物绝对路径、制品绝对路径三个参数，也可读取上述环境变量。命令和文件选择一种方式。</p>`;
  } else {
    const item = cloudProjects.find((item) => item.code === editor?.id);
    title = item ? "编辑云端项目" : "新增云端项目";
    fields = `<div class="form-grid"><label>项目名称<input name="name" required value="${escape(item?.name)}" /></label><label>项目编码<input name="code" required value="${escape(item?.code)}" pattern="(?![0-9]+$)[A-Za-z0-9][A-Za-z0-9._-]{0,63}" maxlength="64" title="字母、数字、点、下划线或短横线，不能为纯数字" ${item ? "readonly" : ""}/></label></div><div class="form-grid"><label>部署类型<select name="deployType"><option value="FRONTEND" ${item?.deployType === "FRONTEND" ? "selected" : ""}>前端 ZIP</option><option value="BACKEND" ${item?.deployType === "BACKEND" ? "selected" : ""}>后端应用</option></select></label><label>文件名正则规则<input name="filePattern" required value="${escape(item?.filePattern ?? ".*\\.zip")}" /></label></div><label>服务器部署目录<input name="deployPath" required value="${escape(item?.deployPath)}" placeholder="填写服务器实际目录" /></label><label data-cloud-command>部署后执行命令<textarea name="command" rows="3" placeholder="sh /opt/app/start.sh {{DEPLOY_ARGS}}">${escape(item?.command)}</textarea><small>sh 示例：sh /opt/app/start.sh {{DEPLOY_ARGS}}。发布时将占位符替换为工作台已拼接的参数；未传参数时替换为空。</small></label>${item?.id ? launchControls() : ""}<div class="form-grid"><label>命令执行方式<select name="commandExecutor">${["AUTO", "BASH", "POWERSHELL", "CMD", "DIRECT"].map((value) => `<option ${value === (item?.commandExecutor ?? "AUTO") ? "selected" : ""}>${value}</option>`).join("")}</select></label><label>命令工作目录<input name="workingDirectory" value="${escape(item?.workingDirectory)}" placeholder="可选" /></label></div><label>前端服务器保护路径<textarea name="preservePaths" rows="2">${escape((item?.frontendPreservePaths ?? ["config.js"]).join("\n"))}</textarea><small>每行一个相对路径，仅用于前端项目</small></label><p class="field-note">保存到 ${escape(center()?.name)} · ${escape(center()?.baseUrl)}</p>`;
  }
  return `<dialog class="${editor?.kind === "project" ? "wide-dialog" : ""}" aria-labelledby="editor-title"><form id="editor-form"><div class="dialog-header"><h2 id="editor-title">${title}</h2><button type="button" data-action="close-editor" aria-label="关闭" ${saving ? "disabled" : ""}>${icon("x")}</button></div><div class="editor-fields"><p class="field-note" data-editor-restriction role="status" ${editorRestriction() ? "" : "hidden"}>${escape(editorRestriction())}</p><fieldset ${saving || editorRestriction() ? "disabled" : ""}>${fields}</fieldset></div><p id="form-error" class="form-error" role="alert"></p><div class="dialog-footer"><button type="button" data-action="close-editor" ${saving ? "disabled" : ""}>取消</button><button class="primary" type="submit" ${saving || editorRestriction() ? "disabled" : ""}>${saving ? "保存中…" : editorRestriction() ? "发布期间只读" : editor?.kind === "release-login" ? "登录并继续发布" : "保存"}</button></div></form></dialog>`;
}
function openEditor(kind: Editor["kind"], id?: string) {
  cancelPendingPush();
  branchPicker = null;
  if (saving) return;
  if (kind === "project")
    projectDraft = structuredClone(
      state.projects.find((item) => item.id === id) ?? {
        id: crypto.randomUUID(),
        name: "",
        root: "",
        scriptId: "",
        buildCommand: "",
        outputDir: "",
        artifactName: "web.zip",
        centerId: "",
        deployConfigCode: "",
        bindings: [],
      },
    );
  visibleProgressId = "";
  editor = { kind, id };
  render();
  if (kind === "cloud" && id) root.querySelector<HTMLButtonElement>("[data-read-launch]")?.click();
}
function syncEditorRestrictions() {
  const form = root.querySelector<HTMLFormElement>("#editor-form");
  if (!editor || !form || saving) return;
  const restriction = editorRestriction();
  const note = form.querySelector<HTMLElement>("[data-editor-restriction]")!;
  note.textContent = restriction;
  note.hidden = !restriction;
  form.querySelector<HTMLFieldSetElement>("fieldset")!.disabled = Boolean(restriction);
  const submit = form.querySelector<HTMLButtonElement>('[type="submit"]')!;
  submit.disabled = Boolean(restriction);
  submit.textContent = restriction ? "发布期间只读" : editor.kind === "release-login" ? "登录并继续发布" : "保存";
  if (editor.kind === "center") {
    const locked = Boolean(editor.id && activeCenterRelease(editor.id));
    form.querySelector<HTMLInputElement>('[name="baseUrl"]')!.readOnly = locked;
    form.querySelector<HTMLElement>("[data-center-address-note]")!.textContent = locked
      ? "此中心仍有发布任务，服务地址暂时只读，避免切换正在使用的目标；任务结束后恢复编辑。名称、生产环境标记和登录信息仍可修改。"
      : "服务地址可编辑；此中心有发布任务时，仅服务地址暂时只读，其他信息仍可修改。";
  }
}
function closeEditor() {
  if (saving || root.querySelector('[data-launch-context][data-saving="true"]')) return;
  if (root.querySelector('[data-launch-context][data-dirty="true"]') && !window.confirm("云端参数尚未保存，是否放弃修改并关闭？")) return;
  editor = null;
  projectDraft = null;
  render();
}
function bindClick(
  selector: string,
  handler: (element: HTMLButtonElement) => void | Promise<void>,
) {
  root.querySelectorAll<HTMLButtonElement>(selector).forEach((element) =>
    element.addEventListener("click", () => {
      Promise.resolve(handler(element)).catch((error) =>
        notify(errorText(error), true),
      );
    }),
  );
}
function bindEvents() {
  root.querySelector<HTMLSelectElement>("#platform-center")?.addEventListener("change", event => selectCenter((event.target as HTMLSelectElement).value));
  bindClick('[data-action="refresh-platform"]', refreshPlatform);
  bindClick('[data-action="upload-platform"]', uploadPlatform);
  bindClick('[data-action="choose-platform-jar"]', async () => {
    const generation = platformGeneration;
    try {
      const path = await open({ multiple: false, filters: [{ name: "平台 JAR", extensions: ["jar"] }] });
      if (generation === platformGeneration && typeof path === "string") { platformArtifact = path; render(); }
    } catch (error) {
      if (generation === platformGeneration) notify(errorText(error), true);
    }
  });
  bindClick('[data-platform-record]', async button => { platformRecord = button.dataset.platformRecord!; platformLogs = ""; await refreshPlatform(); });
  bindClick('[data-read-launch=""]', button => readLaunchContext("", button));
  root.querySelector<HTMLElement>(".binding-section")?.addEventListener("click", bindingSectionClick);
  root.querySelector<HTMLElement>(".binding-section")?.addEventListener("change", event => {
    const field = event.target as HTMLInputElement;
    if (field.name.startsWith("code-")) field.closest(".binding-row")?.querySelector<HTMLButtonElement>("[data-read-launch]")?.click();
  });
  root.querySelectorAll<HTMLElement>("[data-project-card]").forEach((card) => {
    card.addEventListener("dblclick", (event) => {
      if ((event.target as Element).closest("button, a, input, select, textarea")) return;
      openEditor("project", card.dataset.projectCard);
    });
  });
  bindClick("[data-open-progress]", (button) => {
    const item = state.projects.find((project) => project.id === button.dataset.progressProject);
    if (!item) return;
    let progress = projectProgress(item);
    if (!progress) {
      progress = { id: crypto.randomUUID(), projectId: item.id, projectName: item.name, centerId: "", centerName: "", phase: "prepare", state: "idle", message: "尚无推送记录", logs: [] };
      releaseProgress.set(progress.id, progress);
    }
    visibleProgressId = progress.id;
    editor = null;
    render();
    if (progress.historical && progress.releaseId && !progress.releaseId.startsWith("mcp-") && progress.state === "running") void streamDeployment(progress.releaseId);
  });
  bindClick('[data-action="close-progress"]', closeProgress);
  bindClick('[data-action="login-release"]', () => {
    const progress = releaseProgress.get(visibleProgressId);
    if (!progress?.requiresLogin || saving) return;
    editor = { kind: "release-login", id: progress.id };
    render();
  });
  bindClick('[data-action="continue-release"]', async () => {
    const progress = releaseProgress.get(visibleProgressId);
    if (progress?.requiresLogin && progress.releaseId) await continueRelease(progress.releaseId);
  });
  bindClick('[data-action="retry-release"]', async () => {
    const progress = releaseProgress.get(visibleProgressId);
    if (!progress || progress.state !== "failed") return;
    projectId = progress.projectId;
    await releaseProject(progress.centerId);
  });
  bindClick('[data-action="retry-tracking"]', async () => {
    const progress = releaseProgress.get(visibleProgressId);
    if (!progress?.releaseId) return;
    if (progress.releaseId.startsWith("mcp-")) { await refreshRelease(progress.releaseId); return; }
    progress.state = "running";
    progress.streamWarning = undefined;
    progress.message = "正在重新查询发布中心状态…";
    render();
    void monitorRelease(progress.releaseId);
    void streamDeployment(progress.releaseId);
  });
  root.querySelector<HTMLInputElement>('[name="worktreeEnabled"]')?.addEventListener("change", (event) => {
    const fields = root.querySelector<HTMLElement>("[data-branch-fields]");
    if (fields) fields.hidden = !(event.target as HTMLInputElement).checked;
  });
  bindClick("[data-edit-project]", (button) => openEditor("project", button.dataset.editProject));
  bindClick("[data-toggle-source]", async (button) => {
    cancelPendingPush();
    if (saving) return;
    const restriction = projectEditRestriction(button.dataset.toggleSource);
    if (restriction) { notify(restriction, true); return; }
    saving = true;
    try { await persist((current) => ({ ...current, projects: current.projects.map((item) => item.id === button.dataset.toggleSource ? { ...item, sourceMode: isWorktree(item) ? "local" : "branch", worktreeEnabled: true } : item) })); }
    finally { saving = false; render(); }
  });
  root.querySelectorAll<HTMLButtonElement>("[data-release-project]").forEach((button) => {
    const id = button.dataset.releaseProject!; const target = button.dataset.releaseCenter!;
    button.addEventListener("click", (event) => {
      cancelPendingPush();
      const item = state.projects.find((item) => item.id === id);
      if (!item || busy || saving) return;
      if (!isWorktree(item)) { projectId = id; void releaseProject(target).catch((error) => notify(errorText(error), true)); return; }
      if (event.detail < 2) pendingPush = window.setTimeout(() => openBranchPicker(id, target), 500);
    });
    button.addEventListener("dblclick", () => {
      cancelPendingPush();
      const item = state.projects.find((item) => item.id === id);
      if (item && isWorktree(item)) void pushWorktree(id, target, item.gitBranch ?? "").catch((error) => notify(errorText(error), true));
    });
  });
  bindClick("[data-close-branch]", closeBranchPicker);
  bindClick("[data-refresh-branches]", refreshBranches);
  root.querySelector<HTMLInputElement>('[name="branch"]')?.addEventListener("input", (event) => { if (branchPicker) branchPicker.branch = (event.target as HTMLInputElement).value; });
  root.querySelector<HTMLFormElement>("#branch-form")?.addEventListener("submit", (event) => {
    event.preventDefault(); const picker = branchPicker;
    if (picker) void pushWorktree(picker.projectId, picker.centerId, picker.branch).catch((error) => notify(errorText(error), true));
  });
  bindClick('[data-action="refresh-mcp"]', refreshMcpStatus);
  bindClick('[data-action="register-codex"]', async () => {
    if (saving) return;
    saving = true; render();
    try { notify(await call<string>("register_codex")); }
    catch (error) { notify(errorText(error), true); }
    finally { saving = false; render(); }
  });
  root.querySelector<HTMLFormElement>("#mcp-settings-form")?.addEventListener("submit", (event) => {
    event.preventDefault(); if (saving) return;
    const values = new FormData(event.currentTarget as HTMLFormElement);
    saving = true;
    void call<McpStatus>("configure_mcp", { enabled: values.get("mcpEnabled") === "on" })
      .then((status) => { mcpStatus = status; mcpError = ""; notify(status.running ? "MCP 服务已启动" : "MCP 服务已关闭"); })
      .catch((error) => { mcpError = errorText(error); })
      .finally(() => { saving = false; render(); });
    render();
  });
  root.querySelector<HTMLFormElement>("#worktree-settings-form")?.addEventListener("submit", (event) => {
    event.preventDefault();
    if (saving) return;
    const worktreeRoot = String(new FormData(event.currentTarget as HTMLFormElement).get("worktreeRoot") ?? "").trim();
    saving = true;
    void persist((current) => ({ ...current, worktreeRoot })).then(async () => { worktreeDirectory = await call<string>("get_worktree_directory"); notify("工作目录已保存"); }).catch((error) => notify(errorText(error), true)).finally(() => { saving = false; render(); });
  });
  bindClick("[data-show-project]", async (button) => {
    const artifact = artifacts.get(button.dataset.showProject!);
    if (artifact)
      await call("show_artifact", { artifactPath: artifact.artifactPath });
  });
  root
    .querySelector<HTMLFormElement>("#editor-form")
    ?.addEventListener("input", (event) => {
      if (editor?.kind !== "project") return;
      const field = event.target as HTMLInputElement;
      if (field.name?.startsWith("code-")) {
        const summary = field.closest(".binding-row")?.querySelector<HTMLElement>("[data-binding-summary]");
        if (summary) summary.textContent = field.value.trim() || "待选择云端项目";
      }
      root.querySelectorAll<HTMLElement>("[data-launch-context]").forEach(container => {
        const target = container.dataset.launchContext;
        const codeField = root.querySelector<HTMLFormElement>("#editor-form")?.elements.namedItem(`code-${target}`) as HTMLInputElement | null;
        const artifactName = (root.querySelector<HTMLFormElement>("#editor-form")?.elements.namedItem("artifactName") as HTMLInputElement | null)?.value.trim() || "";
        if (container.dataset.loadedCode && (container.dataset.loadedCode !== codeField?.value.trim() || container.dataset.loadedArtifact !== artifactName)) {
          container.dataset.request = String(Number(container.dataset.request || 0) + 1);
          container.querySelector<HTMLElement>("[data-launch-content]")!.textContent = "项目编码或制品文件名已变化，请重新读取云端配置。";
          const trigger = container.closest(".binding-row")?.querySelector<HTMLButtonElement>("[data-read-launch]");
          if (trigger) trigger.disabled = false;
          container.dataset.loadedCode = "";
          container.dataset.dirty = "false";
        }
      });

    });
  root
    .querySelector<HTMLSelectElement>("#apply-project-select")
    ?.addEventListener("change", (event) => {
      applyToProjectId = (event.target as HTMLSelectElement).value;
    });
  root
    .querySelector<HTMLSelectElement>("#center-select")
    ?.addEventListener("change", (event) =>
      selectCenter((event.target as HTMLSelectElement).value),
    );
  bindClick("[data-view]", (button) => navigate(button.dataset.view as View));
  bindClick("[data-edit-center]", (button) =>
    openEditor("center", button.dataset.editCenter),
  );
  bindClick("[data-edit-script]", (button) => openEditor("script", button.dataset.editScript));
  bindClick("[data-edit-cloud]", (button) =>
    openEditor("cloud", button.dataset.editCloud),
  );
  bindClick("[data-delete-script]", (button) =>
    deleteScript(button.dataset.deleteScript!),
  );
  bindClick("[data-test-center]", (button) =>
    testCenter(button.dataset.testCenter!, button),
  );
  bindClick("[data-open-center]", (button) => {
    selectCenter(button.dataset.openCenter!);
    navigate("cloud");
  });
  bindClick("[data-apply]", (button) => applyProject(button.dataset.apply!));
  bindClick("[data-monitor]", (button) =>
    refreshRelease(button.dataset.monitor!),
  );
  bindClick("[data-action]", (button) => handleAction(button.dataset.action!));
  root
    .querySelector<HTMLFormElement>("#editor-form")
    ?.addEventListener("submit", (event) => {
      event.preventDefault();
      void saveEditor(event.currentTarget as HTMLFormElement);
    });
}
async function handleAction(action: string) {
  if (action === "new-project") openEditor("project");
  if (action === "new-center") openEditor("center");
  if (action === "new-script") openEditor("script");
  if (action === "new-cloud") openEditor("cloud");
  if (action === "close-editor") closeEditor();
  if (action === "logout-center") {
    const item = state.centers.find((entry) => entry.id === editor?.id);
    if (item && !saving) {
      const button = root.querySelector<HTMLButtonElement>('[data-action="logout-center"]');
      if (button) button.disabled = true;
      try {
        await call("logout_center", { baseUrl: item.baseUrl });
        catalogs.delete(item.id);
        if (centerId === item.id) {
          cloudLoaded = false;
          cloudProjects = [];
          cloudError = "";
        }
        notify(`已退出 ${item.name}`);
      } finally {
        if (button) button.disabled = false;
      }
    }
  }
  if (action === "load-cloud") await loadCloud();
  if (action === "choose-worktree-root") {
    const folder = await open({ directory: true, multiple: false, title: "选择工作区管理目录" });
    const input = root.querySelector<HTMLInputElement>('[name="worktreeRoot"]');
    if (folder && input) input.value = String(folder);
  }
  if (action === "choose-folder") {
    const folder = await open({
      directory: true,
      multiple: false,
      title: "选择本机项目目录",
    });
    const input = root.querySelector<HTMLInputElement>('[name="root"]');
    if (folder && input) {
      input.value = String(folder);
      input.dispatchEvent(new Event("input", { bubbles: true }));
    }
  }
  if (action === "import-script") {
    const path = await open({
      multiple: false,
      filters: [{ name: "打包脚本", extensions: ["ps1", "cmd", "bat"] }],
    });
    if (path) {
      const imported = await call<string>("import_script", { filePath: path });
      root.querySelector<HTMLInputElement>('[name="filePath"]')!.value =
        imported;
      root.querySelector<HTMLSpanElement>("#script-file-label")!.textContent =
        String(path).split(/[\\/]/).pop()!;
      root.querySelector<HTMLTextAreaElement>('[name="command"]')!.value = "";
    }
  }
  if (action === "clear-script-file") {
    root.querySelector<HTMLInputElement>('[name="filePath"]')!.value = "";
    root.querySelector<HTMLSpanElement>("#script-file-label")!.textContent =
      "未选择文件";
  }
}
async function loadCloud() {
  const selected = center();
  if (!selected || cloudBusy) return;
  const requestedCenterId = selected.id;
  const requestedBaseUrl = selected.baseUrl;
  const requestIsCurrent = () =>
    centerId === requestedCenterId && center()?.baseUrl === requestedBaseUrl;
  cloudBusy = true;
  cloudError = "";
  render();
  try {
    const result = await call<DeployConfig[]>("get_deploy_configs", {
      baseUrl: selected.baseUrl,
    });
    if (!requestIsCurrent()) return;
    cloudProjects = result;
    catalogs.set(requestedCenterId, {
      baseUrl: requestedBaseUrl,
      projects: result,
    });
    cloudLoaded = true;
  } catch (error) {
    if (requestIsCurrent()) cloudError = errorText(error);
  } finally {
    cloudBusy = false;
    if (!editor) render();
    if (!requestIsCurrent() && view === "cloud") void loadCloud();
  }
}
async function applyProject(code: string) {
  const requestedCenterId = centerId;
  const config = cloudProjects.find((item) => item.code === code);
  if (!config) return;
  const existing = state.projects.find((item) =>
    bindingsFor(item).some(
      (binding) =>
        binding.centerId === requestedCenterId &&
        binding.deployConfigCode === code,
    ),
  );
  if (existing && !applyToProjectId) {
    projectId = existing.id;
    navigate("workspace");
    return;
  }
  const destination = applyToProjectId;
  const restriction = projectEditRestriction(destination);
  if (restriction) throw new Error(restriction);
  const item: Project = {
    id: crypto.randomUUID(),
    name: config.name,
    root: "",
    scriptId: "",
    outputDir: config.deployType === "FRONTEND" ? "dist" : "",
    artifactName: `${config.code}.${config.deployType === "FRONTEND" ? "zip" : "jar"}`,
    centerId: requestedCenterId,
    deployConfigCode: code,
    bindings: [
      {
        centerId: requestedCenterId,
        deployConfigCode: code,
        baseCommand: "",
        arguments: "",
      },
    ],
  };
  await persist((current) => {
    if (destination)
      return {
        ...current,
        projects: current.projects.map((project) =>
          project.id === destination
            ? {
                ...project,
                bindings: [
                  ...bindingsFor(project).filter(
                    (binding) => binding.centerId !== requestedCenterId,
                  ),
                  {
                    centerId: requestedCenterId,
                    deployConfigCode: code,
                    baseCommand: "",
                    arguments: "",
                  },
                ],
              }
            : project,
        ),
      };
    if (
      current.projects.some((project) =>
        bindingsFor(project).some(
          (binding) =>
            binding.centerId === requestedCenterId &&
            binding.deployConfigCode === code,
        ),
      )
    )
      return current;
    return { ...current, projects: [...current.projects, item] };
  });
  projectId =
    destination ||
    state.projects.find((item) =>
      bindingsFor(item).some(
        (binding) =>
          binding.centerId === requestedCenterId &&
          binding.deployConfigCode === code,
      ),
    )!.id;
  artifacts.delete(projectId);
  navigate("workspace");
  notify(destination ? "云端项目已绑定" : "项目已添加，请配置本机目录和脚本");
}
async function saveEditor(form: HTMLFormElement) {
  const currentEditor = editor;
  if (!currentEditor || saving) return;
  const restriction = editorRestriction(currentEditor);
  if (restriction) { syncEditorRestrictions(); notify(restriction, true); return; }
  if (form.querySelector('[data-launch-context][data-dirty="true"], [data-launch-context][data-saving="true"]')) {
    notify("请先保存云端参数，或刷新以放弃修改，再保存项目", true);
    return;
  }
  const values = new FormData(form);
  const value = (name: string) => String(values.get(name) ?? "").trim();
  saving = true;
  form
    .querySelectorAll<HTMLButtonElement>('[data-action="close-editor"]')
    .forEach((button) => {
      button.disabled = true;
    });
  form.querySelector<HTMLFieldSetElement>("fieldset")!.disabled = true;
  form.querySelector<HTMLButtonElement>('[type="submit"]')!.disabled = true;
  form.querySelector<HTMLButtonElement>('[type="submit"]')!.textContent =
    "保存中…";
  let centerLoginMessage = "";
  try {
    if (currentEditor.kind === "release-login") {
      const progress = releaseProgress.get(currentEditor.id ?? "");
      const record = state.releases.find(item => item.id === progress?.releaseId);
      const target = state.centers.find(item => item.id === progress?.centerId);
      if (!progress?.releaseId || !target || !record?.baseUrl) throw new Error("发布任务或发布中心已不可用，请重新发布");
      await call("login_center", { baseUrl: record.baseUrl, username: value("loginUsername"), password: String(values.get("loginPassword") ?? "") });
      await continueRelease(progress.releaseId);
    } else if (currentEditor.kind === "project") {
      const item = readProjectForm(values);
      const previous = state.projects.find((project) => project.id === item.id);
      if (
        !item.name ||
        !item.root ||
        !item.buildCommand?.trim() ||
        !item.outputDir ||
        !item.artifactName
      )
        throw new Error("请填写名称、目录、打包命令和产物配置");
      if (/[\\/:*?"<>|]/.test(item.artifactName))
        throw new Error("制品文件名不能包含目录或无效字符");
      if (bindingsFor(item).some((binding) => !binding.deployConfigCode))
        throw new Error("请为已添加的研发中心选择云端项目编码");
      for (const binding of bindingsFor(item).filter(binding => binding.logObservationEnabled)) {
        try { new Intl.DateTimeFormat("zh-CN", { timeZone: binding.logTimezone || "Asia/Shanghai" }); }
        catch { throw new Error("日志时区无效，请填写 Asia/Shanghai、UTC 等 IANA 时区"); }
      }
      await persist((current) => ({
        ...current,
        projects: current.projects.some((project) => project.id === item.id)
          ? current.projects.map((project) =>
              project.id === item.id ? item : project,
            )
          : [...current.projects, item],
      }));
      projectId = item.id;
      const before = previous;
      if (
        ["root", "scriptId", "buildCommand", "outputDir", "artifactName", "sourceMode", "worktreeEnabled", "gitRemote", "gitBranch", "gitPrepareCommand"].some(
          (key) =>
            !before ||
            before[key as keyof Project] !== item[key as keyof Project],
        )
      )
        artifacts.delete(item.id);
    } else if (currentEditor.kind === "center") {
      const url = new URL(value("baseUrl"));
      if (
        !["http:", "https:"].includes(url.protocol) ||
        url.username ||
        url.password ||
        url.search ||
        url.hash
      )
        throw new Error("请输入有效的 HTTP/HTTPS 发布中心地址");
      const item: DeploymentCenter = {
        id: currentEditor.id ?? crypto.randomUUID(),
        name: value("name"),
        baseUrl: url.href.replace(/\/$/, ""),
        production: values.get("production") === "on",
      };
      const originalCenter = state.centers.find(center => center.id === item.id);
      if (originalCenter && activeCenterRelease(item.id) && item.baseUrl !== originalCenter.baseUrl)
        throw new Error("此中心仍有发布任务，暂时不能修改服务地址；其他信息可正常保存。");
      const loginPassword = String(values.get("centerCredential") ?? "");
      if (loginPassword) {
        centerLoginMessage = await call<string>("login_center", { baseUrl: item.baseUrl, username: value("loginUsername"), password: loginPassword });
      }
      await persist((current) => ({
        ...current,
        centers: currentEditor.id
          ? current.centers.map((entry) =>
              entry.id === item.id ? item : entry,
            )
          : [...current.centers, item],
      }));
      if (!centerId) centerId = item.id;
      if (item.id === centerId) {
        state.projects
          .filter((project) =>
            bindingsFor(project).some(
              (binding) => binding.centerId === item.id,
            ),
          )
          .forEach((project) => artifacts.delete(project.id));
        cloudLoaded = false;
        cloudProjects = [];
        cloudError = "";
      }
    } else if (currentEditor.kind === "script") {
      const command = value("command");
      const filePath = value("filePath");
      if (Boolean(command) === Boolean(filePath))
        throw new Error("请填写命令或导入脚本文件，选择其中一种方式");
      const item: ScriptPreset = {
        id: currentEditor.id ?? crypto.randomUUID(),
        name: value("name"),
        command,
        description: value("description"),
        filePath: filePath || null,
      };
      await persist((current) => ({
        ...current,
        scripts: currentEditor.id
          ? current.scripts.map((entry) =>
              entry.id === item.id ? item : entry,
            )
          : [...current.scripts, item],
      }));
      state.projects
        .filter((project) => typeof project.buildCommand !== "string" && project.scriptId === item.id)
        .forEach((project) => artifacts.delete(project.id));
    } else {
      const selected = center();
      if (!selected) throw new Error("请选择发布中心");
      const original = cloudProjects.find(
        (item) => item.code === currentEditor.id,
      );
      const config: DeployConfig = {
        ...original,
        id: original?.id ?? null,
        code: value("code"),
        name: value("name"),
        deployType: value("deployType"),
        filePattern: value("filePattern"),
        deployPath: value("deployPath"),
        command: form.querySelector('[data-launch-context][data-standard="true"]') ? (original?.command || "") : value("command"),
        commandExecutor: value("commandExecutor"),
        workingDirectory: value("workingDirectory"),
        frontendPreservePaths: value("preservePaths")
          .split(/\r?\n/)
          .map((path) => path.trim())
          .filter(Boolean),
      };
      if (config.deployType === "BACKEND" && !config.command)
        throw new Error("后端项目需要填写启动命令");
      const saved = await call<DeployConfig>("save_deploy_config", {
        baseUrl: selected.baseUrl,
        config,
      });
      cloudProjects = [
        ...cloudProjects.filter((item) => item.code !== saved.code),
        saved,
      ];
      cloudLoaded = true;
      catalogs.set(selected.id, {
        baseUrl: selected.baseUrl,
        projects: cloudProjects,
      });
    }
    editor = null;
    saving = false;
    render();
    notify(centerLoginMessage || (currentEditor.kind === "release-login" ? "登录成功，已继续发布" : currentEditor.kind === "cloud" ? "云端项目已保存" : "配置已保存"));
  } catch (error) {
    saving = false;
    form
      .querySelectorAll<HTMLButtonElement>('[data-action="close-editor"]')
      .forEach((button) => {
        button.disabled = false;
      });
    form.querySelector<HTMLFieldSetElement>("fieldset")!.disabled = Boolean(editorRestriction());
    form.querySelector<HTMLButtonElement>('[type="submit"]')!.disabled = Boolean(editorRestriction());
    form.querySelector<HTMLButtonElement>('[type="submit"]')!.textContent =
      currentEditor.kind === "release-login" ? "登录并继续发布" : "保存";
    root.querySelector<HTMLParagraphElement>("#form-error")!.textContent =
      errorText(error);
    syncEditorRestrictions();
  }
}
async function deleteScript(id: string) {
  if (state.projects.some((item) => typeof item.buildCommand !== "string" && item.scriptId === id))
    throw new Error("此脚本已绑定项目，请先在项目中更换脚本");
  await persist((current) => ({
    ...current,
    scripts: current.scripts.filter((item) => item.id !== id),
  }));
  render();
  notify("脚本已从列表移除");
}
async function testCenter(id: string, button: HTMLButtonElement) {
  const selected = state.centers.find((item) => item.id === id);
  if (!selected) return;
  button.disabled = true;
  button.textContent = "连接中…";
  try {
    await call("test_center", { baseUrl: selected.baseUrl });
    notify(`${selected.name} 连接正常`);
  } finally {
    button.disabled = false;
    button.textContent = "测试连接";
  }
}
function appendLog(event: BuildLog) {
  const progress = latestProgress(event.projectId);
  if (event.stream === "stage") {
    if (progress?.state === "running" && ["prepare", "build", "verify"].includes(event.line)) {
      const phase = event.line as ReleaseStage;
      const message = phase === "prepare" ? "准备项目代码与打包环境…" : phase === "build" ? "正在项目目录执行打包命令…" : "正在核对制品路径、大小和 SHA-256…";
      setProgressStage(progress, phase, message);
    }
    return;
  }
  if (progress?.state === "running") progressLog(progress, event.line, event.stream === "info" ? "工作台" : "脚本");
  const entries = logs.get(event.projectId) ?? [];
  entries.push(event);
  if (entries.length > 2000) entries.shift();
  logs.set(event.projectId, entries);
  renderLog();
}
function renderLog() {
  root.querySelectorAll<HTMLPreElement>("[data-progress-log]").forEach((output) => {
    const nearBottom = output.scrollHeight - output.scrollTop - output.clientHeight < 60;
    output.textContent = releaseProgress.get(output.dataset.progressLog!)?.logs.join("\n") || "等待执行输出…";
    if (nearBottom) output.scrollTop = output.scrollHeight;
  });
  root
    .querySelectorAll<HTMLPreElement>("[data-log-project]")
    .forEach((output) => {
      output.textContent =
        (logs.get(output.dataset.logProject!) ?? [])
          .map((entry) => entry.line)
          .join("\n") || "打包后显示脚本输出";
      output.scrollTop = output.scrollHeight;
    });
}
async function releaseProject(targetId: string) {
  cancelPendingPush();
  const current = project();
  const target = state.centers.find((item) => item.id === targetId);
  if (!current || !target || busy) return;
  if (state.releases.some((record) => record.projectId === current.id && !terminal(record.state)))
    throw new Error("该项目仍有发布任务，请先核实执行状态");
  if (!scriptFor(current) || !readyProject(current)) throw new Error("请先完整配置项目目录、打包命令和制品文件位置");
  const binding = bindingFor(current, targetId);
  if (!binding?.deployConfigCode) throw new Error("请先绑定发布中心的云端项目");
  if (target.production && !window.confirm(`确认发布到生产环境「${target.name}」？这会运行已配置的部署命令。`)) return;
  busy = true; busyProjectId = current.id;
  editor = null; branchPicker = null;
  try {
    const job = await call<SharedReleaseJob>("start_release", { request: {
      projectId: current.id, centerId: targetId, requestId: crypto.randomUUID(),
      ...(isWorktree(current) ? { branch: current.gitBranch } : {}), confirmProduction: target.production,
    }});
    receiveSharedRelease(job);
    visibleProgressId = job.id;
    render();
  } catch (error) {
    busy = false; busyProjectId = "";
    buildMessages.set(current.id, { text: errorText(error), error: true });
    render(); throw error;
  }
}
async function continueRelease(id: string) {
  if (resumingReleases.has(id)) return;
  resumingReleases.add(id);
  if (!editor) render();
  try {
    const job = await call<SharedReleaseJob>("resume_release", { releaseId: id });
    receiveSharedRelease(job);
    visibleProgressId = job.id;
  } finally {
    resumingReleases.delete(id);
    if (!editor) render();
  }
}
function receiveSharedRelease(job: SharedReleaseJob) {
  let progress = releaseProgress.get(job.id);
  if (!progress) {
    progress = { id: job.id, releaseId: job.id, projectId: job.projectId, projectName: job.projectName,
      centerId: job.centerId, centerName: job.centerName, phase: job.phase, state: "running", logs: [], message: job.message };
    releaseProgress.set(job.id, progress);
  }
  progress.phase = job.phase;
  progress.createdAt = job.createdAt;
  progress.requiresLogin = job.state === "AUTH_REQUIRED";
  progress.state = job.state === "SUCCESS" ? "success" : ["FAILED", "INTERRUPTED", "AUTH_REQUIRED"].includes(job.state) ? "failed" : ["UNKNOWN", "TRACKING_ERROR"].includes(job.state) ? "tracking-error" : "running";
  if (!progress.logs.length || progress.message !== job.message) progressLog(progress, job.message);
  progress.message = job.message;
  progress.artifact = job.artifact;
  progress.serverProgress = job.serverProgress;
  const release: ReleaseRecord = { id: job.id, projectId: job.projectId, centerId: job.centerId,
    projectName: job.projectName, centerName: job.centerName, artifactName: job.artifact?.artifactName ?? "",
    gitCommit: job.artifact?.gitCommit, gitBranch: job.artifact?.gitBranch, baseUrl: job.baseUrl,
    taskId: job.taskId, state: job.state, message: job.message, createdAt: job.createdAt };
  state.releases = [release, ...state.releases.filter((item) => item.id !== job.id)]
    .sort((a, b) => (Date.parse(b.createdAt) || 0) - (Date.parse(a.createdAt) || 0)).slice(0, 200);
  const building = [...releaseProgress.values()].find((item) => item.state === "running" && item.phase !== "deploy");
  busy = Boolean(building); busyProjectId = building?.projectId ?? "";
  buildMessages.set(job.projectId, { text: `${job.centerName} · ${job.message}`, error: progress.state === "failed" || progress.state === "tracking-error" });
  if (!editor) render(); else syncEditorRestrictions();
}
async function refreshMcpStatus() {
  try { mcpStatus = await call<McpStatus>("get_mcp_status"); mcpError = ""; }
  catch (error) { mcpError = errorText(error); }
  if (view === "mcp") render();
}
function mcpView() {
  return `${pageHeader("Codex / MCP", "让 Codex 发布项目、更新远端平台，并查询任务进度。")}
    <form id="mcp-settings-form" class="worktree-settings mcp-settings" aria-label="MCP 服务设置">
      <div class="mcp-status" role="status"><strong>${mcpStatus?.running ? "服务已启动" : "服务未启动"}</strong><span>stdio · 本机连接</span></div>
      ${mcpError || mcpStatus?.error ? `<p class="field-note error" role="alert">${escape(mcpError || mcpStatus?.error)}</p>` : ""}
      <label class="checkbox"><input name="mcpEnabled" type="checkbox" ${mcpStatus?.enabled ? "checked" : ""}/>启用本机 MCP 服务</label>
      <p class="field-note">Codex 启动 shipyard-mcp.exe，发布使用当前工作台的登录会话。使用发布工具时请保持工作台运行。</p>
      <div class="mcp-actions"><button type="submit" class="primary" ${saving || !mcpStatus ? "disabled" : ""}>${saving ? "正在保存…" : "保存服务设置"}</button><button type="button" data-action="refresh-mcp">刷新状态</button></div>
      <hr/>
      <div><h2>连接 Codex</h2><p class="field-note">仅更新当前用户 Codex 配置中的 shipyard MCP 条目，保留其他设置。登记后请刷新 Codex 的 MCP 连接，或新建会话；必要时重启 Codex。</p></div>
      <div class="mcp-actions"><button type="button" data-action="register-codex" ${saving || !mcpStatus?.codexConfig ? "disabled" : ""}>登记到 Codex</button></div>
      <details><summary>手动配置</summary><textarea class="mcp-config" aria-label="Codex MCP 配置" readonly rows="3">${escape(mcpStatus?.codexConfig ?? "")}</textarea></details>
      <p class="field-note">支持项目发布、平台自更新与任务查询。生产发布须明确确认，提交超时后先查询原任务。</p>
    </form>`;
}

async function updateRelease(id: string) {
  const release = state.releases.find((item) => item.id === id);
  const selected = state.centers.find((item) => item.id === release?.centerId);
  if (!release?.taskId || !selected) return true;
  const result = await call<TaskStatus>("get_deployment_task", {
    baseUrl: release.baseUrl ?? selected.baseUrl,
    taskId: release.taskId,
  });
  applyServerProgress(id, result);
  await persist((current) => ({
    ...current,
    releases: current.releases.map((item) =>
      item.id === id
        ? {
            ...item,
            state: result.state,
            message: result.error || result.message,
          }
        : item,
    ),
  }));
  if (release.projectId && busyProjectId !== release.projectId) buildMessages.set(release.projectId, {text: `${release.centerName} · ${statusLabels[result.state] ?? result.state}`, error: result.state === "FAILED" || result.state === "INTERRUPTED"});
  if (!editor) render();
  return result.completed || terminal(result.state);
}
async function refreshRelease(id: string) {
  if (id.startsWith("mcp-")) { receiveSharedRelease(await call<SharedReleaseJob>("get_release", { releaseId: id })); return; }
  if (monitoring.has(id)) await updateRelease(id);
  else void monitorRelease(id);
}
async function monitorRelease(id: string) {
  if (monitoring.has(id)) return;
  monitoring.add(id);
  try {
    for (;;) {
      if (await updateRelease(id)) break;
      await new Promise((resolve) => window.setTimeout(resolve, 2000));
    }
  } catch (error) {
    const progress = progressForRelease(id);
    if (progress && progress.state !== "success" && progress.state !== "failed") {
      progress.state = "tracking-error";
      progress.message = "无法查询服务端结果，部署可能仍在继续。请重新跟踪确认结果。";
      progressLog(progress, errorText(error), "状态查询");
    }
    notify(`状态跟踪中断，可在发布记录中继续跟踪。${errorText(error)}`, true);
  } finally {
    monitoring.delete(id);
    if (!editor) render(); else syncEditorRestrictions();
  }
}
function formatDate(value: string) {
  const date = new Date(value);
  return Number.isNaN(date.getTime())
    ? value
    : date.toLocaleString("zh-CN", { hour12: false });
}
async function bootstrap() {
  if (isTauri()) {
    try {
      state = await call<WorkbenchState>("load_state");
      await listen<SharedReleaseJob>("release-job", (event) => receiveSharedRelease(event.payload));
      await listen<BuildLog>("build-log", (event) => appendLog(event.payload));
      await listen<DeploymentEvent>("deployment-event", (event) => receiveDeploymentEvent(event.payload));
    } catch (error) {
      render();
      notify(errorText(error), true);
      return;
    }
  }
  for (const release of state.releases.filter((item) => item.id.startsWith("mcp-"))) {
    try { receiveSharedRelease(await call<SharedReleaseJob>("get_release", { releaseId: release.id })); }
    catch (error) { console.warn("读取共享发布任务失败", errorText(error)); }
  }
  centerId = state.centers[0]?.id ?? "";
  projectId = localProjects()[0]?.id ?? "";
  render();
  state.releases
    .filter(
      (release) =>
        !release.id.startsWith("mcp-") && !terminal(release.state) && release.centerId && release.taskId,
    )
    .forEach((release) => void monitorRelease(release.id));
}
void bootstrap();
