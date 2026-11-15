import { promises as fs } from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import { afterEach, describe, expect, it } from "vitest";
import { deployConfigReference, isPathInside, loadWorkspaceProjects, parseConfiguration } from "../src/config";

const temporaryDirectories: string[] = [];

async function temporaryDirectory(): Promise<string> {
  const directory = await fs.mkdtemp(path.join(os.tmpdir(), "quick-deploy-config-test-"));
  temporaryDirectories.push(directory);
  return directory;
}

afterEach(async () => {
  await Promise.all(temporaryDirectories.splice(0).map((directory) => fs.rm(directory, { recursive: true, force: true })));
});

describe("project configuration", () => {
  it("parses a valid project and rejects duplicate ids", () => {
    const project = {
      id: "web",
      name: "Web",
      root: ".",
      buildCommand: "npm run build",
      outputDir: "dist",
      artifactName: "web.zip",
      platformProfile: "test",
      deployConfigCode: "web-test"
    };
    expect(parseConfiguration(JSON.stringify({ version: 1, projects: [project] })).projects[0]).toMatchObject(project);
    expect(() => parseConfiguration(JSON.stringify({ version: 1, projects: [project, project] })))
      .toThrow("项目 id 重复");
  });

  it("requires deployConfigCode and rejects legacy deployConfigId-only projects", () => {
    const base = {
      id: "web",
      name: "Web",
      root: ".",
      buildCommand: "npm run build",
      outputDir: "dist",
      artifactName: "web.zip",
      platformProfile: "test"
    };
    const coded = parseConfiguration(JSON.stringify({
      version: 1,
      projects: [{ ...base, deployConfigCode: "web-prod" }]
    })).projects[0];
    expect(deployConfigReference(coded)).toBe("web-prod");

    expect(() => parseConfiguration(JSON.stringify({
      version: 1,
      projects: [{ ...base, deployConfigId: 7 }]
    }))).toThrow(/deployConfigCode/);
  });

  it("rejects whitespace and numeric-only deployConfigCode values", () => {
    const base = {
      id: "web",
      name: "Web",
      root: ".",
      buildCommand: "npm run build",
      outputDir: "dist",
      artifactName: "web.zip",
      platformProfile: "test"
    };
    for (const deployConfigCode of ["", "12345", "web prod", " web-prod", "web-prod "]) {
      expect(() => parseConfiguration(JSON.stringify({
        version: 1,
        projects: [{ ...base, deployConfigCode }]
      }))).toThrow(/deployConfigCode/);
    }
  });

  it("rejects absolute and escaping paths", () => {
    const base = {
      id: "web",
      name: "Web",
      root: ".",
      buildCommand: "npm run build",
      outputDir: "../outside",
      artifactName: "web.zip",
      platformProfile: "test",
      deployConfigCode: "web-test"
    };
    expect(() => parseConfiguration(JSON.stringify({ version: 1, projects: [base] })))
      .toThrow("不能超出工作区");
    expect(isPathInside(path.join(path.sep, "workspace"), path.join(path.sep, "workspace", "app"))).toBe(true);
    expect(isPathInside(path.join(path.sep, "workspace"), path.join(path.sep, "outside"))).toBe(false);
  });

  it("resolves project and output paths inside a workspace", async () => {
    const workspace = await temporaryDirectory();
    await fs.mkdir(path.join(workspace, ".vscode"), { recursive: true });
    await fs.mkdir(path.join(workspace, "frontend"), { recursive: true });
    await fs.writeFile(path.join(workspace, ".vscode", "quick-deploy.json"), JSON.stringify({
      version: 1,
      projects: [{
        id: "web",
        name: "Web",
        root: "frontend",
        buildCommand: "npm run build",
        outputDir: "dist",
        artifactName: "web.zip",
        platformProfile: "test",
        deployConfigCode: "web-test"
      }]
    }));
    const projects = await loadWorkspaceProjects(workspace);
    expect(projects).toHaveLength(1);
    expect(projects[0].rootPath).toBe(await fs.realpath(path.join(workspace, "frontend")));
    expect(projects[0].outputPath).toBe(path.join(projects[0].rootPath, "dist"));
  });
});
