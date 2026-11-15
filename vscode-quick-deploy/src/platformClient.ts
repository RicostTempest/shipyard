import { createReadStream } from "node:fs";
import axios, { AxiosError, AxiosInstance, AxiosProxyConfig } from "axios";
import FormData from "form-data";
import { QuickDeployError } from "./errors";
import {
  DeploymentLogEvent,
  DeploymentTaskStatus,
  PlatformDeployConfig,
  UploadedFile
} from "./types";

export interface PlatformClientOptions {
  baseUrl: string;
  timeoutMs: number;
  proxyUrl?: string;
}

export interface DeploymentHandlers {
  onStatus?: (status: DeploymentTaskStatus) => void;
  onLog?: (event: DeploymentLogEvent) => void;
  onConnectionIssue?: (message: string) => void;
}

interface JsonResult<T> {
  code: number;
  message: string;
  data: T;
}

function parseProxy(proxyUrl?: string): AxiosProxyConfig | false {
  if (!proxyUrl?.trim()) {
    return false;
  }
  let parsed: URL;
  try {
    parsed = new URL(proxyUrl);
  } catch (error) {
    throw new QuickDeployError(`代理地址无效: ${proxyUrl}`, { cause: error });
  }
  if (parsed.protocol !== "http:" && parsed.protocol !== "https:") {
    throw new QuickDeployError("代理地址只支持 HTTP 或 HTTPS 协议");
  }
  return {
    protocol: parsed.protocol.slice(0, -1),
    host: parsed.hostname,
    port: parsed.port ? Number(parsed.port) : (parsed.protocol === "https:" ? 443 : 80),
    auth: parsed.username ? {
      username: decodeURIComponent(parsed.username),
      password: decodeURIComponent(parsed.password)
    } : undefined
  };
}

function platformError(error: unknown, action: string): QuickDeployError {
  if (axios.isAxiosError(error)) {
    const axiosError = error as AxiosError<{ message?: string } | string>;
    const body = axiosError.response?.data;
    const serverMessage = typeof body === "string" ? body : body?.message;
    if (axiosError.code === "ERR_CANCELED") {
      return new QuickDeployError(`${action}已取消`, { cause: error });
    }
    if (axiosError.response) {
      return new QuickDeployError(
        `${action}失败（HTTP ${axiosError.response.status}）${serverMessage ? `: ${serverMessage}` : ""}`,
        { cause: error }
      );
    }
    return new QuickDeployError(`${action}失败: ${axiosError.message}`, { cause: error });
  }
  return new QuickDeployError(`${action}失败: ${error instanceof Error ? error.message : String(error)}`, { cause: error });
}

function parseSseBlock(block: string): { event: string; data: string } | undefined {
  let event = "message";
  const data: string[] = [];
  for (const line of block.split(/\r?\n/)) {
    if (line.startsWith(":")) {
      continue;
    }
    const separator = line.indexOf(":");
    const field = separator >= 0 ? line.slice(0, separator) : line;
    let value = separator >= 0 ? line.slice(separator + 1) : "";
    if (value.startsWith(" ")) {
      value = value.slice(1);
    }
    if (field === "event") {
      event = value;
    } else if (field === "data") {
      data.push(value);
    }
  }
  return data.length > 0 ? { event, data: data.join("\n") } : undefined;
}

function wait(delayMs: number, signal?: AbortSignal): Promise<void> {
  return new Promise((resolve, reject) => {
    const done = (): void => {
      signal?.removeEventListener("abort", abort);
      resolve();
    };
    const timeout = setTimeout(done, delayMs);
    const abort = (): void => {
      clearTimeout(timeout);
      reject(new QuickDeployError("等待部署结果已取消"));
    };
    signal?.addEventListener("abort", abort, { once: true });
    if (signal?.aborted) {
      abort();
    }
  });
}

export class PlatformClient {
  private readonly http: AxiosInstance;
  private apiPrefix?: "api" | "api/v2";

  public readonly baseUrl: string;

