import { createHash } from "node:crypto";
import { createReadStream, promises as fs } from "node:fs";
import * as path from "node:path";
import * as vscode from "vscode";
import { packageArtifact, cleanupArtifact } from "./artifactPackager";
import { runBuild } from "./buildRunner";
import {
  CONFIG_RELATIVE_PATH,
  deployConfigReference,
  loadWorkspaceProjects,
  parseConfiguration
} from "./config";
import {
  DeployViewPhase,
  DeployViewProject,
  QuickDeployViewProvider
} from "./deployViewProvider";
import {
  errorDetail,
  errorSummary,
  errorTitle,
  QuickDeployError,
  stageError
} from "./errors";
import { normalizeLogMessage } from "./logging";
import { PlatformClient } from "./platformClient";
import {
  ArtifactResult,
  DeploymentReference,
  DeploymentTaskStatus,
  PlatformDeployConfig,
  PlatformProfile,
  ProjectConfig,
  ResolvedProject
} from "./types";

const LATEST_DEPLOYMENT_KEY = "quickDeploy.latestDeployment";

let output: vscode.OutputChannel;
let statusBar: vscode.StatusBarItem;
let deployView: QuickDeployViewProvider;
let busy = false;

interface DeployableArtifact {
  zipPath: string;
  artifactName: string;
  zipBytes: number;
  sha256: string;
}

interface NamedPlatformProfile {
  name: string;
  profile: PlatformProfile;
}

const MAX_DIAGNOSTIC_LINES = 12;

function log(message: string): void {
  const line = `[${new Date().toLocaleTimeString()}] ${normalizeLogMessage(message)}`;
  output.appendLine(line);
  deployView?.appendLog(line);
}

function formatBytes(bytes: number): string {
  if (bytes < 1024) {
    return `${bytes} B`;
  }
  const units = ["KB", "MB", "GB"];
  let value = bytes;
  let unit = "B";
  for (const candidate of units) {
    value /= 1024;
    unit = candidate;
    if (value < 1024) {
      break;
    }
  }
  return `${value.toFixed(2)} ${unit}`;
}

function diagnosticTail(lines: string[], label: string): string | undefined {
  const normalized = lines
    .map((line) => normalizeLogMessage(line).trim())
    .filter(Boolean)
    .slice(-MAX_DIAGNOSTIC_LINES)
    .map((line) => line.length > 500 ? `${line.slice(0, 500)}...` : line);
  return normalized.length > 0 ? `${label}:\n${normalized.join("\n")}` : undefined;
}

async function executeStage<T>(
  stage: string,
  operation: () => Promise<T>,
  detail?: () => string | undefined
): Promise<T> {
  try {
    return await operation();
  } catch (error) {
    throw stageError(stage, error, detail?.());
  }
}

function setStatus(
  text: string,
  tooltip: string,
  spinning = false,
  phase: DeployViewPhase = spinning ? "running" : "idle",
  progress = 0
): void {
  statusBar.text = `${spinning ? "$(sync~spin)" : "$(rocket)"} ${text}`;
  statusBar.tooltip = tooltip;
  deployView?.setStatus({ phase, title: text, detail: tooltip, progress });
}

function setProgress(progress: number, title: string, detail: string): void {
  deployView?.setStatus({ phase: "running", title, detail, progress });
}

function projectKey(project: ResolvedProject): string {
  return `${project.configPath}\u0000${project.id}`;
}

async function allProjects(): Promise<ResolvedProject[]> {
  const folders = vscode.workspace.workspaceFolders ?? [];
  const projectGroups = await Promise.all(folders.map((folder) => loadWorkspaceProjects(folder.uri.fsPath)));
  return projectGroups.flat();
}

async function viewProjects(): Promise<DeployViewProject[]> {
  const projects = await allProjects();
  const profiles = configuredPlatformProfiles();
  const platformProfiles = Object.entries(profiles)
    .filter(([, profile]) => profile?.baseUrl?.trim())
    .map(([name, profile]) => ({
      name,
      baseUrl: profile.baseUrl,
      production: profile.production === true
    }))
    .sort((left, right) => left.name.localeCompare(right.name));
  return projects.map((project) => {
    return {
      key: projectKey(project),
      name: project.name,
      platformProfile: project.platformProfile,
      platformProfiles,
      deployConfigReference: deployConfigReference(project),
      rootPath: project.rootPath,
      buildCommand: project.buildCommand,
      outputDir: project.outputDir,
      artifactName: project.artifactName
    };
  });
}

async function openProjectConfig(preferredProjectKey: string): Promise<void> {
  const project = await selectProject(preferredProjectKey);
  if (!project) {
    return;
  }
  const document = await vscode.workspace.openTextDocument(vscode.Uri.file(project.configPath));
  await vscode.window.showTextDocument(document);
}

