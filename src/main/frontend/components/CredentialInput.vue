<script setup lang="ts">
import { ref } from "vue";

const model = defineModel<string>({ required: true });
const props = withDefaults(defineProps<{ masked?: boolean }>(), {
  masked: true,
});
const input = ref<HTMLInputElement>();

function preventMaskedCopy(event: ClipboardEvent) {
  if (props.masked) event.preventDefault();
}

defineExpose({ focus: () => input.value?.focus() });
</script>

<template>
  <input
    ref="input"
    v-model="model"
    type="text"
    autocomplete="off"
    autocapitalize="none"
    autocorrect="off"
    :spellcheck="false"
    :class="{ 'masked-input': masked }"
    @copy="preventMaskedCopy"
    @cut="preventMaskedCopy"
  />
</template>

<style scoped>
/* Keep these fields outside the browser's login form detection. */
.masked-input {
  -webkit-text-security: disc;
}
</style>