  public constructor(options: PlatformClientOptions) {
    let baseUrl: URL;
    try {
      baseUrl = new URL(options.baseUrl);
    } catch (error) {
      throw new QuickDeployError(`平台地址无效: ${options.baseUrl}`, { cause: error });
    }
    if (baseUrl.protocol !== "http:" && baseUrl.protocol !== "https:") {
      throw new QuickDeployError("平台地址只支持 HTTP 或 HTTPS 协议");
    }
    baseUrl.pathname = `${baseUrl.pathname.replace(/\/$/, "")}/`;
    this.baseUrl = baseUrl.toString().replace(/\/$/, "");
    this.http = axios.create({
      baseURL: baseUrl.toString(),
      timeout: options.timeoutMs,
      maxBodyLength: Number.POSITIVE_INFINITY,
      maxContentLength: Number.POSITIVE_INFINITY,
      proxy: parseProxy(options.proxyUrl)
    });
  }

  public async getDeployConfig(deployConfigCode: string, signal?: AbortSignal): Promise<PlatformDeployConfig> {
    try {
      const prefix = await this.getApiPrefix(signal);
      const response = await this.http.get<PlatformDeployConfig | JsonResult<PlatformDeployConfig>>(
        `${prefix}/frontend/configs/resolve/${encodeURIComponent(deployConfigCode)}`,
        { signal }
      );
      return this.readData(response.data, prefix);
    } catch (error) {
      throw platformError(error, "读取平台部署配置");
    }
  }

  public async testArtifactName(pattern: string, artifactName: string, signal?: AbortSignal): Promise<boolean> {
    try {
      const prefix = await this.getApiPrefix(signal);
      const modern = prefix === "api/v2";
      const request = { pattern, filename: artifactName };
      const response = await this.http.post<{ match: boolean } | JsonResult<{ match: boolean }>>(
        `${prefix}/test-pattern`,
        modern ? request : undefined,
        { params: modern ? undefined : request, signal }
      );
      return this.readData(response.data, prefix).match === true;
    } catch (error) {
      throw platformError(error, "校验制品文件名");
    }
  }

  public async uploadArtifact(
    zipPath: string,
    artifactName: string,
    deployConfigCode: string,
    signal?: AbortSignal,
    onProgress?: (uploaded: number, total?: number) => void
  ): Promise<UploadedFile> {
    const form = new FormData();
    form.append("file", createReadStream(zipPath), {
      filename: artifactName,
      contentType: "application/zip"
    });
    try {
      const prefix = await this.getApiPrefix(signal);
      const response = await this.http.post<UploadedFile | JsonResult<UploadedFile>>(`${prefix}/frontend/files`, form, {
        params: { deployConfigCode },
        headers: form.getHeaders(),
        signal,
        onUploadProgress: (event) => onProgress?.(event.loaded, event.total)
      });
      const uploaded = this.readData(response.data, prefix);
      if (!uploaded?.id) {
        throw new QuickDeployError("平台上传响应缺少文件 ID");
      }
      return uploaded;
    } catch (error) {
      if (error instanceof QuickDeployError) {
        throw error;
      }
      throw platformError(error, "上传制品");
    }
  }

  public async startDeployment(
    fileId: number,
    deployConfigCode: string,
    signal?: AbortSignal
  ): Promise<DeploymentTaskStatus> {
    try {
      const prefix = await this.getApiPrefix(signal);
      const modern = prefix === "api/v2";
      const request = { fileId, deployConfigCode };
      const response = await this.http.post<DeploymentTaskStatus | JsonResult<DeploymentTaskStatus>>(
        `${prefix}/frontend/deploy/async`,
        modern ? request : undefined,
        { params: modern ? undefined : request, signal }
      );
      const task = this.readData(response.data, prefix);
      if (!task?.taskId) {
        throw new QuickDeployError("平台部署响应缺少任务 ID");
      }
      return task;
    } catch (error) {
      if (error instanceof QuickDeployError) {
        throw error;
      }
      throw platformError(error, "创建部署任务");
    }
  }

  public async getDeploymentTask(taskId: string, signal?: AbortSignal): Promise<DeploymentTaskStatus> {
    try {
      const prefix = await this.getApiPrefix(signal);
      const response = await this.http.get<DeploymentTaskStatus | JsonResult<DeploymentTaskStatus>>(
        `${prefix}/deploy/tasks/${encodeURIComponent(taskId)}`,
        { signal }
      );
      return this.readData(response.data, prefix);
    } catch (error) {
      throw platformError(error, "查询部署任务");
    }
  }