async function selectProject(preferredProjectKey?: string): Promise<ResolvedProject | undefined> {
  const projects = await allProjects();
  if (projects.length === 0) {
    const action = await vscode.window.showInformationMessage(
      "当前工作区还没有 .vscode/quick-deploy.json",
      "初始化配置"
    );
    if (action === "初始化配置") {
      await initializeProject();
    }
    return undefined;
  }
  if (preferredProjectKey) {
    const project = projects.find((candidate) => projectKey(candidate) === preferredProjectKey);
    if (!project) {
      throw new QuickDeployError("所选项目配置已变化，请刷新 Shipyard 面板后重试");
    }
    return project;
  }
  if (projects.length === 1) {
    return projects[0];
  }
  return vscode.window.showQuickPick(
    projects.map((project) => ({
      label: project.name,
      description: `${project.platformProfile} / 配置 ${deployConfigReference(project)}`,
      detail: project.rootPath,
      project
    })),
    { placeHolder: "选择要构建和部署的项目" }
  ).then((item) => item?.project);
}

function configuredPlatformProfiles(): Record<string, PlatformProfile> {
  return vscode.workspace.getConfiguration("quickDeploy")
    .get<Record<string, PlatformProfile>>("platformProfiles", {});
}

function resolvePlatformProfile(project: ResolvedProject, profileName: string): NamedPlatformProfile {
  const profile = configuredPlatformProfiles()[profileName];
  if (!profile?.baseUrl) {
    throw new QuickDeployError(`未配置平台环境 ${profileName || project.platformProfile}，请先执行“Shipyard: 管理平台地址”`);
  }
  return { name: profileName, profile };
}

async function selectPlatformProfile(
  project: ResolvedProject,
  preferredProfileName?: string
): Promise<NamedPlatformProfile | undefined> {
  if (preferredProfileName) {
    return resolvePlatformProfile(project, preferredProfileName);
  }
  const profiles = Object.entries(configuredPlatformProfiles())
    .filter(([, profile]) => profile?.baseUrl?.trim())
    .sort(([left], [right]) => {
      if (left === project.platformProfile) return -1;
      if (right === project.platformProfile) return 1;
      return left.localeCompare(right);
    });
  if (profiles.length === 0) {
    throw new QuickDeployError("尚未配置平台地址，请先执行“Shipyard: 管理平台地址”");
  }
  const selected = await vscode.window.showQuickPick(
    profiles.map(([name, profile]) => ({
      label: name,
      description: profile.production ? "生产环境" : "非生产环境",
      detail: profile.baseUrl,
      picked: name === project.platformProfile,
      profile
    })),
    {
      placeHolder: `选择 ${project.name} 要使用的部署平台`,
      matchOnDescription: true,
      matchOnDetail: true
    }
  );
  return selected ? { name: selected.label, profile: selected.profile } : undefined;
}

function createClient(profile: PlatformProfile): PlatformClient {
  const quickDeploy = vscode.workspace.getConfiguration("quickDeploy");
  const proxyUrl = quickDeploy.get<string>("httpProxy", "").trim()
    || vscode.workspace.getConfiguration("http").get<string>("proxy", "").trim();
  return new PlatformClient({
    baseUrl: profile.baseUrl,
    timeoutMs: quickDeploy.get<number>("requestTimeoutSeconds", 300) * 1000,
    proxyUrl: proxyUrl || undefined
  });
}

async function preflight(
  project: ResolvedProject,
  client: PlatformClient,
  signal?: AbortSignal,
  artifactName = project.artifactName
): Promise<PlatformDeployConfig> {
  return executeStage("平台预检", async () => {
    const configReference = deployConfigReference(project);
    setProgress(6, "平台预检", `读取配置 ${configReference}`);
    log(`读取平台配置 ${configReference}`);
    const config = await client.getDeployConfig(configReference, signal);
    if (config.deployType?.toUpperCase() !== "FRONTEND") {
      throw new QuickDeployError(`平台配置 #${config.id} 不是 FRONTEND 类型，插件不会触发后端部署路径`);
    }
    if (!await client.testArtifactName(config.filePattern, artifactName, signal)) {
      throw new QuickDeployError(`制品名称 ${artifactName} 不匹配平台规则 ${config.filePattern}`);
    }
    const protectedPaths = config.frontendPreservePaths?.length
      ? config.frontendPreservePaths
      : ["config.js"];
    log(`平台预检通过: ${configReference} -> 内部 ID #${config.id} / ${config.name}`);
    log(`平台保护文件: ${protectedPaths.join(", ")}`);
    setProgress(12, "平台预检通过", `${config.name} -> ${config.deployPath}`);
    return { ...config, frontendPreservePaths: protectedPaths };
  });
}

