const ANSI_CONTROL_SEQUENCE = /\u001b\[[0-?]*[ -/]*[@-~]/g;

export function normalizeLogMessage(message: string): string {
  return message.replace(ANSI_CONTROL_SEQUENCE, "");
}
