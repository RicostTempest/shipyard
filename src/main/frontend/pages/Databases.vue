<script setup lang="ts">
import StatusNotice from "../components/StatusNotice.vue";
import CredentialInput from "../components/CredentialInput.vue";
import {
  ref,
  reactive,
  computed,
  watch,
  onMounted,
  onBeforeUnmount,
} from "vue";
import {
  Database,
  Plus,
  RefreshCw,
  Pencil,
  Trash2,
  Terminal,
  Eye,
  EyeOff,
  CircleHelp,
  LoaderCircle,
} from "@lucide/vue";
import { api, json, errorText } from "../api";
import { confirmAction, notify } from "../ui";
import Modal from "../components/Modal.vue";
import { confirmDiscardChanges, trackUnsavedChanges, useFormDraft } from "../unsavedChanges";
import { useRouter } from "vue-router";
import DatabaseIcon from "../components/DatabaseIcon.vue";
interface Connection {
  id: string;
  name: string;
  type: string;
  host: string;
  port: number;
  database: string;
  username: string;
  passwordSet: boolean;
  oracleMode: string;
  sslMode: string;
}
const connections = ref<Connection[]>([]),
  selectedId = ref(""),
  loadError = ref(""),
  loading = ref(true);
const selected = computed(() =>
  connections.value.find((item) => item.id === selectedId.value),
);
const running = ref(false);
const router = useRouter();
const connectionModal = ref(false),
  editId = ref(""),
  saving = ref(false),
  testing = ref(false),
  formError = ref(""),
  testError = ref("");
const testResult = ref<{ product: string; version: string } | null>(null);
let formRevision = 0;
const connectionFeedback = computed<{
  state: "success" | "error" | "pending";
  title: string;
  detail: string;
} | null>(() => {
  if (testing.value)
    return {
      state: "pending",
      title: "正在测试连接",
      detail: "正在验证连接，请稍候…",
    };
  if (formError.value)
    return { state: "error", title: "保存失败", detail: formError.value };
  if (testError.value)
    return { state: "error", title: "连接失败", detail: testError.value };
  if (testResult.value)
    return {
      state: "success",
      title: "连接成功",
      detail: [testResult.value.product, testResult.value.version]
        .filter(Boolean)
        .join(" "),
    };
  return null;
});
const savePassword = ref(true);
const showPassword = ref(false);
const form = reactive({
  name: "",
  type: "MYSQL",
  host: "127.0.0.1",
  port: 3306,
  database: "",
  username: "",
  password: "",
  clearPassword: false,
  oracleMode: "SERVICE",
  sslMode: "PREFERRED",
});
const connectionDraft = useFormDraft(() => [form, savePassword.value]);
trackUnsavedChanges(() => connectionModal.value && connectionDraft.dirty.value);
watch(
  [form, savePassword],
  () => {
    formRevision++;
    testResult.value = null;
    testError.value = "";
    formError.value = "";
  },
  { deep: true, flush: "sync" },
);
const databaseName = (type: string) =>
  ({ MYSQL: "MySQL", POSTGRESQL: "PostgreSQL", ORACLE: "Oracle" })[type] ||
  type;
