<script setup lang="ts">
import { computed, ref } from "vue";
import { Plus, Search, Trash2, LockKeyhole, ArrowLeftRight, FolderOpen, ClipboardPaste } from "@lucide/vue";
import CredentialInput from "./CredentialInput.vue";
type Parameter = {
  name: string;
  label: string;
  defaultValue: string;
  value?: string | null;
  secret: boolean;
  required: boolean;
};
const props = defineProps<{ parameters: Parameter[]; valuesOnly?: boolean; importing?: boolean }>();
const emit = defineEmits<{ add: []; nacos: []; remove: [index: number]; importEnv: [source: "file" | "text"] }>();
const search = ref("");
const tableScroll = ref<HTMLElement>();
const scrollPosition = ref(0);
function syncScroll() {
  const element = tableScroll.value;
  if (!element) return;
  const distance = element.scrollWidth - element.clientWidth;
  scrollPosition.value =
    distance > 0 ? (element.scrollLeft / distance) * 100 : 0;
}
function moveScroll(event: Event) {
  const element = tableScroll.value;
  if (!element) return;
  scrollPosition.value = Number((event.target as HTMLInputElement).value);
  element.scrollLeft =
    ((element.scrollWidth - element.clientWidth) * scrollPosition.value) / 100;
}
const rows = computed(() => {
  const query = search.value.trim().toLowerCase();
  return props.parameters
    .map((parameter, index) => ({ parameter, index }))
    .filter(
      ({ parameter }) =>
        !query ||
        `${parameter.name} ${parameter.label}`.toLowerCase().includes(query),
    );
});
const overrides = computed(
  () =>
    props.parameters.filter((p) => p.value != null && p.value !== "").length,
);
</script>
<template>
  <section class="parameter-editor" aria-label="启动参数管理">
    <header class="parameter-toolbar">
      <div class="parameter-title">
        <h3>启动参数</h3>
        <span class="parameter-count">{{ parameters.length }}</span>
      </div>
      <div v-if="!valuesOnly" class="parameter-toolbar-actions">
        <button type="button" class="button" aria-haspopup="dialog" :disabled="importing" @click="emit('importEnv', 'file')">
          <FolderOpen :size="15" aria-hidden="true" />选择服务器文件
        </button>
        <button type="button" class="button" aria-haspopup="dialog" :disabled="importing" @click="emit('importEnv', 'text')">
          <ClipboardPaste :size="15" aria-hidden="true" />粘贴参数文本
        </button>
        <button type="button" class="button" @click="emit('nacos')">
          添加 Nacos 模板
        </button>
        <button
          type="button"
          class="button primary"
          @click="
            search = '';
            emit('add');
          "
        >
          <Plus :size="15" />添加参数
        </button>
      </div>
    </header>
    <div class="parameter-filterbar">
      <label class="parameter-search"
        ><Search :size="15" aria-hidden="true" /><input
          v-model="search"
          type="search"
          aria-label="搜索启动参数"
          placeholder="搜索参数名或显示名称"
      /></label>
      <span class="parameter-summary"
        >{{
          search.trim()
            ? `${rows.length} / ${parameters.length} 项`
            : `共 ${parameters.length} 项`
        }}<span v-if="overrides"> · {{ overrides }} 项服务值</span></span
      >
    </div>
    <div
      ref="tableScroll"
      @scroll="syncScroll"
      class="parameter-table-scroll"
      :class="{ 'parameter-table-external-scroll': !valuesOnly }"
      role="region"
      :aria-label="valuesOnly ? '启动参数表格' : '启动参数表格，可左右滚动'"
      :tabindex="valuesOnly ? undefined : 0"
    >
      <table class="parameter-table" :class="{ 'parameter-values-only': valuesOnly }">
        <caption class="sr-only">
          每行一个启动参数；服务值优先于默认值，敏感值不会回显。
        </caption>
        <colgroup>
          <col class="parameter-name-col" />
          <col class="parameter-value-col" />
          <col class="parameter-label-col" />
          <col class="parameter-default-col" />
          <col v-if="!valuesOnly" class="parameter-flag-col" />
          <col v-if="!valuesOnly" class="parameter-flag-col" />
          <col v-if="!valuesOnly" class="parameter-action-col" />
        </colgroup>
        <thead>
          <tr>
            <th scope="col">参数名</th>
            <th scope="col" class="parameter-value-heading">
              服务值 <span>优先使用</span>
            </th>
            <th scope="col" class="parameter-metadata">显示名称</th>
            <th scope="col" class="parameter-metadata">默认值</th>
            <th v-if="!valuesOnly" scope="col">敏感</th>
            <th v-if="!valuesOnly" scope="col">必填</th>
            <th v-if="!valuesOnly" scope="col">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="{ parameter: p, index } in rows"
            :key="index"
            :class="{ 'has-project-value': p.value != null && p.value !== '' }"
          >
            <th scope="row">
              <template v-if="valuesOnly">
                <code>{{ p.name }}</code>
                <small class="parameter-inline-details">
                  <span v-if="p.label">{{ p.label }}</span>
                  <span v-if="!p.secret && p.defaultValue">默认值 {{ p.defaultValue }}</span>
                </small>
              </template>
              <input
                v-else
                v-model="p.name"
                :aria-label="`第 ${index + 1} 行参数名`"
                required
                pattern="[A-Z][A-Z0-9_]{0,63}"
                placeholder="SERVER_PORT"
                class="parameter-name-input"
              />
            </th>
            <td class="parameter-project-cell">
              <CredentialInput
                :model-value="p.value ?? ''"
                @update:model-value="p.value = $event || null"
                :aria-label="`${p.name || '第 ' + (index + 1) + ' 行'}服务值`"
                :masked="p.secret"
                :placeholder="p.secret ? '留空保留已保存值' : '留空使用默认值'"
              />
            </td>
            <td class="parameter-metadata">
              <span v-if="valuesOnly">{{ p.label || "—" }}</span>
              <input
                v-else
                v-model="p.label"
                :aria-label="`${p.name || '第 ' + (index + 1) + ' 行'}显示名称`"
                maxlength="100"
                placeholder="服务端口"
              />
            </td>
            <td class="parameter-metadata">
              <span v-if="valuesOnly">{{ p.secret ? "不回显" : p.defaultValue || "—" }}</span>
              <CredentialInput
                v-else
                v-model="p.defaultValue"
                :aria-label="`${p.name || '第 ' + (index + 1) + ' 行'}默认值`"
                :masked="p.secret"
                :placeholder="
                  p.secret ? '敏感值不回显；留空保留' : '未填写时使用此值'
                "
              />
            </td>
            <td v-if="!valuesOnly" class="parameter-check-cell">
              <input
                v-model="p.secret"
                type="checkbox"
                :aria-label="`${p.name || '第 ' + (index + 1) + ' 行'}敏感值（导出时排除）`"
              />
            </td>
            <td v-if="!valuesOnly" class="parameter-check-cell">
              <input
                v-model="p.required"
                type="checkbox"
                :aria-label="`${p.name || '第 ' + (index + 1) + ' 行'}必填`"
              />
            </td>
            <td v-if="!valuesOnly" class="parameter-operation">
              <button
                type="button"
                class="icon-button danger-text"
                :aria-label="`移除 ${p.name || '第 ' + (index + 1) + ' 行参数'}`"
                title="移除参数"
                @click="emit('remove', index)"
              >
                <Trash2 :size="16" />
              </button>
            </td>
          </tr>
          <tr v-if="!rows.length">
            <td :colspan="valuesOnly ? 4 : 7" class="parameter-empty">
              {{
                search.trim()
                  ? "没有匹配的参数，请调整搜索条件。"
                  : valuesOnly ? "暂无可修改的启动参数。" : "暂无启动参数，可添加参数或使用运行环境默认项。"
              }}
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <div v-if="!valuesOnly" class="parameter-scroll-controls">
      <ArrowLeftRight :size="14" aria-hidden="true" />
      <input
        type="range"
        min="0"
        max="100"
        step="any"
        :value="scrollPosition"
        @input="moveScroll"
        aria-label="横向滚动参数表"
        :aria-valuetext="`已滚动 ${Math.round(scrollPosition)}%`"
      />
      <span>左右滚动</span>
    </div>
    <footer class="parameter-table-note">
      <span><LockKeyhole :size="13" />{{ valuesOnly ? "敏感值不回显" : "敏感值不回显，导出时排除" }}</span
      ><span>服务值优先于默认值</span>
    </footer>
  </section>
</template>
<style scoped>
.parameter-values-only {
  min-width: 0;
  overflow-wrap: anywhere;
}
.parameter-values-only .parameter-name-col { width: 26%; }
.parameter-values-only .parameter-value-col { width: 32%; }
.parameter-values-only .parameter-label-col { width: 17%; }
.parameter-values-only .parameter-default-col { width: 25%; }
.parameter-inline-details { display: none; }

@media (max-width: 600px) {
  .parameter-values-only .parameter-name-col { width: 43%; }
  .parameter-values-only .parameter-value-col { width: 57%; }
  .parameter-values-only :is(.parameter-label-col, .parameter-default-col, .parameter-metadata) {
    display: none;
  }
  .parameter-inline-details {
    display: grid;
    gap: 2px;
    margin-top: 4px;
    color: var(--muted);
    font-weight: normal;
  }
}
</style>
