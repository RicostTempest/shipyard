/**
 * @author xiesong
 * @date 2026-11-19
 * @description 验证完整服务器命令的项目定位、参数优先级、转义和敏感信息边界。
 */
import { describe, expect, test } from "vitest";
import { spawnSync } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";
import {
  renderProjectCommand,
  shellQuote,
  type CommandParameter,
  type CommandProfile,
} from "./project-command";
const parameter = (
  name: string,
  value: string | null = null,
  defaultValue = "",
): CommandParameter => ({
  name,
  value,
  defaultValue,
  label: name,
  secret: false,
  required: false,
});
const profile = (parameters: CommandParameter[] = []): CommandProfile => ({
  runtime: "PYTHON",
  script: "shipyard-python-start.sh",
  parameters,
});
const context = {
  code: "omni-knowledge",
  javaRoot: "/ktwork/java",
  pythonRoot: "/ktwork/python",
  artifact: "/ktwork/python/sources/omni-knowledge.tar",
};
describe("standalone server command", () => {
  test("includes project, exact package, work root and zero-argument launcher", () => {
    const result = renderProjectCommand(
      profile([parameter("APP_COMMAND_JSON", '["python","main.py","all"]')]),
      context,
    );
    expect(result.error).toBe("");
    expect(result.command).toContain("SHIPYARD_PROJECT_CODE='omni-knowledge'");
    expect(result.command).toContain(
      "SHIPYARD_ARTIFACT='/ktwork/python/sources/omni-knowledge.tar'",
    );
    expect(result.command).toContain("SHIPYARD_PYTHON_ROOT='/ktwork/python'");
    expect(result.command).toContain(
      "SHIPYARD_PARAMETER_NAMES='[\"APP_COMMAND_JSON\"]'",
    );
    expect(result.command).toContain(
      `APP_COMMAND_JSON='["python","main.py","all"]'`,
    );
    expect(result.command).toContain(
      "bash '/ktwork/python/scripts/shipyard-python-start.sh'\n)",
    );
    expect(result.command).not.toContain("--project");
  });
  test("uses project override then default, preserving explicit empty strings and JSON", () => {
    const json = '["/resources/path with space:/target:ro"]';
    const result = renderProjectCommand(
      profile([
        parameter("SERVER_PORT", "18120", "8000"),
        parameter("EMPTY", "", "fallback"),
        parameter("DEFAULT_ONLY", null, "default"),
        parameter("PYTHON_MOUNTS_JSON", json),
        parameter("PROJECT_LOG_PATH", "/logs/app.log"),
      ]),
      context,
    );
    expect(result.command).toContain("SERVER_PORT='18120'");
    expect(result.command).toContain("EMPTY=''");
    expect(result.command).toContain("DEFAULT_ONLY='default'");
    expect(result.command).toContain(`PYTHON_MOUNTS_JSON='${json}'`);
    expect(result.command).not.toContain("PROJECT_LOG_PATH");
  });
  test("quotes shell metacharacters, quotes and line breaks literally", () => {
    expect(shellQuote("O'Reilly $(touch /tmp/unsafe)\nnext")).toBe(
      "'O'\"'\"'Reilly $(touch /tmp/unsafe)\nnext'",
    );
    expect(
      renderProjectCommand(
        profile([parameter("TEXT", "`id`; $(id) & > x")]),
        context,
      ).command,
    ).toContain("TEXT='`id`; $(id) & > x'");
  });
  test.each([
    "NACOS_AUTH_PWD",
    "PASSWORD",
    "PASSWD",
    "TOKEN",
    "SECRET",
    "CREDENTIAL",
    "PRIVATE_KEY",
  ])("does not serialize %s and reads it at execution", (name) => {
    const p = {
      ...parameter(name, "SENSITIVE-override", "SENSITIVE-default"),
      required: true,
    };
    const result = renderProjectCommand(profile([p]), context);
    expect(result.secrets).toBe(1);
    expect(result.command).not.toContain("SENSITIVE");
    expect(result.command).toContain(`unset ${name}`);
    expect(result.command).toContain(
      `IFS= read -r -s -p '${name}: ' ${name} < /dev/tty || exit 1`,
    );
    expect(result.command).toContain(`${name}="$${name}"`);
    expect(result.command).toContain(`"$${name}" ] ||`);
  });
  test("also protects manually flagged secrets with ordinary names", () => {
    expect(
      renderProjectCommand(
        profile([{ ...parameter("CUSTOM", "private"), secret: true }]),
        context,
      ).command,
    ).not.toContain("private");
  });
  test("supports Java and clears ambient Shipyard artifact and root state", () => {
    const result = renderProjectCommand(
      {
        runtime: "JAVA",
        script: "shipyard-java-start.sh",
        parameters: [parameter("JAVA_XMX_MB", "1024")],
      },
      { ...context, artifact: "/ktwork/java/sources/example.jar" },
    );
    expect(result.command).toContain("SHIPYARD_JAVA_ROOT='/ktwork/java'");
    expect(result.command).toContain("JAVA_XMX_MB='1024'");
    expect(result.command).toContain(
      "bash '/ktwork/java/scripts/shipyard-java-start.sh'",
    );
    expect(result.command).toContain("-u SHIPYARD_ARTIFACT");
  });
  test.each([
    "a;id",
    "1INVALID",
    "SHIPYARD_PROJECT_CODE",
    "BASH_ENV",
    "PATH",
    "JAVA_TOOL_OPTIONS",
    "CDPATH",
  ])("rejects unsafe parameter %s", (name) => {
    expect(
      renderProjectCommand(profile([parameter(name, "value")]), context)
        .command,
    ).toBe("");
  });
  test("blocks duplicates and missing required parameters", () => {
    expect(
      renderProjectCommand(profile([parameter("A"), parameter("A")]), context)
        .command,
    ).toBe("");
    expect(
      renderProjectCommand(
        profile([{ ...parameter("SERVER_PORT"), required: true }]),
        context,
      ).error,
    ).toContain("SERVER_PORT");
  });
  test.each([
    "",
    "/elsewhere/app.tar",
    "/ktwork/python/sources/../app.tar",
    "/ktwork/python/sources/app.tar\nwhoami",
  ])("does not generate a misleading command for path %s", (artifact) => {
    expect(
      renderProjectCommand(profile(), { ...context, artifact }).command,
    ).toBe("");
  });
  test("blocks missing roots, invalid project codes and unsupported scripts", () => {
    expect(
      renderProjectCommand(profile(), { ...context, pythonRoot: "" }).command,
    ).toBe("");
    expect(
      renderProjectCommand(profile(), { ...context, code: "../other" }).command,
    ).toBe("");
    expect(
      renderProjectCommand({ ...profile(), script: "custom.sh" }, context)
        .command,
    ).toBe("");
  });
});

