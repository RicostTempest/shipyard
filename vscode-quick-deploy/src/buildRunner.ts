import { ChildProcess, spawn } from "node:child_process";
import { QuickDeployError } from "./errors";

export interface BuildRunOptions {
  command: string;
  cwd: string;
  signal?: AbortSignal;
  onOutput?: (line: string, stream: "stdout" | "stderr") => void;
}

function forwardLines(
  chunk: Buffer,
  stream: "stdout" | "stderr",
  buffers: Record<"stdout" | "stderr", string>,
  callback?: BuildRunOptions["onOutput"]
): void {
  const text = buffers[stream] + chunk.toString("utf8");
  const lines = text.split(/\r?\n/);
  buffers[stream] = lines.pop() ?? "";
  for (const line of lines) {
    callback?.(line, stream);
  }
}

function terminateProcess(child: ChildProcess): void {
  if (!child.pid || child.exitCode !== null) {
    return;
  }
  if (process.platform === "win32") {
    const killer = spawn("taskkill", ["/pid", String(child.pid), "/T", "/F"], {
      windowsHide: true,
      stdio: "ignore"
    });
    killer.unref();
    return;
  }
  try {
    process.kill(-child.pid, "SIGTERM");
  } catch {
    child.kill("SIGTERM");
  }
}

export async function runBuild(options: BuildRunOptions): Promise<void> {
  if (options.signal?.aborted) {
    throw new QuickDeployError("构建已取消");
  }
  await new Promise<void>((resolve, reject) => {
    const child = spawn(options.command, {
      cwd: options.cwd,
      shell: true,
      windowsHide: true,
      detached: process.platform !== "win32",
      env: process.env
    });
    const buffers = { stdout: "", stderr: "" };
    let cancelled = false;
    const abort = (): void => {
      cancelled = true;
      terminateProcess(child);
    };
    options.signal?.addEventListener("abort", abort, { once: true });
    child.stdout?.on("data", (chunk: Buffer) => forwardLines(chunk, "stdout", buffers, options.onOutput));
    child.stderr?.on("data", (chunk: Buffer) => forwardLines(chunk, "stderr", buffers, options.onOutput));
    child.on("error", (error) => {
      options.signal?.removeEventListener("abort", abort);
      reject(new QuickDeployError(`无法启动构建命令: ${error.message}`, { cause: error }));
    });
    child.on("close", (code, signal) => {
      options.signal?.removeEventListener("abort", abort);
      for (const stream of ["stdout", "stderr"] as const) {
        if (buffers[stream]) {
          options.onOutput?.(buffers[stream], stream);
        }
      }
      if (cancelled) {
        reject(new QuickDeployError("构建已取消"));
      } else if (code === 0) {
        resolve();
      } else {
        reject(new QuickDeployError(`构建命令执行失败（退出码 ${code ?? "未知"}${signal ? `，信号 ${signal}` : ""}）`));
      }
    });
  });
}
