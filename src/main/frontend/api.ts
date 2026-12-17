import { reactive } from "vue";
// Legacy call sites retain a scope argument, but all browser requests use one session.
export const credentials = reactive({ system: "", files: "", runtime: "" });
export const auth = reactive({
  ready: false,
  enabled: true,
  authenticated: false,
  username: "",
  csrfToken: "",
  mustChangePassword: false,
  centerRole: "RELEASE_EXECUTION",
  fullCapabilities: false,
});
export async function refreshSession() {
  Object.assign(auth, await api("/auth/session"), { ready: true });
}
export async function logout() {
  await api("/auth/logout", json("POST"));
  Object.assign(auth, {
    authenticated: false,
    username: "",
    csrfToken: "",
    mustChangePassword: false,
    fullCapabilities: false,
  });
}
export class ApiError extends Error {
  constructor(
    message: string,
    public status: number,
  ) {
    super(message);
  }
}
export async function api<T>(
  path: string,
  options: RequestInit = {},
  scope?: keyof typeof credentials,
  retried = false,
): Promise<T> {
  const headers = new Headers(options.headers);
  if (options.body && !(options.body instanceof FormData))
    headers.set("Content-Type", "application/json");
  if (auth.csrfToken) headers.set("X-CSRF-Token", auth.csrfToken);
  const response = await fetch("/api/v2" + path, {
    ...options,
    headers,
    signal: options.signal ?? AbortSignal.timeout(15000),
    credentials: "same-origin",
  });
  const result = await response.json().catch(() => null);
  // 服务重启后 HttpOnly 凭证会恢复新会话；只重试被 CSRF 过滤器提前拒绝的请求，避免重复业务操作。
  if (
    response.status === 403 &&
    result?.message === "会话校验失败，请刷新页面" &&
    !retried &&
    path !== "/auth/session"
  ) {
    await refreshSession();
    if (auth.authenticated) return api<T>(path, options, scope, true);
  }
  if (response.status === 401) auth.authenticated = false;
  if (response.status === 403 && result?.message === "当前为发布执行中心，请在环境准备中解锁此功能") {
    auth.fullCapabilities = false;
  }
  if (!response.ok || !result || result.code !== 0)
    throw new ApiError(
      result?.message ?? `请求失败（${response.status}），请重试`,
      response.status,
    );
  return result.data as T;
}
export const json = (method: string, data?: unknown): RequestInit => ({
  method,
  ...(data === undefined ? {} : { body: JSON.stringify(data) }),
});
export async function download(path: string) {
  const response = await fetch(
    "/api/v2/file-manager/download?path=" + encodeURIComponent(path),
    {
      credentials: "same-origin",
      signal: AbortSignal.timeout(120000),
    },
  );
  if (!response.ok) {
    const error = await response.json().catch(() => null);
    throw new ApiError(error?.message ?? "下载失败", response.status);
  }
  const url = URL.createObjectURL(await response.blob());
  const anchor = document.createElement("a");
  anchor.href = url;
  anchor.download =
    path.split(String.fromCharCode(92)).join("/").split("/").pop() ||
    "download";
  anchor.click();
  setTimeout(() => URL.revokeObjectURL(url), 10000);
}
export function bytes(value: number | null | undefined) {
  if (value == null || !Number.isFinite(value)) return "—";
  const units = ["B", "KB", "MB", "GB", "TB"];
  let index = 0;
  let size = Math.abs(value);
  while (size >= 1024 && index < 4) {
    size /= 1024;
    index++;
  }
  return `${size.toFixed(index > 1 ? 2 : index ? 1 : 0)} ${units[index]}`;
}
export const percent = (value: number | null | undefined) =>
  value == null || !Number.isFinite(value) ? "—" : value.toFixed(1) + "%";
export const errorText = (error: unknown) =>
  error instanceof Error ? error.message : "操作失败，请重试";
