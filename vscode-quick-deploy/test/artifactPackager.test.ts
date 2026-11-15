import { promises as fs } from "node:fs";
import * as os from "node:os";
import * as path from "node:path";
import AdmZip from "adm-zip";
import { afterEach, describe, expect, it } from "vitest";
import { cleanupArtifact, packageArtifact } from "../src/artifactPackager";
import { ResolvedProject } from "../src/types";

const temporaryDirectories: string[] = [];

async function createProject(exclude: string[] = []): Promise<ResolvedProject> {
  const rootPath = await fs.mkdtemp(path.join(os.tmpdir(), "quick-deploy-artifact-test-"));
  temporaryDirectories.push(rootPath);
  const outputPath = path.join(rootPath, "dist");
  await fs.mkdir(path.join(outputPath, "assets"), { recursive: true });
  return {
    id: "web",
    name: "Web",
    root: ".",
    buildCommand: "npm run build",
    outputDir: "dist",
    artifactName: "web.zip",
    platformProfile: "test",
    deployConfigCode: "web-test",
    exclude,
    workspacePath: rootPath,
    configPath: path.join(rootPath, ".vscode", "quick-deploy.json"),
    rootPath,
    outputPath
  };
}

afterEach(async () => {
  await Promise.all(temporaryDirectories.splice(0).map((directory) => fs.rm(directory, { recursive: true, force: true })));
});

describe("artifact packager", () => {
  it("keeps protected files even when excluded and creates a flat ZIP root", async () => {
    const project = await createProject(["**/*.js", "**/*.map"]);
    await fs.writeFile(path.join(project.outputPath, "config.js"), "window.API='test';");
    await fs.writeFile(path.join(project.outputPath, "index.html"), "<main>ok</main>");
    await fs.writeFile(path.join(project.outputPath, "assets", "app.js"), "console.log('app')");
    await fs.writeFile(path.join(project.outputPath, "assets", "app.js.map"), "{}");

    const artifact = await packageArtifact(project, ["config.js"]);
    try {
      const zip = new AdmZip(artifact.zipPath);
      const names = zip.getEntries().map((entry) => entry.entryName).sort();
      expect(names).toEqual(["config.js", "index.html"]);
      expect(zip.readAsText("config.js")).toBe("window.API='test';");
      expect(names.some((name) => name.startsWith("dist/"))).toBe(false);
      expect(artifact.sha256).toMatch(/^[a-f0-9]{64}$/);
    } finally {
      await cleanupArtifact(artifact);
    }
  });

  it("fails when config.js is absent", async () => {
    const project = await createProject();
    await fs.writeFile(path.join(project.outputPath, "index.html"), "ok");
    await expect(packageArtifact(project, ["config.js"])).rejects.toThrow("ZIP 必须包含平台保护文件");
  });

  it("requires every additional platform protected path", async () => {
    const project = await createProject();
    await fs.writeFile(path.join(project.outputPath, "config.js"), "ok");
    await expect(packageArtifact(project, ["config.js", "static/runtime.js"]))
      .rejects.toThrow("static/runtime.js");
  });

  it("uses the platform protected paths instead of forcing config.js", async () => {
    const project = await createProject();
    await fs.writeFile(path.join(project.outputPath, "serverConfig.js"), "server");
    await fs.writeFile(path.join(project.outputPath, "chatConfig.js"), "chat");
    await fs.writeFile(path.join(project.outputPath, "index.html"), "ok");

    const artifact = await packageArtifact(project, ["serverConfig.js", "chatConfig.js"]);
    try {
      expect(artifact.entries).toEqual(["chatConfig.js", "index.html", "serverConfig.js"]);
    } finally {
      await cleanupArtifact(artifact);
    }
  });
});
