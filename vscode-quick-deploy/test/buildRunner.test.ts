import { describe, expect, it } from "vitest";
import { runBuild } from "../src/buildRunner";

describe("build runner", () => {
  it("runs a shell command and forwards UTF-8 output", async () => {
    const lines: string[] = [];
    await runBuild({
      command: "node -e \"console.log('build-ok')\"",
      cwd: process.cwd(),
      onOutput: (line) => lines.push(line)
    });
    expect(lines).toContain("build-ok");
  });

  it("rejects a non-zero exit code", async () => {
    await expect(runBuild({
      command: "node -e \"process.exit(3)\"",
      cwd: process.cwd()
    })).rejects.toThrow("退出码 3");
  });
});
