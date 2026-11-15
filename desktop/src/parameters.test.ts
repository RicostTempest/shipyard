import { expect, test } from "vitest";
import {
  parameterNames,
  resolveArguments,
  deploymentParameterNames,
  resolveDeploymentArguments,
} from "./parameters";
import { execFileSync } from "node:child_process";

test("parameters deduplicate across templates without using workbench reserved variables", () => {
  expect(
    parameterNames("{{Mode}} $env:MODE {{VERSION}}", "$env:QD_PROJECT_DIR"),
  ).toEqual(["MODE", "VERSION"]);
});
test("variable values remain one literal argument and unmatched quotes fail before execution", () => {
  const value = `x ' ; $(Write-Output injected) with spaces`;
  expect(
    resolveArguments('--name {{NAME}} "fixed phrase"', { NAME: value }),
  ).toEqual(["--name", value, "fixed phrase"]);
  expect(() => resolveArguments('--name "open', {})).toThrow("引号未闭合");
  expect(() => resolveArguments("{{MISSING}}", {})).toThrow("MISSING");
});

test("every discovered argument marker resolves using its session value", () => {
  expect(
    resolveArguments("{{MODE}} $env:mode %MODE%", {
      MODE: "value with spaces",
    }),
  ).toEqual(["value with spaces", "value with spaces", "value with spaces"]);
});

test("sh parameters preserve the Python container command structure and server path token", () => {
  const template =
    '--project {{PROJECT}} --image {{IMAGE}} --restart --sync --package "{deployFilePath}" --port {{PORT}} --mount "/ktwork/python/run/omni-knowledge/browsers\\:/resources/browsers:ro" --env "PLAYWRIGHT_BROWSERS_PATH=/resources/browsers" --mount "/ktwork/python/run/omni-knowledge/system/lib:/usr/lib:ro" --mount "/ktwork/python/run/omni-knowledge/system/share:/usr/share:ro" --mount "/ktwork/python/run/omni-knowledge/system/fonts\\:/etc/fonts:ro" -- python main.py all';
  expect(deploymentParameterNames(template)).toEqual([
    "PROJECT",
    "IMAGE",
    "PORT",
  ]);
  const result = resolveDeploymentArguments(template, {
    PROJECT: "omni-knowledge",
    IMAGE: "pywork/python-runtime:3.11.14-uv0.13.7-bookworm-20261110",
    PORT: "18120",
  });
  expect(result).toContain('--package "{deployFilePath}" --port 18120');
  expect(result.match(/--mount/g)).toHaveLength(4);
  expect(result).toContain("browsers\\:/resources/browsers:ro");
  expect(result.endsWith("-- python main.py all")).toBe(true);
});

test("sh substitution passes literal values through unquoted, single-quoted and double-quoted markers", () => {
  const value =
    `spaces ' " $HOME $(printf injected) \x60printf bad\x60 \\path 中文`.replaceAll(
      "\\x60",
      "`",
    );
  const fragment = resolveDeploymentArguments(
    `{{VALUE}} '{{VALUE}}' "{{VALUE}}"`,
    { VALUE: value },
  );
  const shell =
    process.platform === "win32" ? "D:/Program/Git/bin/sh.exe" : "/bin/sh";
  const result = execFileSync(
    shell,
    ["-c", `set -- ${fragment}; printf '%s\\0' "$@"`],
    { encoding: "utf8", env: { ...process.env, MSYS_NO_PATHCONV: "1" } },
  );
  expect(result.split("\0").slice(0, -1)).toEqual([value, value, value]);
});

test("deployment templates reject missing values and malformed quoting before upload", () => {
  expect(() => resolveDeploymentArguments("--port {{PORT}}", {})).toThrow(
    "PORT",
  );
  expect(() =>
    resolveDeploymentArguments("--port {{PORT}}", { PORT: "" }),
  ).toThrow("PORT");
  expect(() =>
    resolveDeploymentArguments('--name "{{NAME}}', { NAME: "test" }),
  ).toThrow("未闭合");
  expect(() => resolveDeploymentArguments("--name {{BAD-NAME}}", {})).toThrow(
    "占位符",
  );
  expect(resolveDeploymentArguments("", {})).toBe("");
});
