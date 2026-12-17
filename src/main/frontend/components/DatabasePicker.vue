<!-- @author xiesong @date 2026-11-18 @description 与项目风格统一的可搜索数据源和 Schema 选择器 -->
<script setup lang="ts">
import { computed, ref, watch, nextTick } from "vue";
import { ChevronDown, Database, Check, Search } from "@lucide/vue";
import DatabaseIcon from "./DatabaseIcon.vue";
const props = withDefaults(
  defineProps<{
    modelValue: string;
    label: string;
    options: {
      value: string;
      label: string;
      type?: string;
      description?: string;
    }[];
    disabled?: boolean;
    placeholder?: string;
    schema?: boolean;
    showLabel?: boolean;
  }>(),
  { placeholder: "请选择" },
);
const emit = defineEmits<{ "update:modelValue": [value: string] }>();
const open = ref(false),
  query = ref(""),
  highlight = ref(0),
  root = ref<HTMLElement>(),
  input = ref<HTMLInputElement>();
const id = "database-picker-" + Math.random().toString(36).slice(2);
const selected = computed(() =>
  props.options.find((o) => o.value === props.modelValue),
);
const filtered = computed(() =>
  props.options.filter((o) =>
    (o.label + " " + (o.description || ""))
      .toLowerCase()
      .includes(query.value.toLowerCase()),
  ),
);
watch(query, () => {
  highlight.value = 0;
});
watch(
  () => props.disabled,
  (value) => {
    if (value) open.value = false;
  },
);
async function toggle() {
  if (props.disabled) return;
  open.value = !open.value;
  if (open.value) {
    query.value = "";
    highlight.value = Math.max(
      0,
      props.options.findIndex((o) => o.value === props.modelValue),
    );
    await nextTick();
    input.value?.focus();
  }
}
function choose(value: string) {
  emit("update:modelValue", value);
  open.value = false;
  root.value?.querySelector<HTMLButtonElement>("button")?.focus();
}
function key(event: KeyboardEvent) {
  if (event.key === "Escape") {
    event.preventDefault();
    open.value = false;
    root.value?.querySelector<HTMLButtonElement>("button")?.focus();
  } else if (event.key === "ArrowDown" || event.key === "ArrowUp") {
    event.preventDefault();
    highlight.value = Math.max(
      0,
      Math.min(
        filtered.value.length - 1,
        highlight.value + (event.key === "ArrowDown" ? 1 : -1),
      ),
    );
    root.value
      ?.querySelector("#" + id + "-" + highlight.value)
      ?.scrollIntoView({ block: "nearest" });
  } else if (event.key === "Enter" && filtered.value[highlight.value]) {
    event.preventDefault();
    choose(filtered.value[highlight.value]!.value);
  }
}
</script>
<template>
  <div
    ref="root"
    class="database-picker"
    :class="{ 'schema-picker': schema }"
    @focusout="
      (event) => {
        if (!root?.contains(event.relatedTarget as Node)) open = false;
      }
    "
  >
    <button
      class="database-picker-trigger"
      :aria-label="label"
      aria-haspopup="listbox"
      :aria-expanded="open"
      :aria-controls="id"
      :disabled="disabled"
      :title="selected?.description || selected?.label"
      @click="toggle"
      @keydown.down.prevent="!open && toggle()"
    >
      <Database v-if="schema" :size="20" aria-hidden="true" /><DatabaseIcon
        v-else
        :type="selected?.type"
        :size="23"
      />
      <small v-if="showLabel" class="database-picker-context-label">{{
        label
      }}</small>
      <span>{{ selected?.label || placeholder }}</span
      ><ChevronDown :size="16" />
    </button>
    <template v-if="open">
      <div class="database-picker-backdrop" @pointerdown="open = false"></div>
      <div class="database-picker-popup" @keydown="key">
        <label class="database-picker-search"
          ><Search :size="14" /><input
            ref="input"
            v-model="query"
            role="combobox"
            :aria-label="'搜索' + label"
            :aria-controls="id"
            :aria-activedescendant="
              filtered[highlight] ? id + '-' + highlight : undefined
            "
            aria-expanded="true"
            aria-autocomplete="list"
            :placeholder="'搜索' + label"
        /></label>
        <div
          :id="id"
          role="listbox"
          :aria-label="label"
          class="database-picker-options"
        >
          <div
            v-for="(option, index) in filtered"
            :id="id + '-' + index"
            :key="option.value"
            role="option"
            :aria-selected="modelValue === option.value"
            class="database-picker-option"
            :class="{ highlighted: highlight === index }"
            @pointermove="highlight = index"
            @mousedown.prevent
            @click="choose(option.value)"
          >
            <Database v-if="schema" :size="18" /><DatabaseIcon
              v-else
              :type="option.type"
              :size="22"
            />
            <span
              ><strong>{{ option.label }}</strong
              ><small v-if="option.description">{{
                option.description
              }}</small></span
            ><Check v-if="modelValue === option.value" :size="15" />
          </div>
          <p v-if="!filtered.length" class="database-picker-empty">
            没有匹配的{{ label }}
          </p>
        </div>
      </div>
    </template>
  </div>
</template>
