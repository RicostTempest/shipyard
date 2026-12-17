import * as vscode from "vscode";
import selectStyles from "../../src/main/frontend/public/select.css";

export type DeployViewPhase = "idle" | "running" | "success" | "error";

export interface DeployViewPlatformProfile {
  name: string;
  baseUrl: string;
  production: boolean;
}

export interface DeployViewProject {
  key: string;
  name: string;
  platformProfile: string;
  platformProfiles: DeployViewPlatformProfile[];
  deployConfigReference: string;
  rootPath: string;
  buildCommand: string;
  outputDir: string;
  artifactName: string;
}

export interface DeployViewStatus {
  phase: DeployViewPhase;
  title: string;
  detail: string;
  progress: number;
}

export interface DeployViewActions {
  loadProjects(): Promise<DeployViewProject[]>;
  deploy(projectKey: string, platformProfile?: string): Promise<void>;
  deployArtifact(projectKey: string, platformProfile?: string): Promise<void>;
  buildArtifact(projectKey: string, platformProfile?: string): Promise<void>;
  openProjectConfig(projectKey: string): Promise<void>;
}

interface WebviewMessage {
  type?: string;
  projectKey?: string;
  platformProfile?: string;
}

const MAX_LOG_LINES = 500;

export class QuickDeployViewProvider implements vscode.WebviewViewProvider, vscode.Disposable {
  static readonly viewType = "quickDeploy.dashboard";

  private view?: vscode.WebviewView;
  private readonly disposables: vscode.Disposable[] = [];
  private readonly logs: string[] = [];
  private projects: DeployViewProject[] = [];
  private status: DeployViewStatus = {
    phase: "idle",
    title: "准备就绪",
    detail: "选择项目后即可构建或部署",
    progress: 0
  };

  constructor(
    private readonly extensionUri: vscode.Uri,
    private readonly actions: DeployViewActions
  ) {}

  resolveWebviewView(view: vscode.WebviewView): void {
    this.view = view;
    view.webview.options = {
      enableScripts: true,
      localResourceRoots: [vscode.Uri.joinPath(this.extensionUri, "media")]
    };
    view.webview.html = this.html(view.webview);
    this.disposables.push(
      view.webview.onDidReceiveMessage((message: WebviewMessage) => this.handleMessage(message)),
      view.onDidDispose(() => {
        if (this.view === view) {
          this.view = undefined;
        }
      })
    );
    void this.refresh();
  }

  appendLog(line: string): void {
    this.logs.push(line);
    if (this.logs.length > MAX_LOG_LINES) {
      this.logs.splice(0, this.logs.length - MAX_LOG_LINES);
    }
    void this.postMessage({ type: "log", line });
  }

  setStatus(status: DeployViewStatus): void {
    this.status = {
      ...status,
      progress: Math.max(0, Math.min(100, Math.round(status.progress)))
    };
    void this.postMessage({ type: "status", status: this.status });
  }

  async refresh(): Promise<void> {
    try {
      this.projects = await this.actions.loadProjects();
      await this.postSnapshot();
    } catch (error) {
      const message = error instanceof Error ? error.message : String(error);
      this.setStatus({ phase: "error", title: "配置读取失败", detail: message, progress: 0 });
      await this.postSnapshot();
    }
  }

  dispose(): void {
    for (const disposable of this.disposables) {
      disposable.dispose();
    }
  }

  private async handleMessage(message: WebviewMessage): Promise<void> {
    const projectKey = message.projectKey ?? "";
    switch (message.type) {
      case "ready":
      case "refresh":
        await this.refresh();
        return;
      case "clearLogs":
        this.logs.length = 0;
        await this.postMessage({ type: "logsCleared" });
        return;
      case "deploy":
        await this.actions.deploy(projectKey, message.platformProfile);
        return;
      case "deployArtifact":
        await this.actions.deployArtifact(projectKey, message.platformProfile);
        return;
      case "buildArtifact":
        await this.actions.buildArtifact(projectKey, message.platformProfile);
        return;
      case "openProjectConfig":
        await this.actions.openProjectConfig(projectKey);
        return;
      default:
        return;
    }
  }

