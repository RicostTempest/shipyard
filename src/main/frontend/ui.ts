import { reactive } from "vue";
export const ui = reactive({
  toast: "",
  error: false,
  confirm: null as null | {
    title: string;
    message: string;
    label: string;
    danger: boolean;
    cancelLabel: string;
    warning: boolean;
    resolve: (value: boolean) => void;
  },
});
let timer: ReturnType<typeof setTimeout> | undefined;
export function notify(message: string, error = false) {
  clearTimeout(timer);
  ui.toast = message;
  ui.error = error;
  timer = setTimeout(() => (ui.toast = ""), 5500);
}
export function confirmAction(
  title: string,
  message: string,
  label = "确认",
  danger = true,
  { cancelLabel = "取消", warning = false } = {},
): Promise<boolean> {
  if (ui.confirm) return Promise.resolve(false);
  return new Promise((resolve) => {
    ui.confirm = { title, message, label, danger, cancelLabel, warning, resolve };
  });
}
export function resolveConfirm(value: boolean) {
  ui.confirm?.resolve(value);
  ui.confirm = null;
}