async function buildAndPackage(
  project: ResolvedProject,
  platformConfig: PlatformDeployConfig,
  progress: vscode.Progress<{ message?: string; increment?: number }>,
  signal: AbortSignal
): Promise<ArtifactResult> {
  const buildOutput: string[] = [];
  setProgress(18, "正在构建", project.buildCommand);
  progress.report({ message: "执行本地构建", increment: 10 });
  log(`执行构建命令: ${project.buildCommand}`);
  log(`构建目录: ${project.rootPath}`);
  await executeStage(
    "本地构建",
    () => runBuild({
      command: project.buildCommand,
      cwd: project.rootPath,
      signal,
      onOutput: (line, stream) => {
        const outputLine = `${stream === "stderr" ? "[stderr] " : ""}${line}`;
        buildOutput.push(outputLine);
        if (buildOutput.length > 100) buildOutput.shift();
        log(outputLine);
      }
    }),
    () => diagnosticTail(buildOutput, "最近构建输出")
  );
  setProgress(38, "构建完成", `正在打包 ${project.outputDir}`);
  progress.report({ message: "校验产物并生成 ZIP", increment: 20 });
  const artifact = await executeStage(
    "ZIP 打包",
    () => packageArtifact(project, platformConfig.frontendPreservePaths ?? [], signal),
    () => `产物目录: ${project.outputPath}\nZIP 文件名: ${project.artifactName}`
  );
  log(`ZIP 已生成: ${artifact.zipPath}`);
  log(`制品摘要: ${artifact.fileCount} 个文件，源文件 ${formatBytes(artifact.sourceBytes)}，ZIP ${formatBytes(artifact.zipBytes)}`);
  log(`SHA-256: ${artifact.sha256}`);
  setProgress(48, "ZIP 已生成", `${artifact.fileCount} 个文件 / ${formatBytes(artifact.zipBytes)}`);
  return artifact;
}

function tokenSignal(token: vscode.CancellationToken): AbortController {
  const controller = new AbortController();
  token.onCancellationRequested(() => controller.abort());
  return controller;
}

async function confirmProduction(
  project: ResolvedProject,
  profile: PlatformProfile,
  config: PlatformDeployConfig,
  artifact: DeployableArtifact
): Promise<boolean> {
  if (!profile.production || !vscode.workspace.getConfiguration("quickDeploy")
    .get<boolean>("confirmBeforeProduction", true)) {
    return true;
  }
  const protectedPaths = config.frontendPreservePaths?.join(", ") || "config.js";
  const answer = await vscode.window.showWarningMessage(
    `确认部署 ${project.name} 到生产环境？`,
    {
      modal: true,
      detail: [
        `平台: ${profile.baseUrl}`,
        `平台配置: #${config.id} ${config.name}`,
        `目标目录: ${config.deployPath}`,
        `制品: ${artifact.artifactName} (${formatBytes(artifact.zipBytes)})`,
        `SHA-256: ${artifact.sha256}`,
        `服务器保护文件: ${protectedPaths}`
      ].join("\n")
    },
    "确认部署"
  );
  return answer === "确认部署";
}

async function sha256File(filePath: string): Promise<string> {
  const hash = createHash("sha256");
  for await (const chunk of createReadStream(filePath)) {
    hash.update(chunk as Buffer);
  }
  return hash.digest("hex");
}

async function selectedArtifact(uri: vscode.Uri): Promise<DeployableArtifact> {
  const artifactName = path.basename(uri.fsPath);
  if (path.extname(artifactName).toLowerCase() !== ".zip") {
    throw new QuickDeployError("历史部署包必须是 ZIP 文件");
  }
  let stats;
  try {
    stats = await fs.stat(uri.fsPath);
  } catch (error) {
    throw new QuickDeployError(`无法读取历史部署包: ${uri.fsPath}`, { cause: error });
  }
  if (!stats.isFile() || stats.size <= 0) {
    throw new QuickDeployError("历史部署包必须是非空普通文件");
  }
  return {
    zipPath: uri.fsPath,
    artifactName,
    zipBytes: stats.size,
    sha256: await sha256File(uri.fsPath)
  };
}

