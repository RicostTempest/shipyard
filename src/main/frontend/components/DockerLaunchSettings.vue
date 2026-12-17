<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { api, errorText, json } from "../api";
import type { DockerImage } from "../types";
import ImageArchivePicker from "./ImageArchivePicker.vue";
import StatusNotice from "./StatusNotice.vue";

type RunOptions = { image: string; flags: string[]; args: string[] };
type ImportJob = { id: string; state: "RUNNING" | "SUCCESS" | "FAILED"; message: string; output?: string };
const props = defineProps<{ showUpload?: boolean; allowUpload?: boolean }>();
const emit = defineEmits<{ imageImported: [selected: boolean]; busy: [value: boolean] }>();
const uploadSection = ref<HTMLDetailsElement>();
const uploadOpen = ref(!!props.showUpload);
const command = defineModel<string>({ required: true });
const initial = command.value;
const images = ref<DockerImage[]>([]);
const image = ref("");
const importedReferences = ref<string[]>([]);
const name = ref("");
const ports = ref("");
const volumes = ref("");
const environment = ref("");
const selectedArchive = ref<File>();
const restart = ref("");
const advancedFlags = ref("[]");
const containerArgs = ref("[]");
const pastedCommand = ref("");
const error = ref("");
const imageError = ref("");
const imageStatus = ref("");
const importing = ref(false);
const loading = ref(false);
const mapping = ref(false);
const unresolvedInitial = ref(false);
const transferBusy = computed(() => importing.value || mapping.value);
watch(transferBusy, (value) => emit("busy", value), { flush: "sync" });
watch([image, importedReferences], ([selected, references]) => emit("imageImported", references.includes(selected.trim())));
const controller = new AbortController();
let disposed = false;
onBeforeUnmount(() => { disposed = true; controller.abort(); });

const lines = (value: string) => value.split(/\r?\n/).map((item) => item.trim()).filter(Boolean);
function tokens(value: string): string[] {
  const parsed: unknown = JSON.parse(value || "[]");
  if (!Array.isArray(parsed) || !parsed.every((item) => typeof item === "string")) {
    throw new Error("高级参数与容器命令需要填写字符串数组");
  }
  return parsed;
}
function quote(value: string) {
  if (value.includes("\n") || value.includes("\r")) throw new Error("Docker 参数不能包含换行");
  return /^[a-zA-Z0-9_.,:=/@+%~-]+$/.test(value) ? value : `"${value.replaceAll("\\", "\\\\").replaceAll('"', '\\"')}"`;
}
const preview = computed(() => {
  if (!image.value.trim()) return { text: "", error: "" };
  try {
    const flags = tokens(advancedFlags.value);
    const args = tokens(containerArgs.value);
    const options = [
      ...(name.value ? [`--name=${name.value.trim()}`] : []),
      ...lines(ports.value).map((item) => `--publish=${item}`),
      ...lines(volumes.value).map((item) => `--volume=${item}`),
      ...lines(environment.value).map((item) => `--env=${item}`),
      ...(restart.value ? [`--restart=${restart.value}`] : []),
      ...flags,
    ];
    return { text: ["docker", "run", ...options, image.value.trim(), ...args].map(quote).join(" "), error: "" };
  } catch (failure) {
    return { text: "", error: errorText(failure) };
  }
});
watch(preview, (value) => {
  if (!mapping.value && !unresolvedInitial.value) command.value = value.text;
}, { flush: "sync" });

async function loadImages() {
  loading.value = true;
  imageError.value = "";
  try {
    images.value = await api<DockerImage[]>("/docker-images", { signal: controller.signal });
  } catch (failure) {
    if (!disposed) imageError.value = errorText(failure);
  } finally {
    loading.value = false;
  }
}

