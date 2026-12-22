<!-- @author xiesong @date 2026-12-02 @description DBX 浏览器版代理入口与 Linux 安装引导 -->
<script setup lang="ts">
import { computed, onMounted, onBeforeUnmount, ref, watch } from "vue";
import { ArrowUpRight, FolderOpen, RefreshCw, Upload, Play, Square, RotateCw, Trash2 } from "@lucide/vue";
import { api, auth, errorText, json, refreshSession } from "../api";
import LogViewer from "../components/LogViewer.vue";
import { confirmAction, notify } from "../ui";
import StatusNotice from "../components/StatusNotice.vue";
import ServerPathPicker from "../components/ServerPathPicker.vue";
import ImageArchivePicker from "../components/ImageArchivePicker.vue";
import { dbxService, dbxBusy, dbxStatusError, dbxLabels, refreshDbxService, dbxEndpoint, shellQuote, type DbxServiceState } from "../dbxService";

type ProxyState = {
  managed: boolean;
  mode: "direct" | "nginx";
  accessPort: number;
  servicePort: number;
  routes: { slug: string; port: number; preservePrefix?: boolean }[];
};
type Image = { reference: string; platforms: string[] };
type ImportJob = { id: string; state: string; message: string; output?: string };
const imageEndpoint = "/docker-images";
const state = ref<ProxyState>();
const loading = ref(false);
const error = ref("");
const dbxRoute = computed(() => state.value?.routes.find(rule => rule.slug === "dbx"));
const accessUrl = computed(() => {
  const service = dbxService.value;
  if (dbxBusy.value || service?.status !== "running") return "";
  if (state.value?.mode === "nginx" && dbxRoute.value?.port === service.port && dbxRoute.value?.preservePrefix) return "/apps/dbx/";
  if (service.bindingHost === "0.0.0.0" || service.bindingHost === "::") return `http://${window.location.hostname}:${service.port}/apps/dbx/`;
  return "";
});
const status = computed(() => dbxBusy.value ? "transitioning" : dbxStatusError.value ? "unknown" : dbxService.value?.status || "unknown");
const label = computed(() => dbxLabels[status.value] || dbxLabels.unknown);
const canManagePackages = computed(() => auth.enabled && auth.username === "admin");
const images = ref<Image[]>([]);
const selectedImage = ref("");
const selectedArchive = ref<File>();
const loadingPackages = ref(false);
const uploading = ref(false);
const uploadProgress = ref<number>();
const packageError = ref("");
const job = ref<ImportJob>();
const installDir = ref("");
const installPort = ref(4224);
const password = ref("");
const scriptUrl = `${import.meta.env.BASE_URL}shipyard-dbx-install.sh`;
const picker = ref(false);
const imagePattern = /^(?:t8y2\/dbx|docker\.cnb\.cool\/dbxio\.com\/dbx|shipyard-dbx):/;
watch(() => dbxService.value, (next, previous) => {
  if (!next) return;
  if (!previous || next.installDir !== previous.installDir || next.port !== previous.port || next.installed !== previous.installed) {
    installDir.value = next.installDir;
    installPort.value = next.port;
    void refresh();
  }
}, { immediate: true });
const installSettingsValid = computed(() => installDir.value.startsWith("/") && Number.isInteger(installPort.value)
  && installPort.value >= 1 && installPort.value <= 65535 && installPort.value !== state.value?.accessPort && installPort.value !== state.value?.servicePort);
