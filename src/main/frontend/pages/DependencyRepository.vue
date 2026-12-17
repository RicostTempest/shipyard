<!-- @author xiesong @date 2026-11-19 @description 发布模块的 Python 依赖仓库设置、资源管理与离线检测 -->
<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { Package, Upload, Search, RefreshCw, Save, Download, Trash2, Play, ChevronDown } from "@lucide/vue";
import { api, bytes, errorText, json } from "../api";
import { confirmAction, notify } from "../ui";
import { trackUnsavedChanges, useFormDraft } from "../unsavedChanges";
import StatusNotice from "../components/StatusNotice.vue";
import type { Config } from "../types";

type Settings = { directory: string; autoPull: boolean; configured: boolean; available: boolean; writable: boolean; packageCount: number; packageBytes: number; cacheBytes: number; freeBytes: number; activeTasks: number; problem?: string };
type Resource = { id: string; fileName: string; name: string; version: string; type: string; tags: string; size: number; sha256: string; origin: string; uploadedAt: string };
type Migration = { id: string; image: string; state: string; message: string; result?: { imported: number; duplicate: number; failed: number; unreferenced: number; errors: { entry: string; reason: string }[] } };
type Release = { id: string; version: string; fileName: string };
type WheelCoverage = { name: string; version: string; status: "WHEEL" | "CACHE" | "SOURCE" | "MISSING" };
type Check = { id: string; configId: string; releaseId: string; image: string; state: string; message: string; updatedAt: string; log?: string; result?: { checked?: number; coverage?: WheelCoverage[]; runtime?: { python: string; machine: string; system: string }; missing: { name: string; version: string; reason: string }[] } };
const endpoint = "/dependency-repository";
const settings = ref<Settings>();
const form = ref({ directory: "", autoPull: false });
const saved = ref("");
const settingsOpen = ref(false);
const settingsBusy = ref(false);
type Relocation = { id: string; state: "RUNNING" | "SUCCESS" | "FAILED"; target: string; message: string };
const relocation = ref<Relocation>();
const relocationTarget = ref("");
const relocationOpen = ref(false);
const relocationSubmitting = ref(false);
const relocationError = ref("");
const relocating = computed(() => relocationSubmitting.value || relocation.value?.state === "RUNNING");
async function refreshRelocation() {
  try {
    const result = await api<Partial<Relocation>>(endpoint + "/relocation", { signal: lifecycle.signal });
    if (!result?.id || disposed) return;
    const previous = relocation.value;
    relocation.value = result as Relocation;
    if (previous?.state === "RUNNING") relocationError.value = "";
    if (result.state === "SUCCESS" && previous?.state === "RUNNING") {
      relocationTarget.value = "";
      await load();
    }
  } catch (e) {
    if (!disposed && relocation.value?.state === "RUNNING") relocationError.value = errorText(e);
  }
}
async function relocate() {
  const target = relocationTarget.value.trim();
  if (!target || relocating.value) return;
  relocationSubmitting.value = true;
  relocationError.value = "";
  try {
    if (!(await confirmAction("迁移依赖仓库", `将包资源、索引和 uv 缓存复制到 ${target}，复制完成后切换仓库。原目录保留。`, "开始迁移", true, { warning: true }))) return;
    relocation.value = await api<Relocation>(endpoint + "/relocation", json("POST", { target }));
  } catch (e) { relocationError.value = errorText(e); }
  finally { relocationSubmitting.value = false; }
}
const loading = ref(true);
const failure = ref("");
const resources = ref<Resource[]>([]);
const search = ref("");
const kind = ref("");
const tab = ref<"resources" | "checks">("resources");
const picker = ref<HTMLInputElement>();
const uploading = ref(false);
const uploadMessage = ref("");
const uploadErrors = ref<string[]>([]);
const deleting = ref("");
const projects = ref<Config[]>([]);
const configId = ref("");
const releaseId = ref("");
const image = ref("");
const releases = ref<Release[]>([]);
const projectError = ref("");
const projectLoading = ref(false);
const projectPython = ref(false);
const checks = ref<Check[]>([]);
const migrations = ref<Migration[]>([]);
const migrationOpen = ref(false);
const migrationImage = ref("pywork/python-runtime:3.11.14-uv0.13.7-bookworm-20261110");
const migrating = ref(false);
const migrationFailure = ref("");
const migrationActive = computed(() => migrations.value.some(job => job.state === "RUNNING"));
const submitting = ref(false);
const checkFailure = ref("");
const dirty = computed(() => JSON.stringify(form.value) !== saved.value);
const checkDraft = useFormDraft(() => [configId.value, releaseId.value, image.value]);
const migrationDraft = useFormDraft(() => migrationImage.value);
trackUnsavedChanges(() =>
  (!!saved.value && dirty.value) || migrationDraft.dirty.value || checkDraft.dirty.value,
);
const active = computed(() => checks.value.some(job => job.state === "RUNNING"));
const filtered = computed(() => resources.value.filter(item => (!kind.value || item.type === kind.value) && [item.name, item.version, item.fileName, item.tags].join(" ").toLowerCase().includes(search.value.toLowerCase())));
const ready = computed(() => !!settings.value?.available && settings.value.writable && !dirty.value && !settingsBusy.value && !relocating.value);
const lifecycle = new AbortController();
let disposed = false;
let timer: ReturnType<typeof setInterval> | undefined;
let selecting = 0;
function acceptSettings(value: Settings) {
  settings.value = value;
  form.value = { directory: value.directory, autoPull: value.autoPull };
  saved.value = JSON.stringify(form.value);
}
async function load() {
  loading.value = true;
  failure.value = "";
  try {
    const value = await api<Settings>(endpoint + "/settings", { signal: lifecycle.signal });
    if (disposed) return;
    if (!settings.value || !dirty.value) acceptSettings(value); else settings.value = value;
    if (!value.configured) settingsOpen.value = true;
    resources.value = value.available ? await api<Resource[]>(endpoint + "/packages", { signal: lifecycle.signal }) : [];
  } catch (e) { if (!disposed) failure.value = errorText(e); }
  finally { if (!disposed) loading.value = false; }
}
async function save() {
  settingsBusy.value = true;
  try {
    acceptSettings(await api<Settings>(endpoint + "/settings", json("PUT", form.value)));
    failure.value = ""; notify("依赖仓库设置已保存，对后续 Python 任务生效"); await load();
  } catch (e) { failure.value = errorText(e); }
  finally { settingsBusy.value = false; }
}
async function upload(event: Event) {
  const input = event.target as HTMLInputElement;
  const files = Array.from(input.files || []); input.value = "";
  if (!files.length) return;
  uploading.value = true; uploadErrors.value = [];
  try {
    for (let i = 0; i < files.length; i++) {
      if (disposed) break;
      const file = files[i]!; uploadMessage.value = '正在校验并上传 ' + (i + 1) + '/' + files.length + '：' + file.name;
      try {
        if (!/\.(whl|tar\.gz|zip)$/i.test(file.name)) throw new Error("仅支持 .whl、.tar.gz 或 .zip");
        if (file.size > 500 * 1024 * 1024 || !file.size) throw new Error("文件须为1至500 MiB");
        const body = new FormData(); body.append("file", file);
        await api(endpoint + "/packages", { method: "POST", body, signal: lifecycle.signal });
      } catch (e) { if (!disposed) uploadErrors.value.push(file.name + "：" + errorText(e)); }
    }
    if (!disposed) { notify(uploadErrors.value.length ? "部分依赖资源上传失败，请查看详情" : "依赖资源已入库", !!uploadErrors.value.length); await load(); }
  } finally { if (!disposed) { uploading.value = false; uploadMessage.value = ""; } }
}
async function remove(item: Resource) {
  if (!(await confirmAction("删除依赖资源", "确认删除 " + item.fileName + "？后续离线打包和发布可能需要重新上传该资源，已部署环境不受影响。", "删除", true))) return;
  deleting.value = item.id;
  try { await api(endpoint + "/packages/" + item.id, json("DELETE")); await load(); notify("依赖资源已删除"); }
  catch (e) { notify(errorText(e), true); }
  finally { deleting.value = ""; }
}
async function refreshChecks() {
  try { checks.value = await api<Check[]>(endpoint + "/checks", { signal: lifecycle.signal }); checkFailure.value = ""; }
  catch (e) { if (!disposed) checkFailure.value = errorText(e); }
}
async function refreshMigrations() {
  try {
    const previous = migrations.value;
    const next = await api<Migration[]>(endpoint + "/migrations", { signal: lifecycle.signal }) || [];
    if (disposed) return;
    migrations.value = next; migrationFailure.value = "";
    if (next.some(job => job.state !== "RUNNING" && previous.some(old => old.id === job.id && old.state === "RUNNING"))) await load();
  } catch (e) { if (!disposed) migrationFailure.value = errorText(e); }
}
async function startMigration() {
  migrating.value = true; migrationFailure.value = "";
  try {
    const accepted = await api<Migration>(endpoint + "/migrations", json("POST", { image: migrationImage.value }));
    if (disposed) return;
    migrations.value = [accepted, ...migrations.value]; migrationOpen.value = false;
    migrationDraft.reset();
    notify("旧缓存迁移已在后台开始，完成后自动更新包资源列表");
  } catch (e) { if (!disposed) migrationFailure.value = errorText(e); }
  finally { if (!disposed) migrating.value = false; }
}
watch(configId, async value => {
  const sequence = ++selecting;
  releaseId.value = ""; releases.value = []; image.value = ""; projectError.value = ""; projectPython.value = false;
  if (!value) { projectLoading.value = false; return; }
  projectLoading.value = true;
  try {
    const profile = await api<{ runtime: string; parameters: { name: string; value?: string; defaultValue?: string }[] }>("/configs/" + value + "/parameters", { signal: lifecycle.signal });
    if (disposed || sequence !== selecting) return;
    if (profile.runtime !== "PYTHON") { projectError.value = "该服务未配置 Python 运行环境，请选择 Python 服务。"; return; }
    const parameter = (profile.parameters || []).find(p => p.name === "PYTHON_IMAGE");
    image.value = parameter?.value || parameter?.defaultValue || "pywork/python-runtime:3.11.14-uv0.13.7-bookworm-20261110";
    const items = await api<Release[]>("/configs/" + value + "/releases", { signal: lifecycle.signal });
    if (disposed || sequence !== selecting) return;
    projectPython.value = true; releases.value = items;
  } catch (e) { if (!disposed && sequence === selecting) projectError.value = errorText(e); }
  finally { if (!disposed && sequence === selecting) projectLoading.value = false; }
});
async function startCheck() {
  submitting.value = true;
  try {
    const accepted = await api<Check>(endpoint + "/checks", json("POST", { configId: configId.value, releaseId: releaseId.value, image: image.value }));
    checkDraft.reset();
    checks.value = [accepted, ...checks.value]; checkFailure.value = ""; notify("依赖检测已在后台开始，离开页面仍会继续");
  } catch (e) { checkFailure.value = errorText(e); }
  finally { submitting.value = false; }
}
function moveTab(event: KeyboardEvent, value: "resources" | "checks") {
  tab.value = value;
  const list = (event.currentTarget as HTMLElement).parentElement;
  requestAnimationFrame(() => list?.querySelector<HTMLButtonElement>('[aria-selected="true"]')?.focus());
}
const coverageLabel: Record<WheelCoverage["status"], string> = {
  WHEEL: "已入库，可下载", CACHE: "仅在缓存，待入库", SOURCE: "仅有源码，待构建", MISSING: "缺失或不兼容",
};
const stateLabel = (state: string) => ({ RUNNING: "检测中", SUCCESS: "依赖齐全", MISSING: "缺少依赖", FAILED: "检测失败" }[state] || state);
const projectName = (id: string) => projects.value.find(p => String(p.id) === id)?.name || "服务 " + id;
onMounted(async () => {
  await Promise.all([load(), refreshChecks(), refreshMigrations(), refreshRelocation(), api<Config[]>("/configs", { signal: lifecycle.signal }).then(value => { projects.value = value; }).catch(e => { if (!disposed) projectError.value = errorText(e); })]);
  if (!disposed) timer = setInterval(() => { void refreshChecks(); void refreshMigrations(); void refreshRelocation(); }, 3000);
});
onBeforeUnmount(() => { disposed = true; lifecycle.abort(); clearInterval(timer); });
</script>

