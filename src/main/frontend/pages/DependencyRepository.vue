<!-- @author xiesong @date 2026-11-19 @description 发布模块的 Python 依赖仓库设置、资源管理与离线检测 -->
<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { Package, Upload, Search, RefreshCw, Save, Download, Trash2, Play, ChevronLeft, ChevronRight, ChevronDown } from "@lucide/vue";
import { api, auth, bytes, errorText, json } from "../api";
import { confirmAction, notify } from "../ui";
import { trackUnsavedChanges, useFormDraft } from "../unsavedChanges";
import StatusNotice from "../components/StatusNotice.vue";
import type { Config } from "../types";

type Settings = { directory: string; autoPull: boolean; pipEnabled?: boolean; pipExternalToken?: boolean; configured: boolean; available: boolean; writable: boolean; packageCount: number; packageBytes: number; cacheBytes: number; legacyCacheBytes?: number; freeBytes: number; activeTasks: number; problem?: string };
type Resource = { sourceHashes?: string[]; requiresPython?: string; id: string; fileName: string; name: string; version: string; type: string; tags: string; size: number; sha256: string; origin: string; uploadedAt: string };
type Migration = { id: string; image: string; state: string; message: string; result?: { imported: number; duplicate: number; failed: number; unreferenced: number; errors: { entry: string; fileName?: string; reason: string }[] } };
type Release = { id: string; version: string; fileName: string };
type WheelCoverage = { name: string; version: string; status: "WHEEL" | "CACHE" | "SOURCE" | "MISSING" };
type Check = { targetPlatform?: string; id: string; configId: string; releaseId: string; image: string; state: string; message: string; updatedAt: string; log?: string; result?: { checked?: number; coverage?: WheelCoverage[]; runtime?: { python: string; machine: string; system: string }; missing: { name: string; version: string; reason: string }[] } };
const endpoint = "/dependency-repository";
const pipIndex = window.location.origin + "/wheelhouse/simple/";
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
    if (!(await confirmAction("迁移依赖仓库", `将依赖包、镜像归档、索引和 uv 缓存复制到 ${target}，复制完成后切换仓库。原目录保留。`, "开始迁移", true, { warning: true }))) return;
    relocation.value = await api<Relocation>(endpoint + "/relocation", json("POST", { target }));
  } catch (e) { relocationError.value = errorText(e); }
  finally { relocationSubmitting.value = false; }
}
const loading = ref(true);
const failure = ref("");
const resources = ref<Resource[]>([]);
const search = ref("");
const kind = ref("");
const checking = ref(false);
const picker = ref<HTMLInputElement>();
const uploading = ref(false);
const uploadMessage = ref("");
const uploadErrors = ref<string[]>([]);
const deleting = ref("");
const projects = ref<Config[]>([]);
const configId = ref("");
const releaseId = ref("");
const image = ref("");
const targetPlatform = ref("");
const releases = ref<Release[]>([]);
const projectError = ref("");
const projectLoading = ref(false);
const projectPython = ref(false);
const checks = ref<Check[]>([]);
function issuePlatform(file = "") {
  if (/(aarch64|arm64)/i.test(file)) return "ARM64";
  if (/(x86_64|amd64)/i.test(file)) return "X86_64";
  return file.endsWith("-any.whl") ? "跨架构" : "平台待核对";
}
const migrations = ref<Migration[]>([]);
const migrationOpen = ref(false);
const migrationImage = ref("pywork/python-runtime:3.11.14-uv0.13.7-bookworm-20261110");
const migrating = ref(false);
const migrationFailure = ref("");
const migrationActive = computed(() => migrations.value.some(job => job.state === "RUNNING"));
const submitting = ref(false);
const checkFailure = ref("");
const dirty = computed(() => JSON.stringify(form.value) !== saved.value);
const checkDraft = useFormDraft(() => [configId.value, releaseId.value, image.value, targetPlatform.value]);
const migrationDraft = useFormDraft(() => migrationImage.value);
trackUnsavedChanges(() =>
  (!!saved.value && dirty.value) || migrationDraft.dirty.value || checkDraft.dirty.value,
);
const active = computed(() => checks.value.some(job => job.state === "RUNNING"));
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
    if (!value.pipEnabled || value.pipExternalToken) pipToken.value = "";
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
type Candidate = { indexes?: string; conflict?: string; sourceVersion?: string; downloadHost?: string; fileName: string; sha256: string; requiresPython: string };
const wheelPicker = ref<HTMLInputElement>();
const selection = ref<string[]>([]);
const online = ref(false);
const platform = ref("");
const tagFilter = ref("");
function localTags(item: Resource) {
  return ["本地", item.type === "SDIST" ? "源码包" : "Wheel", originLabel(item.origin)];
}
function filterTag(tag: string) {
  tagFilter.value = tagFilter.value === tag ? "" : tag;
}
function similarNames(name: string) {
  tagFilter.value = "";
  search.value = name.slice(0, Math.max(1, Math.min(4, Math.floor(name.length / 2))));
}
const onlineBusy = ref(false);
const onlineError = ref("");
const remoteNames = ref<string[]>([]);
const remoteFiles = ref(new Map<string, Candidate[]>());
const remoteErrors = ref(new Set<string>());
const page = ref(1);
const pageSize = ref(10);
const tableTop = ref<HTMLElement>();
const queried = ref(new Map<string,string>());
const unavailable = ref(new Map<string,string>());
const origins: Record<string,string> = { UPLOAD: "本地上传", SCAN: "目录扫描", ZIP: "ZIP 导入", COLLECTED: "平台收集", CACHE_REBUILT: "缓存重建", BUILT: "源码构建" };
function originLabel(origin: string) {
  return origin.startsWith("UPSTREAM@") ? "拉取 · " + origin.split("@")[1] : origins[origin] || "来源未知";
}
function changePage(target: number) {
  page.value = Math.max(1, Math.min(pages.value, target));
  void nextTick(() => tableTop.value?.scrollIntoView?.({ block: "start" }));
}
const expanded = ref("");
const selectedVersion = ref("");
const allVersions = ref(new Set<string>());
const scanReport = ref<{ files: number; added: number; issues: string[] }>();
const scanning = ref(false);
const localHashes = computed(() => new Set(resources.value.map(item => item.id)));
const normalize = (text: string) => text.toLowerCase().replace(/[-_.]+/g, "-");
const pin = computed(() => /^([a-z0-9_.-]+)\s*==\s*([a-z0-9_.+!]+)$/i.exec(search.value.trim()));
const keyword = computed(() => normalize(pin.value?.[1] || search.value.trim()));
const pinnedVersion = computed(() => pin.value?.[2]?.toLowerCase() || "");
const networking = computed(() => online.value && ready.value && !!settings.value?.autoPull);
const localNames = computed(() => new Set(resources.value.map(item => normalize(item.name))));
function matchesPlatform(tags: string) {
  return !platform.value || /(^|[ /.-])any($|[ .])|universal2/i.test(tags)
    || (platform.value === "arm" ? /arm64|aarch64/i.test(tags) : /amd64|x86_64/i.test(tags));
}
const filtered = computed(() => resources.value.filter(item =>
  (!pinnedVersion.value || (normalize(item.name) === keyword.value && item.version.toLowerCase() === pinnedVersion.value)) &&
  (!kind.value || item.type === kind.value) && (item.type === "SDIST" || matchesPlatform(item.tags)) &&
  (!tagFilter.value || (tagFilter.value === "外部查询" ? remoteNames.value.includes(normalize(item.name)) : localTags(item).includes(tagFilter.value))) &&
  [item.name, item.version, item.fileName, item.tags, ...localTags(item), ...(item.sourceHashes || [])].some(value => normalize(value).includes(keyword.value))));