async function uploadAndDeploy(
  context: vscode.ExtensionContext,
  project: ResolvedProject,
  profileName: string,
  client: PlatformClient,
  config: PlatformDeployConfig,
  artifact: DeployableArtifact,
  progress: vscode.Progress<{ message?: string; increment?: number }>,
  signal: AbortSignal
): Promise<DeploymentTaskStatus> {
  setProgress(52, "正在上传", artifact.artifactName);
  progress.report({ message: "上传制品", increment: 15 });
  const uploaded = await executeStage(
    "制品上传",
    () => client.uploadArtifact(
      artifact.zipPath,
      artifact.artifactName,
      deployConfigReference(project),
      signal,
      (loaded, total) => {
        if (total) {
          const uploadProgress = Math.min(100, Math.round(loaded / total * 100));
          progress.report({ message: `上传制品 ${uploadProgress}%` });
          setProgress(52 + uploadProgress * 0.16, "正在上传", `${uploadProgress}% / ${artifact.artifactName}`);
        }
      }
    ),
    () => `平台: ${client.baseUrl}\n制品: ${artifact.artifactName} (${formatBytes(artifact.zipBytes)})`
  );
  if (uploaded.configId !== config.id) {
    throw new QuickDeployError(`上传文件绑定的配置不一致: 期望 #${config.id}，实际 #${uploaded.configId}`);
  }
  log(`上传完成: 文件 #${uploaded.id}`);

  setProgress(70, "创建部署任务", `平台配置 ${deployConfigReference(project)}`);
  progress.report({ message: "创建部署任务", increment: 10 });
  const initialTask = await executeStage(
    "创建部署任务",
    () => client.startDeployment(
      uploaded.id,
      deployConfigReference(project),
      signal
    ),
    () => `平台: ${client.baseUrl}\n上传文件 ID: ${uploaded.id}`
  );
  if (initialTask.configId !== config.id) {
    throw new QuickDeployError(`部署任务绑定的配置不一致: 期望 #${config.id}，实际 #${initialTask.configId}`);
  }
  log(`部署任务已创建: ${initialTask.taskId}`);
  const reference: DeploymentReference = {
    profileName,
    baseUrl: client.baseUrl,
    projectName: project.name,
    taskId: initialTask.taskId,
    createdAt: new Date().toISOString()
  };
  await context.globalState.update(LATEST_DEPLOYMENT_KEY, reference);

  let lastProgress = 0;
  const platformLogs: string[] = [];
  const timeoutMinutes = vscode.workspace.getConfiguration("quickDeploy")
    .get<number>("deployTimeoutMinutes", 30);
  const finalTask = await executeStage(
    "平台发布",
    () => client.followDeployment(
      initialTask.taskId,
      timeoutMinutes * 60 * 1000,
      {
        onStatus: (status) => {
          const current = Math.max(0, Math.min(100, status.progress));
          const increment = Math.max(0, (current - lastProgress) * 0.45);
          lastProgress = current;
          progress.report({ message: status.message || `平台部署 ${current}%`, increment });
          setProgress(72 + current * 0.28, "平台部署中", status.message || `${current}%`);
          log(`[${status.state}] ${current}% ${status.message ?? ""}`);
        },
        onLog: (event) => {
          platformLogs.push(event.line);
          if (platformLogs.length > 100) platformLogs.shift();
          log(`[平台] ${event.line}`);
        },
        onConnectionIssue: (message) => log(`[连接] ${message}`)
      },
      signal
    ),
    () => [
      `任务 ID: ${initialTask.taskId}`,
      diagnosticTail(platformLogs, "最近平台输出")
    ].filter(Boolean).join("\n")
  );
  if (finalTask.state !== "SUCCESS") {
    throw new QuickDeployError(
      finalTask.error || finalTask.message || `部署任务状态: ${finalTask.state}`,
      {
        stage: "平台发布",
        detail: [
          `任务 ID: ${finalTask.taskId}`,
          `最终状态: ${finalTask.state}`,
          diagnosticTail(platformLogs, "最近平台输出")
        ].filter(Boolean).join("\n")
      }
    );
  }
  return finalTask;
}

async function executeBuildArtifact(
  preferredProjectKey?: string,
  revealOutput = true,
  preferredProfileName?: string
): Promise<void> {
  if (busy) {
    throw new QuickDeployError("已有 Shipyard 任务正在执行");
  }
  const project = await selectProject(preferredProjectKey);
  if (!project) {
    return;
  }
  const selectedProfile = await selectPlatformProfile(project, preferredProfileName);
  if (!selectedProfile) {
    return;
  }
  const { name: profileName, profile } = selectedProfile;
  const client = createClient(profile);
  if (revealOutput) {
    output.show(true);
  }
  busy = true;
  log(`使用部署平台: ${profileName} / ${profile.baseUrl}`);
  setStatus("构建中", `${project.name} / ${profileName}`, true, "running", 0);
  let artifact: ArtifactResult | undefined;
  try {
    artifact = await vscode.window.withProgress(
      { location: vscode.ProgressLocation.Notification, title: `Shipyard: ${project.name}`, cancellable: true },
      async (progress, token) => {
        const controller = tokenSignal(token);
        const config = await preflight(project, client, controller.signal);
        return buildAndPackage(project, config, progress, controller.signal);
      }
    );
    const destination = await vscode.window.showSaveDialog({
      defaultUri: vscode.Uri.file(path.join(project.workspacePath, project.artifactName)),
      filters: { "ZIP archive": ["zip"] },
      saveLabel: "保存部署包"
    });
    if (!destination) {
      setStatus("已取消保存", project.name, false, "idle", 0);
      return;
    }
    await vscode.workspace.fs.copy(vscode.Uri.file(artifact.zipPath), destination, { overwrite: true });
    setStatus("ZIP 已保存", destination.fsPath, false, "success", 100);
    void vscode.window.showInformationMessage(`部署包已保存: ${destination.fsPath}`);
  } catch (error) {
    setStatus(errorTitle(error, "构建失败"), errorSummary(error), false, "error", 0);
    throw error;
  } finally {
    busy = false;
    if (artifact) {
      await cleanupArtifact(artifact);
    }
  }
}

