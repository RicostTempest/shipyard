<script setup lang="ts">
import { ref, onMounted, onBeforeUnmount } from "vue";
import { CircleAlert, X } from "@lucide/vue";
const props = withDefaults(
  defineProps<{
    title: string;
    wide?: boolean;
    drawer?: boolean;
    warning?: boolean;
    describedBy?: string;
  }>(),
  {
    wide: false,
  },
);
const emit = defineEmits<{ close: [] }>();
const element = ref<HTMLElement>();
const previous = document.activeElement as HTMLElement | null;
function key(event: KeyboardEvent) {
  const dialogs = document.querySelectorAll("[role=dialog]");
  if (dialogs[dialogs.length - 1] !== element.value) return;
  if (event.key === "Escape") {
    event.preventDefault();
    emit("close");
  }
  if (event.key === "Tab") {
    const items = Array.from(
      element.value?.querySelectorAll<HTMLElement>(
        'button:not(:disabled),input:not(:disabled),select,textarea,a[href],[tabindex="0"]',
      ) ?? [],
    );
    if (!items.length) return;
    const lastItem = items[items.length - 1];
    if (event.shiftKey && document.activeElement === items[0]) {
      event.preventDefault();
      lastItem.focus();
    } else if (!event.shiftKey && document.activeElement === lastItem) {
      event.preventDefault();
      items[0]?.focus();
    }
  }
}
onMounted(() => {
  const target = element.value?.querySelector<HTMLElement>("[data-modal-initial-focus]") ?? element.value;
  target?.focus();
  document.addEventListener("keydown", key);
});
onBeforeUnmount(() => {
  document.removeEventListener("keydown", key);
  previous?.focus();
});
</script>
<template>
  <Teleport to="body"
    ><div class="modal-backdrop" @mousedown.self.prevent @click.self="emit('close')">
      <section
        ref="element"
        class="modal"
        :class="{ wide: props.wide, drawer: props.drawer }"
        role="dialog"
        aria-modal="true"
        :aria-label="title"
        :aria-describedby="describedBy"
        tabindex="-1"
      >
        <header class="modal-head">
          <h2>
            <CircleAlert v-if="warning" class="modal-warning-icon" :size="21" aria-hidden="true" />
            {{ title }}
          </h2>
          <div class="modal-head-actions">
            <slot name="header-actions" />
            <button
              class="icon-button"
              aria-label="关闭对话框"
              @click="emit('close')"
            >
              <X :size="20" />
            </button>
          </div>
        </header>
        <div class="modal-content"><slot /></div>
        <footer v-if="$slots.footer" class="modal-footer">
          <slot name="footer" />
        </footer>
      </section></div
  ></Teleport>
</template>
<style scoped>
.modal-head h2 {
  display: flex;
  align-items: center;
  gap: 9px;
}
.modal-warning-icon {
  flex: none;
  color: var(--feedback-warning);
}
.modal-head-actions {
  display: flex;
  flex: none;
  align-items: center;
  gap: 4px;
}
</style>