const busy = computed(() => uploading.value || dbxBusy.value || job.value?.state === "RUNNING");
async function refreshPackages() {
  if (!canManagePackages.value || !dbxService.value?.canManage || dbxService.value.installed) return;
  loadingPackages.value = true;
  packageError.value = "";
  try {
    images.value = (await api<Image[]>(imageEndpoint)).filter(image => imagePattern.test(image.reference));
    if (!images.value.some(image => image.reference === selectedImage.value)) selectedImage.value = images.value[0]?.reference || "";
  } catch (e) { packageError.value = errorText(e); }
  finally { loadingPackages.value = false; }
}
watch([() => dbxService.value?.canManage, () => dbxService.value?.installed], () => void refreshPackages(), { immediate: true });
async function sendArchive(file: File, retried = false): Promise<ImportJob> {
  uploadProgress.value = 0;
  const response = await new Promise<{ status: number; data: { code?: number; message?: string; data?: ImportJob } | null }>((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open("POST", "/api/v2" + dbxEndpoint + "/image-imports?filename=" + encodeURIComponent(file.name));
    xhr.responseType = "json";
    xhr.setRequestHeader("Content-Type", "application/octet-stream");
    if (auth.csrfToken) xhr.setRequestHeader("X-CSRF-Token", auth.csrfToken);
    xhr.upload.onprogress = event => {
      if (event.lengthComputable) uploadProgress.value = Math.floor(100 * event.loaded / event.total);
    };
    xhr.onload = () => resolve({ status: xhr.status, data: xhr.response });
    xhr.onerror = () => reject(new Error("镜像上传连接中断。请检查代理上传大小、连接超时和服务器可用空间，再重试。"));
    xhr.send(file);
  });
  if (!retried && response.status === 403 && response.data?.message === "会话校验失败，请刷新页面") {
    await refreshSession();
    if (auth.authenticated) return sendArchive(file, true);
  }
  if (response.status === 401) auth.authenticated = false;
  if (response.status === 413) throw new Error(response.data?.message || "镜像超过服务器或代理的上传大小限制");
  if (response.data?.code !== 0 || !response.data.data) {
    throw new Error(response.data?.message || `镜像上传失败（HTTP ${response.status}）`);
  }
  return response.data.data;
}
async function uploadPackages() {
  const archive = selectedArchive.value;
  if (!archive || busy.value) return;
  uploading.value = true;
  packageError.value = "";
  job.value = undefined;
  try {
    job.value = await sendArchive(archive);
    uploadProgress.value = undefined;
    let pollErrors = 0;
    while (job.value.state === "RUNNING") {
      await new Promise(resolve => setTimeout(resolve, 2000));
      try {
        const jobs = await api<ImportJob[]>(imageEndpoint + "/imports");
        const next = jobs.find(item => item.id === job.value?.id);
        if (!next) throw new Error("无法读取镜像导入任务");
        job.value = next;
        pollErrors = 0;
      } catch (e) {
        if (++pollErrors >= 5) throw e;
      }
    }
    if (job.value.state !== "SUCCESS") throw new Error(job.value.message || "镜像导入失败");
    selectedArchive.value = undefined;
    await refreshPackages();
  } catch (e) { packageError.value = errorText(e); job.value = undefined; }
  finally { uploading.value = false; uploadProgress.value = undefined; }
}
async function install() {
  if (busy.value || !selectedImage.value || !installSettingsValid.value) return;
  dbxBusy.value = true;
  packageError.value = "";
  try {
    dbxService.value = await api<DbxServiceState>(dbxEndpoint + "/install", {
      ...json("POST", { image: selectedImage.value, installDir: installDir.value, port: installPort.value, password: password.value }),
      signal: AbortSignal.timeout(180000),
    });
    password.value = "";
    await refresh();
  } catch (e) { packageError.value = errorText(e); }
  finally { dbxBusy.value = false; void refreshDbxService(); }
}
const manualCommand = ref("");
const changed = computed(() => installDir.value !== dbxService.value?.installDir || installPort.value !== dbxService.value?.port);
const canManage = computed(() => canManagePackages.value && dbxService.value?.canManage);
async function manage(action: "start" | "stop" | "restart" | "uninstall") {
  const service = dbxService.value;
  if (!service?.installed || busy.value || !canManagePackages.value) return;
  if ((action === "start" || action === "restart") && !installSettingsValid.value) return;
  if (action === "uninstall" && !(await confirmAction("卸载 DBX", "将停止并移除 DBX 容器，保留数据目录和登录密码。", "卸载", true, { warning: true }))) return;
  packageError.value = "";
  manualCommand.value = "";
  if (!service.canManage) {
    if (service.mode === "native") manualCommand.value = `sudo bash ./shipyard-dbx-install.sh --${action === "restart" && changed.value ? "configure" : action}` + (action === "restart" && changed.value ? ` --install-dir ${shellQuote(installDir.value)} --port ${installPort.value}` : "");
    return;
  }
  dbxBusy.value = true;
  try {
    const settings = action === "restart" || action === "start" ? { installDir: installDir.value, port: installPort.value } : undefined;
    dbxService.value = await api<DbxServiceState>(dbxEndpoint + "/" + action, { ...json("POST", settings), signal: AbortSignal.timeout(240000) });
    installDir.value = dbxService.value.installDir;
    installPort.value = dbxService.value.port;
    notify({ start: "DBX 已启动", stop: "DBX 已停止", restart: "DBX 已重启", uninstall: "DBX 已卸载" }[action]);
    await refresh();
  } catch (e) { packageError.value = errorText(e); }
  finally { dbxBusy.value = false; void refreshDbxService(); }
}
async function refresh() {
  if (!auth.enabled) return;
  loading.value = true;
  error.value = "";
  try { state.value = await api<ProxyState>("/service-proxy"); }
  catch (e) { state.value = undefined; error.value = errorText(e); }
  finally { loading.value = false; }
}
let timer: ReturnType<typeof setInterval>;
onMounted(() => {
  void refresh();
  if (auth.enabled) void refreshDbxService();
  timer = setInterval(() => { if (auth.enabled && !document.hidden) void refreshDbxService(); }, 5000);
});
onBeforeUnmount(() => clearInterval(timer));
</script>