<template>
  <div class="dependency-repository">
    <StatusNotice v-if="failure" variant="error" :message="failure"><template #actions><button class="text-button" @click="load">重新加载</button></template></StatusNotice>
    <section class="panel repository-overview">
      <div class="panel-heading"><div><h2>Python 依赖仓库</h2><p class="help">集中管理包版本与共享缓存，为完整打包、增量打包和离线发布提供依赖。</p></div><button class="button secondary" :disabled="loading || uploading" @click="load"><RefreshCw :size="15" />刷新</button></div>
      <div v-if="loading && !settings" role="status" class="empty-state">正在读取依赖仓库…</div>
      <template v-else-if="settings">
        <div class="repository-summary">
          <div><span>包资源</span><strong>{{ settings.packageCount }} <small>个 · {{ bytes(settings.packageBytes) }}</small></strong></div>
          <div><span>uv 缓存</span><strong>{{ bytes(settings.cacheBytes) }}</strong></div>
          <div><span>目录可用空间</span><strong>{{ settings.available ? bytes(settings.freeBytes) : '待配置' }}</strong></div>
          <div><span>依赖获取策略</span><strong>{{ settings.autoPull ? '允许自动拉取' : '仅本地资源' }}</strong></div>
        </div>
        <StatusNotice v-if="settings.problem" variant="warning" :message="settings.problem" />
        <button class="repository-settings-toggle" :aria-expanded="settingsOpen" aria-controls="repository-settings" @click="settingsOpen = !settingsOpen"><ChevronDown :size="16" :class="{ rotated: settingsOpen }"/><span>{{ settings.configured ? settings.directory : '首次使用，请配置服务器上的依赖存储目录' }}</span><span class="help">仓库设置</span></button>
        <form v-if="settingsOpen" id="repository-settings" class="form-stack repository-settings" @submit.prevent="save">
          <label>宿主机存储目录<input v-model="form.directory" required placeholder="例如 /srv/shipyard/dependencies" :disabled="settingsBusy || uploading || active || migrationActive || relocating" /></label>
          <p class="help">填写服务器上已有的绝对目录。系统在其中管理包资源、索引和 uv 缓存；切换目录保留原目录内容。</p>
          <label class="repository-checkbox"><input v-model="form.autoPull" type="checkbox" :disabled="settingsBusy || active || migrationActive || relocating" /><span>允许容器自动拉取缺失依赖</span></label>
          <p class="help">为 Python 打包和发布设置默认联网策略。项目单独设置 PYTHON_ONLINE 时，发布收集按项目设置执行。检测始终断网。</p>
          <div class="repository-save"><button class="button primary" :disabled="settingsBusy || uploading || active || migrationActive || relocating || !dirty"><Save :size="15"/>{{ settingsBusy ? '保存中…' : '保存设置' }}</button><span v-if="dirty" class="help">有未保存的设置</span><span v-if="active" class="help">检测完成后可修改仓库设置</span></div>
        </form>
        <div v-if="settings.configured" class="repository-relocation">
          <button type="button" class="button" aria-controls="repository-relocate" :aria-expanded="relocationOpen" @click="relocationOpen = !relocationOpen">迁移仓库目录</button>
          <form v-if="relocationOpen" id="repository-relocate" class="form-stack repository-settings" @submit.prevent="relocate">
            <label>迁移目标目录<input v-model.trim="relocationTarget" required placeholder="例如 /ktwork/dependency-repository" :disabled="relocating" /></label>
            <p class="help">目标目录须尚未创建且上级目录可写。复制完成后，后续 Python 任务会使用新目录。</p>
            <button class="button primary" :disabled="relocating || !relocationTarget || settingsBusy || uploading || dirty || active || migrationActive || !!settings.activeTasks">开始迁移</button>
          </form>
          <StatusNotice v-if="relocationError" variant="error" :message="relocationError" />
          <StatusNotice v-else-if="relocation" :variant="relocation.state === 'RUNNING' ? 'pending' : relocation.state === 'SUCCESS' ? 'success' : 'error'" :message="relocation.message" />
        </div>
      </template>
    </section>

    <section class="panel repository-content">
      <div class="repository-tabs" role="tablist" aria-label="依赖仓库管理">
        <button id="repository-resource-tab" role="tab" :aria-selected="tab === 'resources'" aria-controls="repository-resource-panel" :tabindex="tab === 'resources' ? 0 : -1" @click="tab = 'resources'" @keydown.right.prevent="moveTab($event, 'checks')" @keydown.left.prevent="moveTab($event, 'checks')" @keydown.end.prevent="moveTab($event, 'checks')" @keydown.home.prevent="moveTab($event, 'resources')">包资源 <span>{{ resources.length }}</span></button>
        <button id="repository-check-tab" role="tab" :aria-selected="tab === 'checks'" aria-controls="repository-check-panel" :tabindex="tab === 'checks' ? 0 : -1" @click="tab = 'checks'" @keydown.left.prevent="moveTab($event, 'resources')" @keydown.right.prevent="moveTab($event, 'resources')" @keydown.home.prevent="moveTab($event, 'resources')" @keydown.end.prevent="moveTab($event, 'checks')">依赖检测<span v-if="active" class="status-dot" aria-label="存在运行中任务"></span></button>
      </div>
      <div v-if="tab === 'resources'" id="repository-resource-panel" role="tabpanel" aria-labelledby="repository-resource-tab">
        <div class="repository-toolbar">
          <label class="repository-search"><Search :size="16"/><input v-model="search" aria-label="搜索依赖包" placeholder="搜索包名、版本或平台标签" /></label>
          <select v-model="kind" aria-label="资源类型"><option value="">全部类型</option><option value="WHEEL">Wheel</option><option value="SDIST">源码包</option></select>
          <button class="button primary" :disabled="!ready || uploading" @click="picker?.click()"><Upload :size="15"/>{{ uploading ? '上传中…' : '上传依赖包' }}</button>
          <button class="button secondary" :disabled="!ready || migrationActive || migrating || uploading" :aria-expanded="migrationOpen" aria-controls="cache-migration-form" @click="migrationOpen = !migrationOpen"><RefreshCw :size="15"/>{{ migrationActive ? '缓存迁移中' : '迁移旧缓存' }}</button>
          <input ref="picker" type="file" accept=".whl,.tar.gz,.zip" multiple hidden aria-label="选择依赖包文件" @change="upload" />
        </div>
        <p class="help repository-note">支持 Wheel 与 Python 源码包，单文件最大 500 MiB。入库检查元数据、文件名和摘要；运行兼容性通过依赖检测验证。</p>
        <form v-if="migrationOpen" id="cache-migration-form" class="form-stack repository-migration" @submit.prevent="startMigration">
          <h3>将旧缓存转为包资源</h3>
          <p class="help">读取当前仓库的 cache 目录，校验原始来源摘要和包内文件后重建标准 Wheel 并登记索引。保留原缓存，全程断网；已存在资源自动跳过，同名冲突和无法校验的条目单独报告。</p>
          <label>迁移运行镜像<input v-model="migrationImage" required :disabled="migrating" placeholder="服务器上已导入的 Python 运行镜像" /></label>
          <p class="help">重建后的 Wheel 使用新摘要，通过来源映射与原锁文件关联；不会修改服务的 uv.lock。</p>
          <div><button class="button primary" :disabled="!ready || !migrationImage || migrationActive || migrating">{{ migrating ? '提交中…' : '开始后台迁移' }}</button></div>
        </form>
        <StatusNotice v-if="migrationFailure" variant="error" :message="migrationFailure" />
        <article v-for="job in migrations" :key="job.id" class="repository-job" aria-live="polite">
          <StatusNotice :variant="job.state === 'RUNNING' ? 'pending' : job.state === 'FAILED' ? 'error' : job.state === 'PARTIAL' ? 'warning' : 'success'" :message="job.message" />
          <p class="help">缓存迁移 · {{ job.image }}</p>
          <p v-if="job.result" class="help">新增 {{ job.result.imported }} · 已存在 {{ job.result.duplicate }} · 失败 {{ job.result.failed }} · 缺少可验证来源 {{ job.result.unreferenced }}</p>
          <details v-if="job.result?.errors?.length"><summary>查看未迁移明细</summary><ul><li v-for="(item, index) in job.result.errors" :key="index"><code>{{ item.entry }}</code>：{{ item.reason }}</li></ul></details>
        </article>
        <StatusNotice v-if="dirty" variant="warning" message="请先保存仓库设置，再上传资源或提交检测。" />
        <StatusNotice v-if="uploading" variant="pending" :message="uploadMessage" />
        <StatusNotice v-if="uploadErrors.length" variant="error" title="以下文件未能入库"><template #detail><ul><li v-for="message in uploadErrors" :key="message">{{ message }}</li></ul></template></StatusNotice>
        <div v-if="filtered.length" class="table-wrap"><table><thead><tr><th>依赖包 / 版本</th><th>类型与适用环境</th><th>大小 / 来源</th><th>SHA-256</th><th class="right">操作</th></tr></thead><tbody><tr v-for="item in filtered" :key="item.id"><td><strong>{{ item.name }}</strong><div class="help">{{ item.version }}</div><div class="help repository-filename">{{ item.fileName }}</div></td><td><span class="badge">{{ item.type === 'WHEEL' ? 'Wheel' : '源码包' }}</span><div class="help">{{ item.tags }}</div></td><td>{{ bytes(item.size) }}<div class="help">{{ item.origin === 'UPLOAD' ? '手动上传' : item.origin === 'CACHE_REBUILT' ? '缓存迁移' : '打包收集' }}</div></td><td><code :title="item.sha256">{{ item.sha256.slice(0, 12) }}…</code></td><td><div class="row-actions"><a class="icon-button" :href="'/api/v2' + endpoint + '/packages/' + item.id + '/download'" :aria-label="'下载 ' + item.fileName" :title="'下载 ' + item.fileName"><Download :size="16"/></a><button class="icon-button danger-text" :disabled="!!deleting || uploading || active || migrationActive" :aria-label="'删除 ' + item.fileName" @click="remove(item)"><Trash2 :size="16"/></button></div></td></tr></tbody></table></div>
        <div v-else class="empty-state repository-empty"><Package :size="28"/><h3>{{ resources.length ? '没有匹配的依赖包' : '仓库中还没有依赖资源' }}</h3><p>{{ resources.length ? '尝试其他包名或清除筛选条件。' : settings?.configured ? '发布时会自动收集所需的 Wheel。也可以上传资源或迁移历史缓存。' : '首次受管 Python 发布会自动建仓，也可以指定存储目录。' }}</p></div>
      </div>

      <div v-else id="repository-check-panel" role="tabpanel" aria-labelledby="repository-check-tab" class="repository-checks">
        <div class="panel-heading"><div><h3>Wheel 仓库覆盖检测</h3><p class="help">按项目版本和运行镜像检查仓库中可下载的 Wheel，查看缓存、源码和缺失项。检测全程断网。</p></div></div>
        <form class="repository-check-form" @submit.prevent="startCheck">
          <label>服务<select v-model="configId" aria-label="服务" required :disabled="submitting"><option value="">选择 Python 服务</option><option v-for="project in projects" :key="project.id" :value="String(project.id)">{{ project.name }}</option></select></label>
          <label>目标版本<select v-model="releaseId" aria-label="目标版本" required :disabled="projectLoading || !projectPython || submitting"><option value="">{{ projectLoading ? '正在读取版本…' : '选择版本' }}</option><option v-for="release in releases" :key="release.id" :value="String(release.id)">{{ release.version }}</option></select></label>
          <label class="repository-image">运行镜像<input v-model="image" required :disabled="!projectPython || submitting" placeholder="使用服务配置的 Python 镜像" /></label>
          <button class="button primary" :disabled="!ready || !projectPython || !releaseId || !image || active || submitting"><Play :size="15"/>{{ submitting ? '提交中…' : active ? '检测进行中' : '开始检测' }}</button>
        </form>
        <StatusNotice v-if="projectError" variant="warning" :message="projectError"/>
        <p v-else-if="projectPython && !releases.length" class="help">服务还没有版本，请在该服务的「版本发版」中创建版本。</p>
        <StatusNotice v-if="!ready" variant="info" message="请先保存有效的依赖仓库设置。"/>
        <StatusNotice v-if="checkFailure" variant="error" :message="checkFailure"><template #actions><button class="text-button" @click="refreshChecks">重试查询</button></template></StatusNotice>
        <div class="repository-check-heading"><h3>最近检测</h3><span class="help">保留本次服务启动后的最近 20 次检测</span></div>
        <article v-for="job in checks" :key="job.id" class="repository-job">
          <div class="panel-heading"><div><strong>{{ projectName(job.configId) }}</strong><span class="help"> · 版本 {{ releases.find(r => String(r.id) === job.releaseId && configId === job.configId)?.version || job.releaseId }}</span></div><span class="badge" :class="{ success: job.state === 'SUCCESS', failed: ['FAILED','MISSING'].includes(job.state) }">{{ stateLabel(job.state) }}</span></div>
          <p>{{ job.message }}</p><p class="help repository-filename">{{ job.image }}<template v-if="job.result?.runtime"> · Python {{ job.result.runtime.python }} · {{ job.result.runtime.machine }}</template><template v-if="job.result?.checked != null"> · 已检查 {{ job.result.checked }} 项</template></p>
          <div v-if="job.result?.missing?.length" class="table-wrap"><table><thead><tr><th>缺失依赖</th><th>版本约束</th><th>原因</th></tr></thead><tbody><tr v-for="item in job.result.missing" :key="item.name"><td>{{ item.name }}</td><td><code>{{ item.version }}</code></td><td>{{ item.reason }}</td></tr></tbody></table></div>
          <details v-if="job.result?.coverage">
            <summary>仓库 Wheel 已覆盖 {{ job.result.coverage.filter(item => item.status === 'WHEEL').length }} / {{ job.result.coverage.length }} 项</summary>
            <div class="table-wrap">
              <table aria-label="Wheel 仓库覆盖详情">
                <thead><tr><th scope="col">依赖</th><th scope="col">版本约束</th><th scope="col">仓库覆盖</th></tr></thead>
                <tbody><tr v-for="(item, index) in job.result.coverage" :key="index"><td>{{ item.name }}</td><td><code>{{ item.version }}</code></td><td>{{ coverageLabel[item.status] }}</td></tr></tbody>
              </table>
            </div>
          </details>
          <details v-if="job.log"><summary>查看检测日志</summary><pre class="repository-log">{{ job.log }}</pre></details>
        </article>
        <div v-if="!checks.length" class="empty-state"><h3>还没有检测记录</h3><p>选择服务、版本及运行镜像，确认离线发布所需依赖是否齐全。</p></div>
      </div>
    </section>
  </div>
