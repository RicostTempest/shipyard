<script lang="ts">
// A file paste goes to the most recently opened or focused import zone.
const pasteTargets: symbol[] = [];
const namedPasteTargets = new Map<symbol, RegExp>();
</script>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from "vue";
import { Upload } from "@lucide/vue";
import { bytes } from "../api";
import StatusNotice from "./StatusNotice.vue";

const props = withDefaults(defineProps<{
  active?: boolean;
  disabled?: boolean;
  archiveLabel?: string;
  extensions?: string[];
  maxBytes?: number;
  pasteName?: RegExp;
}>(), {
  active: true,
  archiveLabel: "镜像归档",
  extensions: () => [".tar", ".tar.gz", ".tgz"],
  maxBytes: 4 * 1024 ** 3,
});
const model = defineModel<File>();
const emit = defineEmits<{ picked: [] }>();
const zone = ref<HTMLElement>();
const picker = ref<HTMLInputElement>();
const dragging = ref(false);
const error = ref("");
const target = Symbol("image-archive-picker");
const accepted = (file: File) => props.extensions.some(extension => file.name.toLowerCase().endsWith(extension));
const extensionHint = computed(() => props.extensions.join("、"));
const sizeHint = computed(() => props.maxBytes === 4 * 1024 ** 3 ? "4 GB" : bytes(props.maxBytes));

function removePasteTarget() {
  const index = pasteTargets.indexOf(target);
  if (index !== -1) pasteTargets.splice(index, 1);
  namedPasteTargets.delete(target);
}

function activate() {
  if (!props.active) return;
  removePasteTarget();
  pasteTargets.push(target);
  if (props.pasteName) namedPasteTargets.set(target, props.pasteName);
}

watch(() => props.active, (active) => {
  if (active) activate();
  else {
    removePasteTarget();
    dragging.value = false;
    error.value = "";
  }
});

function select(files: File[]) {
  if (props.disabled || !props.active || !files.length) return;
  emit("picked");
  error.value = "";
  model.value = undefined;
  if (files.length !== 1) {
    error.value = `每次只能导入一个${props.archiveLabel}。`;
    return;
  }
  const [file] = files;
  if (!accepted(file) || file.size === 0 || file.size > props.maxBytes) {
    error.value = `请选择非空的 ${extensionHint.value} ${props.archiveLabel}，最大 ${sizeHint.value}。`;
    return;
  }
  model.value = file;
}

function picked(event: Event) {
  const input = event.currentTarget as HTMLInputElement;
  select(Array.from(input.files ?? []));
  input.value = "";
}

function dragOver(event: DragEvent) {
  if (!event.dataTransfer?.types.includes("Files")) return;
  event.preventDefault();
  event.dataTransfer.dropEffect = props.disabled ? "none" : "copy";
  dragging.value = !props.disabled;
}

function dragLeave(event: DragEvent) {
  const destination = event.relatedTarget;
  if (destination instanceof Node && (event.currentTarget as Element).contains(destination)) return;
  dragging.value = false;
}

function dropped(event: DragEvent) {
  dragging.value = false;
  const files = Array.from(event.dataTransfer?.files ?? []);
  if (!files.length) return;
  event.preventDefault();
  activate();
  select(files);
}

function pasted(event: ClipboardEvent) {
  if (props.disabled || !props.active || event.defaultPrevented) return;
  const dialogs = document.querySelectorAll('[role="dialog"][aria-modal="true"]');
  const topDialog = dialogs[dialogs.length - 1];
  if (topDialog && !topDialog.contains(zone.value ?? null)) return;
  const focused = event.target;
  if (focused instanceof HTMLElement && (focused.isContentEditable || focused.closest("input, textarea"))) return;
  const clipboard = event.clipboardData;
  if (!clipboard) return;
  const files = Array.from(clipboard.files ?? []);
  if (!files.length) {
    for (const item of Array.from(clipboard.items ?? [])) {
      if (item.kind !== "file") continue;
      const file = item.getAsFile();
      if (file) files.push(file);
    }
  }
  if (!files.length) return;
  const focusInZone = focused instanceof Node && zone.value?.contains(focused);
  const focusedZone = focused instanceof Element && focused.closest(".image-archive-picker");
  const namedTarget = files.length === 1 && !focusedZone
    ? Array.from(namedPasteTargets.entries()).reverse().find(([, pattern]) => pattern.test(files[0].name))?.[0]
    : undefined;
  if ((namedTarget || pasteTargets[pasteTargets.length - 1]) !== target) return;
  if (!topDialog && !focusInZone && !files.some(accepted)) return;
  event.preventDefault();
  select(files);
}

onMounted(() => {
  activate();
  window.addEventListener("paste", pasted, true);
});
onBeforeUnmount(() => {
  removePasteTarget();
  window.removeEventListener("paste", pasted, true);
});
</script>

<template>
  <div ref="zone" class="image-archive-picker" @dragover="dragOver" @dragleave="dragLeave" @drop="dropped" @focusin="activate">
    <input
      ref="picker"
      type="file"
      hidden
      :accept="extensions.join(',')"
      :disabled="disabled"
      :aria-label="'选择' + archiveLabel"
      @change="picked"
    />
    <button
      type="button"
      class="queue-dropzone image-archive-dropzone"
      :class="{ 'is-dragging': dragging }"
      :disabled="disabled"
      @click="picker?.click()"
    >
      <Upload :size="19" aria-hidden="true" />
      <strong>点击选择、拖拽或粘贴{{ archiveLabel }}</strong>
      <span>{{ extensionHint }} · 最大 {{ sizeHint }}</span>
    </button>
    <p v-if="model" class="help image-archive-name" role="status">{{ model.name }} · {{ bytes(model.size) }}</p>
    <StatusNotice v-if="error" variant="error" :message="error" />
  </div>
</template>

<style scoped>
.image-archive-picker { display: grid; gap: 8px; min-width: 0; }
.image-archive-dropzone { min-height: 112px; width: 100%; }
.image-archive-name { margin: 0; overflow-wrap: anywhere; }
</style>