<template>
  <div class="dbx-page">
    <section class="panel dbx-section" aria-labelledby="dbx-title">
      <div class="section-head dbx-header">
        <div>
          <h2 id="dbx-title">DBX 工作台</h2>
          <p class="help">{{ dbxService?.installed ? '管理 DBX 服务及持久化数据。' : '离线导入镜像并安装 DBX 容器。' }}</p>
        </div>
        <div class="dbx-actions">
          <button type="button" class="button" :disabled="loading || busy" @click="refresh(); refreshDbxService(); refreshPackages()"><RefreshCw :size="15" />刷新</button>
          <a v-if="accessUrl" class="button primary" :href="accessUrl" target="_blank" rel="noopener noreferrer"><ArrowUpRight :size="16" />打开 DBX</a>
          <button v-else type="button" class="button primary" disabled><ArrowUpRight :size="16" />打开 DBX</button>
        </div>
      </div>
      <StatusNotice v-if="dbxStatusError || packageError || error" variant="error" :message="dbxStatusError || packageError || error" />
      <StatusNotice v-if="!auth.enabled" message="启用 Shipyard 登录认证后可以管理 DBX。" />
      <StatusNotice v-else-if="!dbxService && !dbxStatusError" variant="pending" message="正在读取 DBX 状态…" />
      <template v-if="dbxService?.installed">
        <div class="dbx-facts">
          <div><span>运行状态</span><strong class="dbx-state"><span class="dbx-dot" :class="'dbx-' + status"></span>{{ label }}</strong></div>
          <div><span>容器名称</span><strong>{{ dbxService.containerName || (dbxService.mode === 'native' ? 'shipyard-dbx.service' : 'shipyard-dbx') }}</strong></div>
          <div><span>镜像</span><strong>{{ dbxService.image || 'Linux 服务版' }}</strong></div>
          <div><span>当前端口</span><strong>{{ dbxService.port || '—' }}</strong></div>
          <div v-if="dbxService.containerId"><span>容器 ID</span><code :title="dbxService.containerId">{{ dbxService.containerId.slice(0, 12) }}</code></div>
          <div v-if="dbxService.dockerStatus"><span>Docker 状态</span><strong>{{ dbxService.dockerStatus }}{{ dbxService.dockerStatus === 'exited' ? ` (${dbxService.exitCode ?? 0})` : '' }}</strong></div>
        </div>
        <StatusNotice v-if="dbxService.mode === 'docker' && !dbxService.canManage" variant="warning" message="检测到同名容器，当前容器由外部创建。" />
        <StatusNotice v-else-if="dbxService.status === 'running' && !accessUrl && dbxService.mode === 'docker'" message="点击重启以应用当前平台的访问方式。" />
        <template v-if="canManagePackages && (canManage || dbxService.mode === 'native')">
          <div class="dbx-config">
            <h3>服务配置</h3>
            <div class="dbx-package-fields">
              <div class="dbx-field">
                <label for="dbx-manage-dir">{{ dbxService.mode === 'native' ? '安装位置' : '数据目录' }}</label>
                <div class="dbx-actions dbx-path"><input id="dbx-manage-dir" v-model="installDir" :disabled="busy" /><button class="button" :disabled="busy" @click="picker = true"><FolderOpen :size="15" />选择</button></div>
              </div>
              <div class="dbx-field">
                <label for="dbx-manage-port">监听端口</label>
                <input id="dbx-manage-port" v-model.number="installPort" type="number" min="1" max="65535" :disabled="busy" />
              </div>
            </div>
            <p v-if="changed" class="help">修改后的配置将在启动或重启时生效。</p>
            <div class="dbx-actions dbx-manage-actions">
              <button v-if="dbxService.mode === 'docker' && ['stopped', 'failed'].includes(dbxService.status)" class="button primary" :disabled="busy || !installSettingsValid" @click="manage('start')"><Play :size="15" />启动</button>
              <button v-if="dbxService.mode === 'docker' && !['stopped', 'failed'].includes(dbxService.status)" class="button" :disabled="busy" @click="manage('stop')"><Square :size="15" />停止</button>
              <button class="button" :class="{ primary: changed }" :disabled="busy || !installSettingsValid" @click="manage('restart')"><RotateCw :size="15" />{{ changed ? '保存并重启' : '重启' }}</button>
              <button class="button danger-outline dbx-uninstall" :disabled="busy" @click="manage('uninstall')"><Trash2 :size="15" />卸载</button>
            </div>
            <div v-if="manualCommand" class="form-stack"><a :href="scriptUrl" download="shipyard-dbx-install.sh" class="button">下载安装脚本</a><code class="dbx-command">{{ manualCommand }}</code></div>
          </div>
        </template>
      </template>
      <StatusNotice v-else-if="dbxService && !dbxService.canManage" variant="warning" message="Docker 不可用，请检查 Docker 服务和平台运行用户的访问权限。" />
      <template v-else-if="dbxService?.canManage && canManagePackages">
        <p class="help">无需解锁维护能力。请单独导出一个 DBX 镜像，标签仅支持 t8y2/dbx、docker.cnb.cool/dbxio.com/dbx 或 shipyard-dbx 仓库。</p>
        <ImageArchivePicker v-model="selectedArchive" archive-label="DBX Docker 镜像" :disabled="busy" />
        <div class="dbx-actions">
          <button type="button" class="button" :disabled="!selectedArchive || busy" @click="uploadPackages"><Upload :size="16" />{{ uploading ? (uploadProgress === undefined ? '正在导入镜像…' : `正在上传 ${uploadProgress}%`) : '上传并导入镜像' }}</button>
        </div>
        <StatusNotice v-if="job?.state === 'RUNNING'" variant="pending" :message="job.message" />
        <StatusNotice v-else-if="job?.state === 'SUCCESS'" variant="success" message="镜像导入完成" />
        <label>本地 DBX 镜像<select v-model="selectedImage" :disabled="busy || loadingPackages"><option value="">请选择已导入的 DBX 镜像</option><option v-for="image in images" :key="image.reference" :value="image.reference">{{ image.reference }}{{ image.platforms?.length ? ` (${image.platforms.join(', ')})` : '' }}</option></select></label>
        <div class="dbx-package-fields">
          <div class="dbx-field">
            <label for="dbx-install-dir">数据目录</label>
            <div class="dbx-actions dbx-path">
              <input id="dbx-install-dir" v-model="installDir" placeholder="/路径/dbx" :disabled="busy" />
              <button type="button" class="button" :disabled="busy" @click="picker = true"><FolderOpen :size="15" />选择</button>
            </div>
          </div>
          <div class="dbx-field">
            <label for="dbx-install-port">监听端口</label>
            <input id="dbx-install-port" v-model.number="installPort" type="number" min="1" max="65535" :disabled="busy" />
          </div>
        </div>
        <label>DBX 登录密码<input v-model="password" type="password" autocomplete="new-password" placeholder="首次安装设置 8–128 位密码" :disabled="busy" /></label>
        <p class="help">已有数据目录将使用原登录密码。数据与备份持久化至所选目录。</p>
        <div class="dbx-actions"><button type="button" class="button primary" :disabled="busy || !selectedImage || !installSettingsValid" @click="install"><Play :size="16" />{{ dbxBusy ? '正在启动 DBX…' : '安装并启动容器' }}</button></div>
      </template>
    </section>
    <section v-if="canManagePackages && dbxService?.installed && dbxService.mode === 'docker'" class="panel dbx-section" aria-labelledby="dbx-logs-title">
      <div class="section-head"><h2 id="dbx-logs-title">容器日志</h2></div>
      <LogViewer inline title="DBX" :endpoint="dbxEndpoint + '/logs'" />
    </section>
    <ServerPathPicker v-if="picker" title="选择 DBX 数据目录" :initial-path="installDir" @close="picker = false" @select="installDir = $event; picker = false" />
  </div>