async function executeBuildAndDeploy(
  context: vscode.ExtensionContext,
  preferredProjectKey?: string,
  revealOutput = true,
  preferredProfileName?: string
): Promise<void> {
  if (busy) {
    throw new QuickDeployError("已有 Shipyard 任务正在执行");
  }
  const project = await selectProject(preferredProjectKey);
  if (!project) {
    return;
  }
  const selectedProfile = await selectPlatformProfile(project, preferredProfileName);
  if (!selectedProfile) {
    return;
  }
  const { name: profileName, profile } = selectedProfile;
  const client = createClient(profile);
  if (revealOutput) {
    output.show(true);
  }
  busy = true;
  log(`使用部署平台: ${profileName} / ${profile.baseUrl}`);
  setStatus("部署中", `${project.name} / ${profileName}`, true, "running", 0);
  let artifact: ArtifactResult | undefined;
  try {
    const result = await vscode.window.withProgress(
      { location: vscode.ProgressLocation.Notification, title: `Shipyard: ${project.name}`, cancellable: true },
      async (progress, token) => {
        const controller = tokenSignal(token);
        const config = await preflight(project, client, controller.signal);
        artifact = await buildAndPackage(project, config, progress, controller.signal);
        const deployableArtifact: DeployableArtifact = {
          zipPath: artifact.zipPath,
          artifactName: project.artifactName,
          zipBytes: artifact.zipBytes,
          sha256: artifact.sha256
        };
        if (!await confirmProduction(project, profile, config, deployableArtifact)) {
          throw new QuickDeployError("已取消生产环境部署");
        }
        return uploadAndDeploy(context, project, profileName, client, config, deployableArtifact, progress, controller.signal);
      }
    );
    setStatus("部署成功", `${project.name} / 任务 ${result.taskId}`, false, "success", 100);
    void vscode.window.showInformationMessage(
      `部署成功: ${project.name}${result.deploymentId ? `（部署记录 #${result.deploymentId}）` : ""}`
    );
  } catch (error) {
    setStatus(errorTitle(error, "部署失败"), errorSummary(error), false, "error", 0);
    throw error;
  } finally {
    busy = false;
    if (artifact) {
      await cleanupArtifact(artifact);
    }
  }
}

async function executeDeployArtifact(
  context: vscode.ExtensionContext,
  preferredProjectKey?: string,
  revealOutput = true,
  preferredProfileName?: string
): Promise<void> {
  if (busy) {
    throw new QuickDeployError("已有 Shipyard 任务正在执行");
  }
  const project = await selectProject(preferredProjectKey);
  if (!project) {
    return;
  }
  const selectedProfile = await selectPlatformProfile(project, preferredProfileName);
  if (!selectedProfile) {
    return;
  }
  const { name: profileName, profile } = selectedProfile;
  const selection = await vscode.window.showOpenDialog({
    title: `选择 ${project.name} 的历史部署包`,
    defaultUri: vscode.Uri.file(project.workspacePath),
    canSelectFiles: true,
    canSelectFolders: false,
    canSelectMany: false,
    filters: { "ZIP archive": ["zip"] },
    openLabel: "选择并部署"
  });
  if (!selection?.[0]) {
    return;
  }

  const client = createClient(profile);
  if (revealOutput) {
    output.show(true);
  }
  busy = true;
  log(`使用部署平台: ${profileName} / ${profile.baseUrl}`);
  setStatus("部署历史 ZIP", `${project.name} / ${profileName}`, true, "running", 0);
  try {
    const result = await vscode.window.withProgress(
      { location: vscode.ProgressLocation.Notification, title: `Shipyard: ${project.name}`, cancellable: true },
      async (progress, token) => {
        const controller = tokenSignal(token);
        const artifact = await selectedArtifact(selection[0]);
        log(`已选择历史部署包: ${artifact.zipPath}`);
        log(`历史制品摘要: ZIP ${formatBytes(artifact.zipBytes)}`);
        log(`SHA-256: ${artifact.sha256}`);
        const config = await preflight(project, client, controller.signal, artifact.artifactName);
        if (!await confirmProduction(project, profile, config, artifact)) {
          throw new QuickDeployError("已取消生产环境部署");
        }
        return uploadAndDeploy(context, project, profileName, client, config, artifact, progress, controller.signal);
      }
    );
    setStatus("部署成功", `${project.name} / 任务 ${result.taskId}`, false, "success", 100);
    void vscode.window.showInformationMessage(
      `历史 ZIP 部署成功: ${project.name}${result.deploymentId ? `（部署记录 #${result.deploymentId}）` : ""}`
    );
  } catch (error) {
    setStatus(errorTitle(error, "部署失败"), errorSummary(error), false, "error", 0);
    throw error;
  } finally {
    busy = false;
  }
}