  private postSnapshot(): Thenable<boolean> | undefined {
    return this.postMessage({
      type: "snapshot",
      projects: this.projects,
      status: this.status,
      logs: this.logs
    });
  }

  private postMessage(message: unknown): Thenable<boolean> | undefined {
    return this.view?.webview.postMessage(message);
  }

  private html(webview: vscode.Webview): string {
    const nonce = createNonce();
    const csp = [
      "default-src 'none'",
      `style-src ${webview.cspSource} 'nonce-${nonce}'`,
      `script-src 'nonce-${nonce}'`,
      "img-src data:"
    ].join("; ");
    return `<!DOCTYPE html>
<html lang="zh-CN">
<head>
  <meta charset="UTF-8">
  <meta name="viewport" content="width=device-width, initial-scale=1.0">
  <meta http-equiv="Content-Security-Policy" content="${csp}">
  <title>Shipyard</title>
  <style nonce="${nonce}">
    ${selectStyles}
    * { box-sizing: border-box; }
    :root {
      color-scheme: light dark;
      --select-surface: var(--vscode-dropdown-background);
      --select-text: var(--vscode-dropdown-foreground);
      --select-border: var(--vscode-dropdown-border, var(--vscode-widget-border));
      --select-hover-border: var(--vscode-focusBorder);
      --select-focus: var(--vscode-focusBorder);
      --select-muted: var(--vscode-descriptionForeground);
      --select-active-surface: var(--vscode-list-activeSelectionBackground);
      --select-active-text: var(--vscode-list-activeSelectionForeground);
      --select-hover-surface: var(--vscode-list-hoverBackground);
      --select-radius: 6px;
      --select-font-size: 13px;
    }
    body {
      margin: 0;
      color: var(--vscode-foreground);
      background: var(--vscode-sideBar-background);
      font-family: var(--vscode-font-family);
      font-size: 13px;
    }
    button, select { font: inherit; }
    button { cursor: pointer; }
    button:disabled { cursor: not-allowed; opacity: .52; }
    button:focus-visible, select:focus-visible {
      outline: 1px solid var(--vscode-focusBorder);
      outline-offset: 2px;
    }
    .shell { min-width: 220px; padding: 14px 14px 20px; }
    .icon { width: 16px; height: 16px; flex: 0 0 16px; fill: none; stroke: currentColor; stroke-linecap: round; stroke-linejoin: round; stroke-width: 2; }
    .section {
      padding: 14px 0;
      border-top: 1px solid var(--vscode-sideBarSectionHeader-border, var(--vscode-widget-border));
    }
    .section-title {
      display: flex;
      align-items: center;
      justify-content: space-between;
      min-height: 22px;
      margin-bottom: 9px;
    }
    .section-title h2 { margin: 0; font-size: 11px; font-weight: 700; letter-spacing: 0; text-transform: uppercase; }
    .field-label { display: block; margin-bottom: 6px; color: var(--vscode-descriptionForeground); font-size: 11px; }
    .platform-label { margin-top: 10px; }
    select { width: 100%; }
    .project-details {
      display: grid;
      grid-template-columns: minmax(0, 1fr) minmax(70px, .65fr);
      gap: 9px 12px;
      margin: 11px 0 0;
    }
    .detail { min-width: 0; }
    .detail.wide { grid-column: 1 / -1; }
    .detail dt { margin: 0 0 3px; color: var(--vscode-descriptionForeground); font-size: 10px; }
    .detail dd { margin: 0; overflow-wrap: anywhere; font-size: 12px; line-height: 1.35; }
    .mono { font-family: var(--vscode-editor-font-family); }
    .environment {
      display: inline-flex;
      align-items: center;
      gap: 5px;
    }
    .environment::before { width: 6px; height: 6px; background: #42b883; border-radius: 50%; content: ""; }
    .environment.production::before { background: #e2a23b; }
    .actions { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 8px; }
    .button {
      display: inline-flex;
      align-items: center;
      justify-content: center;
      gap: 7px;
      min-width: 0;
      min-height: 32px;
      padding: 6px 9px;
      color: var(--vscode-button-secondaryForeground);
      background: var(--vscode-button-secondaryBackground);
      border: 1px solid var(--vscode-button-border, transparent);
      border-radius: 4px;
      transition: background-color 160ms ease, border-color 160ms ease;
    }
    .button:hover:not(:disabled) { background: var(--vscode-button-secondaryHoverBackground); }
    .button.primary {
      grid-column: 1 / -1;
      min-height: 36px;
      color: #08241b;
      background: #48c99a;
      border-color: #48c99a;
      font-weight: 700;
    }
    .button.primary:hover:not(:disabled) { background: #5ad4a8; border-color: #5ad4a8; }
    .button.wide { grid-column: 1 / -1; }
    .icon-button {
      display: inline-grid;
      width: 26px;
      height: 26px;
      padding: 0;
      place-items: center;
      color: var(--vscode-icon-foreground);
      background: transparent;
      border: 0;
      border-radius: 4px;
    }
    .icon-button:hover:not(:disabled) { background: var(--vscode-toolbar-hoverBackground); }
    .status-panel {
      padding: 11px;
      background: var(--vscode-editorWidget-background);
      border: 1px solid var(--vscode-widget-border);
      border-left: 3px solid var(--vscode-descriptionForeground);
      border-radius: 4px;
    }
    .status-panel.running { border-left-color: #d7a13b; }
    .status-panel.success { border-left-color: #42b883; }
    .status-panel.error { border-left-color: var(--vscode-errorForeground); }
    .status-line { display: flex; align-items: flex-start; justify-content: space-between; gap: 10px; }
    .status-copy { min-width: 0; }
    .status-copy strong { display: block; font-size: 12px; }
    .status-copy span { display: block; margin-top: 4px; color: var(--vscode-descriptionForeground); font-size: 11px; line-height: 1.4; overflow-wrap: anywhere; }
    .status-value { flex: 0 0 auto; color: var(--vscode-descriptionForeground); font-family: var(--vscode-editor-font-family); font-size: 11px; }
    .progress-track { height: 4px; margin-top: 10px; overflow: hidden; background: var(--vscode-progressBar-background, #315f50); border-radius: 2px; opacity: .4; }
    .progress-bar { width: 0; height: 100%; background: #48c99a; transition: width 180ms ease; }
    .status-panel.running .progress-track { opacity: 1; }
    .log-toolbar { display: flex; align-items: center; gap: 2px; }
    .log-output {
      width: 100%;
      height: clamp(190px, 34vh, 340px);
      margin: 0;
      padding: 10px;
      overflow: auto;
      color: var(--vscode-terminal-foreground, var(--vscode-editor-foreground));
      background: var(--vscode-terminal-background, var(--vscode-editor-background));
      border: 1px solid var(--vscode-widget-border);
      border-radius: 4px;
      font: 11px/1.55 var(--vscode-editor-font-family);
      overflow-wrap: anywhere;
      white-space: pre-wrap;
    }
    .empty { padding: 18px 0 4px; color: var(--vscode-descriptionForeground); text-align: center; }
    .empty strong { display: block; margin-bottom: 5px; color: var(--vscode-foreground); font-size: 12px; }
    .hidden { display: none !important; }
    @media (max-width: 265px) {
      .actions, .project-details { grid-template-columns: 1fr; }
      .detail.wide, .button.primary, .button.wide { grid-column: 1; }
    }
    @media (prefers-reduced-motion: reduce) {
      *, *::before, *::after { scroll-behavior: auto !important; transition-duration: 0s !important; }
    }
  </style>
</head>
<body>
  <main class="shell">
    <section class="section" aria-labelledby="project-title">
      <div class="section-title">
        <h2 id="project-title">部署项目</h2>
        <button class="icon-button" id="refresh" type="button" title="刷新项目">${icon("refresh")}</button>
      </div>
      <div id="project-content">
        <label class="field-label" for="project-select">当前项目</label>
        <select id="project-select" aria-label="选择部署项目"></select>
        <label class="field-label platform-label" for="platform-select">部署平台</label>
        <select id="platform-select" aria-label="选择部署平台"></select>
        <dl class="project-details">
          <div class="detail wide"><dt>平台地址</dt><dd class="mono" id="platform-url"></dd></div>
          <div class="detail"><dt>配置标识</dt><dd class="mono" id="config-reference"></dd></div>
          <div class="detail"><dt>环境类型</dt><dd id="profile"></dd></div>
          <div class="detail wide"><dt>构建</dt><dd class="mono" id="build-command"></dd></div>
          <div class="detail"><dt>产物目录</dt><dd class="mono" id="output-dir"></dd></div>
          <div class="detail"><dt>ZIP</dt><dd class="mono" id="artifact-name"></dd></div>
        </dl>
      </div>
      <div class="empty hidden" id="empty-projects">
        <strong>尚未配置部署项目</strong>
        在当前工作区初始化配置后即可开始。
      </div>
    </section>

    <section class="section" aria-label="部署操作">
      <div class="actions">
        <button class="button primary" id="deploy" type="button">${icon("uploadCloud")}<span>构建并部署</span></button>
        <button class="button wide" id="deploy-artifact" type="button">${icon("historyUpload")}<span>选择历史 ZIP 部署</span></button>
        <button class="button" id="build-artifact" type="button">${icon("package")}<span>仅构建 ZIP</span></button>
        <button class="button" id="open-config" type="button">${icon("fileCode")}<span>项目配置</span></button>
      </div>
    </section>

    <section class="section" aria-labelledby="status-title">
      <div class="section-title"><h2 id="status-title">任务状态</h2></div>
      <div class="status-panel idle" id="status-panel" aria-live="polite">
        <div class="status-line">
          <div class="status-copy"><strong id="status-heading">准备就绪</strong><span id="status-detail">选择项目后即可构建或部署</span></div>
          <span class="status-value" id="status-progress">0%</span>
        </div>
        <div class="progress-track" role="progressbar" aria-label="部署进度" aria-valuemin="0" aria-valuemax="100" aria-valuenow="0">
          <div class="progress-bar" id="progress-bar"></div>
        </div>
      </div>
    </section>

    <section class="section" aria-labelledby="logs-title">
      <div class="section-title">
        <h2 id="logs-title">实时日志</h2>
        <div class="log-toolbar">
          <button class="icon-button" id="scroll-bottom" type="button" title="滚动到底部">${icon("arrowDown")}</button>
          <button class="icon-button" id="clear-logs" type="button" title="清空日志">${icon("trash")}</button>
        </div>
      </div>
      <pre class="log-output" id="logs" tabindex="0" aria-label="Shipyard 实时日志">等待部署任务...</pre>
    </section>

  </main>
  <script nonce="${nonce}">
    const vscode = acquireVsCodeApi();
    const elements = {
      select: document.getElementById("project-select"),
      platformSelect: document.getElementById("platform-select"),
      content: document.getElementById("project-content"),
      empty: document.getElementById("empty-projects"),
      profile: document.getElementById("profile"),
      configReference: document.getElementById("config-reference"),
      platformUrl: document.getElementById("platform-url"),
      buildCommand: document.getElementById("build-command"),
      outputDir: document.getElementById("output-dir"),
      artifactName: document.getElementById("artifact-name"),
      deploy: document.getElementById("deploy"),
      deployArtifact: document.getElementById("deploy-artifact"),
      buildArtifact: document.getElementById("build-artifact"),
      openConfig: document.getElementById("open-config"),
      statusPanel: document.getElementById("status-panel"),
      statusHeading: document.getElementById("status-heading"),
      statusDetail: document.getElementById("status-detail"),
      statusProgress: document.getElementById("status-progress"),
      progressTrack: document.querySelector("[role=progressbar]"),
      progressBar: document.getElementById("progress-bar"),
      logs: document.getElementById("logs")
    };
    let projects = [];
    let currentStatus = { phase: "idle", title: "准备就绪", detail: "选择项目后即可构建或部署", progress: 0 };
    const savedState = vscode.getState() || {};
    let selectedKey = savedState.selectedKey || "";
    const selectedProfiles = savedState.selectedProfiles || {};

    function saveState() {
      vscode.setState({ selectedKey, selectedProfiles });
    }

    function send(type) {
      vscode.postMessage({
        type,
        projectKey: selectedKey,
        platformProfile: elements.platformSelect.value || undefined
      });
    }

    function currentProject() {
      return projects.find((project) => project.key === selectedKey);
    }

    function renderProject() {
      const project = currentProject();
      const hasProjects = Boolean(project);
      elements.content.classList.toggle("hidden", !hasProjects);
      elements.empty.classList.toggle("hidden", hasProjects);
      if (!project) {
        elements.platformSelect.replaceChildren();
        elements.platformSelect.disabled = true;
        elements.deploy.disabled = true;
        elements.deployArtifact.disabled = true;
        elements.buildArtifact.disabled = true;
        elements.openConfig.disabled = true;
        return;
      }
      const profiles = Array.isArray(project.platformProfiles) ? project.platformProfiles : [];
      let selectedProfileName = selectedProfiles[project.key];
      if (!profiles.some((profile) => profile.name === selectedProfileName)) {
        selectedProfileName = profiles.some((profile) => profile.name === project.platformProfile)
          ? project.platformProfile
          : profiles[0]?.name || "";
      }
      selectedProfiles[project.key] = selectedProfileName;
      elements.platformSelect.replaceChildren();
      for (const profile of profiles) {
        const option = document.createElement("option");
        option.value = profile.name;
        option.textContent = profile.name + (profile.name === project.platformProfile ? "（默认）" : "");
        option.selected = profile.name === selectedProfileName;
        elements.platformSelect.appendChild(option);
      }
      if (profiles.length === 0) {
        const option = document.createElement("option");
        option.textContent = "未配置平台地址";
        elements.platformSelect.appendChild(option);
      }
      const selectedProfile = profiles.find((profile) => profile.name === selectedProfileName);
      elements.profile.textContent = selectedProfile
        ? (selectedProfile.production ? "生产环境" : "非生产环境")
        : "未配置";
      elements.configReference.textContent = project.deployConfigReference;
      elements.platformUrl.textContent = selectedProfile?.baseUrl || "未配置";
      elements.buildCommand.textContent = project.buildCommand;
      elements.outputDir.textContent = project.outputDir;
      elements.artifactName.textContent = project.artifactName;
      renderBusyState();
    }

    function renderProjects(nextProjects) {
      projects = Array.isArray(nextProjects) ? nextProjects : [];
      if (!projects.some((project) => project.key === selectedKey)) {
        selectedKey = projects[0]?.key || "";
      }
      elements.select.replaceChildren();
      for (const project of projects) {
        const option = document.createElement("option");
        option.value = project.key;
        option.textContent = project.name;
        option.selected = project.key === selectedKey;
        elements.select.appendChild(option);
      }
      saveState();
      renderProject();
    }

    function renderBusyState() {
      const project = currentProject();
      const disabled = currentStatus.phase === "running" || !project || !elements.platformSelect.value;
      elements.select.disabled = currentStatus.phase === "running";
      elements.platformSelect.disabled = currentStatus.phase === "running" || !project
        || !project.platformProfiles?.length;
      elements.deploy.disabled = disabled;
      elements.deployArtifact.disabled = disabled;
      elements.buildArtifact.disabled = disabled;
      elements.openConfig.disabled = !currentProject();
    }

    function renderStatus(status) {
      currentStatus = status || currentStatus;
      const progress = Math.max(0, Math.min(100, Number(currentStatus.progress) || 0));
      elements.statusPanel.className = "status-panel " + currentStatus.phase;
      elements.statusHeading.textContent = currentStatus.title;
      elements.statusDetail.textContent = currentStatus.detail;
      elements.statusProgress.textContent = progress + "%";
      elements.progressBar.style.width = progress + "%";
      elements.progressTrack.setAttribute("aria-valuenow", String(progress));
      renderBusyState();
    }

    function replaceLogs(lines) {
      elements.logs.textContent = lines.length ? lines.join("\\n") : "等待部署任务...";
      scrollLogs();
    }

    function appendLog(line) {
      const isEmpty = elements.logs.textContent === "等待部署任务...";
      elements.logs.textContent = (isEmpty ? "" : elements.logs.textContent + "\\n") + line;
      scrollLogs();
    }

    function scrollLogs() {
      elements.logs.scrollTop = elements.logs.scrollHeight;
    }

    elements.select.addEventListener("change", () => {
      selectedKey = elements.select.value;
      saveState();
      renderProject();
    });
    elements.platformSelect.addEventListener("change", () => {
      selectedProfiles[selectedKey] = elements.platformSelect.value;
      saveState();
      renderProject();
    });
    document.getElementById("refresh").addEventListener("click", () => send("refresh"));
    elements.deploy.addEventListener("click", () => send("deploy"));
    elements.deployArtifact.addEventListener("click", () => send("deployArtifact"));
    elements.buildArtifact.addEventListener("click", () => send("buildArtifact"));
    elements.openConfig.addEventListener("click", () => send("openProjectConfig"));
    document.getElementById("clear-logs").addEventListener("click", () => send("clearLogs"));
    document.getElementById("scroll-bottom").addEventListener("click", scrollLogs);

    window.addEventListener("message", (event) => {
      const message = event.data;
      if (message.type === "snapshot") {
        renderProjects(message.projects);
        renderStatus(message.status);
        replaceLogs(message.logs || []);
      } else if (message.type === "status") {
        renderStatus(message.status);
      } else if (message.type === "log") {
        appendLog(message.line);
      } else if (message.type === "logsCleared") {
        replaceLogs([]);
      }
    });
    send("ready");
  </script>
</body>
</html>`;
  }
}

