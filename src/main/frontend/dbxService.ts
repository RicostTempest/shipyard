import { ref } from "vue";
import { api, errorText } from "./api";

export type DbxServiceState = {
  installed: boolean;
  status: string;
  installDir: string;
  port: number;
  canManage: boolean;
  mode?: 'docker' | 'native';
  image?: string;
  containerName?: string;
  containerId?: string;
  dockerStatus?: string;
  bindingHost?: string;
  startedAt?: string;
  exitCode?: number;
};
export const dbxService = ref<DbxServiceState>();
export const dbxStatusError = ref("");
export const dbxBusy = ref(false);
let loading = false;
export const dbxEndpoint = "/dbx-installation/service";
export const dbxLabels: Record<string, string> = {
  running: "运行中", stopped: "已停止", failed: "运行异常", unavailable: "服务未就绪",
  transitioning: "状态切换中", unknown: "状态未知", uninstalled: "未安装",
};
export async function refreshDbxService() {
  if (loading || dbxBusy.value) return;
  loading = true;
  const previous = dbxService.value;
  try {
    const state = await api<DbxServiceState>(dbxEndpoint);
    if (!dbxBusy.value && dbxService.value === previous) {
      dbxService.value = state;
      dbxStatusError.value = "";
    }
  } catch (error) {
    if (!dbxBusy.value && dbxService.value === previous) dbxStatusError.value = errorText(error);
  } finally {
    loading = false;
  }
}
export const shellQuote = (value: string) => "'" + value.replace(/'/g, "'\\''") + "'";
