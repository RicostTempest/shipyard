<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { Copy } from "@lucide/vue";
import { renderProjectCommand, type CommandProfile } from "../project-command";
import type { Artifact } from "../types";
const props = defineProps<{
  profile: CommandProfile;
  code: string;
  roots: { javaRoot: string; pythonRoot: string };
  artifacts: Artifact[];
  rawCommand?: string;
  rawHint?: string;
}>();
const artifactOverride = ref("");
const available = computed(() =>
  props.artifacts
    .filter((a) =>
      props.profile.runtime === "JAVA"
        ? /\.jar$/i.test(a.name)
        : /\.(whl|tar|tar\.gz|tgz)$/i.test(a.name),
    )
    .sort((a, b) => b.id - a.id),
);
const latest = computed(() => available.value[0]);
const artifactDefault = computed(() => {
  const root =
    props.profile.runtime === "JAVA"
      ? props.roots.javaRoot
      : props.roots.pythonRoot;
  return latest.value
    ? `${root.replace(/\/+$/, "")}/sources/${latest.value.name}`
    : "";
});
const artifact = computed(
  () => artifactOverride.value || artifactDefault.value,
);
const rendered = computed(() => {
  if (props.rawCommand !== undefined) {
    return { command: props.rawCommand.trim(), error: "请先填写启动命令。", secrets: 0 };
  }
  return renderProjectCommand(props.profile, {
    code: props.code,
    ...props.roots,
    artifact: artifact.value,
  });
});
const copied = ref(false);
const copyError = ref("");
const commandField = ref<HTMLTextAreaElement>();
watch(
  () => rendered.value.command,
  () => {
    copied.value = false;
    copyError.value = "";
  },
);
watch(
  () => props.profile.runtime,
  () => {
    artifactOverride.value = "";
  },
);
async function copy() {
  copied.value = false;
  copyError.value = "";
  try {
    if (navigator.clipboard?.writeText)
      await navigator.clipboard.writeText(rendered.value.command);
    else {
      commandField.value?.focus();
      commandField.value?.select();
      if (!document.execCommand("copy"))
        throw new Error("clipboard unavailable");
    }
    copied.value = true;
  } catch {
    commandField.value?.focus();
    commandField.value?.select();
    copyError.value = "已选中命令，请按 Ctrl+C 复制。";
  }
}
</script>
<template>
  <section class="project-command full" aria-label="服务器完整启动命令">
    <div class="project-command-header">
      <strong>服务器启动命令</strong>
      <button
        type="button"
        class="button"
        :disabled="!rendered.command"
        @click="copy"
      >
        <Copy :size="14" />{{ copied ? "已复制" : "复制命令" }}
      </button>
    </div>
    <label v-if="rawCommand === undefined"
      >资源包绝对路径
      <input
        :value="artifact"
        @input="
          artifactOverride = ($event.target as HTMLInputElement).value;
          copied = false;
        "
        placeholder="选择已上传的资源包，或填写服务器 sources 下的完整路径"
      />
    </label>
    <select
      v-if="rawCommand === undefined && available.length > 1"
      aria-label="选择服务器资源包"
      :value="artifact"
      @change="
        artifactOverride = ($event.target as HTMLSelectElement).value;
        copied = false;
      "
    >
      <option
        v-for="item in available"
        :key="item.id"
        :value="`${(profile.runtime === 'JAVA' ? roots.javaRoot : roots.pythonRoot).replace(/\/+$/, '')}/sources/${item.name}`"
      >
        {{ item.name }}
      </option>
    </select>
    <textarea
      v-if="rendered.command"
      ref="commandField"
      :value="rendered.command"
      readonly
      spellcheck="false"
      rows="10"
      :aria-label="rawCommand === undefined ? '可复制的完整 Bash 命令' : '可复制的启动指令'"
      @focus="copied = false"
    />
    <p v-else class="help" role="status">{{ rendered.error }}</p>
    <p v-if="rawCommand !== undefined" class="help">{{ rawHint }}</p>
    <p v-else class="help">
      随当前参数实时生成；在服务器 Bash
      中执行会重新部署并启动所选资源包。资源包必须已在上述路径，参数修改仍需保存才影响平台发布。<template
        v-if="rendered.secrets"
        >敏感参数在执行时逐项输入，不写入命令或终端历史。</template
      >
    </p>
    <p v-if="copyError" class="help" role="status">{{ copyError }}</p>
  </section>
</template>
<style scoped>
.project-command {
  display: grid;
  gap: 10px;
  min-width: 0;
}
.project-command-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
.project-command-header strong {
  font-size: 13px;
}
.project-command-header .button {
  padding: 5px 9px;
  font-size: 12px;
}
.project-command textarea {
  min-height: 160px;
  max-height: 360px;
  resize: vertical;
  font-family: "IBM Plex Mono", monospace;
  font-size: 12px;
  line-height: 1.65;
  white-space: pre;
  overflow: auto;
}
.project-command .help {
  margin: 0;
}
</style>
