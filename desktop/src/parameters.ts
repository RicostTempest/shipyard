import type { Project, ProjectBinding } from "./types";

export function projectBindings(project: Project): ProjectBinding[] {
  return (
    project.bindings ??
    (project.centerId && project.deployConfigCode
      ? [
          {
            centerId: project.centerId,
            deployConfigCode: project.deployConfigCode,
            baseCommand: "",
            arguments: "",
          },
        ]
      : [])
  );
}

const marker =
  /\{\{([A-Za-z_][A-Za-z0-9_]*)\}\}|\$env:([A-Za-z_][A-Za-z0-9_]*)|%([A-Za-z_][A-Za-z0-9_]*)%/gi;
export function parameterNames(...templates: string[]): string[] {
  return [
    ...new Set(
      templates.flatMap((template) =>
        [...template.matchAll(marker)].map((match) =>
          (match[1] || match[2] || match[3]).toUpperCase(),
        ),
      ),
    ),
  ].filter((name) => !name.startsWith("QD_"));
}

// Split the template first; values are substituted afterwards so one parameter
// remains one argument even when its value contains spaces or shell syntax.
export function resolveArguments(
  template: string,
  values: Record<string, string>,
): string[] {
  const tokens: string[] = [];
  let token = "",
    quote = "",
    started = false;
  for (const char of template) {
    if ((char === '"' || char === "'") && (!quote || quote === char)) {
      quote = quote ? "" : char;
      started = true;
    } else if (/\s/.test(char) && !quote) {
      if (started) {
        tokens.push(token);
        token = "";
        started = false;
      }
    } else {
      token += char;
      started = true;
    }
  }
  if (quote) throw new Error("追加参数的引号未闭合");
  if (started) tokens.push(token);
  return tokens.map((value) =>
    value.replace(
      marker,
      (_, curly: string, environment: string, batch: string) => {
        const key = (curly || environment || batch).toUpperCase();
        if (!(key in values)) throw new Error(`请先填写会话变量 ${key}`);
        return values[key];
      },
    ),
  );
}

// A deployment fragment is rendered locally for POSIX sh. Only values are
// quoted; the developer-controlled template retains its command structure.
const deploymentMarker = /\{\{([A-Za-z_][A-Za-z0-9_]*)\}\}/g;
export function deploymentParameterNames(template: string): string[] {
  return [
    ...new Set(
      [...template.matchAll(deploymentMarker)].map((match) => match[1]),
    ),
  ];
}
export function resolveDeploymentArguments(
  template: string,
  values: Record<string, string>,
): string {
  let result = "",
    quote = "",
    escaped = false;
  for (let index = 0; index < template.length; index++) {
    if (!escaped && template.startsWith("{{", index)) {
      const match = /^\{\{([A-Za-z_][A-Za-z0-9_]*)\}\}/.exec(
        template.slice(index),
      );
      if (!match) throw new Error("参数占位符格式应为 {{NAME}}");
      const name = match[1];
      if (
        !Object.prototype.hasOwnProperty.call(values, name) ||
        !values[name]?.trim()
      )
        throw new Error(`请填写发布参数 ${name}`);
      const value = values[name];
      if (value.includes("\0"))
        throw new Error(`发布参数 ${name} 不能包含空字符`);
      if (quote === "'") result += value.replaceAll("'", "'\"'\"'");
      else if (quote === '"')
        result += value.replace(/[\\`$"]/g, (char) => "\\" + char);
      else
        result += /^[A-Za-z0-9_./:@=+,-]+$/.test(value)
          ? value
          : "'" + value.replaceAll("'", "'\"'\"'") + "'";
      index += match[0].length - 1;
      continue;
    }
    const char = template[index];
    result += char;
    if (escaped) {
      escaped = false;
      continue;
    }
    if (char === "\\" && quote !== "'") {
      escaped = true;
      continue;
    }
    if ((char === "'" || char === '"') && (!quote || quote === char))
      quote = quote ? "" : char;
  }
  if (quote || escaped) throw new Error("发布参数模板的引号或转义未闭合");
  return result.trim();
}