async function refresh() {
  loading.value = true;
  try {
    connections.value = await api<Connection[]>("/databases");
    if (!selected.value) selectedId.value = connections.value[0]?.id || "";
    loadError.value = "";
  } catch (e) {
    loadError.value = errorText(e);
  } finally {
    loading.value = false;
  }
}
function edit(connection?: Connection) {
  editId.value = connection?.id || "";
  savePassword.value = true;
  showPassword.value = false;
  Object.assign(
    form,
    {
      name: "",
      type: "MYSQL",
      host: "127.0.0.1",
      port: 3306,
      database: "",
      username: "",
      oracleMode: "SERVICE",
      sslMode: "PREFERRED",
    },
    connection || {},
    { password: "", clearPassword: false },
  );
  formError.value = "";
  testResult.value = null;
  testError.value = "";
  connectionDraft.reset();
  connectionModal.value = true;
}
function changeType() {
  form.port =
    form.type === "MYSQL" ? 3306 : form.type === "ORACLE" ? 1521 : 5432;
  form.sslMode = form.type === "ORACLE" ? "DISABLED" : "PREFERRED";
  testResult.value = null;
  testError.value = "";
}
async function closeForm() {
  if (saving.value || testing.value) return;
  if (!(await confirmDiscardChanges(connectionDraft.dirty.value))) return;
  connectionModal.value = false;
  form.password = "";
  showPassword.value = false;
}
function connectionPayload(forTest = false) {
  return {
    ...form,
    password: savePassword.value || forTest ? form.password : "",
    clearPassword: forTest
      ? !savePassword.value && !form.password
      : !savePassword.value,
  };
}
async function save() {
  if (saving.value || testing.value) return;
  saving.value = true;
  formError.value = "";
  try {
    const value = await api<Connection>(
      "/databases" + (editId.value ? "/" + editId.value : ""),
      json(editId.value ? "PUT" : "POST", connectionPayload()),
    );
    selectedId.value = value.id;
    connectionModal.value = false;
    form.password = "";
    await refresh();
    notify("数据库连接已保存");
  } catch (e) {
    formError.value = errorText(e);
  } finally {
    saving.value = false;
  }
}
async function testConnection() {
  if (testing.value || saving.value) return;
  const revision = formRevision;
  testing.value = true;
  formError.value = "";
  testResult.value = null;
  testError.value = "";
  try {
    const value = await api<{ product: string; version: string }>(
      "/databases" + (editId.value ? "/" + editId.value : "") + "/test",
      {
        ...json("POST", connectionPayload(true)),
        signal: AbortSignal.timeout(20000),
      },
    );
    if (revision === formRevision) testResult.value = value;
  } catch (e) {
    if (revision === formRevision) testError.value = errorText(e);
  } finally {
    testing.value = false;
  }
}
async function remove(connection: Connection) {
  if (
    !(await confirmAction(
      "删除数据库连接",
      `仅删除「${connection.name}」的连接配置，不会删除数据库或其中数据。`,
      "删除连接",
    ))
  )
    return;
  try {
    await api("/databases/" + connection.id, json("DELETE"));
    await refresh();
  } catch (e) {
    notify(errorText(e), true);
  }
}
onMounted(refresh);
onBeforeUnmount(() => {
  form.password = "";
});
</script>
<template>
  <Teleport to="#page-actions"
    ><button class="button primary" @click="edit()">
      <Plus :size="16" />新增连接
    </button></Teleport
  >
  <StatusNotice v-if="loadError" variant="error"
    >{{ loadError
    }}<template #actions
      ><button class="text-button" @click="refresh">重试</button></template
    ></StatusNotice
  >
  <div class="database-manager-page">
    <section class="panel database-connections database-manager">
      <div class="section-head">
        <h2>
          数据库连接 <span class="muted">{{ connections.length }}</span>
        </h2>
        <button
          class="icon-button"
          aria-label="刷新数据库连接"
          :disabled="loading"
          @click="refresh"
        >
          <RefreshCw :size="16" />
        </button>
      </div>
      <div v-if="loading && !connections.length" class="database-empty">
        正在读取连接…
      </div>
      <div v-else-if="!connections.length" class="database-empty">
        <Database :size="30" /><strong>还没有数据库连接</strong
        ><span>支持 MySQL、PostgreSQL 和 Oracle</span
        ><button class="text-button" @click="edit()">配置第一个连接</button>
      </div>
      <div
        v-for="connection in connections"
        :key="connection.id"
        class="database-connection"
        :class="{ selected: selectedId === connection.id }"
      >
        <button
          class="database-connection-main"
          :title="connection.host + ':' + connection.port"
          @click="
            router.push({
              path: '/databases/executor',
              query: { connection: connection.id },
            })
          "
        >
          <DatabaseIcon :type="connection.type" :size="22" /><span
            ><strong>{{ connection.name }}</strong
            ><small
              >{{ databaseName(connection.type) }} · {{ connection.database }} ·
              {{ connection.host }}:{{ connection.port }}</small
            ></span
          >
        </button>
        <div class="database-connection-actions">
          <button
            class="text-button"
            @click="
              router.push({
                path: '/databases/executor',
                query: { connection: connection.id },
              })
            "
          >
            <Terminal :size="15" />打开执行器
          </button>
          <button
            class="icon-button"
            :aria-label="'编辑连接 ' + connection.name"
            :disabled="running"
            @click="edit(connection)"
          >
            <Pencil :size="14" /></button
          ><button
            class="icon-button"
            :aria-label="'删除连接 ' + connection.name"
            :disabled="running"
            @click="remove(connection)"
          >
            <Trash2 :size="14" />
          </button>
        </div>
      </div>
      <p class="database-aside-note">
        连接从部署平台服务器发起，不是从浏览器发起。请使用最小权限账号。
      </p>
    </section>
  </div>
  <Modal
    v-if="connectionModal"
    :title="editId ? '编辑数据库连接' : '新增数据库连接'"
    @close="closeForm"
    ><form class="database-connection-form" @submit.prevent="save">
      <StatusNotice
        v-if="connectionFeedback"
        class="database-connection-feedback"
        :class="`is-${connectionFeedback.state}`"
        :variant="connectionFeedback.state"
        :title="connectionFeedback.title"
        :message="connectionFeedback.detail"
      />
      <label
        >连接名称<input
          v-model="form.name"
          maxlength="80"
          required
          placeholder="例如：测试环境数据库"
      /></label>
      <div class="database-form-grid">
        <label
          >数据库类型<select v-model="form.type" @change="changeType">
            <option value="MYSQL">MySQL</option>
            <option value="POSTGRESQL">PostgreSQL</option>
            <option value="ORACLE">Oracle</option>
          </select></label
        ><label
          >连接加密<select v-model="form.sslMode">
            <option value="PREFERRED" :disabled="form.type === 'ORACLE'">
              优先 TLS
            </option>
            <option value="DISABLED">禁用 TLS</option>
            <option value="REQUIRED">要求 TLS</option>
            <option value="VERIFY_FULL">TLS 并验证证书 / 主机</option>
          </select></label
        >
      </div>
      <div class="database-form-host">
        <label
          >主机 / IP<input
            v-model="form.host"
            required
            autocomplete="off"
            placeholder="127.0.0.1" /></label
        ><label
          >端口<input
            v-model.number="form.port"
            type="number"
            min="1"
            max="65535"
            required
        /></label>
      </div>
      <div class="database-form-grid">
        <label
          >{{ form.type === "ORACLE" ? "服务名 / SID" : "数据库名称"
          }}<input v-model="form.database" required autocomplete="off" /></label
        ><label v-if="form.type === 'ORACLE'"
          >标识类型<select v-model="form.oracleMode">
            <option value="SERVICE">Service Name</option>
            <option value="SID">SID（仅非 TLS）</option>
          </select></label
        ><label v-else
          >用户名<input v-model="form.username" required autocomplete="off"
        /></label>
      </div>
      <label v-if="form.type === 'ORACLE'"
        >用户名<input v-model="form.username" required autocomplete="off"
      /></label>
      <div class="database-password-field">
        <label for="database-credential">密码</label>
        <div class="database-password-controls">
          <div class="database-password-input">
            <CredentialInput
              id="database-credential"
              v-model="form.password"
              :masked="!showPassword"
              :placeholder="
                editId && savePassword
                  ? '留空保留已保存密码'
                  : '数据库账号密码（可为空）'
              "
            />
            <button
              type="button"
              class="icon-button"
              :aria-label="showPassword ? '隐藏密码' : '显示密码'"
              :aria-pressed="showPassword"
              @click="showPassword = !showPassword"
            >
              <EyeOff v-if="showPassword" :size="17" /><Eye v-else :size="17" />
            </button>
          </div>
          <div class="database-password-options">
            <label class="database-save-password"
              ><input
                v-model="savePassword"
                type="checkbox"
                aria-describedby="database-password-help"
              />保存密码</label
            >
            <span
              class="database-password-help"
              tabindex="0"
              role="note"
              aria-label="保存密码说明"
            >
              <CircleHelp :size="15" aria-hidden="true" />
              <span id="database-password-help" role="tooltip"
                >勾选后密码在服务器加密保存，浏览器不保存。编辑时留空保留原密码；取消勾选并保存会清除原密码。测试连接仍可使用本次输入，但不会保存；执行器使用已保存的连接凭据。</span
              >
            </span>
          </div>
        </div>
      </div>
      <p class="muted">测试连接不会自动保存配置。</p>
      <div class="database-form-actions">
        <button
          type="button"
          class="button"
          :disabled="testing || saving"
          @click="testConnection"
        >
          <LoaderCircle v-if="testing" :size="14" class="spinning" />{{
            testing ? "测试中…" : "测试连接"
          }}</button
        ><span></span
        ><button
          type="button"
          class="button"
          :disabled="testing || saving"
          @click="closeForm"
        >
          取消</button
        ><button class="button primary" :disabled="saving || testing">
          {{ saving ? "保存中…" : "保存连接" }}
        </button>
      </div>
    </form></Modal
  >
</template>
