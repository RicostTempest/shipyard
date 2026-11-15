import { createHash } from "node:crypto";
import { createReadStream, createWriteStream } from "node:fs";
import { promises as fs } from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import { ZipArchive } from "archiver";
import { minimatch } from "minimatch";
import { isPathInside } from "./config";
import { QuickDeployError } from "./errors";
import { ArtifactResult, ResolvedProject } from "./types";

interface PackageEntry {
  absolutePath: string;
  archivePath: string;
  size: number;
}

function normalizeArchivePath(value: string): string {
  const normalized = value.replace(/\\/g, "/").replace(/^\.\//, "");
  if (!normalized || normalized.startsWith("/") || /^[A-Za-z]:/.test(normalized)
      || normalized.split("/").includes("..")) {
    throw new QuickDeployError(`无效的制品相对路径: ${value}`);
  }
  return normalized;
}

function normalizedProtectedPaths(paths: string[]): string[] {
  const configuredPaths = paths.length > 0 ? paths : ["config.js"];
  return [...new Set(configuredPaths.map(normalizeArchivePath).map((item) => item.toLowerCase()))];
}

async function collectEntries(
  directory: string,
  outputRoot: string,
  exclude: string[],
  protectedPaths: Set<string>,
  entries: PackageEntry[]
): Promise<void> {
  const children = await fs.readdir(directory, { withFileTypes: true });
  children.sort((left, right) => left.name.localeCompare(right.name));
  for (const child of children) {
    const absolutePath = path.join(directory, child.name);
    const archivePath = normalizeArchivePath(path.relative(outputRoot, absolutePath));
    const archivePathLower = archivePath.toLowerCase();
    if (child.isSymbolicLink()) {
      throw new QuickDeployError(`产物目录包含符号链接，已停止打包: ${archivePath}`);
    }
    if (child.isDirectory()) {
      await collectEntries(absolutePath, outputRoot, exclude, protectedPaths, entries);
      continue;
    }
    if (!child.isFile()) {
      throw new QuickDeployError(`产物目录包含不支持的文件类型: ${archivePath}`);
    }
    const excluded = exclude.some((pattern) => minimatch(archivePath, pattern, { dot: true }));
    if (excluded && !protectedPaths.has(archivePathLower)) {
      continue;
    }
    const stats = await fs.stat(absolutePath);
    entries.push({ absolutePath, archivePath, size: stats.size });
  }
}

async function sha256(filePath: string): Promise<string> {
  const hash = createHash("sha256");
  for await (const chunk of createReadStream(filePath)) {
    hash.update(chunk as Buffer);
  }
  return hash.digest("hex");
}

export async function packageArtifact(
  project: ResolvedProject,
  platformProtectedPaths: string[],
  signal?: AbortSignal
): Promise<ArtifactResult> {
  if (signal?.aborted) {
    throw new QuickDeployError("打包已取消");
  }
  let outputRoot: string;
  try {
    outputRoot = await fs.realpath(project.outputPath);
  } catch (error) {
    throw new QuickDeployError(`打包目标目录不存在: ${project.outputPath}`, { cause: error });
  }
  const stats = await fs.stat(outputRoot);
  if (!stats.isDirectory() || !isPathInside(project.rootPath, outputRoot)) {
    throw new QuickDeployError("打包目标必须是项目目录内的普通目录");
  }

  const protectedPathList = normalizedProtectedPaths(platformProtectedPaths);
  const protectedPaths = new Set(protectedPathList);
  const entries: PackageEntry[] = [];
  await collectEntries(outputRoot, outputRoot, project.exclude ?? [], protectedPaths, entries);
  if (entries.length === 0) {
    throw new QuickDeployError("打包目标目录中没有可发布文件");
  }
  const entryPaths = new Set(entries.map((entry) => entry.archivePath.toLowerCase()));
  const missingProtected = protectedPathList.filter((protectedPath) => !entryPaths.has(protectedPath));
  if (missingProtected.length > 0) {
    throw new QuickDeployError(`ZIP 必须包含平台保护文件: ${missingProtected.join(", ")}`);
  }

  const tempDirectory = await fs.mkdtemp(path.join(os.tmpdir(), "quick-deploy-"));
  const zipPath = path.join(tempDirectory, project.artifactName);
  try {
    await new Promise<void>((resolve, reject) => {
      const output = createWriteStream(zipPath);
      const archive = new ZipArchive({ zlib: { level: 9 } });
      const abort = (): void => {
        archive.abort();
        output.destroy(new QuickDeployError("打包已取消"));
      };
      signal?.addEventListener("abort", abort, { once: true });
      output.on("close", () => {
        signal?.removeEventListener("abort", abort);
        resolve();
      });
      output.on("error", reject);
      archive.on("warning", (error) => reject(error));
      archive.on("error", reject);
      archive.pipe(output);
      for (const entry of entries) {
        archive.file(entry.absolutePath, { name: entry.archivePath });
      }
      void archive.finalize();
    });
    const zipStats = await fs.stat(zipPath);
    return {
      zipPath,
      tempDirectory,
      sha256: await sha256(zipPath),
      fileCount: entries.length,
      sourceBytes: entries.reduce((total, entry) => total + entry.size, 0),
      zipBytes: zipStats.size,
      entries: entries.map((entry) => entry.archivePath)
    };
  } catch (error) {
    await fs.rm(tempDirectory, { recursive: true, force: true });
    throw new QuickDeployError(`生成 ZIP 失败: ${error instanceof Error ? error.message : String(error)}`, { cause: error });
  }
}

export async function cleanupArtifact(artifact: ArtifactResult): Promise<void> {
  await fs.rm(artifact.tempDirectory, { recursive: true, force: true });
}
