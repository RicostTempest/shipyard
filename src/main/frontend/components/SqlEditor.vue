<script setup lang="ts">
import { onMounted, onBeforeUnmount, ref, watch } from "vue";
import { EditorState, Compartment } from "@codemirror/state";
import {
  EditorView,
  keymap,
  lineNumbers,
  highlightActiveLine,
  placeholder,
} from "@codemirror/view";
import {
  defaultKeymap,
  history,
  historyKeymap,
  indentWithTab,
} from "@codemirror/commands";
import { sql, MySQL, PostgreSQL, PLSQL } from "@codemirror/lang-sql";
import { autocompletion, completionKeymap } from "@codemirror/autocomplete";
import {
  syntaxHighlighting,
  defaultHighlightStyle,
  bracketMatching,
} from "@codemirror/language";
const props = withDefaults(
  defineProps<{ modelValue: string; type: string; readonly?: boolean }>(),
  { readonly: false },
);
const emit = defineEmits<{
  "update:modelValue": [value: string];
  execute: [];
}>();
const root = ref<HTMLElement>();
const dialect = new Compartment(),
  editable = new Compartment();
let editor: EditorView | undefined;
const language = () =>
  sql({
    dialect:
      props.type === "POSTGRESQL"
        ? PostgreSQL
        : props.type === "ORACLE"
          ? PLSQL
          : MySQL,
  });
function selected() {
  return (
    editor?.state.sliceDoc(
      editor.state.selection.main.from,
      editor.state.selection.main.to,
    ) || ""
  );
}
defineExpose({ selected });
onMounted(() => {
  editor = new EditorView({
    parent: root.value,
    state: EditorState.create({
      doc: props.modelValue,
      extensions: [
        lineNumbers(),
        history(),
        highlightActiveLine(),
        bracketMatching(),
        autocompletion(),
        syntaxHighlighting(defaultHighlightStyle),
        dialect.of(language()),
        editable.of(EditorState.readOnly.of(props.readonly)),
        EditorView.lineWrapping,
        placeholder("输入 SQL，或选择服务器上的 .sql 文件…"),
        EditorView.contentAttributes.of({
          "aria-label": "SQL 编辑器",
          spellcheck: "false",
        }),
        keymap.of([
          {
            key: "Mod-Enter",
            run: () => {
              if (!props.readonly) emit("execute");
              return true;
            },
          },
          ...defaultKeymap,
          ...historyKeymap,
          ...completionKeymap,
          indentWithTab,
        ]),
        EditorView.updateListener.of((update) => {
          if (update.docChanged)
            emit("update:modelValue", update.state.doc.toString());
        }),
        EditorView.theme({
          "&": { fontSize: "13px", minHeight: "290px" },
          ".cm-scroller": {
            fontFamily: '"IBM Plex Mono", Consolas, monospace',
            overflow: "auto",
            maxHeight: "480px",
          },
          ".cm-content": { padding: "14px 0", minHeight: "290px" },
          ".cm-gutters": {
            backgroundColor: "#f8faff",
            borderRight: "1px solid #edf1f7",
            color: "#8996ac",
          },
          ".cm-line": { paddingLeft: "12px" },
          "&.cm-focused": { outline: "none" },
          ".cm-activeLine": { backgroundColor: "#f4f7ff" },
        }),
      ],
    }),
  });
});
watch(
  () => props.modelValue,
  (value) => {
    if (editor && editor.state.doc.toString() !== value)
      editor.dispatch({
        changes: { from: 0, to: editor.state.doc.length, insert: value },
      });
  },
);
watch(
  () => props.type,
  () => editor?.dispatch({ effects: dialect.reconfigure(language()) }),
);
watch(
  () => props.readonly,
  (value) =>
    editor?.dispatch({
      effects: editable.reconfigure(EditorState.readOnly.of(value)),
    }),
);
onBeforeUnmount(() => editor?.destroy());
</script>
<template><div ref="root" class="sql-editor"></div></template>