function createNonce(): string {
  const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
  return Array.from({ length: 32 }, () => alphabet.charAt(Math.floor(Math.random() * alphabet.length))).join("");
}

function icon(name: string): string {
  const paths: Record<string, string> = {
    uploadCloud: '<path d="M12 13v8"/><path d="m16 17-4-4-4 4"/><path d="M5 17.5a4.5 4.5 0 0 1 .5-8.97A7 7 0 0 1 19 10.5a3.5 3.5 0 0 1 0 7"/>',
    historyUpload: '<path d="M3 12a9 9 0 1 0 3-6.7L3 8"/><path d="M3 3v5h5"/><path d="M12 17V9"/><path d="m8.5 12.5 3.5-3.5 3.5 3.5"/>',
    package: '<path d="m7.5 4.27 9 5.15"/><path d="M21 8a2 2 0 0 0-1-1.73l-7-4a2 2 0 0 0-2 0l-7 4A2 2 0 0 0 3 8v8a2 2 0 0 0 1 1.73l7 4a2 2 0 0 0 2 0l7-4A2 2 0 0 0 21 16Z"/><path d="m3.3 7 8.7 5 8.7-5"/><path d="M12 22V12"/>',
    fileCode: '<path d="M14.5 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V7.5Z"/><polyline points="14 2 14 8 20 8"/><path d="m10 13-2 2 2 2"/><path d="m14 17 2-2-2-2"/>',
    refresh: '<path d="M20 6v5h-5"/><path d="M4 18v-5h5"/><path d="M18.5 9a7 7 0 0 0-12-2.5L4 11"/><path d="M5.5 15a7 7 0 0 0 12 2.5L20 13"/>',
    arrowDown: '<path d="M12 5v14"/><path d="m19 12-7 7-7-7"/>',
    trash: '<path d="M3 6h18"/><path d="M8 6V4h8v2"/><path d="m19 6-1 14H6L5 6"/><path d="M10 11v5"/><path d="M14 11v5"/>',
  };
  return `<svg class="icon" viewBox="0 0 24 24" aria-hidden="true">${paths[name] ?? paths.package}</svg>`;
}
