import { promises as fs } from "node:fs";
import * as path from "node:path";
import { QuickDeployError } from "./errors";
import { ProjectConfig, QuickDeployFile, ResolvedProject } from "./types";

export const CONFIG_RELATIVE_PATH = path.join(".vscode", "quick-deploy.json");

function requiredString(value: unknown, field: string): string {
  if (typeof value !== "string" || value.trim() === "") {
    throw new QuickDeployError(`配置字段 ${field} 不能为空`);
  }
  return value.trim();
}

export function isPathInside(parentPath: string, childPath: string): boolean {
  const relative = path.relative(path.resolve(parentPath), path.resolve(childPath));
  return relative === "" || (!relative.startsWith(`..${path.sep}`) && relative !== ".." && !path.isAbsolute(relative));
}

function validateRelativePath(value: unknown, field: string): string {
  const relativePath = requiredString(value, field);
  if (path.isAbsolute(relativePath)) {
    throw new QuickDeployError(`${field} 必须是相对路径`);
  }
  const normalized = path.normalize(relativePath);
  if (normalized === ".." || normalized.startsWith(`..${path.sep}`)) {
    throw new QuickDeployError(`${field} 不能超出工作区`);
  }
  return relativePath;
}

function validateProject(value: unknown, index: number): ProjectConfig {
  if (!value || typeof value !== "object" || Array.isArray(value)) {
    throw new QuickDeployError(`projects[${index}] 必须是对象`);
  }
  const candidate = value as Record<string, unknown>;
  if (typeof candidate.deployConfigCode !== "string" || candidate.deployConfigCode === "") {
    throw new QuickDeployError(`projects[${index}].deployConfigCode 不能为空`);
  }
  const deployConfigCode = candidate.deployConfigCode;
  if (!/^(?![0-9]+$)[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/.test(deployConfigCode)) {
    throw new QuickDeployError(`projects[${index}].deployConfigCode 不允许空格、纯数字或非法字符`);
  }
  const artifactName = requiredString(candidate.artifactName, `projects[${index}].artifactName`);
  if (path.basename(artifactName) !== artifactName || !artifactName.toLowerCase().endsWith(".zip")) {
    throw new QuickDeployError(`projects[${index}].artifactName 必须是不含路径的 ZIP 文件名`);
  }
  if (candidate.exclude !== undefined && (!Array.isArray(candidate.exclude)
      || candidate.exclude.some((item) => typeof item !== "string" || item.trim() === ""))) {
    throw new QuickDeployError(`projects[${index}].exclude 必须是非空字符串数组`);
  }

  return {
    id: requiredString(candidate.id, `projects[${index}].id`),
    name: requiredString(candidate.name, `projects[${index}].name`),
    root: validateRelativePath(candidate.root, `projects[${index}].root`),
    buildCommand: requiredString(candidate.buildCommand, `projects[${index}].buildCommand`),
    outputDir: validateRelativePath(candidate.outputDir, `projects[${index}].outputDir`),
    artifactName,
    platformProfile: requiredString(candidate.platformProfile, `projects[${index}].platformProfile`),
    deployConfigCode,
    exclude: (candidate.exclude as string[] | undefined)?.map((item) => item.trim())
  };
}

export function deployConfigReference(project: Pick<ProjectConfig, "deployConfigCode">): string {
  return project.deployConfigCode;
}

export function parseConfiguration(content: string): QuickDeployFile {
  let parsed: unknown;
  try {
    parsed = JSON.parse(content);
  } catch (error) {
    throw new QuickDeployError("quick-deploy.json 不是有效的 JSON", { cause: error });
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw new QuickDeployError("quick-deploy.json 根节点必须是对象");
  }
  const candidate = parsed as Record<string, unknown>;
  if (candidate.version !== 1) {
    throw new QuickDeployError("仅支持 quick-deploy.json version 1");
  }
  if (!Array.isArray(candidate.projects) || candidate.projects.length === 0) {
    throw new QuickDeployError("quick-deploy.json 至少需要一个项目");
  }
  const projects = candidate.projects.map(validateProject);
  const ids = new Set<string>();
  for (const project of projects) {
    if (ids.has(project.id)) {
      throw new QuickDeployError(`项目 id 重复: ${project.id}`);
    }
    ids.add(project.id);
  }
  return { version: 1, projects };
}

export async function loadWorkspaceProjects(workspacePath: string): Promise<ResolvedProject[]> {
  const configPath = path.join(workspacePath, CONFIG_RELATIVE_PATH);
  let content: string;
  try {
    content = await fs.readFile(configPath, "utf8");
  } catch (error) {
    const code = (error as NodeJS.ErrnoException).code;
    if (code === "ENOENT") {
      return [];
    }
    throw error;
  }
  const config = parseConfiguration(content);
  const realWorkspacePath = await fs.realpath(workspacePath);

  return Promise.all(config.projects.map(async (project) => {
    const rootPath = path.resolve(realWorkspacePath, project.root);
    if (!isPathInside(realWorkspacePath, rootPath)) {
      throw new QuickDeployError(`${project.name} 的 root 超出工作区`);
    }
    let realRootPath: string;
    try {
      realRootPath = await fs.realpath(rootPath);
    } catch (error) {
      throw new QuickDeployError(`${project.name} 的项目目录不存在: ${rootPath}`, { cause: error });
    }
    if (!isPathInside(realWorkspacePath, realRootPath)) {
      throw new QuickDeployError(`${project.name} 的项目目录通过符号链接指向工作区外`);
    }
    const outputPath = path.resolve(realRootPath, project.outputDir);
    if (!isPathInside(realRootPath, outputPath)) {
      throw new QuickDeployError(`${project.name} 的 outputDir 超出项目目录`);
    }
    return {
      ...project,
      workspacePath: realWorkspacePath,
      configPath,
      rootPath: realRootPath,
      outputPath
    };
  }));
}