async function selectWorkspaceFolder(): Promise<vscode.WorkspaceFolder | undefined> {
  const folders = vscode.workspace.workspaceFolders ?? [];
  if (folders.length === 0) {
    throw new QuickDeployError("请先打开一个 VS Code 工作区");
  }
  if (folders.length === 1) {
    return folders[0];
  }
  return vscode.window.showWorkspaceFolderPick({ placeHolder: "选择项目配置所在的工作区" });
}

async function inputRequired(prompt: string, value?: string): Promise<string | undefined> {
  return vscode.window.showInputBox({
    prompt,
    value,
    ignoreFocusOut: true,
    validateInput: (input) => input.trim() ? undefined : "此项不能为空"
  });
}

async function initializeProject(): Promise<void> {
  const folder = await selectWorkspaceFolder();
  if (!folder) {
    return;
  }
  const name = await inputRequired("项目显示名称", folder.name);
  if (name === undefined) return;
  const id = await inputRequired("项目唯一 ID", folder.name.toLowerCase().replace(/[^a-z0-9_-]+/g, "-"));
  if (id === undefined) return;
  const buildCommand = await inputRequired("打包命令", "npm run build");
  if (buildCommand === undefined) return;
  const outputDir = await inputRequired("打包目标目录（相对项目根目录）", "dist");
  if (outputDir === undefined) return;
  const artifactName = await inputRequired("ZIP 文件名", `${id}.zip`);
  if (artifactName === undefined) return;
  const platformProfileName = await inputRequired("平台环境名称", "test");
  if (platformProfileName === undefined) return;
  const deployConfigCode = await vscode.window.showInputBox({
    prompt: "平台前端部署配置编码",
    placeHolder: "例如 vue3-production",
    ignoreFocusOut: true,
    validateInput: (value) => /^(?![0-9]+$)[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/.test(value)
      ? undefined
      : "编码必填，不允许空格或纯数字，只能使用字母、数字、点、下划线和短横线"
  });
  if (deployConfigCode === undefined) return;

  const configPath = path.join(folder.uri.fsPath, CONFIG_RELATIVE_PATH);
  let projects: ProjectConfig[] = [];
  try {
    const existing = await fs.readFile(configPath, "utf8");
    projects = parseConfiguration(existing).projects;
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code !== "ENOENT") {
      throw error;
    }
  }
  if (projects.some((project) => project.id === id)) {
    throw new QuickDeployError(`项目 ID 已存在: ${id}`);
  }
  projects.push({
    id,
    name,
    root: ".",
    buildCommand,
    outputDir,
    artifactName,
    platformProfile: platformProfileName,
    deployConfigCode,
    exclude: ["**/*.map", "**/.DS_Store", "**/Thumbs.db"]
  });
  await fs.mkdir(path.dirname(configPath), { recursive: true });
  await fs.writeFile(configPath, `${JSON.stringify({ version: 1, projects }, null, 2)}\n`, "utf8");
  const document = await vscode.workspace.openTextDocument(vscode.Uri.file(configPath));
  await vscode.window.showTextDocument(document);
  await vscode.window.showInformationMessage("Shipyard 项目配置已创建，请继续管理平台地址");
}

