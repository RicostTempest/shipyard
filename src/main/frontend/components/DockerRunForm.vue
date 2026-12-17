<!-- @author xiesong @date 2026-11-22 @description 服务运行设置的本地镜像与 Docker 命令启动表单 -->
<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from "vue";
import { Play, RefreshCw } from "@lucide/vue";
import { api, errorText, json } from "../api";
import type { DockerImage, Runtime } from "../types";
import { notify } from "../ui";
import StatusNotice from "./StatusNotice.vue";

const props = defineProps<{ configId: number; disabled: boolean; linked: boolean }>();
const emit = defineEmits<{ changed: [] }>();
const mode = ref<"image" | "command">("image");
const images = ref<DockerImage[]>();
const image = ref("");
const command = ref("");
const failure = ref("");
const imageFailure = ref("");
const loading = ref(false);
const running = ref(false);
const lifecycle = new AbortController();
const available = computed(() => !props.disabled && !running.value && !props.linked);
const runCommand = computed(() => mode.value === "image" ? (image.value ? `docker run ${image.value}` : "") : command.value.trim());
const dirty = computed(() => !!(image.value || command.value));
defineExpose({ dirty, running });

async function loadImages() {
  if (loading.value) return;
  loading.value = true;
  imageFailure.value = "";
  try {
    images.value = await api<DockerImage[]>("/docker-images", {
      signal: AbortSignal.any([lifecycle.signal, AbortSignal.timeout(15000)]),
    });
    if (!images.value.some((row) => row.reference === image.value)) image.value = "";
  } catch (e) {
    if (!lifecycle.signal.aborted) imageFailure.value = errorText(e);
  } finally { loading.value = false; }
}

function opened(event: Event) {
  if ((event.currentTarget as HTMLDetailsElement).open && !images.value) void loadImages();
}

async function run() {
  if (!available.value || !runCommand.value) return;
  running.value = true;
  failure.value = "";
  try {
    const result = await api<Runtime>(`/configs/${props.configId}/runtime/docker-run`, {
      ...json("POST", { command: runCommand.value }),
      signal: AbortSignal.any([lifecycle.signal, AbortSignal.timeout(50000)]),
    });
    command.value = "";
    image.value = "";
    if (result.state === "RUNNING") notify("容器已启动并关联到此服务");
    else failure.value = `容器已关联，当前运行状态：${result.message}`;
  } catch (e) {
    if (!lifecycle.signal.aborted) failure.value = errorText(e);
  } finally {
    running.value = false;
    if (!lifecycle.signal.aborted) emit("changed");
  }
}

onBeforeUnmount(() => lifecycle.abort());
</script>

<template>
  <details class="runtime-advanced docker-run-settings" @toggle="opened">
    <summary>用 Docker 镜像或命令启动</summary>
    <form class="form-stack" @submit.prevent="run">
      <p class="help">Docker 在发布服务器上以后台模式启动本地镜像。创建后自动关联此服务，可在服务卡片启停和打开日志。</p>
      <StatusNotice v-if="linked" variant="info" message="服务已关联实例。如需创建新容器，请先停止并在下方解除关联。" />
      <label>启动方式
        <select v-model="mode" :disabled="running">
          <option value="image">选择本地镜像</option>
          <option value="command">输入 Docker 命令</option>
        </select>
      </label>
      <template v-if="mode === 'image'">
        <label>服务器镜像
          <select v-model="image" required :disabled="!available || loading || !images?.length">
            <option value="">{{ loading ? "正在读取镜像…" : "选择镜像" }}</option>
            <option v-for="item in images" :key="item.reference" :value="item.reference">{{ item.reference }}</option>
          </select>
        </label>
        <StatusNotice v-if="imageFailure" variant="error" :message="imageFailure" />
        <div class="actions">
          <button type="button" class="button secondary" :disabled="loading || running" @click="loadImages"><RefreshCw :size="15" />刷新镜像</button>
          <RouterLink to="/docker-images" class="text-button">镜像仓库</RouterLink>
        </div>
      </template>
      <label v-else>Docker 启动命令
        <textarea v-model="command" required rows="3" maxlength="8192" spellcheck="false" class="docker-command-input"
          placeholder="docker run --name web -p 8080:80 nginx:alpine" :disabled="!available" />
        <span class="help">可指定端口、挂载和环境变量。平台会启用后台模式，省略容器名称时使用 shipyard-service-{{ configId }}。</span>
      </label>
      <StatusNotice v-if="failure" variant="error" :message="failure" />
      <div class="actions">
        <button class="button primary" :disabled="!available || !runCommand"><Play :size="15" />{{ running ? "启动中…" : "启动容器" }}</button>
      </div>
    </form>
  </details>
</template>

<style scoped>
.docker-run-settings .form-stack { margin-top: 14px; }
.docker-run-settings .help { margin: 0; }
.docker-command-input { font-family: var(--mono); }
</style>
