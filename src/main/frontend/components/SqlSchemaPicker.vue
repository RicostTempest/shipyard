<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { Link2 } from "@lucide/vue";
import { api, errorText, json } from "../api";
import { notify } from "../ui";
import { confirmDiscardChanges, trackUnsavedChanges } from "../unsavedChanges";
import DatabasePicker from "./DatabasePicker.vue";
import Modal from "./Modal.vue";
import StatusNotice from "./StatusNotice.vue";

const props = defineProps<{
  endpoint: string;
  connections: { id: string; name: string; type: string; host: string; port: number }[];
}>();
const emit = defineEmits<{ close: []; saved: [] }>();

const connectionId = ref("");
const database = ref("");
const databases = ref<string[]>([]);
const schemas = ref<string[]>([]);
const selected = ref<string[]>([]);
const query = ref("");
const page = ref(1);
const pageSize = 10;
const loading = ref(false);
const saving = ref(false);
const error = ref("");
const dirty = () => !!connectionId.value || selected.value.length > 0;
trackUnsavedChanges(dirty);
async function close() {
  if (saving.value || !(await confirmDiscardChanges(dirty()))) return;
  emit("close");
}
const connection = computed(() => props.connections.find((item) => item.id === connectionId.value));
const filtered = computed(() => {
  const name = query.value.trim().toLowerCase();
  return schemas.value.filter((schema) => schema.toLowerCase().includes(name));
});
const pages = computed(() => Math.max(1, Math.ceil(filtered.value.length / pageSize)));
const visible = computed(() => filtered.value.slice((page.value - 1) * pageSize, page.value * pageSize));
const pageSelected = computed(() => visible.value.length > 0
  && visible.value.every((schema) => selected.value.includes(schema)));
const pagePartial = computed(() => !pageSelected.value
  && visible.value.some((schema) => selected.value.includes(schema)));
let revision = 0;

async function load(resetDatabase: boolean) {
  const current = ++revision;
  const source = connection.value;
  if (resetDatabase) {
    database.value = "";
    databases.value = [];
  }
  schemas.value = [];
  selected.value = [];
  query.value = "";
  page.value = 1;
  error.value = "";
  loading.value = !!source;
  if (!source) return;
  const path = `/databases/${encodeURIComponent(source.id)}`;
  try {
    if (source.type === "POSTGRESQL" && resetDatabase) {
      const result = await api<{ databases: string[]; defaultDatabase: string }>(`${path}/databases`);
      if (current !== revision) return;
      databases.value = result.databases;
      database.value = result.defaultDatabase;
    }
    const result = await api<{ schemas: string[] }>(
      `${path}/schemas?${new URLSearchParams({ database: database.value })}`,
    );
    if (current === revision) schemas.value = result.schemas;
  } catch (failure) {
    if (current === revision) error.value = errorText(failure);
  } finally {
    if (current === revision) loading.value = false;
  }
}
watch(connectionId, () => void load(true));
watch(query, () => { page.value = 1; });

function selectPage(event: Event) {
  const checked = (event.target as HTMLInputElement).checked;
  const names = new Set(visible.value);
  selected.value = checked ? Array.from(new Set([...selected.value, ...names]))
    : selected.value.filter((schema) => !names.has(schema));
}

async function save() {
  if (saving.value || loading.value || !selected.value.length || selected.value.length > 100) return;
  saving.value = true;
  error.value = "";
  try {
    const added = await api<number>(props.endpoint, json("POST", {
      connectionId: connectionId.value,
      database: database.value,
      schemas: selected.value,
    }));
    notify(added ? `已关联 ${added} 个 Schema` : "所选 Schema 已关联");
    emit("saved");
  } catch (failure) {
    error.value = errorText(failure);
  } finally {
    saving.value = false;
  }
}
</script>

<template>
  <Modal title="关联 Schema" @close="close">
    <div class="schema-picker" :aria-busy="loading || saving">
      <div class="schema-picker-source">
        <DatabasePicker
          v-model="connectionId"
          label="数据库连接"
          :disabled="saving"
          :options="connections.map((item) => ({ value: item.id, label: item.name, type: item.type, description: `${item.host}:${item.port}` }))"
        />
        <DatabasePicker
          v-if="connection?.type === 'POSTGRESQL'"
          v-model="database"
          label="目标数据库"
          :disabled="loading || saving"
          :options="databases.map((name) => ({ value: name, label: name }))"
          @update:model-value="load(false)"
        />
      </div>
      <StatusNotice v-if="error" variant="error">{{ error }}</StatusNotice>
      <p v-if="!connections.length" class="muted">请先在数据库连接器中添加数据源。</p>
      <p v-else-if="loading" class="muted" role="status">正在读取 Schema…</p>
      <template v-else-if="connection && !error">
        <input v-model="query" type="search" aria-label="搜索可关联 Schema" placeholder="搜索 Schema 名称" />
        <fieldset v-if="visible.length" class="schema-picker-options" :disabled="saving">
          <legend>可关联 Schema</legend>
          <label class="schema-picker-row schema-picker-all">
            <input type="checkbox" :checked="pageSelected" :indeterminate="pagePartial" @change="selectPage" />
            选择本页
          </label>
          <label v-for="name in visible" :key="name" class="schema-picker-row">
            <input v-model="selected" type="checkbox" :value="name" />
            <code>{{ name }}</code>
          </label>
        </fieldset>
        <p v-else class="muted">没有匹配的 Schema</p>
        <nav v-if="pages > 1" class="schema-picker-pagination" aria-label="可关联 Schema 分页">
          <button class="button small" :disabled="page <= 1" @click="page--">上一页</button>
          <span>第 {{ page }} / {{ pages }} 页</span>
          <button class="button small" :disabled="page >= pages" @click="page++">下一页</button>
        </nav>
      </template>
    </div>
    <template #footer>
      <span class="schema-picker-count" :class="{ 'danger-text': selected.length > 100 }">
        已选 {{ selected.length }} 项<template v-if="selected.length > 100"> · 每批最多 100 项</template>
      </span>
      <button class="button" :disabled="saving" @click="close">取消</button>
      <button class="button primary" :disabled="loading || saving || !selected.length || selected.length > 100" @click="save">
        <Link2 :size="15" aria-hidden="true" />{{ saving ? "正在关联…" : "确认关联" }}
      </button>
    </template>
  </Modal>
</template>

<style scoped>
.schema-picker,
.schema-picker-source {
  display: grid;
  gap: 10px;
}
.schema-picker-source {
  grid-template-columns: repeat(auto-fit, minmax(min(100%, 180px), 1fr));
}
.schema-picker-options {
  min-width: 0;
  margin: 0;
  padding: 0;
  border: 1px solid var(--line);
  border-radius: 8px;
}
.schema-picker-options legend {
  position: absolute;
  inline-size: 1px;
  block-size: 1px;
  overflow: hidden;
  clip-path: inset(50%);
}
.schema-picker-row {
  display: flex;
  flex-direction: row;
  align-items: center;
  min-height: 32px;
  padding: 4px 10px;
  cursor: pointer;
  overflow-wrap: anywhere;
}
.schema-picker-row + .schema-picker-row {
  border-top: 1px solid var(--line);
}
.schema-picker-row input {
  flex: none;
  margin: 0 4px 0 0;
}
.schema-picker-all {
  background: #f5f7fb;
}
.schema-picker-pagination {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
  color: var(--muted);
  font-size: 12px;
}
.schema-picker-count {
  align-self: center;
  margin-inline-end: auto;
  font-size: 12px;
}
</style>
