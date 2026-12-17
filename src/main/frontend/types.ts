export interface Config {
  id: number;
  code: string;
  name: string;
  deployType: "BACKEND" | "FRONTEND" | "DOCKER_COMMAND" | "JAVA_SCRIPT" | "PYTHON_SCRIPT" | "FREE_SCRIPT";
  deployPath: string;
  filePattern: string;
  command: string;
  commandExecutor: string;
  workingDirectory: string;
  frontendPreservePaths: string[];
}
export interface Artifact {
  id: number;
  name: string;
  size: number;
  configId: number;
  uploadTimeText: string;
  status: string;
  gitBranch?: string | null;
  gitCommit?: string | null;
  buildSource?: string | null;
}
export interface DeploymentProject {
  code: string;
  name: string;
  serviceIds: number[];
}
export interface ProjectReleaseState {
  configId: number;
  baselineVersion: string;
  independentUpdate: boolean;
}
export interface Deployment {
  id: number;
  deployId: string;
  configId: number;
  fileName: string;
  deployTimeText: string;
  status: string;
  statusText: string;
  reasonText: string;
  errorMessage: string;
  logPath: string;
}
export interface Task {
  taskId: string;
  state: string;
  progress: number;
  completed: boolean;
  message: string;
  error: string;
}
export interface Metric {
  timestamp: number;
  hostname: string;
  operatingSystem: string;
  architecture: string;
  cpuModel: string;
  logicalCores: number;
  physicalCores: number;
  uptime: number;
  cpuPercent: number | null;
  load1: number | null;
  load5: number | null;
  load15: number | null;
  memoryTotal: number;
  memoryUsed: number;
  memoryPercent: number | null;
  swapTotal: number;
  swapUsed: number;
  networkSentPerSecond: number | null;
  networkReceivedPerSecond: number | null;
  networkSent: number;
  networkReceived: number;
  diskReadPerSecond: number | null;
  diskWritePerSecond: number | null;
  scope: string;
  samplingDurationMillis: number;
  physicalDisks: PhysicalDisk[];
  disks: {
    name: string;
    mount: string;
    volume: string;
    options: string;
    free: number;
    available: number;
    totalInodes: number | null;
    freeInodes: number | null;
    type: string;
    total: number;
    used: number;
    percent: number | null;
  }[];
  networks: {
    name: string;
    displayName: string;
    addresses: string[];
    sent: number;
    received: number;
    sentPerSecond: number | null;
    receivedPerSecond: number | null;
  }[];
  warnings: string[];
}
export interface FileEntry {
  name: string;
  path: string;
  directory: boolean;
  size: number;
  modifiedTime: number;
  readable: boolean;
  writable: boolean;
  editable: boolean;
}
export interface Process {
  applicationName?: string;
  commandSummary?: string;
  executablePath?: string;
  workingDirectory?: string;
  pid: number;
  parentPid: number;
  name: string;
  user: string;
  state: string;
  cpuPercent: number;
  memoryBytes: number;
  threads: number;
  startTime: number;
  identity: string;
  protectedProcess: boolean;
}
export interface Firewall {
  backend: string;
  state: string;
  message: string;
  writable: boolean;
  scope: string;
  rules: { id: string; description: string; managed: boolean }[];
}
export interface Runtime {
  type: string;
  runtimeId: string;
  runtimeReference?: string;
  state: string;
  startCommand: string;
  healthUrl: string;
  health: string;
  message: string;
  bound: boolean;
  logPath?: string;
  canStart: boolean;
  canStop: boolean;
  canRestart?: boolean;
  canSelectArtifact?: boolean;
  artifactFileId?: number;
  artifactName?: string;
  artifactAvailable?: boolean;
}

export interface DockerImage {
  id: string;
  reference: string;
  repository: string;
  tag: string;
  size: string;
  createdAt: string;
  platforms?: string[];
}

export interface PhysicalDisk {
  name: string;
  model: string;
  size: number;
  readBytes: number;
  writeBytes: number;
  readPerSecond: number | null;
  writePerSecond: number | null;
  readsPerSecond: number | null;
  writesPerSecond: number | null;
  partitions: { name: string; type: string; mount: string; size: number }[];
}
