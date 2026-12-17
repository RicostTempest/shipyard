import { reactive } from "vue";
import { api, json } from "./api";
import type { Config, Task } from "./types";
export interface QueueTask extends Task {
  fileId: number;
  configId: number;
  fileName: string;
  deploymentId?: number;
  createdAt?: number;
  finishedAt?: number;
}
export type DependencyMode = "NONE" | "FULL" | "DELTA";
export interface ArtifactExport {
  id: string;
  state: "RUNNING" | "SUCCESS" | "FAILED";
  message: string;
  fileName: string;
  mode: DependencyMode;
  configId: number;
  projectName: string;
  version: string;
  baseVersion?: string;
  queryError?: string;
  createdAt?: number;
  updatedAt?: string;
  finishedAt?: number;
}
export const dependencyModeName = (mode: DependencyMode) =>
  ({ NONE: "不带依赖", FULL: "完整依赖", DELTA: "增量依赖" })[mode];
export const RECENT_TASK_WINDOW_MS = 30 * 60 * 1000;
export function isRecentExport(job: ArtifactExport, now = Date.now()) {
  if (job.state === "RUNNING") return true;
  const finishedAt = job.finishedAt ?? Date.parse(job.updatedAt || "");
  return (
    Number.isFinite(finishedAt) && finishedAt >= now - RECENT_TASK_WINDOW_MS
  );
}
const exportStorageKey = "shipyard:artifact-exports";
export function restoreArtifactExports(): ArtifactExport[] {
  try {
    const saved = JSON.parse(sessionStorage.getItem(exportStorageKey) || "[]");
    return Array.isArray(saved)
      ? saved
          .filter(
            (job) =>
              typeof job.id === "string" &&
              typeof job.configId === "number" &&
              ["RUNNING", "SUCCESS", "FAILED"].includes(job.state) &&
              ["NONE", "FULL", "DELTA"].includes(job.mode) &&
              isRecentExport(job),
          )
          .slice(0, 50)
      : [];
  } catch {
    return [];
  }
}
export const deploymentQueue = reactive({
  tasks: [] as QueueTask[],
  exports: restoreArtifactExports(),
  open: false,
  revision: 0,
});
export function deployArtifact(
  project: Pick<Config, "id" | "code" | "deployType">,
  fileId: number,
) {
  return project.deployType === "FRONTEND"
    ? api<QueueTask>("/frontend/deploy/async", json("POST", { fileId, deployConfigCode: project.code }))
    : api<QueueTask>("/deploy/async", json("POST", { fileId, configId: project.id }));
}
export function announceDeployment(task: QueueTask) {
  deploymentQueue.tasks = [
    task,
    ...deploymentQueue.tasks.filter((item) => item.taskId !== task.taskId),
  ];
  deploymentQueue.open = true;
  deploymentQueue.revision++;
}

export function saveArtifactExports() {
  try {
    sessionStorage.setItem(
      exportStorageKey,
      JSON.stringify(
        deploymentQueue.exports.filter((job) => isRecentExport(job)),
      ),
    );
  } catch {
    /* A blocked storage backend must not prevent background downloads. */
  }
}
export function announceArtifactExport(job: ArtifactExport) {
  deploymentQueue.exports = [
    { ...job, createdAt: job.createdAt ?? Date.now() },
    ...deploymentQueue.exports.filter(
      (item) => item.id !== job.id || item.configId !== job.configId,
    ),
  ];
  saveArtifactExports();
  deploymentQueue.open = true;
  deploymentQueue.revision++;
}