const visibleWheels = computed(() => filtered.value.filter(item => item.type === "WHEEL"));
const allVisible = computed(() => !!visibleWheels.value.length && visibleWheels.value.every(item => selection.value.includes(item.id)));
function toggleFiles(rows: Resource[]) {
  const selected = new Set(selection.value);
  const wheels = rows.filter(row => row.type === "WHEEL");
  const clear = wheels.every(row => selected.has(row.id));
  for (const row of wheels) clear ? selected.delete(row.id) : selected.add(row.id);
  selection.value = Array.from(selected);
}
const localGroups = computed(() => {
  const map = new Map<string, Resource[]>();
  for (const item of filtered.value) {
    const name = normalize(item.name);
    if (!map.has(name)) map.set(name, []);
    map.get(name)!.push(item);
  }
  return map;
});
const tagOptions = computed(() => [...new Set(["本地", ...(networking.value ? ["外部查询"] : []), ...resources.value.map(item => originLabel(item.origin))])]);
const names = computed(() => {
  const keys = new Set(localGroups.value.keys());
  if (!tagFilter.value || tagFilter.value === "外部查询") remoteNames.value.forEach(name => keys.add(name));
  return [...keys].sort((a,b) => Number(b === keyword.value) - Number(a === keyword.value)
    || Number(localGroups.value.has(b)) - Number(localGroups.value.has(a)));
});
const pages = computed(() => Math.max(1, Math.ceil(names.value.length / pageSize.value)));
const pageNames = computed(() => names.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value));
const pageLinks = computed(() => {
  const total = pages.value;
  const start = Math.max(2, Math.min(page.value - 1, total - 3));
  const links: number[] = [];
  for (let n = 1; n <= total; n++) {
    if (total <= 7 || n === 1 || n === total || (page.value <= 4 && n <= 5) || (page.value >= total - 3 && n >= total - 4) || (n >= start && n <= start + 2)) links.push(n);
    else if (links[links.length - 1]! > 0) links.push(-n);
  }
  return links;
});
const versions = new Intl.Collator("en", { numeric: true, sensitivity: "base" });
type FileRow = { fileName: string; sha256: string; tags: string; local?: Resource; remote?: Candidate };
const rows = computed(() => pageNames.value.map(name => {
  const local = localGroups.value.get(name) || [];
  const releases = new Map<string, FileRow[]>();
  function add(version: string, row: FileRow) {
    if (!releases.has(version)) releases.set(version, []);
    releases.get(version)!.push(row);
  }
  for (const item of local) add(item.version, { ...item, local: item });
  const external = (!tagFilter.value || tagFilter.value === "外部查询") && remoteNames.value.includes(name);
  const candidates = external ? remoteFiles.value.get(name) || [] : [];
  const sources = candidates.filter(item => item.sourceVersion);
  const wheelVersions = new Set(local.filter(item => item.type === "WHEEL").map(item => item.version));
  let otherPlatform = false;
  for (const item of candidates) {
    if (item.sourceVersion || kind.value === "SDIST") continue;
    if (localHashes.value.has(item.sha256)) continue;
    const parts = item.fileName.slice(0, -4).split("-");
    const tags = parts.slice(-3).join(" / ");
    if (!matchesPlatform(tags)) { otherPlatform = true; continue; }
    wheelVersions.add(parts[1]!);
    add(parts[1]!, { ...item, tags, remote: item });
  }
  for (const item of sources) {
    if (kind.value === "WHEEL" || localHashes.value.has(item.sha256) || wheelVersions.has(item.sourceVersion!)) continue;
    add(item.sourceVersion!, { ...item, tags: "源码包", remote: item });
  }
  const numbers = [...releases.keys()].sort((a,b) => versions.compare(b,a));
  const files = releases.get(selectedVersion.value) || [];
  const from = new Set(local.map(item => originLabel(item.origin)));
  if (external) from.add("外部查询");
  const sites = [...new Set(candidates.flatMap(c => c.indexes?.split("、") || []))].join("、");
  return { name, local, external, sites: sites || queried.value.get(name), size: local.reduce((n,f) => n + f.size, 0), numbers, releases, files, wheelVersions, otherPlatform, from: [...from],
    hasSources: !!sources.length, hasWheels: candidates.some(item => !item.sourceVersion),
    wheels: local.filter(item => item.type === "WHEEL"),
    visible: allVersions.value.has(name) ? numbers : numbers.slice(0,4),
    fetching: external && !remoteFiles.value.has(name) && !remoteErrors.value.has(name) };
}));
function showVersion(name: string, version: string) {
  const close = expanded.value === name && selectedVersion.value === version;
  expanded.value = close ? "" : name;
  selectedVersion.value = close ? "" : version;
}
let suggestRequest: AbortController | undefined;
let versionRequest: AbortController | undefined;
let debounce: ReturnType<typeof setTimeout> | undefined;
function cancelSearch() {
  clearTimeout(debounce);
  suggestRequest?.abort();
  versionRequest?.abort();
}
function searchPackages(immediate = false) {
  cancelSearch();
  page.value = 1;
  expanded.value = "";
  allVersions.value.clear();
  queried.value.clear();
  unavailable.value.clear();
  remoteNames.value = [];
  remoteFiles.value.clear();
  remoteErrors.value.clear();
  onlineError.value = "";
  onlineBusy.value = false;
  const key = keyword.value;
  if (disposed || !networking.value || !key) return;
  if (!/^[a-z0-9-]{1,200}$/.test(key)) {
    onlineError.value = "联网搜索请输入英文包名或片段，可包含数字、点、下划线和短横线。";
    return;
  }
  if (pinnedVersion.value) { remoteNames.value = [key]; return; }
  const controller = suggestRequest = new AbortController();
  onlineBusy.value = true;
  const run = async () => {
    try {
      const found = await api<string[]>(endpoint + "/wheels/suggest?name=" + encodeURIComponent(key), { signal: controller.signal });
      if (!controller.signal.aborted) remoteNames.value = immediate && remoteFiles.value.get(key)?.length && !found.includes(key) ? [key,...found] : found;
    } catch {
      if (!controller.signal.aborted) {
        onlineError.value = "上游目录不可用，已尝试按完整包名查询。";
        remoteNames.value = [key];
      }
    } finally { if (!controller.signal.aborted) onlineBusy.value = false; }
  };
  // Enter also looks up the exact name without waiting for a cold Simple catalog.
  if (immediate) {
    remoteNames.value = [key];
    void run();
  }
  else debounce = setTimeout(run, 400);
}
async function fetchVersions(name: string, signal: AbortSignal) {
  remoteErrors.value.delete(name);
  try {
    const version = pinnedVersion.value ? "&version=" + encodeURIComponent(pinnedVersion.value) : "";
    const result = await api<{upstream: string; failedSources?: string[]; files: Candidate[]}>(endpoint + "/wheels/candidates?name=" + encodeURIComponent(name) + version, { signal });
    if (!Array.isArray(result.files)) throw new Error("上游版本响应无效");
    if (!signal.aborted) {
      queried.value.set(name, result.upstream);
      unavailable.value.set(name, result.failedSources?.join("、") || "");
      remoteFiles.value.set(name, result.files);
    }
  } catch { if (!signal.aborted) remoteErrors.value.add(name); }
}
function loadAgain(name: string) {
  remoteFiles.value.delete(name);
  loadPage();
}
function loadPage() {
  versionRequest?.abort();
  const request = versionRequest = new AbortController();
  if (tagFilter.value && tagFilter.value !== "外部查询") return;
  const queue = pageNames.value.filter(name => remoteNames.value.includes(name) && !remoteFiles.value.has(name));
  async function worker() {
    while (queue.length && !request.signal.aborted) await fetchVersions(queue.shift()!, request.signal);
  }
  for (let i = 0; i < 3; i++) void worker();
}
watch([keyword, pinnedVersion, networking], () => searchPackages());
let keepPackage = "";
function revealAlternatives(name: string, filter: "kind" | "platform") {
  keepPackage = name;
  if (filter === "kind") kind.value = "";
  else platform.value = "";
}
watch(networking, enabled => { if (!enabled && tagFilter.value === "外部查询") tagFilter.value = ""; });
watch(tagOptions, options => { if (!options.includes(tagFilter.value)) tagFilter.value = ""; });
watch([kind, platform, pageSize, tagFilter], () => {
  const index = keepPackage ? names.value.indexOf(keepPackage) : -1;
  page.value = index < 0 ? 1 : Math.floor(index / pageSize.value) + 1;
  expanded.value = "";
  keepPackage = "";
});
watch(page, () => { expanded.value = ""; });
watch(pages, count => { page.value = Math.min(page.value, count); });
watch([pageNames, remoteNames], loadPage);
watch(resources, () => { selection.value = selection.value.filter(id => localHashes.value.has(id)); });
watch(() => settings.value?.autoPull, enabled => { if (!enabled) online.value = false; });
watch(() => settings.value?.directory, () => { selection.value = []; online.value = false; scanReport.value = undefined; });
async function rebuildCatalog() {
  if (scanning.value || !ready.value || !admin.value) return;
  if (!await confirmAction("从文件重建依赖目录", "校验历史索引及 packages 根目录的包文件。未登记的有效包会加入仓库，启用 pip 后可供下载。仅扫描可信目录，异常文件保留原位。", "开始扫描", true)) return;
  scanning.value = true;
  try {
    scanReport.value = await api<{ files: number; added: number; issues: string[] }>(endpoint + "/catalog/rebuild", { ...json("POST"), signal: lifecycle.signal });
    await load();
  } catch (error) { notify(errorText(error), true); }
  finally { scanning.value = false; }
}
async function transferWheel(operation: "pull" | "import" | "export", item?: Candidate) {
  if (!ready.value || uploading.value || scanning.value || (operation === "pull" && !networking.value)) return;
  if (item?.sourceVersion && !await confirmAction("收录源码包", item.fileName + " 将作为构建输入。仅在项目锁定摘要匹配时由目标镜像构建，源码不会通过 pip 分发。", "收录源码")) return;
  const file = wheelPicker.value?.files?.[0];
  if (operation === "import" && !file) return;
  if (wheelPicker.value) wheelPicker.value.value = "";
  uploading.value = true; uploadErrors.value = [];
  uploadMessage.value = operation === "export" ? "正在校验并打包 Wheel" : item?.sourceVersion ? "正在校验源码包" : "正在获取并校验 Wheel";
  try {
    const path = endpoint + "/wheels/" + (item?.sourceVersion ? "source" : operation);
    if (operation === "export") {
      if (resources.value.reduce((n, row) => n + (selection.value.includes(row.id) ? row.size : 0), 0) > 1024 ** 3)
        throw new Error("所选 Wheel 超过 1 GiB，请分批导出");
      const response = await fetch("/api/v2" + path, { method: "POST", headers: { "Content-Type": "application/json", "X-CSRF-Token": auth.csrfToken }, body: JSON.stringify(selection.value), signal: lifecycle.signal });
      if (!response.ok || !response.headers.get("content-type")?.includes("application/zip"))
        throw new Error((await response.json().catch(() => null))?.message || "导出失败，请刷新后重试");
      const url = URL.createObjectURL(await response.blob());
      const link = document.createElement("a"); link.href = url; link.download = "shipyard-wheels.zip"; link.click();
      setTimeout(() => URL.revokeObjectURL(url), 60000);
      return;
    }
    if (operation === "import") {
      const body = new FormData(); body.append("file", file!);
      const count = await api<number>(path, { method: "POST", body, signal: lifecycle.signal });
      notify("已处理 " + count + " 个 Wheel，相同摘要自动复用");
    } else {
      await api(path, { ...json("POST", item), signal: lifecycle.signal });
      notify(item!.fileName + " 已入库");
    }
  } catch (error) { uploadErrors.value = [errorText(error)]; }
  finally {
    uploading.value = false; uploadMessage.value = "";
    if (!disposed && operation !== "export") await load();
  }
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
    const accepted = await api<Check>(endpoint + "/checks", json("POST", { configId: configId.value, releaseId: releaseId.value, image: image.value, targetPlatform: targetPlatform.value || undefined }));
    checkDraft.reset();
    checks.value = [accepted, ...checks.value]; checkFailure.value = ""; notify("依赖检测已在后台开始，离开页面仍会继续");
  } catch (e) { checkFailure.value = errorText(e); }
  finally { submitting.value = false; }
}
const pipBusy = ref(false);
const pipToken = ref("");
const pipFailure = ref("");
const pipHelp = ref(false);
type BuildJob = { id: string; state: string; fileName: string; platform: string; message?: string };
const buildJob = ref<BuildJob>();
const buildTarget = ref("linux/amd64");
const startingBuild = ref(false);
const building = computed(() => startingBuild.value || buildJob.value?.state === "RUNNING");
watch(platform, value => { if (value) buildTarget.value = value === "arm" ? "linux/arm64" : "linux/amd64"; });
async function refreshBuild(initial = false) {
  if (!admin.value || (!initial && buildJob.value?.state !== "RUNNING")) return;
  const previous = buildJob.value;
  try {
    const job = await api<BuildJob>(endpoint + "/wheels/build", { signal: lifecycle.signal });
    if (disposed || previous !== buildJob.value || !job?.id) return;
    if (initial && job.state !== "RUNNING") return;
    buildJob.value = job;
    if (job.state !== "RUNNING") await load();
  } catch (e) { if (!disposed && !initial) notify(errorText(e), true); }
}
async function buildSource(file: FileRow) {
  if (!admin.value || !ready.value || building.value || uploading.value || scanning.value) return;
  const target = buildTarget.value;
  const online = networking.value;
  if (!await confirmAction("构建 Wheel", file.fileName + " · " + target +
    (online ? "。优先使用本地工具，缺少的构建依赖将从上游获取。" : "。仅使用镜像和本地构建依赖。") +
    "将在断网容器中执行源码，请确认来源可信。产物仅供内部锁定依赖使用。", "开始构建")) return;
  startingBuild.value = true;
  try {
    buildJob.value = await api<BuildJob>(endpoint + "/wheels/build", json("POST", {
      fileName: file.fileName, sha256: file.sha256, platform: target, online: String(online)
    }));
  } catch (e) { notify(errorText(e), true); }
  finally { startingBuild.value = false; }
}
const admin = computed(() => auth.authenticated && auth.username === "admin");
const insecure = window.location.protocol !== "https:";
async function managePip(action: "enable" | "disable" | "rotate") {
  const current = settings.value;
  if (!current || !admin.value || pipBusy.value) return;
  const label = { enable: "启用 pip 安装源", disable: "停用 pip 安装源", rotate: "重置令牌" }[action];
  const message = action === "disable"
    ? "新的 pip 请求将被拒绝。平台内部发布和已安装的依赖不受影响。" + (current.pipExternalToken ? "" : "当前令牌将失效。")
    : action === "rotate" ? "旧令牌立即失效，所有客户端都需要更新凭据。新令牌只显示一次。"
    : (current.autoPull ? "持有令牌的客户端可下载 Wheel，并可触发上游补拉。" : "持有令牌的客户端只能下载仓库已有的可分发 Wheel。")
      + (current.pipExternalToken ? "使用服务端已有令牌。" : "系统会生成令牌，仅显示一次。");
  const warning = insecure && action !== "disable" && !current.pipExternalToken
    ? " 当前页面使用 HTTP，令牌将以明文传输。建议切换至 HTTPS 后操作。" : "";
  if (!await confirmAction(label, message + warning, label, action !== "enable", { warning: !!warning })) return;
  pipBusy.value = true;
  pipFailure.value = "";
  try {
    const data = await api<{ pipEnabled: boolean; pipExternalToken: boolean; token?: string }>(
      endpoint + "/pip/" + action, json("POST"));
    if (disposed || !settings.value) return;
    settings.value.pipEnabled = data.pipEnabled;
    settings.value.pipExternalToken = data.pipExternalToken;
    pipToken.value = data.token || "";
    pipHelp.value = data.pipEnabled;
    notify(action === "rotate" ? "令牌已重置" : data.pipEnabled ? "pip 安装源已启用" : "pip 安装源已停用");
  } catch (error) { pipFailure.value = errorText(error); }
  finally { pipBusy.value = false; }
}
async function copyToken(input: HTMLInputElement) {
  input.select();
  try {
    if (navigator.clipboard) await navigator.clipboard.writeText(input.value);
    else if (!document.execCommand("copy")) throw new Error();
    notify("令牌已复制");
  } catch { notify("已选中令牌，请手动复制"); }
}
const tokenInput = ref<HTMLInputElement>();
const coverageLabel: Record<WheelCoverage["status"], string> = {
  WHEEL: "已入库，可下载", CACHE: "仅在缓存，待入库", SOURCE: "仅有源码，待构建", MISSING: "缺失或不兼容",
};
const stateLabel = (state: string) => ({ RUNNING: "检测中", SUCCESS: "依赖齐全", MISSING: "缺少依赖", FAILED: "检测失败" }[state] || state);
const projectName = (id: string) => projects.value.find(p => String(p.id) === id)?.name || "服务 " + id;
onMounted(async () => {
  await Promise.all([load(), refreshBuild(true), refreshChecks(), refreshMigrations(), refreshRelocation(), api<Config[]>("/configs", { signal: lifecycle.signal }).then(value => { projects.value = value; }).catch(e => { if (!disposed) projectError.value = errorText(e); })]);
  if (!disposed) timer = setInterval(() => { void refreshBuild(); void refreshChecks(); void refreshMigrations(); void refreshRelocation(); }, 3000);
});
onBeforeUnmount(() => { disposed = true; cancelSearch(); lifecycle.abort(); clearInterval(timer); });
</script>

