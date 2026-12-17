export interface Project {
  id: string;
  name: string;
  root: string;
  scriptId: string;
  buildCommand?: string;
  outputDir: string;
  artifactName: string;
  centerId: string;
  deployConfigCode: string;
  worktreeEnabled?: boolean;
  sourceMode?: "local" | "branch";
  gitRemote?: string;
  gitBranch?: string;
  gitPrepareCommand?: string;
  bindings?: ProjectBinding[];
  baseCommand?: string;
  arguments?: string;
}
export interface ProjectBinding {
  logObservationEnabled?: boolean;
  logTimezone?: string;
  deploymentArgumentTemplate?: string;
  deploymentParameterValues?: Record<string, string>;
  centerId: string;
  deployConfigCode: string;
  baseCommand: string;
  arguments: string;
}
export interface ScriptPreset {
  id: string;
  name: string;
  command: string;
  description: string;
  filePath?: string | null;
}
export interface DeploymentCenter {
  id: string;
  name: string;
  baseUrl: string;
  production: boolean;
}
export interface ReleaseRecord {
  id: string;
  projectId?: string;
  centerId?: string;
  projectName: string;
  centerName: string;
  artifactName: string;
  gitCommit?: string;
  gitBranch?: string;
  baseUrl?: string;
  taskId?: string | null;
  state: string;
  message: string;
  createdAt: string;
}
export interface WorkbenchState {
  worktreeRoot?: string;
  projects: Project[];
  scripts: ScriptPreset[];
  centers: DeploymentCenter[];
  releases: ReleaseRecord[];
}
export interface ArtifactInfo {
  projectId: string;
  artifactPath: string;
  artifactName: string;
  gitCommit?: string;
  gitBranch?: string;
  sourceRoot?: string;
  fileCount: number;
  zipBytes: number;
  sha256: string;
}
export interface DeployConfig {
  id?: number | null;
  code: string;
  name: string;
  filePattern: string;
  command: string;
  deployPath: string;
  commandExecutor: string;
  workingDirectory: string;
  deployType: string;
  frontendPreservePaths: string[] | null;
}
export interface TaskStatus {
  taskId: string;
  state: string;
  progress: number;
  message: string;
  completed: boolean;
  error?: string;
}
export interface BuildLog {
  projectId: string;
  line: string;
  stream: string;
}
export type View = "workspace" | "cloud" | "scripts" | "centers" | "projects" | "worktrees" | "mcp" | "platform-update";
export type Editor = {
  kind: "script" | "center" | "cloud" | "project" | "release-login";
  id?: string;
};

export interface McpStatus {
  enabled: boolean; running: boolean;
  error?: string; codexConfig: string;
}
export interface SharedReleaseJob {
  id: string; projectId: string; projectName: string; centerId: string; centerName: string;
  state: string; phase: "prepare" | "build" | "verify" | "upload" | "deploy";
  message: string; createdAt: string; baseUrl: string; taskId?: string;
  artifact?: ArtifactInfo; serverProgress?: number;
}