const bash = ["/bin/bash", "C:/Program Files/Git/bin/bash.exe", "D:/Program/Git/bin/bash.exe"].find(existsSync);
test.skipIf(!bash)("executes copied Bash command literally with isolated environment and zero script arguments", () => {
  const outputRoot = resolve(import.meta.dirname, "../../../outputs/2026-11-19-standalone-start-command/tmp");
  mkdirSync(outputRoot, { recursive: true });
  const directory = mkdtempSync(outputRoot + "/bash-");
  mkdirSync(directory + "/scripts");
  const script = `#!/usr/bin/env bash\nprintf '%s\\0' "$SHIPYARD_PROJECT_CODE" "$SHIPYARD_ARTIFACT" "$SHIPYARD_PARAMETER_NAMES" "$APP_COMMAND_JSON" "$TEXT" "$EMPTY" "$#"\n`;
  writeFileSync(directory + "/scripts/shipyard-python-start.sh", script);
  const linuxRoot = directory.replaceAll("\\", "/").replace(/^([A-Za-z]):/, (_, drive) => "/" + drive.toLowerCase());
  const text = "O'Reilly; $(printf INJECTED) `whoami`\nnext";
  const command = renderProjectCommand(profile([parameter("APP_COMMAND_JSON", '["python","main.py","all"]'), parameter("TEXT", text), parameter("EMPTY", "", "not empty")]), { ...context, pythonRoot: linuxRoot, artifact: linuxRoot + "/sources/omni-knowledge.tar" }).command;
  expect(command).not.toBe("");
  const result = spawnSync(bash!, ["-c", command], { encoding: "utf8", env: { ...process.env, SHIPYARD_PROJECT_CODE: "wrong-project", SHIPYARD_ARTIFACT: "/wrong.tar", MSYS_NO_PATHCONV: "1" } });
  expect(result.stderr).toBe("");
  expect(result.status).toBe(0);
  expect(result.stdout.split("\0")).toEqual(["omni-knowledge", linuxRoot + "/sources/omni-knowledge.tar", '["APP_COMMAND_JSON","TEXT","EMPTY"]', '["python","main.py","all"]', text, "", "0", ""]);
});