</template>

<style scoped>
.dependency-repository { display: grid; gap: 20px; min-width: 0; }
.repository-overview, .repository-content { padding: 22px; min-width: 0; }
.panel-heading { display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; }
h2, h3 { margin: 0; } .panel-heading p { margin: 7px 0 0; }
.repository-summary { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 20px; padding: 24px 0; }
.repository-summary > div { display: grid; gap: 8px; }
.repository-summary span { color: var(--muted); font-size: 12px; }
.repository-summary strong { font-size: 20px; font-weight: 600; }
.repository-summary small { font-size: 12px; font-weight: 400; color: var(--muted); }
.repository-settings-toggle { width: 100%; display: flex; align-items: center; gap: 10px; border: 0; border-top: 1px solid var(--line); background: transparent; padding: 16px 0 0; text-align: left; }
.repository-settings-toggle > span:first-of-type { flex: 1; overflow-wrap: anywhere; min-width: 0; }
.repository-settings-toggle svg { flex-shrink: 0; transition: transform .15s; } .rotated { transform: rotate(180deg); }
.repository-relocation { margin-top: 16px; display: grid; justify-items: start; gap: 10px; }
.repository-relocation .repository-settings { width: min(100%, 620px); padding-top: 0; }
.repository-settings { padding-top: 22px; max-width: 860px; }
.repository-checkbox { display: flex; flex-direction: row; align-items: center; gap: 10px; }
.repository-checkbox input { width: 16px; height: 16px; flex: 0 0 16px; margin: 0; padding: 0; }
.repository-save { display: flex; align-items: center; gap: 12px; }
.repository-tabs { display: flex; gap: 24px; border-bottom: 1px solid var(--line); margin-bottom: 22px; }
.repository-tabs button { display: flex; align-items: center; gap: 8px; border: 0; border-bottom: 2px solid transparent; padding: 0 2px 14px; background: none; color: var(--muted); }
.repository-tabs button[aria-selected="true"] { color: var(--blue); border-bottom-color: var(--blue); font-weight: 600; }
.repository-tabs span { font-size: 12px; }
.repository-toolbar { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.repository-search { display: flex; flex-direction: row; align-items: center; gap: 8px; flex: 1; min-width: 180px; border: 1px solid var(--line); border-radius: 7px; padding: 0 12px; color: var(--muted); }
.repository-search input { border: 0; padding-left: 0; width: 100%; min-width: 0; background: transparent; }
.repository-toolbar select { width: auto; }
.repository-note { margin: 12px 0 18px; }
.repository-empty { display: grid; justify-items: center; gap: 12px; padding: 48px 16px; } .repository-empty p { margin: 0; }
.repository-migration { margin: 18px 0; padding: 18px; border: 1px solid var(--line); border-radius: 7px; max-width: 860px; }
.repository-filename { overflow-wrap: anywhere; max-width: 360px; }
.repository-content table td { vertical-align: top; }
.repository-content .row-actions { justify-content: flex-end; }
.repository-check-form { display: grid; grid-template-columns: 1fr 1fr; align-items: end; gap: 16px; margin: 22px 0; }
.repository-check-form label { min-width: 0; }
.repository-check-form .repository-image { grid-column: 1 / -1; }
.repository-check-form > button { justify-self: start; }
.repository-check-heading { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 10px; border-top: 1px solid var(--line); margin-top: 26px; padding-top: 22px; }
.repository-job { padding: 22px 0; border-bottom: 1px solid var(--line); }
.repository-job p { margin: 10px 0; }
.repository-job details { margin-top: 14px; }
.repository-job summary { cursor: pointer; color: var(--blue); padding: 4px 0; }
.repository-log { white-space: pre-wrap; overflow-wrap: anywhere; font-size: 12px; line-height: 1.65; background: #172235; color: #e1e9f5; padding: 16px; border-radius: 7px; max-height: 360px; overflow: auto; }
.repository-checks .table-wrap { margin-top: 16px; }
@media (max-width: 700px) { .repository-summary { grid-template-columns: 1fr 1fr; } .repository-overview, .repository-content { padding: 16px; } .repository-toolbar > .repository-search { flex-basis: 100%; } .repository-toolbar > button { flex: 1; } .repository-check-form { grid-template-columns: 1fr; } .repository-check-form .repository-image { grid-column: auto; } .repository-settings-toggle > .help { display: none; } }
@media (prefers-reduced-motion: reduce) { .repository-settings-toggle svg { transition: none; } }
</style>
