/**
 * @author xiesong
 * @date 2026-11-19
 * @description 将项目参数渲染为隔离环境的服务器 Bash 命令，不回显敏感值。
 */
export interface CommandParameter {
  name: string;
  label: string;
  defaultValue: string;
  value?: string | null;
  secret: boolean;
  required: boolean;
}
export interface CommandProfile {
  runtime: string;
  script: string;
  parameters: CommandParameter[];
}
export interface CommandContext {
  code: string;
  javaRoot: string;
  pythonRoot: string;
  artifact: string;
}
export function shellQuote(value: string): string {
  return "'" + value.replaceAll("'", "'\"'\"'") + "'";
}
export function renderProjectCommand(
  profile: CommandProfile,
  context: CommandContext,
): { command: string; error: string; secrets: number } {
  const fail = (error: string) => ({ command: "", error, secrets: 0 });
  const runtime = profile.runtime;
  const script =
    runtime === "JAVA"
      ? "shipyard-java-start.sh"
      : runtime === "PYTHON"
        ? "shipyard-python-start.sh"
        : "";
  if (!script || profile.script !== script)
    return fail("选择内置 Java 或 Python 脚本后生成服务器命令。");
  if (
    !/^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/.test(context.code) ||
    [".", ".."].includes(context.code)
  )
    return fail("请先填写有效的服务编码。");
  const workRoot = (
    runtime === "JAVA" ? context.javaRoot : context.pythonRoot
  ).replace(/\/+$/, "");
  if (!workRoot.startsWith("/") || /[\0\r\n]/.test(workRoot))
    return fail("请在环境准备中配置服务器上的 Linux 工作目录。");
  if (
    !context.artifact.startsWith(workRoot + "/sources/") ||
    /[\0\r\n]/.test(context.artifact) ||
    context.artifact.slice((workRoot + "/sources/").length).includes("/") ||
    !context.artifact.slice((workRoot + "/sources/").length)
  )
    return fail("请选择或填写该工作目录 sources 下的资源包绝对路径。");
  if (profile.parameters.length > 100) return fail("参数最多100项。");
  const parameters = profile.parameters.filter(
    (p) => p.name !== "PROJECT_LOG_PATH",
  );
  const names = new Set<string>();
  for (const p of parameters) {
    if (
      !/^[A-Z][A-Z0-9_]{0,63}$/.test(p.name) ||
      p.name.startsWith("SHIPYARD_") ||
      [
        "PATH",
        "BASH_ENV",
        "ENV",
        "SHELLOPTS",
        "BASHOPTS",
        "CDPATH",
        "IFS",
        "JAVA_TOOL_OPTIONS",
        "JDK_JAVA_OPTIONS",
        "_JAVA_OPTIONS",
        "LD_PRELOAD",
        "LD_LIBRARY_PATH",
        "PYTHONPATH",
        "PYTHONHOME",
        "JAVA_HOME",
        "JAVA_BIN",
      ].includes(p.name) ||
      names.has(p.name)
    )
      return fail("参数名无效、重复或使用了系统保留变量。");
    names.add(p.name);
    if ((p.value ?? p.defaultValue ?? "").includes("\0"))
      return fail(p.name + " 不能包含空字符。");
    if (
      p.required &&
      !p.secret &&
      !/PASSWORD|PASSWD|PWD|SECRET|TOKEN|CREDENTIAL|PRIVATE_KEY/.test(p.name) &&
      !(p.value ?? p.defaultValue ?? "")
    )
      return fail("请填写必填参数：" + p.name);
  }
  const secret = parameters.filter(
    (p) =>
      p.secret ||
      /PASSWORD|PASSWD|PWD|SECRET|TOKEN|CREDENTIAL|PRIVATE_KEY/.test(p.name),
  );
  const secretNames = new Set(secret.map((p) => p.name));
  const lines = ["("];
  for (const p of secret) {
    lines.push(
      `  unset ${p.name}`,
      `  IFS= read -r -s -p ${shellQuote(p.name + ": ")} ${p.name} < /dev/tty || exit 1`,
      "  printf '\\n' > /dev/tty",
    );
    if (p.required)
      lines.push(
        `  [ -n "$${p.name}" ] || { printf '%s\\n' ${shellQuote(p.name + " 不能为空")} >&2; exit 1; }`,
      );
  }
  const entries: [string, string][] = [
    ["SHIPYARD_PROJECT_CODE", context.code],
    [
      runtime === "JAVA" ? "SHIPYARD_JAVA_ROOT" : "SHIPYARD_PYTHON_ROOT",
      workRoot,
    ],
    ["SHIPYARD_ARTIFACT", context.artifact],
    ["SHIPYARD_PARAMETER_NAMES", JSON.stringify(parameters.map((p) => p.name))],
  ];
  lines.push(
    "  env -u SHIPYARD_PROJECT_CODE -u SHIPYARD_JAVA_ROOT -u SHIPYARD_PYTHON_ROOT -u SHIPYARD_ARTIFACT -u SHIPYARD_PARAMETER_NAMES \\",
  );
  for (const [name, value] of entries)
    lines.push(`    ${name}=${shellQuote(value)} \\`);
  for (const p of parameters)
    lines.push(
      `    ${p.name}=${secretNames.has(p.name) ? '\"$' + p.name + '\"' : shellQuote(p.value ?? p.defaultValue ?? "")} \\`,
    );
  lines.push(`    bash ${shellQuote(workRoot + "/scripts/" + script)}`, ")");
  return { command: lines.join("\n"), error: "", secrets: secret.length };
}
