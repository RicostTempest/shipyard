<!-- @author xiesong @date 2026-11-18 @description 支持独立数据源与 Schema 上下文的多标签 SQL 工作台 -->
<script setup lang="ts">
import { ref, watch } from "vue";
import { useRoute } from "vue-router";
import { Plus, X, Terminal, LoaderCircle } from "@lucide/vue";
import { sqlTabs, addSqlTab, rememberSqlJobs } from "../databaseTabs";
import { confirmAction, notify } from "../ui";
import SqlWorkspace from "./SqlWorkspace.vue";
const route = useRoute();
const active = ref("");
function create(connection = "") {
  if (sqlTabs.length >= 10) {
    notify("最多同时打开 10 个 SQL 标签页", true);
    return;
  }
  active.value = addSqlTab(connection).id;
}
if (!sqlTabs.length)
  create(
    typeof route.query.connection === "string" ? route.query.connection : "",
  );
else active.value = sqlTabs[0]!.id;
watch(
  () => route.query.connection,
  (id) => {
    if (typeof id !== "string") return;
    const existing = sqlTabs.find((t) => t.connectionId === id);
    if (existing) active.value = existing.id;
    else create(id);
  },
  { immediate: true },
);
async function close(id: string) {
  const index = sqlTabs.findIndex((t) => t.id === id),
    tab = sqlTabs[index];
  if (!tab) return;
  if (tab.busy) {
    notify("请先取消执行或等待完成，再关闭此标签页。", true);
    return;
  }
  if (
    (tab.sqlText.trim() || tab.script) &&
    !(await confirmAction(
      "关闭 SQL 标签页",
      "此标签页的 SQL 和结果不会保存，确认关闭？",
      "关闭标签页",
    ))
  )
    return;
  sqlTabs.splice(index, 1);
  if (!sqlTabs.length) create();
  else if (active.value === id)
    active.value = sqlTabs[Math.min(index, sqlTabs.length - 1)]!.id;
  rememberSqlJobs();
}
function moveTab(event: KeyboardEvent, index: number) {
  let next = index;
  if (event.key === "ArrowRight") next = (index + 1) % sqlTabs.length;
  else if (event.key === "ArrowLeft")
    next = (index + sqlTabs.length - 1) % sqlTabs.length;
  else if (event.key === "Home") next = 0;
  else if (event.key === "End") next = sqlTabs.length - 1;
  else return;
  event.preventDefault();
  active.value = sqlTabs[next]!.id;
  document.getElementById("sql-tab-" + active.value)?.focus();
}
</script>
<template>
  <div class="database-executor-page">
    <div class="sql-work-tabs" role="tablist" aria-label="SQL 工作标签页">
      <div
        v-for="(tab, index) in sqlTabs"
        :key="tab.id"
        class="sql-work-tab"
        :class="{ active: active === tab.id }"
      >
        <button
          :id="'sql-tab-' + tab.id"
          role="tab"
          :aria-selected="active === tab.id"
          :aria-controls="'sql-panel-' + tab.id"
          :tabindex="active === tab.id ? 0 : -1"
          @click="active = tab.id"
          @keydown="moveTab($event, index)"
        >
          <LoaderCircle v-if="tab.busy" class="spinning" :size="14" /><Terminal
            v-else
            :size="14"
          />{{ tab.title }}
        </button>
        <button
          class="icon-button"
          :aria-label="'关闭 ' + tab.title"
          @click="close(tab.id)"
        >
          <X :size="13" />
        </button>
      </div>
      <button
        class="icon-button"
        aria-label="新建 SQL 标签页"
        :disabled="sqlTabs.length >= 10"
        @click="create()"
      >
        <Plus :size="17" />
      </button>
    </div>
    <div
      v-for="tab in sqlTabs"
      :key="tab.id"
      v-show="active === tab.id"
      :id="'sql-panel-' + tab.id"
      role="tabpanel"
      :aria-labelledby="'sql-tab-' + tab.id"
    >
      <SqlWorkspace :state="tab" @changed="rememberSqlJobs" />
    </div>
  </div>
</template>