</template>

<style scoped>
.dbx-page, .dbx-section { display: grid; gap: 16px; }
.dbx-section .help { margin: 4px 0 0; }
.dbx-path input { flex: 1; min-width: 0; }
.dbx-actions { display: flex; flex-wrap: wrap; gap: 8px; }
.dbx-actions.dbx-path { flex-wrap: nowrap; }
.dbx-command { display: block; width: fit-content; max-width: 100%; padding: 8px 12px; border: 1px solid var(--border); border-radius: 6px; overflow-wrap: anywhere; }
.dbx-package-fields { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px 20px; }
.dbx-facts { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 20px 28px; padding: 18px 0; border-top: 1px solid var(--border); border-bottom: 1px solid var(--border); }
.dbx-facts > div { display: grid; gap: 7px; min-width: 0; }
.dbx-facts > div > span { color: var(--muted); font-size: .82rem; }
.dbx-facts strong, .dbx-facts code { overflow-wrap: anywhere; font-size: .9rem; }
.dbx-state { display: inline-flex; align-items: center; gap: 7px; }
.dbx-dot { width: 9px; height: 9px; border-radius: 50%; background: #94a3b8; flex: none; }
.dbx-dot.dbx-running { background: var(--success); }
.dbx-dot.dbx-failed, .dbx-dot.dbx-unavailable { background: var(--danger); }
.dbx-dot.dbx-transitioning { background: #c78a23; }
.dbx-config { display: grid; gap: 14px; }
.dbx-config h3 { margin: 0; font-size: 1rem; }
.dbx-uninstall { margin-left: auto; }
.dbx-header { align-items: flex-start; }
.dbx-section :deep(.inline-log-viewer .live-log-output) { height: 340px; min-height: 240px; max-height: 52vh; }
.dbx-package-fields code { font-size: .8125rem; overflow-wrap: anywhere; }
.dbx-field { display: grid; align-content: start; gap: 8px; min-width: 0; font-size: 12px; }
.dbx-package-fields input { min-width: 0; width: 100%; height: 36px; }
.dbx-path .button { height: 36px; }
@media (max-width: 560px) {
  .dbx-section .section-head { flex-wrap: wrap; }
  .dbx-package-fields { grid-template-columns: minmax(0, 1fr); }
  .dbx-facts { grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px; }
}
</style>