  private async getApiPrefix(signal?: AbortSignal): Promise<"api" | "api/v2"> {
    if (this.apiPrefix) {
      return this.apiPrefix;
    }
    try {
      const response = await this.http.get<{ managementApiVersion?: number }>("api/capabilities", { signal });
      this.apiPrefix = (response.data.managementApiVersion ?? 1) >= 2 ? "api/v2" : "api";
    } catch (error) {
      if (!axios.isAxiosError(error) || error.response?.status !== 404) {
        throw error;
      }
      this.apiPrefix = "api";
    }
    return this.apiPrefix;
  }

  private readData<T>(body: T | JsonResult<T>, prefix: "api" | "api/v2"): T {
    if (prefix === "api") {
      return body as T;
    }
    const result = body as JsonResult<T>;
    if (!result || typeof result.code !== "number" || !("data" in result)) {
      throw new QuickDeployError("平台 v2 响应格式无效");
    }
    if (result.code !== 0) {
      throw new QuickDeployError(result.message || "平台请求失败");
    }
    return result.data;
  }

  private async subscribe(
    taskId: string,
    handlers: DeploymentHandlers,
    signal?: AbortSignal
  ): Promise<DeploymentTaskStatus | undefined> {
    let lastStatus: DeploymentTaskStatus | undefined;
    try {
      const response = await this.http.get<NodeJS.ReadableStream>(
        `api/deploy/progress/${encodeURIComponent(taskId)}`,
        {
          responseType: "stream",
          timeout: 0,
          signal,
          headers: { Accept: "text/event-stream" }
        }
      );
      const stream = response.data;
      let buffer = "";
      for await (const chunk of stream) {
        buffer += Buffer.isBuffer(chunk) ? chunk.toString("utf8") : String(chunk);
        let match = /\r?\n\r?\n/.exec(buffer);
        while (match?.index !== undefined) {
          const block = buffer.slice(0, match.index);
          buffer = buffer.slice(match.index + match[0].length);
          const event = parseSseBlock(block);
          if (event?.event === "progress") {
            lastStatus = JSON.parse(event.data) as DeploymentTaskStatus;
            handlers.onStatus?.(lastStatus);
          } else if (event?.event === "log") {
            handlers.onLog?.(JSON.parse(event.data) as DeploymentLogEvent);
          }
          match = /\r?\n\r?\n/.exec(buffer);
        }
      }
      return lastStatus;
    } catch (error) {
      if (signal?.aborted) {
        throw new QuickDeployError("等待部署结果已取消", { cause: error });
      }
      throw platformError(error, "订阅部署进度");
    }
  }

  public async followDeployment(
    taskId: string,
    timeoutMs: number,
    handlers: DeploymentHandlers,
    signal?: AbortSignal
  ): Promise<DeploymentTaskStatus> {
    const timeoutController = new AbortController();
    const timeout = setTimeout(() => timeoutController.abort(), timeoutMs);
    const combinedSignal = signal
      ? AbortSignal.any([signal, timeoutController.signal])
      : timeoutController.signal;
    try {
      let status: DeploymentTaskStatus | undefined;
      try {
        status = await this.subscribe(taskId, handlers, combinedSignal);
      } catch (error) {
        if (combinedSignal.aborted) {
          throw error;
        }
        handlers.onConnectionIssue?.(`${error instanceof Error ? error.message : String(error)}，改用任务查询接口`);
      }
      while (!status?.completed) {
        if (combinedSignal.aborted) {
          throw new QuickDeployError(timeoutController.signal.aborted ? "等待部署结果超时" : "等待部署结果已取消");
        }
        await wait(2000, combinedSignal);
        status = await this.getDeploymentTask(taskId, combinedSignal);
        handlers.onStatus?.(status);
      }
      return status;
    } catch (error) {
      if (timeoutController.signal.aborted && !signal?.aborted) {
        throw new QuickDeployError("等待部署结果超时", { cause: error });
      }
      throw error;
    } finally {
      clearTimeout(timeout);
    }
  }
}