function populate(options: RunOptions) {
  image.value = options.image;
  const left: string[] = [];
  const published: string[] = [];
  const mounted: string[] = [];
  const variables: string[] = [];
  name.value = "";
  restart.value = "";
  for (let index = 0; index < options.flags.length; index++) {
    const flag = options.flags[index];
    const match = flag.match(/^(--name|--publish|-p|--volume|-v|--env|-e|--restart)(?:=(.*))?$/)
      ?? flag.match(/^(-p|-v|-e)([^=].*)$/);
    if (!match) { left.push(flag); continue; }
    const value = match[2] ?? options.flags[++index];
    if (match[1] === "--name") name.value = value;
    else if (match[1] === "--restart") restart.value = value;
    else if (match[1] === "-p" || match[1] === "--publish") published.push(value);
    else if (match[1] === "-e" || match[1] === "--env") variables.push(value);
    else mounted.push(value);
  }
  ports.value = published.join("\n");
  volumes.value = mounted.join("\n");
  environment.value = variables.join("\n");
  advancedFlags.value = JSON.stringify(left);
  containerArgs.value = JSON.stringify(options.args);
}

async function mapRun(raw = pastedCommand.value, fromSaved = false) {
  if (!raw.trim() || mapping.value || importing.value) return;
  mapping.value = true;
  error.value = "";
  try {
    const options = await api<RunOptions>("/docker-run-options/parse", {
      ...json("POST", { command: raw }), signal: controller.signal,
    });
    if (disposed) return;
    populate(options);
    unresolvedInitial.value = false;
    if (!fromSaved) {
      pastedCommand.value = "";
      command.value = preview.value.text;
    }
  } catch (failure) {
    if (disposed) return;
    error.value = errorText(failure);
    if (fromSaved) { unresolvedInitial.value = true; pastedCommand.value = raw; }
  } finally {
    mapping.value = false;
  }
}

async function importImage() {
  const archive = selectedArchive.value;
  if (!archive || importing.value || mapping.value) return;
  importing.value = true;
  imageStatus.value = "正在上传镜像归档…";
  imageError.value = "";
  const form = new FormData();
  form.append("file", archive);
  try {
    const job = await api<ImportJob>("/docker-images/imports", { method: "POST", body: form, signal: controller.signal });
    imageStatus.value = "服务器正在导入镜像…";
    for (let remaining = 180; remaining > 0 && !disposed; remaining--) {
      const jobs = await api<ImportJob[]>("/docker-images/imports", { signal: controller.signal });
      const latest = jobs.find(({ id }) => id === job.id);
      if (latest?.state === "FAILED") throw new Error(latest.message);
      if (latest?.state === "SUCCESS") {
        const loaded = [...new Set((latest.output ?? "").split(/\r?\n/)
          .map((line) => /^Loaded image(?: ID)?: (\S+)$/.exec(line.trim())?.[1])
          .filter((reference): reference is string => !!reference))];
        await loadImages();
        if (disposed) return;
        importedReferences.value = loaded;
        if (loaded.length === 1) {
          unresolvedInitial.value = false;
          image.value = loaded[0];
        } else if (!loaded.includes(image.value.trim())) {
          imageStatus.value = loaded.length ? `已导入 ${loaded.length} 个镜像。请在本地镜像中选择要使用的标签。` : "镜像已导入。请核对要使用的本地镜像。";
          return;
        }
        imageStatus.value = `已选中 ${image.value}。可保存配置并更新容器。`;
        return;
      }
      await new Promise((resolve) => setTimeout(resolve, 2000));
    }
    if (!disposed) imageStatus.value = "导入任务仍在执行，可在镜像仓库查看结果。";
  } catch (failure) {
    if (!disposed) imageError.value = errorText(failure);
    imageStatus.value = "";
  } finally {
    importing.value = false;
    selectedArchive.value = undefined;
  }
}

onMounted(() => {
  void loadImages();
  if (props.showUpload) uploadSection.value?.querySelector("summary")?.focus();
  if (initial) void mapRun(initial, true);
});
</script>