async function configurePlatform(): Promise<void> {
  const existingProfiles = configuredPlatformProfiles();
  const choice = await vscode.window.showQuickPick(
    [
      { label: "$(add) 新增平台地址", description: "创建新的命名平台" },
      ...Object.entries(existingProfiles)
        .sort(([left], [right]) => left.localeCompare(right))
        .map(([name, profile]) => ({
          label: name,
          description: profile.production ? "生产环境" : "非生产环境",
          detail: profile.baseUrl,
          profileName: name
        }))
    ],
    {
      placeHolder: "选择要管理的平台，或新增平台地址",
      matchOnDescription: true,
      matchOnDetail: true
    }
  );
  if (!choice) return;
  const existingProfileName = "profileName" in choice ? choice.profileName : undefined;
  if (existingProfileName) {
    const action = await vscode.window.showQuickPick(
      [
        { label: "$(edit) 编辑平台", action: "edit" as const },
        { label: "$(trash) 删除平台", action: "delete" as const }
      ],
      { placeHolder: `管理平台 ${existingProfileName}` }
    );
    if (!action) return;
    if (action.action === "delete") {
      const defaultProjects = (await allProjects())
        .filter((project) => project.platformProfile === existingProfileName)
        .map((project) => project.name);
      const detail = [
        `平台地址: ${existingProfiles[existingProfileName].baseUrl}`,
        defaultProjects.length > 0
          ? `仍将此平台作为默认项的项目: ${defaultProjects.join(", ")}`
          : "当前没有项目将此平台作为默认项。",
        "删除后无法撤销，但可以重新添加同名平台。"
      ].join("\n");
      const confirmation = await vscode.window.showWarningMessage(
        `确认删除平台 ${existingProfileName}？`,
        { modal: true, detail },
        "确认删除"
      );
      if (confirmation !== "确认删除") return;
      const profiles = { ...existingProfiles };
      delete profiles[existingProfileName];
      await vscode.workspace.getConfiguration("quickDeploy")
        .update("platformProfiles", profiles, vscode.ConfigurationTarget.Global);
      await vscode.window.showInformationMessage(`平台环境 ${existingProfileName} 已删除`);
      return;
    }
  }
  const profileNameInput = existingProfileName ?? await vscode.window.showInputBox({
    prompt: "平台名称",
    placeHolder: "例如 test、staging、prod",
    ignoreFocusOut: true,
    validateInput: (value) => {
      const name = value.trim();
      if (!name) return "平台名称不能为空";
      return existingProfiles[name] ? "平台名称已存在，请从下拉列表选择后编辑" : undefined;
    }
  });
  if (profileNameInput === undefined) return;
  const profileName = profileNameInput.trim();
  const existingProfile = existingProfiles[profileName];
  const baseUrl = await vscode.window.showInputBox({
    prompt: "平台地址",
    value: existingProfile?.baseUrl ?? "http://localhost:8210",
    ignoreFocusOut: true,
    validateInput: (value) => {
      try {
        const parsed = new URL(value);
        return parsed.protocol === "http:" || parsed.protocol === "https:" ? undefined : "仅支持 HTTP/HTTPS";
      } catch {
        return "请输入有效 URL";
      }
    }
  });
  if (baseUrl === undefined) return;
  const environmentOptions = [
    { label: "测试/非生产环境", production: false },
    { label: "生产环境", production: true }
  ];
  if (existingProfile?.production === true) {
    environmentOptions.reverse();
  }
  const environment = await vscode.window.showQuickPick(
    environmentOptions,
    { placeHolder: "选择环境类型" }
  );
  if (!environment) return;

  const configuration = vscode.workspace.getConfiguration("quickDeploy");
  const profiles = { ...existingProfiles };
  profiles[profileName] = { baseUrl: baseUrl.trim().replace(/\/+$/, ""), production: environment.production };
  await configuration.update("platformProfiles", profiles, vscode.ConfigurationTarget.Global);
  await vscode.window.showInformationMessage(`平台环境 ${profileName} 已保存`);
}

async function showLatestDeployment(context: vscode.ExtensionContext, revealOutput = true): Promise<void> {
  const reference = context.globalState.get<DeploymentReference>(LATEST_DEPLOYMENT_KEY);
  if (!reference) {
    await vscode.window.showInformationMessage("还没有由 Shipyard 创建的部署任务");
    return;
  }
  const profiles = vscode.workspace.getConfiguration("quickDeploy")
    .get<Record<string, PlatformProfile>>("platformProfiles", {});
  const profile = profiles[reference.profileName] ?? { baseUrl: reference.baseUrl };
  const client = createClient(profile);
  const task = await client.getDeploymentTask(reference.taskId);
  const detail = [
    `项目: ${reference.projectName}`,
    `任务: ${task.taskId}`,
    `状态: ${task.state}`,
    `进度: ${task.progress}%`,
    `消息: ${task.message}`,
    task.deploymentId ? `部署记录: #${task.deploymentId}` : undefined,
    task.error ? `错误: ${task.error}` : undefined
  ].filter(Boolean).join("\n");
  if (revealOutput) {
    output.show(true);
  }
  log(detail.replace(/\n/g, " | "));
  await vscode.window.showInformationMessage(`${reference.projectName}: ${task.state} / ${task.progress}%`, { modal: true, detail });
}

