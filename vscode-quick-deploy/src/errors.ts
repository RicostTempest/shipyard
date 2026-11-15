export interface QuickDeployErrorOptions extends ErrorOptions {
  stage?: string;
  detail?: string;
}

export class QuickDeployError extends Error {
  public readonly stage?: string;
  public readonly detail?: string;

  public constructor(message: string, options?: QuickDeployErrorOptions) {
    super(message, options);
    this.name = "QuickDeployError";
    this.stage = options?.stage;
    this.detail = options?.detail;
  }
}

export function errorMessage(error: unknown): string {
  if (error instanceof Error) {
    return error.message;
  }
  return String(error);
}

export function stageError(stage: string, error: unknown, detail?: string): QuickDeployError {
  if (error instanceof QuickDeployError && error.stage) {
    return error;
  }
  return new QuickDeployError(errorMessage(error), { cause: error, stage, detail });
}

export function errorTitle(error: unknown, fallback: string): string {
  return error instanceof QuickDeployError && error.stage ? `${error.stage}失败` : fallback;
}

export function errorDetail(error: unknown): string | undefined {
  const details: string[] = [];
  const seen = new Set<unknown>();
  let current: unknown = error;
  while (current instanceof Error && !seen.has(current)) {
    seen.add(current);
    if (current instanceof QuickDeployError && current.detail?.trim()) {
      details.push(current.detail.trim());
    }
    const cause = current.cause;
    if (!(cause instanceof Error)) {
      break;
    }
    if (cause.message.trim() && cause.message !== current.message) {
      details.push(`原因: ${cause.message.trim()}`);
    }
    current = cause;
  }
  return details.length > 0 ? [...new Set(details)].join("\n") : undefined;
}

export function errorSummary(error: unknown): string {
  const message = errorMessage(error);
  if (error instanceof QuickDeployError && error.stage) {
    return `${error.stage}失败：${message}`;
  }
  return message;
}
