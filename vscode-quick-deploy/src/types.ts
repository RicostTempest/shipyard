export interface QuickDeployFile {
  version: 1;
  projects: ProjectConfig[];
}

export interface ProjectConfig {
  id: string;
  name: string;
  root: string;
  buildCommand: string;
  outputDir: string;
  artifactName: string;
  platformProfile: string;
  deployConfigCode: string;
  exclude?: string[];
}

export interface ResolvedProject extends ProjectConfig {
  workspacePath: string;
  configPath: string;
  rootPath: string;
  outputPath: string;
}

export interface PlatformProfile {
  baseUrl: string;
  production?: boolean;
}

export interface PlatformDeployConfig {
  id: number;
  code?: string | null;
  name: string;
  filePattern: string;
  command?: string | null;
  deployPath: string;
  deployType: string;
  frontendPreservePaths?: string[] | null;
}

export interface UploadedFile {
  id: number;
  name: string;
  size: number;
  configId: number;
}

export interface DeploymentTaskStatus {
  taskId: string;
  fileId: number;
  configId: number;
  fileName: string;
  state: "PENDING" | "RUNNING" | "SUCCESS" | "FAILED" | "INTERRUPTED" | string;
  progress: number;
  message: string;
  completed: boolean;
  deploymentId?: number | null;
  error?: string | null;
}

export interface DeploymentLogEvent {
  taskId: string;
  line: string;
  timestamp: number;
}

export interface ArtifactResult {
  zipPath: string;
  tempDirectory: string;
  sha256: string;
  fileCount: number;
  sourceBytes: number;
  zipBytes: number;
  entries: string[];
}

export interface DeploymentReference {
  profileName: string;
  baseUrl: string;
  projectName: string;
  taskId: string;
  createdAt: string;
}