async function showTools(context: vscode.ExtensionContext): Promise<void> {
  const selection = await vscode.window.showQuickPick(
    [
      {
        label: "$(server-environment) 管理平台地址",
        description: "新增、编辑或删除部署平台",
        action: "configurePlatform" as const
      },
      {
        label: "$(history) 查看最近部署",
        description: "查询最近一次部署任务",
        action: "showLatestDeployment" as const
      },
      {
        label: "$(new-file) 初始化项目配置",
        description: "创建 .vscode/quick-deploy.json",
        action: "initializeProject" as const
      }
    ],
    { placeHolder: "Shipyard 工具" }
  );
  if (!selection) return;
  switch (selection.action) {
    case "configurePlatform":
      await configurePlatform();
      await deployView.refresh();
      return;
    case "showLatestDeployment":
      await showLatestDeployment(context, false);
      return;
    case "initializeProject":
      await initializeProject();
      await deployView.refresh();
      return;
  }
}

async function reportError(error: unknown, revealOutput: boolean): Promise<void> {
  const summary = errorSummary(error);
  const detail = errorDetail(error);
  log(`[错误] ${summary}`);
  if (detail) {
    for (const line of detail.split(/\r?\n/)) {
      log(`[详情] ${line}`);
    }
  }
  if (revealOutput) {
    output.show(true);
  }
  const action = await vscode.window.showErrorMessage(
    `Shipyard: ${summary}`,
    { modal: true, detail },
    "查看完整日志"
  );
  if (action === "查看完整日志") {
    output.show(true);
  }
}

function registerCommand(context: vscode.ExtensionContext, command: string, callback: () => Promise<void>): void {
  context.subscriptions.push(vscode.commands.registerCommand(command, async () => {
    try {
      await callback();
    } catch (error) {
      await reportError(error, true);
    }
  }));
}

async function runViewAction(callback: () => Promise<void>): Promise<void> {
  try {
    await callback();
  } catch (error) {
    await reportError(error, false);
  }
}

export function activate(context: vscode.ExtensionContext): void {
  output = vscode.window.createOutputChannel("Shipyard");
  statusBar = vscode.window.createStatusBarItem(vscode.StatusBarAlignment.Left, 20);
  statusBar.command = "quickDeploy.buildAndDeploy";
  deployView = new QuickDeployViewProvider(context.extensionUri, {
    loadProjects: viewProjects,
    deploy: (key, profileName) => runViewAction(() => executeBuildAndDeploy(context, key, false, profileName)),
    deployArtifact: (key, profileName) => runViewAction(() => executeDeployArtifact(context, key, false, profileName)),
    buildArtifact: (key, profileName) => runViewAction(() => executeBuildArtifact(key, false, profileName)),
    openProjectConfig: (key) => runViewAction(() => openProjectConfig(key))
  });
  setStatus("部署", "打开 Shipyard 面板或构建并部署当前项目", false, "idle", 0);
  statusBar.show();
  context.subscriptions.push(
    output,
    statusBar,
    deployView,
    vscode.window.registerWebviewViewProvider(QuickDeployViewProvider.viewType, deployView, {
      webviewOptions: { retainContextWhenHidden: true }
    })
  );

  registerCommand(context, "quickDeploy.buildAndDeploy", () => executeBuildAndDeploy(context));
  registerCommand(context, "quickDeploy.deployArtifact", () => executeDeployArtifact(context));
  registerCommand(context, "quickDeploy.buildArtifact", executeBuildArtifact);
  registerCommand(context, "quickDeploy.initializeProject", initializeProject);
  registerCommand(context, "quickDeploy.configurePlatform", configurePlatform);
  registerCommand(context, "quickDeploy.showLatestDeployment", () => showLatestDeployment(context));
  registerCommand(context, "quickDeploy.showTools", () => showTools(context));
  registerCommand(context, "quickDeploy.refreshView", () => deployView.refresh());

  const configWatcher = vscode.workspace.createFileSystemWatcher("**/.vscode/quick-deploy.json");
  context.subscriptions.push(
    configWatcher,
    configWatcher.onDidCreate(() => void deployView.refresh()),
    configWatcher.onDidChange(() => void deployView.refresh()),
    configWatcher.onDidDelete(() => void deployView.refresh()),
    vscode.workspace.onDidChangeWorkspaceFolders(() => void deployView.refresh()),
    vscode.workspace.onDidChangeConfiguration((event) => {
      if (event.affectsConfiguration("quickDeploy.platformProfiles")) {
        void deployView.refresh();
      }
    })
  );
  log("Shipyard 0.4.1 已启动");
}

export function deactivate(): void {
  // VS Code disposes registered resources through the extension context.
}
