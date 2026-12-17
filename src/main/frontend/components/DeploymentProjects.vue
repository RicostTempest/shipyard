<script setup lang="ts">
import { computed, ref } from "vue";
import { onBeforeRouteUpdate } from "vue-router";
import { Plus, Settings2 } from "@lucide/vue";
import { api, errorText, json } from "../api";
import type { Config, DeploymentProject } from "../types";
import { notify } from "../ui";
import { confirmDiscardChanges, trackUnsavedChanges, useFormDraft } from "../unsavedChanges";
import Modal from "./Modal.vue";
import StatusNotice from "./StatusNotice.vue";

const props = defineProps<{
  projects: DeploymentProject[];
  services: Config[];
  search: string;
  loading: boolean;
  error: string;
  readOnly?: boolean;
}>();
const emit = defineEmits<{
  saved: [];
  retry: [];
  openService: [service: Config];
}>();

type ServiceDraft = Pick<Config, "code" | "name" | "filePattern" | "deployPath" | "command" | "deployType" | "commandExecutor">;
const editor = ref<{ code: string; name: string; serviceIds: number[]; newServices: ServiceDraft[] }>();
const projectDraft = useFormDraft(() => editor.value);
const projectDirty = () => !!editor.value && projectDraft.dirty.value;
trackUnsavedChanges(projectDirty);
onBeforeRouteUpdate((to, from) =>
  to.query.tab === from.query.tab || confirmDiscardChanges(projectDirty()),
);
const editing = ref(false);
const saving = ref(false);
const saveError = ref("");
const serviceById = computed(() => new Map(props.services.map((service) => [service.id, service])));
const visible = computed(() => props.projects.filter((project) =>
  `${project.name} ${project.code}`.toLowerCase().includes(props.search.trim().toLowerCase()),
));
const availableServices = computed(() => {
  const assigned = new Set(props.projects
    .filter((project) => !(editing.value && project.code === editor.value?.code))
    .flatMap((project) => project.serviceIds));
  return props.services.filter((service) => !assigned.has(service.id));
});

function open(project?: DeploymentProject) {
  editing.value = Boolean(project);
  saveError.value = "";
  editor.value = {
    code: project?.code ?? "",
    name: project?.name ?? "",
    serviceIds: [...(project?.serviceIds ?? [])],
    newServices: [],
  };
  projectDraft.reset();
}

async function close() {
  if (saving.value || !(await confirmDiscardChanges(projectDirty()))) return;
  editor.value = undefined;
}

function addService() {
  editor.value?.newServices.push({
    code: "", name: "", filePattern: "", deployPath: "", command: "",
    deployType: "BACKEND", commandExecutor: "AUTO",
  });
}

async function save() {
  if (!editor.value || saving.value) return;
  const draft = editor.value;
  const path = "/deployment-projects" + (editing.value ? `/${encodeURIComponent(draft.code)}` : "");
  saving.value = true;
  saveError.value = "";
  try {
    await api<DeploymentProject>(path, json(editing.value ? "PUT" : "POST", draft));
    editor.value = undefined;
    notify("项目及服务已保存");
    emit("saved");
  } catch (e) {
    saveError.value = errorText(e);
  } finally {
    saving.value = false;
  }
}

defineExpose({ open });
</script>

