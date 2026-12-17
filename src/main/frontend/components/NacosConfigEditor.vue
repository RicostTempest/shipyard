<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, watch } from "vue";
import {
  Annotation,
  Compartment,
  EditorState,
  Transaction,
} from "@codemirror/state";
import {
  EditorView,
  keymap,
  lineNumbers,
  highlightActiveLine,
} from "@codemirror/view";
import { defaultKeymap, history, historyKeymap } from "@codemirror/commands";
import {
  StreamLanguage,
  bracketMatching,
  defaultHighlightStyle,
  indentOnInput,
  syntaxHighlighting,
} from "@codemirror/language";
import { yaml } from "@codemirror/lang-yaml";
import { json } from "@codemirror/lang-json";
import { xml } from "@codemirror/lang-xml";
import { html } from "@codemirror/lang-html";
import { properties } from "@codemirror/legacy-modes/mode/properties";
import { toml } from "@codemirror/legacy-modes/mode/toml";

const props = defineProps<{
  modelValue: string;
  format: string;
  readonly: boolean;
}>();
const emit = defineEmits<{ "update:modelValue": [value: string] }>();
const root = ref<HTMLElement>();
const language = new Compartment();
const editable = new Compartment();
const modelSync = Annotation.define<boolean>();
let editor: EditorView | undefined;

const languages = new Map([
  ["yaml", yaml()],
  ["json", json()],
  ["xml", xml()],
  ["html", html()],
]);
const legacyLanguages = new Map([
  ["properties", StreamLanguage.define(properties)],
  ["toml", StreamLanguage.define(toml)],
]);
const syntax = (format: string) =>
  languages.get(format) ?? legacyLanguages.get(format) ?? [];
const editing = (readonly: boolean) => [
  EditorState.readOnly.of(readonly),
  EditorView.editable.of(!readonly),
  EditorView.contentAttributes.of({
    "aria-label": "配置内容",
    "aria-readonly": String(readonly),
    autocapitalize: "off",
    spellcheck: "false",
  }),
];
const normalizeLines = (value: string) => value.replace(/\r\n?/g, "\n");

onMounted(() => {
  editor = new EditorView({
    parent: root.value,
    state: EditorState.create({
      doc: props.modelValue,
      extensions: [
        language.of(syntax(props.format)),
        editable.of(editing(props.readonly)),
        lineNumbers(),
        highlightActiveLine(),
        EditorView.lineWrapping,
        history(),
        indentOnInput(),
        bracketMatching(),
        syntaxHighlighting(defaultHighlightStyle),
        keymap.of([...defaultKeymap, ...historyKeymap]),
        EditorView.updateListener.of(({ transactions, state }) => {
          if (
            !transactions.some(
              (tr) => tr.docChanged && !tr.annotation(modelSync),
            )
          )
            return;
          const value = state.doc.toString();
          emit(
            "update:modelValue",
            props.modelValue.includes("\r\n")
              ? value.replace(/\n/g, "\r\n")
              : value,
          );
        }),
      ],
    }),
  });
});
watch(
  () => props.modelValue,
  (value) => {
    if (!editor || normalizeLines(value) === editor.state.doc.toString())
      return;
    editor.dispatch({
      changes: { from: 0, to: editor.state.doc.length, insert: value },
      annotations: [modelSync.of(true), Transaction.addToHistory.of(false)],
    });
  },
);
watch(
  () => props.format,
  (value) => editor?.dispatch({ effects: language.reconfigure(syntax(value)) }),
);
watch(
  () => props.readonly,
  (value) =>
    editor?.dispatch({ effects: editable.reconfigure(editing(value)) }),
);
onBeforeUnmount(() => editor?.destroy());
</script>

<template>
  <div ref="root" class="config-editor" />
</template>

<style scoped>
.config-editor {
  min-width: 0;
  overflow: hidden;
  border: 1px solid #dce4f0;
  border-radius: 8px;
  background: var(--surface);
}
.config-editor:focus-within {
  border-color: var(--blue);
  box-shadow: 0 0 0 2px var(--feedback-info-bg);
}
.config-editor :deep(.cm-editor) {
  height: clamp(180px, 43vh, 550px);
  font:
    400 13px/1.6 "IBM Plex Mono",
    Consolas,
    monospace;
}
.config-editor :deep(.cm-scroller) {
  font: inherit;
}
.config-editor :deep(.cm-editor.cm-focused) {
  outline: none;
}
.config-editor :deep(.cm-gutters) {
  color: var(--muted);
  background: #f8faff;
  border-color: var(--line);
}
.config-editor :deep(.cm-line) {
  padding-inline: 8px;
}
.config-editor :deep(.cm-activeLine) {
  background: var(--feedback-info-bg);
}
</style>
