import { computed, onScopeDispose, ref, shallowReactive, watch } from "vue";
import { confirmAction } from "./ui";

const drafts = shallowReactive(new Set<() => boolean>());
export const hasUnsavedChanges = computed(() => Array.from(drafts).some((dirty) => dirty()));

export function trackUnsavedChanges(dirty: () => boolean) {
  drafts.add(dirty);
  onScopeDispose(() => { drafts.delete(dirty); });
}

export function useFormDraft(read: () => unknown) {
  const snapshot = ref(JSON.stringify(read()));
  return {
    dirty: computed(() => JSON.stringify(read()) !== snapshot.value),
    reset() { snapshot.value = JSON.stringify(read()); },
  };
}

export function confirmDiscardChanges(
  dirty: boolean,
  message = "关闭后，当前修改将丢失。确定要关闭吗？",
) {
  return !dirty || confirmAction("有未保存的更改", message, "放弃更改", true, {
    cancelLabel: "继续编辑",
    warning: true,
  });
}

export function guardBrowserUnload() {
  function beforeUnload(event: BeforeUnloadEvent) {
    event.preventDefault();
    event.returnValue = true;
  }
  watch(hasUnsavedChanges, (dirty) => {
    if (dirty) window.addEventListener("beforeunload", beforeUnload);
    else window.removeEventListener("beforeunload", beforeUnload);
  }, { flush: "sync" });
}