<template>
  <StatusNotice v-if="error" variant="error">
    {{ error }}
    <template #actions><button class="text-button" @click="emit('retry')">重试</button></template>
  </StatusNotice>
  <div v-else-if="loading && !projects.length" class="loading-panel">正在加载项目…</div>
  <div v-else-if="!visible.length" class="loading-panel">
    {{ projects.length ? "没有匹配的项目" : readOnly ? "暂无项目" : "创建项目时可选择已有服务，也可同时创建多个服务。" }}
  </div>
  <div v-else class="table-wrap">
    <table>
      <thead><tr><th>项目</th><th>服务</th><th v-if="!readOnly">操作</th></tr></thead>
      <tbody>
        <tr v-for="project in visible" :key="project.code">
          <td><strong>{{ project.name }}</strong><code v-if="project.code !== project.name" class="project-id">{{ project.code }}</code></td>
          <td>
            <div v-if="project.serviceIds.length" class="member-list">
              <template v-for="id in project.serviceIds" :key="id">
                <button v-if="serviceById.has(id)" class="text-button" @click="emit('openService', serviceById.get(id)!)">
                  {{ serviceById.get(id)?.name }}
                </button>
              </template>
            </div>
            <span v-else>未添加服务</span>
          </td>
          <td v-if="!readOnly"><button class="button" @click="open(project)"><Settings2 :size="15" />编排服务</button></td>
        </tr>
      </tbody>
    </table>
  </div>

  <Modal v-if="editor" :title="editing ? '编排服务' : '创建项目'" wide @close="close">
    <form id="deployment-project-form" class="form-stack" @submit.prevent="save">
      <div class="form-grid">
        <label>项目名称<input v-model.trim="editor.name" required maxlength="100" /></label>
        <label>项目编码<input v-model.trim="editor.code" :readonly="editing" required maxlength="64" pattern="[A-Za-z0-9][A-Za-z0-9._\-]*" /></label>
      </div>
      <fieldset class="existing-service-picker">
        <legend>已有服务</legend>
        <div v-if="availableServices.length" class="existing-services">
          <label v-for="service in availableServices" :key="service.id" class="service-option">
            <input v-model="editor.serviceIds" type="checkbox" :value="service.id" />
            <span class="service-option-details">
              <strong>{{ service.name }}</strong>
              <code v-if="service.name !== service.code">{{ service.code }}</code>
            </span>
          </label>
        </div>
        <p v-else class="help">没有可加入的服务。</p>
        <p v-if="editing && availableServices.length" class="help">取消勾选会解除归属，服务仍可独立发布。</p>
      </fieldset>
      <fieldset v-for="(service, index) in editor.newServices" :key="index">
        <legend>{{ service.name || '新服务' }}</legend>
        <div class="form-grid">
          <label>服务名称<input v-model.trim="service.name" required /></label>
          <label>服务编码<input v-model.trim="service.code" required maxlength="64" pattern="[A-Za-z0-9][A-Za-z0-9._\-]*" /></label>
          <label>发布方式<select v-model="service.deployType"><option value="BACKEND">启动命令</option><option value="FRONTEND">静态目录</option></select></label>
          <label>制品文件名规则<input v-model.trim="service.filePattern" required placeholder="例如 agent-workflow\.tar" /></label>
          <label>部署目录<input v-model.trim="service.deployPath" required /></label>
          <label v-if="service.deployType === 'BACKEND'">执行器<select v-model="service.commandExecutor"><option>AUTO</option><option>BASH</option><option>CMD</option><option>POWERSHELL</option><option>DIRECT</option></select></label>
          <label v-if="service.deployType === 'BACKEND'" class="full-width">启动命令<textarea v-model.trim="service.command" required rows="2" /></label>
        </div>
        <button type="button" class="text-button" @click="editor.newServices.splice(index, 1)">移除这项新服务</button>
      </fieldset>
      <div class="actions"><button type="button" class="button" @click="addService"><Plus :size="15" />新增服务</button></div>
      <StatusNotice v-if="saveError" variant="error">{{ saveError }}</StatusNotice>
    </form>
    <template #footer>
      <button type="button" class="button" :disabled="saving" @click="close">取消</button>
      <button type="submit" form="deployment-project-form" class="button primary" :disabled="saving">{{ saving ? "正在保存…" : "保存项目" }}</button>
    </template>
  </Modal>
</template>

<style scoped>
.project-id { display: block; margin-top: .2rem; color: var(--muted); }
.member-list { display: flex; flex-wrap: wrap; gap: .4rem .8rem; }
fieldset { min-inline-size: 0; margin: 0; border: 1px solid var(--line); border-radius: .5rem; padding: .75rem; }
legend { font-weight: 600; padding-inline: .25rem; }
.existing-service-picker {
  border: 0;
  padding: 0;
}
.existing-service-picker legend {
  padding: 0;
  margin-block-end: 10px;
}
.existing-services {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(min(100%, 200px), 1fr));
  gap: 10px;
}
.existing-services + .help {
  margin-block-start: 8px;
}
.service-option {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  align-items: start;
  gap: 12px;
  min-height: 64px;
  padding: 11px 12px;
  border: 1px solid #dce3ed;
  border-radius: 8px;
  background: var(--surface);
  color: #243047;
  cursor: pointer;
}
.service-option:hover {
  border-color: #a8bafa;
}
.service-option:has(input:checked) {
  border-color: var(--blue);
  background: var(--feedback-info-bg);
}
.service-option:has(input:focus-visible) {
  outline: 2px solid var(--blue);
  outline-offset: 2px;
}
.service-option input {
  grid-column: 2;
  grid-row: 1;
  margin: 3px 0 0;
  width: 16px;
  height: 16px;
  cursor: inherit;
}
.service-option input:focus-visible {
  outline: none;
}
.service-option-details {
  grid-column: 1;
  grid-row: 1;
  display: grid;
  gap: 3px;
  overflow-wrap: anywhere;
}
.service-option-details strong {
  font-size: 13px;
  font-weight: 600;
  line-height: 1.4;
}
.service-option-details code {
  color: var(--muted);
  font-size: 11px;
  line-height: 1.4;
}
.full-width { grid-column: 1 / -1; }
</style>