<template>
  <section class="docker-launch full" aria-label="Docker 启动配置">
    <div class="docker-launch-section">
      <h3>服务镜像</h3>
      <label>
        本地镜像<input v-model="image" required list="launch-image-options" placeholder="例如 order-service:1.2.0" @input="unresolvedInitial = false" />
        <datalist id="launch-image-options">
          <option v-for="item in images" :key="item.reference" :value="item.reference" />
        </datalist>
      </label>
      <details v-if="allowUpload" ref="uploadSection" class="docker-disclosure" :open="uploadOpen" @toggle="uploadOpen = ($event.target as HTMLDetailsElement).open">
        <summary>上传镜像归档</summary>
        <ImageArchivePicker v-model="selectedArchive" :active="uploadOpen" :disabled="transferBusy" @picked="imageError = ''" />
        <button v-if="selectedArchive || importing" type="button" class="button primary" :disabled="transferBusy" @click="importImage">{{ importing ? "正在导入镜像…" : "上传并导入" }}</button>
      </details>
      <StatusNotice v-if="imageError" variant="error" :message="imageError">
        <button type="button" class="button" :disabled="loading || importing" @click="loadImages">刷新镜像列表</button>
      </StatusNotice>
      <p v-if="imageStatus" class="help" role="status">{{ imageStatus }}</p>
    </div>
    <div class="docker-launch-section">
      <h3>容器配置</h3>
      <div class="docker-launch-grid">
        <label>容器名称<input v-model="name" placeholder="留空使用平台生成的名称" /></label>
        <label>重启策略<input v-model="restart" placeholder="例如 unless-stopped" /></label>
        <label>端口映射<textarea v-model="ports" rows="2" placeholder="每行一个，例如 8080:8080" /></label>
        <label>卷挂载<textarea v-model="volumes" rows="2" placeholder="每行一个，例如 /srv/data:/app/data" /></label>
        <label class="full">容器环境变量<textarea v-model="environment" rows="2" placeholder="每行一项，例如 TZ=Asia/Shanghai" /></label>
      </div>
      <details class="docker-disclosure" :open="!!error || undefined">
        <summary>从 docker run 命令映射参数</summary>
        <label>Docker run 命令<textarea v-model="pastedCommand" rows="3" placeholder="docker run -d --name order -p 8080:8080 order-service:1.2.0" /></label>
        <button type="button" class="button" :disabled="transferBusy || !pastedCommand.trim()" @click="mapRun()">{{ mapping ? "映射中…" : "映射到表单" }}</button>
        <span v-if="error" class="project-field-error" role="alert">{{ error }}</span>
      </details>
      <details class="docker-disclosure">
        <summary>高级参数</summary>
        <div class="docker-launch-grid">
          <label>其他 Docker 参数<textarea v-model="advancedFlags" rows="2" placeholder='["--network","host"]' /></label>
          <label>容器命令及参数<textarea v-model="containerArgs" rows="2" placeholder='["python","main.py"]' /></label>
        </div>
        <p class="help">每个参数使用一个 JSON 数组元素，保留参数中的空格。</p>
      </details>
      <p v-if="preview.error" class="project-field-error" role="alert">{{ preview.error }}</p>
    </div>
    <slot />
  </section>
</template>

<style scoped>
.docker-launch, .docker-launch-section { display: grid; gap: 12px; min-width: 0; }
.docker-launch-section { padding: 16px; border: 1px solid var(--line); border-radius: 8px; }
.docker-launch-section h3 { margin: 0; font-size: 14px; }
.docker-launch-section p { margin: 0; }
.docker-launch-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
.docker-disclosure { min-width: 0; }
.docker-disclosure summary { cursor: pointer; font-size: 13px; }
.docker-disclosure[open] > :not(summary) { margin-top: 8px; }
@media (max-width: 600px) {
  .docker-launch-grid { grid-template-columns: minmax(0, 1fr); }
}
</style>