<template>
  <div class="dependency-repository">
    <StatusNotice v-if="failure" variant="error" :message="failure"><template #actions><button class="text-button" @click="load">重新加载</button></template></StatusNotice>
    <section class="panel repository-overview">
      <div class="panel-heading"><div><h2>Python 依赖仓库</h2><p class="help">管理 Wheel 和源码包，支持 X86_64 与 ARM64 离线发布。</p></div><button class="button secondary" :disabled="loading || uploading" @click="load"><RefreshCw :size="15" />刷新</button></div>
      <div v-if="loading && !settings" role="status" class="empty-state">正在读取依赖仓库…</div>
      <template v-else-if="settings">
        <div class="repository-summary">
          <div><span>包资源</span><strong>{{ settings.packageCount }} <small>个 · {{ bytes(settings.packageBytes) }}</small></strong></div>
          <div><span>uv 安装缓存</span><strong>{{ bytes(settings.cacheBytes) }}</strong></div>
          <div><span>目录可用空间</span><strong>{{ settings.available ? bytes(settings.freeBytes) : '待配置' }}</strong></div>
          <div><span>依赖获取策略</span><strong>{{ settings.autoPull ? '允许自动拉取' : '仅本地资源' }}</strong></div>
        </div>
        <StatusNotice v-if="settings.problem" variant="warning" :message="settings.problem" />
        <section class="pip-index" aria-label="pip 安装源">
          <div class="pip-row">
            <div>
              <div class="pip-title"><h3>pip 安装源</h3>
                <span class="badge" :class="{ success: settings.pipEnabled && settings.available }" role="status">{{ !settings.pipEnabled ? "未启用" : settings.available ? "已启用" : "仓库不可用" }}</span>
              </div>
              <p class="help">供外部 Python 客户端使用。{{ settings.autoPull ? "本地优先，缺包时允许从上游补拉。" : "仅提供本地 Wheel。" }}平台内部发布无需启用。</p>
              <p v-if="!admin" class="help">仅 admin 可管理安装源。</p>
              <p v-else-if="!settings.available || !settings.writable" class="help">请先在仓库设置中配置可写目录。</p>
              <p v-if="settings.pipExternalToken" class="help">令牌由服务端环境变量管理。</p>
            </div>
            <div class="pip-actions">
              <button class="text-button" :aria-expanded="pipHelp" aria-controls="pip-help" @click="pipHelp = !pipHelp">{{ pipHelp ? "收起说明" : "接入说明" }}</button>
              <button v-if="settings.pipEnabled && !settings.pipExternalToken" class="button secondary" :disabled="!admin || pipBusy || !ready" @click="managePip('rotate')">重置令牌</button>
              <button class="button" :class="settings.pipEnabled ? 'secondary danger-text' : 'primary'" :disabled="!admin || pipBusy || loading || (!settings.pipEnabled && !ready)" @click="managePip(settings.pipEnabled ? 'disable' : 'enable')">
                {{ pipBusy ? '处理中…' : settings.pipEnabled ? '停用 pip 安装源' : '启用 pip 安装源' }}
              </button>
            </div>
          </div>
          <StatusNotice v-if="pipFailure" variant="error" :message="pipFailure" />
          <div v-if="pipToken" class="pip-secret" role="status">
            <strong>请立即保存令牌，关闭后无法再次查看。</strong>
            <div class="pip-actions">
              <input ref="tokenInput" readonly autocomplete="off" aria-label="一次性显示的 pip 令牌" :value="pipToken" @focus="tokenInput?.select()" />
              <button class="button secondary" @click="tokenInput && copyToken(tokenInput)">复制令牌</button>
              <button class="button secondary" @click="pipToken = ''">已保存，隐藏</button>
            </div>
          </div>
          <div v-show="pipHelp" id="pip-help">
            <p v-if="insecure" class="help">当前地址使用 HTTP。请在客户端配置 HTTPS 代理地址，避免令牌明文传输。</p>
            <p class="help">通过 HTTPS 访问。将用户名 <code>__token__</code> 和令牌保存到客户端的 <code>~/.netrc</code>，Windows 使用 <code>%USERPROFILE%\_netrc</code>。请勿将令牌写入命令行。</p>
            <p class="help">当前中心的索引地址</p>
            <pre>{{ pipIndex }}</pre>
            <p class="help">客户端安装示例</p>
            <pre>python -m pip install --index-url {{ insecure ? 'https://服务域名/wheelhouse/simple/' : pipIndex }} --only-binary=:all: 包名</pre>
            <p class="help">仅分发原始 Wheel。源码包、缓存重建和源码构建的 Wheel 供内部发布使用。</p>
            <p v-if="settings.autoPull" class="help">默认按包名优先使用本地资源。缺少其他版本或架构时，可改用 <code>/wheelhouse/resolve/simple/</code> 合并本地与上游候选。</p>
          </div>
        </section>
        <button class="repository-settings-toggle" :aria-expanded="settingsOpen" aria-controls="repository-settings" @click="settingsOpen = !settingsOpen"><ChevronDown :size="16" :class="{ rotated: settingsOpen }"/><span>{{ settings.configured ? settings.directory : '首次使用，请配置服务器上的依赖存储目录' }}</span><span class="help">仓库设置</span></button>
        <form v-if="settingsOpen" id="repository-settings" class="form-stack repository-settings" @submit.prevent="save">
          <label>宿主机存储目录<input v-model="form.directory" required placeholder="例如 /srv/shipyard/dependencies" :disabled="settingsBusy || uploading || active || migrationActive || relocating" /></label>
          <p class="help">填写服务器上的绝对路径，保存时自动创建缺失的目录。系统在其中管理包资源、索引和 uv 缓存；切换目录保留原目录内容。</p>
          <label class="repository-checkbox"><input v-model="form.autoPull" type="checkbox" :disabled="settingsBusy || active || migrationActive || relocating" /><span>允许 Python 容器和 pip 安装源自动拉取缺失依赖</span></label>
          <p class="help">为 Python 打包和发布设置默认联网策略。项目单独设置 PYTHON_ONLINE 时，发布收集按项目设置执行。检测始终断网。</p>
          <div class="repository-save"><button class="button primary" :disabled="settingsBusy || uploading || active || migrationActive || relocating || !dirty"><Save :size="15"/>{{ settingsBusy ? '保存中…' : '保存设置' }}</button><span v-if="dirty" class="help">有未保存的设置</span><span v-if="active" class="help">检测完成后可修改仓库设置</span></div>
        </form>
        <div v-if="settings.configured && (settingsOpen || migrationActive || migrationOpen || relocationOpen || relocation?.state || scanReport)" class="repository-relocation">
          <div class="catalog-actions">
          <button v-if="admin && settingsOpen" class="button secondary" :disabled="!ready || uploading || migrationActive || scanning || !!settings.activeTasks" @click="rebuildCatalog"><RefreshCw :size="15"/>{{ scanning ? '正在校验文件…' : '从文件重建依赖目录' }}</button>
          <button v-if="settings?.legacyCacheBytes || migrationActive || migrations[0]?.state === 'FAILED'" class="button secondary" :disabled="!ready || migrationActive || migrating || uploading" :aria-expanded="migrationOpen" aria-controls="cache-migration-form" @click="migrationOpen = !migrationOpen"><RefreshCw :size="15"/>{{ migrationActive ? '缓存迁移中' : '整理依赖缓存' }}</button>

          <button v-if="settingsOpen" type="button" class="button" aria-controls="repository-relocate" :aria-expanded="relocationOpen" @click="relocationOpen = !relocationOpen">迁移仓库目录</button>
          </div>
          <div v-if="scanReport" role="status">
            已登记 {{ scanReport.files }} 个文件，新增 {{ scanReport.added }} 个，异常 {{ scanReport.issues.length }} 个。
            <details v-if="scanReport.issues.length"><summary>查看异常文件</summary><p v-for="issue in scanReport.issues" :key="issue">{{ issue }}</p></details>
          </div>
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
      <div v-if="!checking" id="repository-resource-panel">
        <div class="panel-heading package-heading">
          <div><h3>依赖包 <span class="help">本地 {{ localNames.size }} 个包 · {{ resources.length }} 个文件</span></h3></div>
          <div class="catalog-actions">
            <button id="repository-check-tab" class="button secondary" @click="checking = true"><Play :size="15"/>{{ active ? "查看检测进度" : "检查离线发布" }}</button>
            <button class="button secondary" :disabled="!ready || uploading || scanning" title="仅导入可信平台导出的 ZIP，单批最多 1 GiB" @click="wheelPicker?.click()"><Upload :size="15"/>导入 Wheel ZIP</button>
          </div>
        </div>
        <form class="repository-toolbar" @submit.prevent="searchPackages(true)">
          <div class="search-control"><label class="repository-search"><input v-model="search" type="search" aria-label="搜索依赖包" :placeholder="online ? '搜索包名或指定版本，如 numpy==2.3.5' : '搜索包名、版本、来源或标签'" /></label><button type="submit" class="button primary"><Search :size="15"/>搜索</button></div>
          <button type="button" role="switch" :aria-checked="!!networking" :disabled="!settings?.autoPull || !ready"
            :title="!settings?.autoPull ? '请在仓库设置允许自动拉取' : '在列表中补充上游版本'"
            class="network-toggle" @click="online = !online"><span aria-hidden="true"></span>联网搜索</button>
          <select v-model="tagFilter" aria-label="按标签筛选"><option value="">全部标签</option><option v-for="tag in tagOptions" :key="tag" :value="tag">{{ tag }}</option></select>
          <select v-model="kind" aria-label="资源类型"><option value="">全部类型</option><option value="WHEEL">Wheel</option><option value="SDIST">源码包</option></select>
          <select v-model="platform" aria-label="筛选架构"><option value="">全部架构</option><option value="x86">x86_64 与通用</option><option value="arm">ARM64 与通用</option></select>
          <button type="button" class="button secondary" aria-label="上传依赖包" :disabled="!ready || uploading || scanning" title="支持 .whl、.tar.gz 和源码 ZIP，单文件最大 500 MiB" @click="picker?.click()"><Upload :size="15"/>上传依赖包</button>
          <input ref="picker" type="file" accept=".whl,.tar.gz,.zip" multiple hidden aria-label="选择依赖包文件" @change="upload" />
          <input type="file" accept=".zip" ref="wheelPicker" hidden aria-label="选择 Wheel ZIP" @change="transferWheel('import')" />
        </form>
        <div class="catalog-summary">
          <button v-if="tagFilter" class="text-button" @click="tagFilter = ''">清除标签 · {{ tagFilter }} ×</button>
          <span class="help" role="status">{{ names.length }} 个包 {{ onlineBusy ? ' · 正在查询上游包名…' : remoteNames.length ? ' · 包含上游匹配项' : '' }}{{ remoteNames.length === 100 ? ' · 最多展示 100 个上游包名' : '' }}</span>
          <button v-if="selection.length" class="text-button" @click="selection = []">清空选择</button>
          <button class="text-button" :disabled="!ready || uploading || scanning || !selection.length" title="勾选本地 Wheel 后可跨页导出，单批最多 1 GiB" @click="transferWheel('export')"><Download :size="15"/>导出 Wheel ZIP（{{ selection.length }}）</button>
        </div>
        <div v-if="buildJob" class="build-status" role="status">
          <strong>{{ buildJob.fileName }} · {{ buildJob.platform }}</strong>
          <span v-if="building">正在准备构建依赖并生成 Wheel…</span>
          <template v-else>
            <span :class="{ 'danger-text': buildJob.state === 'FAILED' }">{{ buildJob.state === 'SUCCESS' ? '已入库' : '构建失败' }} · {{ buildJob.message }}</span>
            <button class="text-button" @click="buildJob = undefined">关闭</button>
          </template>
        </div>
        <StatusNotice v-if="onlineError" variant="warning" :message="onlineError"/>
        <form v-if="migrationOpen" id="cache-migration-form" class="form-stack repository-migration" @submit.prevent="startMigration">
          <h3>整理旧版 uv 缓存</h3>
          <p class="help">旧缓存占用 {{ bytes(settings?.legacyCacheBytes || 0) }}，全部校验通过后自动删除旧缓存。校验失败时保留旧缓存。</p>
          <p class="help">读取当前仓库的 cache 目录，校验原始来源摘要和包内文件后重建标准 Wheel 并登记索引。全程断网，不清理新版安装缓存和运行环境。已存在资源自动跳过，不同摘要分别保存，无法校验的条目单独报告。</p>
          <label>迁移运行镜像<input v-model="migrationImage" required :disabled="migrating" placeholder="服务器上已导入的 Python 运行镜像" /></label>
          <p class="help">重建后的 Wheel 使用新摘要，通过来源映射与原锁文件关联；不会修改服务的 uv.lock。</p>
          <div><button class="button primary" :disabled="!ready || !migrationImage || migrationActive || migrating">{{ migrating ? '提交中…' : '整理并清理旧缓存' }}</button></div>
        </form>
        <StatusNotice v-if="migrationFailure" variant="error" :message="migrationFailure" />
        <StatusNotice v-if="migrations[0]?.state === 'PARTIAL'" variant="warning" message="请实施人员核对下列包名、版本和平台标签，从正式环境按目标架构（X86_64 或 ARM64）重新导出全依赖包（FULL）并在本环境重新发布。无法识别来源的缓存需人工核对。" />
        <article v-for="job in migrations.slice(0, 1).filter(item => item.state !== 'SUCCESS' || settings?.legacyCacheBytes)" :key="job.id" class="repository-job" aria-live="polite">
          <StatusNotice :variant="job.state === 'RUNNING' ? 'pending' : job.state === 'FAILED' ? 'error' : job.state === 'PARTIAL' ? 'warning' : 'success'" :message="job.message" />
          <p class="help">缓存迁移 · {{ job.image }}</p>
          <p v-if="job.result" class="help">新增 {{ job.result.imported }} · 已存在 {{ job.result.duplicate }} · 失败 {{ job.result.failed }} · 缺少可验证来源 {{ job.result.unreferenced }}</p>
          <details v-if="job.result?.errors?.length"><summary>查看未迁移明细</summary><ul><li v-for="(item, index) in job.result.errors" :key="index"><span class="badge">{{ issuePlatform(item.fileName || item.entry) }}</span> <code>{{ item.fileName || item.entry }}</code>：{{ item.reason }}</li></ul></details>
        </article>
        <StatusNotice v-if="dirty" variant="warning" message="请先保存仓库设置，再上传资源或提交检测。" />
        <StatusNotice v-if="uploading" variant="pending" :message="uploadMessage" />
        <StatusNotice v-if="uploadErrors.length" variant="error" title="以下文件未能入库"><template #detail><ul><li v-for="message in uploadErrors" :key="message">{{ message }}</li></ul></template></StatusNotice>
        <div v-if="rows.length" ref="tableTop" class="catalog-results"><div class="table-wrap catalog-table">
          <table>
            <thead><tr>
              <th><input type="checkbox" aria-label="全选筛选出的 Wheel" :checked="allVisible" :indeterminate="!allVisible && visibleWheels.some(item => selection.includes(item.id))" :disabled="!visibleWheels.length" @change="toggleFiles(visibleWheels)" /></th>
              <th>包名</th><th>版本 <small>点击查看文件 · 绿点表示本地已有</small></th><th>标签 <small>点击筛选</small></th>
            </tr></thead>
            <tbody>
              <template v-for="group in rows" :key="group.name">
                <tr :class="{ 'open-row': expanded === group.name }">
                  <td><input v-if="group.wheels.length" type="checkbox" :aria-label="'选择包 ' + group.name"
                    :checked="group.wheels.every(item => selection.includes(item.id))"
                    :indeterminate="group.wheels.some(item => selection.includes(item.id)) && !group.wheels.every(item => selection.includes(item.id))"
                    @change="toggleFiles(group.wheels)" /></td>
                  <td><strong>{{ group.name }}</strong></td>
                  <td>
                    <div class="versions">
                      <button v-for="version in group.visible" :key="version" class="version-number" :aria-expanded="expanded === group.name && selectedVersion === version"
                        :title="group.name + ' · ' + version + ' · ' + group.releases.get(version)?.length + ' 个文件'"
                        @click="showVersion(group.name,version)"><i v-if="group.releases.get(version)?.some(file => file.local)" aria-label="本地已有"></i>{{ version }}<small v-if="!group.wheelVersions.has(version)">源码</small></button>
                      <button v-if="group.numbers.length > 4" class="text-button" @click="allVersions.has(group.name) ? allVersions.delete(group.name) : allVersions.add(group.name)">
                        {{ allVersions.has(group.name) ? '收起版本' : '另 ' + (group.numbers.length - 4) + ' 个版本' }}
                      </button>
                      <span v-if="group.external && unavailable.get(group.name)" class="help">部分源不可用 · {{ unavailable.get(group.name) }}</span>
                      <span v-if="group.fetching" class="help">查询版本中…</span>
                      <button v-else-if="group.external && remoteErrors.has(group.name)" class="text-button" @click="loadPage">查询失败，重试</button>
                      <template v-else-if="!group.wheelVersions.size && kind !== 'SDIST'">
                        <button v-if="group.otherPlatform" class="text-button" @click="revealAlternatives(group.name, 'platform')">当前架构无 Wheel，查看全部架构</button>
                        <button v-else-if="kind === 'WHEEL' && group.hasSources" class="text-button" @click="revealAlternatives(group.name, 'kind')">仅有源码，查看版本</button>
                        <span v-else-if="group.numbers.length" class="help">点击版本构建 Wheel</span>
                        <template v-else>
                          <span class="help">{{ pinnedVersion ? pinnedVersion + " · " : "" }}未找到可验证的 Wheel 或源码</span>
                          <button class="text-button" @click="loadAgain(group.name)">重新查询</button>
                          <button class="text-button" @click="similarNames(group.name)">查找相近包名</button>
                        </template>
                      </template>
                      <template v-else-if="!group.numbers.length">
                        <span class="help">暂无可验证的源码包</span>
                        <button v-if="group.hasWheels" class="text-button" @click="revealAlternatives(group.name, 'kind')">查看 Wheel</button>
                        <button v-else class="text-button" :disabled="!ready || uploading || scanning" @click="picker?.click()">上传依赖包</button>
                      </template>
                    </div>
                  </td>
                  <td><div class="origin-list">
                    <button v-if="group.local.length" class="badge local-tag" :aria-pressed="tagFilter === '本地'" :title="group.local.length + ' 个本地文件'" @click="filterTag('本地')">本地 · {{ bytes(group.size) }}</button>
                    <button v-for="label in group.from" :key="label" class="badge" :aria-pressed="tagFilter === label" @click="filterTag(label)">{{ label }}{{ label === '外部查询' && group.sites ? ' · ' + group.sites : '' }}</button>
                  </div></td>
                </tr>
                <tr v-if="expanded === group.name && group.files.length" class="release-files">
                  <td colspan="4">
                    <div class="file-heading"><strong>{{ group.name }} · {{ selectedVersion }}</strong><span class="help">{{ group.files.length }} 个文件</span>
                      <button class="text-button" @click="expanded = ''">收起详情</button></div>
                    <p v-if="!group.wheelVersions.has(selectedVersion)" class="help">源码仅用于内部构建。生成的 Wheel 关联源码 SHA-256，供项目锁定依赖使用。</p>
                    <div v-for="file in group.files" :key="file.sha256 + file.fileName" class="catalog-file">
                      <input v-if="file.local?.type === 'WHEEL'" v-model="selection" type="checkbox" :value="file.sha256" :aria-label="'选择 ' + file.fileName" />
                      <span v-else></span>
                      <div>
                        <strong class="repository-filename">{{ file.fileName }}</strong>
                        <div class="help">{{ file.tags }} <span v-if="file.remote?.requiresPython || file.local?.requiresPython"> · Python {{ file.remote?.requiresPython || file.local?.requiresPython }}</span></div>
                        <div v-if="file.local" class="help">入库来源 · {{ originLabel(file.local.origin) }}{{ file.local.origin === 'COLLECTED' ? '（原始站点未记录）' : '' }} {{ file.local.uploadedAt ? ' · ' + new Date(file.local.uploadedAt).toLocaleString() : '' }}</div>
                        <div v-if="file.local?.origin.startsWith('UPSTREAM@')" class="help">下载 · {{ file.local.origin.split('@')[2] || file.local.origin.split('@')[1] }}</div>
                        <div v-if="file.remote" class="help">索引 · {{ file.remote.indexes || group.sites }}　首选下载 · {{ file.remote.downloadHost }}</div>
                        <div v-if="file.remote?.conflict" class="danger-text">同名文件在各源的摘要不同，请核对 SHA-256 后选择。</div>
                        <details v-if="file.local?.sourceHashes?.length" class="help"><summary>构建来源 SHA-256</summary><div v-for="hash in file.local.sourceHashes" :key="hash">{{ hash }}</div></details>
                        <div v-if="file.local?.type === 'SDIST' || file.remote?.sourceVersion" class="source-build">
                          <template v-if="admin">
                            <select v-model="buildTarget" aria-label="构建架构" :disabled="building">
                              <option value="linux/amd64">X86_64</option><option value="linux/arm64">ARM64</option>
                            </select>
                            <button class="button primary" :disabled="building || uploading || scanning || !ready" @click="buildSource(file)">构建 Wheel</button>
                          </template>
                          <span v-else class="help">管理员可从源码构建 Wheel</span>
                        </div>
                        <details class="help"><summary>SHA-256 · {{ file.sha256.slice(0,12) }}…</summary><code>{{ file.sha256 }}</code></details>
                      </div>
                      <template v-if="file.local">
                        <div>{{ bytes(file.local.size) }}<div class="help">{{ ['CACHE_REBUILT','BUILT'].includes(file.local.origin) ? '仅内部' : '本地已有' }}</div></div>
                        <div class="row-actions">
                          <a class="icon-button" :href="'/api/v2' + endpoint + '/packages/' + file.sha256 + '/download'" :aria-label="'下载 ' + file.fileName" title="下载"><Download :size="16"/></a>
                          <button class="icon-button danger-text" :disabled="!!deleting || uploading || active || migrationActive || scanning" :aria-label="'删除 ' + file.fileName" title="删除" @click="remove(file.local)"><Trash2 :size="16"/></button>
                        </div>
                      </template>
                      <template v-else-if="file.remote"><span class="help">上游</span><button class="button secondary" :disabled="!networking || uploading || scanning" @click="transferWheel('pull',file.remote)">{{ file.remote.sourceVersion ? '收录源码' : '加入仓库' }}</button></template>
                    </div>
                  </td>
                </tr>
              </template>
            </tbody>
          </table>
          </div>
          <nav v-if="names.length > 10" class="catalog-pages" aria-label="依赖包分页">
            <span class="help">第 {{ (page-1)*pageSize+1 }}–{{ Math.min(page*pageSize,names.length) }} 个，共 {{ names.length }} 个包</span>
            <select v-model.number="pageSize" aria-label="每页包数"><option v-for="n in [10,20,50]" :key="n" :value="n">{{ n }} 个 / 页</option></select>
            <div class="page-links">
              <button aria-label="上一页" :disabled="page === 1" @click="changePage(page-1)"><ChevronLeft :size="16"/></button>
              <template v-for="n in pageLinks" :key="n">
                <button v-if="n > 0" :aria-label="'第 ' + n + ' 页'" :aria-current="page === n ? 'page' : undefined" @click="changePage(n)">{{ n }}</button>
                <span v-else aria-hidden="true">…</span>
              </template>
              <button aria-label="下一页" :disabled="page === pages" @click="changePage(page+1)"><ChevronRight :size="16"/></button>
            </div>
          </nav>
        </div>
        <div v-else-if="onlineBusy" class="empty-state">正在获取上游包名目录…</div>
        <div v-else class="empty-state repository-empty"><Package :size="28"/><h3>{{ resources.length || keyword ? '没有匹配的依赖包' : '仓库中还没有依赖资源' }}</h3><p>{{ resources.length || keyword ? '尝试其他包名或清除筛选条件。' : settings?.configured ? '发布时会自动收集所需的 Wheel。也可以上传资源或迁移历史缓存。' : '首次受管 Python 发布会自动建仓，也可以指定存储目录。' }}</p></div>
      </div>

      <div v-else id="repository-check-panel" class="repository-checks">
        <div class="panel-heading package-heading">
          <div><h3>检查离线发布</h3><p class="help">选择服务、版本和目标架构，在运行镜像内断网试装依赖，列出缺失或不兼容的包。不会启动服务或修改线上版本。</p></div>
          <button class="button secondary" @click="checking = false">返回依赖包</button>
        </div>
        <form class="repository-check-form" @submit.prevent="startCheck">
          <label>服务<select v-model="configId" aria-label="服务" required :disabled="submitting"><option value="">选择 Python 服务</option><option v-for="project in projects" :key="project.id" :value="String(project.id)">{{ project.name }}</option></select></label>
          <label>目标版本<select v-model="releaseId" aria-label="目标版本" required :disabled="projectLoading || !projectPython || submitting"><option value="">{{ projectLoading ? '正在读取版本…' : '选择版本' }}</option><option v-for="release in releases" :key="release.id" :value="String(release.id)">{{ release.version }}</option></select></label>
          <label>目标架构<select v-model="targetPlatform" :disabled="submitting"><option value="">跟随服务器</option><option value="linux/amd64">X86_64</option><option value="linux/arm64">ARM64</option></select></label>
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
          <p>{{ job.message }}</p><p class="help repository-filename">{{ job.image }} · {{ job.targetPlatform || "跟随服务器" }}<template v-if="job.result?.runtime"> · Python {{ job.result.runtime.python }} · {{ job.result.runtime.machine }}</template><template v-if="job.result?.checked != null"> · 已检查 {{ job.result.checked }} 项</template></p>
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
.catalog-actions, .catalog-summary, .catalog-pages, .versions, .file-heading, .network-toggle, .version-number { display:flex; align-items:center; flex-wrap:wrap; gap:8px; }
.catalog-summary { padding:12px 0; }
.catalog-summary > span, .file-heading > span { margin-right:auto; }
.source-build,.build-status { display:flex; align-items:center; gap:10px; flex-wrap:wrap; margin:10px 0; }
.source-build select { width:auto; }
.build-status { padding:12px; background:#f6f9ff; overflow-wrap:anywhere; }
.catalog-results { min-width:0; scroll-margin-top:76px; }
.catalog-pages { justify-content:flex-end; border-top:1px solid var(--line); padding:16px 0 0; gap:14px; }
.catalog-pages .help { margin-right:auto; font-variant-numeric:tabular-nums; }
.catalog-pages select { width:auto; height:32px; padding:0 9px; font-size:12px; }
.page-links,.origin-list { display:flex; align-items:center; gap:5px; flex-wrap:wrap; }
.page-links button,.page-links span { display:grid; place-items:center; min-width:32px; height:32px; font-size:13px; font-variant-numeric:tabular-nums; }
.page-links button { cursor:pointer; border:1px solid var(--line); border-radius:7px; color:inherit; background:white; }
.page-links button:hover:enabled { border-color:var(--blue); color:var(--blue); }
.page-links button[aria-current],.page-links button[aria-current]:hover { background:var(--blue); color:white; border-color:var(--blue); }
.page-links button:disabled { color:var(--muted); background:#f5f7fb; cursor:not-allowed; }
.origin-list .badge { border:1px solid transparent; cursor:pointer; white-space:normal; overflow-wrap:anywhere; font-size:11px; }
.origin-list .local-tag { color:#116b52; background:#e4f6ef; }
.origin-list .badge:hover,.origin-list .badge[aria-pressed=true] { border-color:currentColor; }
.version-number small { color:#945200; background:#fff4da; padding:1px 4px; border-radius:3px; }
.repository-content .catalog-table td { vertical-align:middle; padding-block:12px; }
.search-control { display:flex; flex:1 1 310px; min-width:0; }
.search-control .repository-search { border-radius:7px 0 0 7px; min-width:0; }
.search-control .repository-search:focus-within { border-color:var(--blue); box-shadow:0 0 0 2px #305bdb18; }
.search-control input:focus { box-shadow:none; outline:none; }
.search-control .button { border-radius:0 7px 7px 0; height:auto; }
@media (max-width:480px) {
  .page-links { gap:3px; }
  .page-links button,.page-links span { min-width:28px; padding:0 3px; }
  .page-links span { min-width:12px; }
}
.network-toggle { border:0; background:none; color:inherit; font:inherit; cursor:pointer; padding:8px 2px; }
.network-toggle:disabled { opacity:.55; cursor:not-allowed; }
.network-toggle span { width:32px; height:18px; padding:3px; border-radius:12px; background:#97a3b7; }
.network-toggle span::before { content:""; display:block; width:12px; height:12px; border-radius:50%; background:white; }
.network-toggle[aria-checked=true] span { background:var(--primary,#305bdb); }
.network-toggle[aria-checked=true] span::before { transform:translateX(14px); }
.catalog-table table { min-width:720px; }
.catalog-table th:first-child { width:40px; }
.catalog-table th:nth-child(2) { width:22%; }
.catalog-table th:nth-child(3) { width:45%; }
.catalog-table th small { margin-left:6px; font-weight:normal; }
.catalog-table td { overflow-wrap:anywhere; white-space:normal; }
.versions { gap:6px; max-height:215px; overflow:auto; padding:3px; }
.version-number { border:1px solid var(--line); background:transparent; font:inherit; font-variant-numeric:tabular-nums; border-radius:5px; color:var(--primary,#305bdb); padding:4px 9px; cursor:pointer; gap:5px; }
.version-number i { width:6px; height:6px; border-radius:50%; background:#158361; }
.version-number:hover,.version-number[aria-expanded=true] { background:#e5edff; border-color:currentColor; }
.catalog-table .open-row td, .catalog-table .release-files td { background:#f6f9ff; }
.catalog-file { display:grid; grid-template-columns:18px minmax(0,1fr) 120px 108px; align-items:center; gap:14px; border-top:1px solid var(--line); padding:12px 4px; }
.catalog-file summary { cursor:pointer; }
.file-heading { padding:0 4px 10px; }
.repository-content input[type="checkbox"] { width: 16px; height: 16px; }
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
.pip-index { overflow-wrap: anywhere; padding: 18px 0; border-top: 1px solid var(--line); }
.pip-row, .pip-actions, .pip-title { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.pip-row { justify-content: space-between; gap: 16px; }
.pip-index .help { margin: 7px 0 0; }
.pip-secret, #pip-help { margin-top: 16px; padding: 15px; border: 1px solid var(--line); border-radius: 8px; }
.pip-secret .pip-actions { margin-top: 10px; }
.pip-secret input { flex: 1 1 320px; min-width: 0; font-family: monospace; }
.pip-index pre { white-space: pre-wrap; overflow-wrap: anywhere; }
.package-heading { margin-bottom: 18px; flex-wrap: wrap; }
.repository-checkbox { display: flex; flex-direction: row; align-items: center; gap: 10px; }
.repository-checkbox input { width: 16px; height: 16px; flex: 0 0 16px; margin: 0; padding: 0; }
.repository-save { display: flex; align-items: center; gap: 12px; }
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
@media (max-width: 700px) { .repository-summary { grid-template-columns: 1fr 1fr; } .repository-overview, .repository-content { padding: 16px; } .repository-toolbar > .search-control { flex-basis: 100%; } .repository-toolbar > button { flex: 1; } .repository-check-form { grid-template-columns: 1fr; } .repository-check-form .repository-image { grid-column: auto; } .repository-settings-toggle > .help { display: none; } }
@media (prefers-reduced-motion: reduce) { .repository-settings-toggle svg { transition: none; } }
</style>
