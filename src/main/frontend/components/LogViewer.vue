<script setup lang="ts">
import { ref, onMounted, onBeforeUnmount, nextTick } from "vue";
import { Pause, Play, RefreshCw } from "@lucide/vue";
import { api, errorText } from "../api";
import Modal from "./Modal.vue";
import StatusNotice from "./StatusNotice.vue";
const props = defineProps<{ title: string; endpoint: string; inline?: boolean }>();
const emit = defineEmits<{ close: [] }>();
type Snapshot = {
  content: string;
  path: string;
  source: string;
  truncated: boolean;
  checkedAt: number;
};
const snapshot = ref<Snapshot>();
const error = ref("");
const busy = ref(false);
const paused = ref(false);
const follow = ref(true);
const output = ref<HTMLElement>();
let alive = true;
let timer: ReturnType<typeof setTimeout> | undefined;
let controller: AbortController | undefined;
function schedule() {
  if (timer !== undefined) clearTimeout(timer);
  if (alive && !paused.value && !document.hidden)
    timer = setTimeout(() => void refresh(), 2000);
}
async function refresh() {
  if (busy.value || !alive) return;
  if (timer !== undefined) clearTimeout(timer);
  busy.value = true;
  controller = new AbortController();
  try {
    const value = await api<Snapshot>(props.endpoint, {
      signal: AbortSignal.any([controller.signal, AbortSignal.timeout(12000)]),
    });
    if (!alive) return;
    snapshot.value = value;
    error.value = "";
    await nextTick();
    if (follow.value && output.value)
      output.value.scrollTop = output.value.scrollHeight;
  } catch (e) {
    if (alive) error.value = errorText(e);
  } finally {
    busy.value = false;
    schedule();
  }
}
function togglePause() {
  paused.value = !paused.value;
  if (timer !== undefined) clearTimeout(timer);
  if (!paused.value) void refresh();
}
function visibility() {
  if (document.hidden) {
    if (timer !== undefined) clearTimeout(timer);
  } else if (!paused.value) void refresh();
}
function scroll() {
  if (output.value)
    follow.value =
      output.value.scrollHeight -
        output.value.scrollTop -
        output.value.clientHeight <
      40;
}
async function resumeFollow() {
  follow.value = true;
  await nextTick();
  if (output.value) output.value.scrollTop = output.value.scrollHeight;
}
onMounted(() => {
  void refresh();
  document.addEventListener("visibilitychange", visibility);
});
onBeforeUnmount(() => {
  alive = false;
  if (timer !== undefined) clearTimeout(timer);
  controller?.abort();
  document.removeEventListener("visibilitychange", visibility);
});
</script>
<template>
  <component :is="inline ? 'div' : Modal" v-bind="inline ? { class: 'inline-log-viewer' } : { title: title + ' · 实时日志', wide: true }" @close="emit('close')">
    <div class="log-toolbar">
      <span class="log-live-state"
        ><span
          class="runtime-dot"
          :class="{ good: !paused && !error, bad: !!error }"
          aria-hidden="true"
        ></span
        >{{ paused ? "已暂停" : error ? "连接异常，将自动重试" : "实时跟随"
        }}<span class="muted">末尾 100 行 · 每 2 秒刷新</span></span
      >
      <div class="actions">
        <button class="button" @click="togglePause">
          <Play v-if="paused" :size="14" /><Pause v-else :size="14" />{{
            paused ? "继续" : "暂停"
          }}</button
        ><button
          class="icon-button"
          aria-label="刷新日志"
          :disabled="busy"
          @click="refresh"
        >
          <RefreshCw :size="15" />
        </button>
      </div>
    </div>
    <StatusNotice v-if="error" variant="error"
      >{{ error
      }}<span v-if="snapshot"
        >，当前保留上次成功读取的内容。</span
      ></StatusNotice
    >
    <code v-if="snapshot" class="editor-path log-source" :title="snapshot.path"
      >{{ snapshot.source === "CONTAINER" ? "容器" : "文件" }} ·
      {{ snapshot.path }}</code
    >
    <p v-if="snapshot?.truncated" class="help">
      仅显示末尾内容；超长日志最多读取 128 KiB。
    </p>
    <pre
      ref="output"
      class="live-log-output"
      tabindex="0"
      aria-label="日志内容"
      :aria-busy="busy"
      @scroll="scroll"
      >{{
        snapshot?.content ||
        (busy && !snapshot
          ? "正在读取日志…"
          : snapshot
            ? "暂无日志输出，等待新内容…"
            : "尚未读取到日志")
      }}</pre
    >
    <div class="log-footer">
      <span class="muted">{{
        snapshot
          ? "更新于 " +
            new Date(snapshot.checkedAt).toLocaleTimeString("zh-CN", {
              hour12: false,
            })
          : "只读预览，不影响服务运行"
      }}</span
      ><button v-if="!follow" class="text-button" @click="resumeFollow">
        回到最新输出
      </button>
    </div>
  </component>
</template>
