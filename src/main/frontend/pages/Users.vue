<script setup lang="ts">
import StatusNotice from "../components/StatusNotice.vue";
import CredentialInput from "../components/CredentialInput.vue";
import { ref, reactive, onMounted, nextTick } from "vue";
import { Plus, RefreshCw, Save, Trash2, KeyRound } from "@lucide/vue";
import { api, json, auth, errorText, refreshSession } from "../api";
import { notify, confirmAction } from "../ui";
import Modal from "../components/Modal.vue";
import { confirmDiscardChanges, trackUnsavedChanges, useFormDraft } from "../unsavedChanges";
type User = { username: string; enabled: boolean; mustChangePassword: boolean };
const users = ref<User[]>([]),
  busy = ref(false),
  error = ref(""),
  show = ref(false),
  editing = ref(false);
const form = reactive({ username: "", password: "", enabled: true });
const own = reactive({ currentPassword: "", password: "", repeat: "" });
const passwordOpen = ref(false);
const passwordError = ref("");
const currentPasswordInput = ref<InstanceType<typeof CredentialInput>>();
const userDraft = useFormDraft(() => form);
const passwordDirty = () => !!(own.currentPassword || own.password || own.repeat);
trackUnsavedChanges(() => (show.value && userDraft.dirty.value) || (passwordOpen.value && passwordDirty()));
function clearOwnPassword() {
  Object.assign(own, { currentPassword: "", password: "", repeat: "" });
  passwordError.value = "";
}
async function openPassword() {
  clearOwnPassword();
  passwordOpen.value = true;
  await nextTick();
  currentPasswordInput.value?.focus();
}
async function closePassword() {
  if (busy.value) return;
  if (!(await confirmDiscardChanges(passwordDirty()))) return;
  passwordOpen.value = false;
  clearOwnPassword();
}
async function closeUser() {
  if (busy.value || !(await confirmDiscardChanges(userDraft.dirty.value))) return;
  show.value = false;
  form.password = "";
}

async function load() {
  try {
    users.value = await api("/users");
    error.value = "";
  } catch (e) {
    error.value = errorText(e);
  }
}
function edit(u?: User) {
  Object.assign(form, u ?? { username: "", enabled: true }, { password: "" });
  editing.value = !!u;
  userDraft.reset();
  show.value = true;
}
async function save() {
  busy.value = true;
  try {
    await api(
      editing.value ? "/users/" + encodeURIComponent(form.username) : "/users",
      json(editing.value ? "PUT" : "POST", form),
    );
    show.value = false;
    form.password = "";
    await load();
    notify("访问账号已保存");
  } catch (e) {
    notify(errorText(e), true);
  } finally {
    busy.value = false;
  }
}
async function remove(u: User) {
  if (
    !(await confirmAction(
      "删除访问账号",
      `确认删除 ${u.username}？该账号的登录会话将立即失效。`,
      "删除",
    ))
  )
    return;
  try {
    await api("/users/" + encodeURIComponent(u.username), json("DELETE"));
    await load();
  } catch (e) {
    notify(errorText(e), true);
  }
}
async function change() {
  if (busy.value) return;
  passwordError.value = "";
  if (own.password !== own.repeat) {
    passwordError.value = "两次输入的密码不一致";
    return;
  }
  busy.value = true;
  try {
    await api(
      "/auth/password",
      json("POST", {
        currentPassword: own.currentPassword,
        password: own.password,
      }),
    );
    clearOwnPassword();
    passwordOpen.value = false;
    notify("密码已修改，请重新登录");
    await refreshSession();
  } catch (e) {
    passwordError.value = errorText(e);
  } finally {
    busy.value = false;
  }
}
onMounted(load);
</script>
<template>
  <Teleport to="#page-actions" defer
    ><button class="button primary" @click="edit()">
      <Plus :size="16" />新增访问人员
    </button></Teleport
  >
  <StatusNotice variant="info"
    >当前不划分角色和资源权限。所有启用账号均可管理项目、文件、系统及其他账号；仅添加可信人员。</StatusNotice
  >
  <StatusNotice v-if="error" variant="error"
    >{{ error
    }}<template #actions
      ><button class="text-button" @click="load">重试</button></template
    ></StatusNotice
  >
  <section class="panel">
    <div class="section-head">
      <h2>访问人员</h2>
      <button class="icon-button" aria-label="刷新用户列表" @click="load">
        <RefreshCw :size="17" />
      </button>
    </div>
    <div class="table-wrap">
      <table>
        <thead>
          <tr>
            <th>账号</th>
            <th>状态</th>
            <th>密码状态</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="u in users" :key="u.username">
            <td>
              <strong>{{ u.username }}</strong>
              <span v-if="u.username === auth.username" class="badge"
                >当前账号</span
              >
            </td>
            <td>
              <span class="badge" :class="u.enabled ? 'good' : ''">{{
                u.enabled ? "已启用" : "已停用"
              }}</span>
            </td>
            <td>{{ u.mustChangePassword ? "下次登录须改密" : "已设置" }}</td>
            <td>
              <div class="row-actions" v-if="u.username !== auth.username && (u.username !== 'admin' || auth.username === 'admin')">
                <button class="text-button" @click="edit(u)">
                  编辑 / 重置密码</button
                ><button
                  class="icon-button danger-text"
                  :aria-label="'删除账号 ' + u.username"
                  @click="remove(u)"
                >
                  <Trash2 :size="16" />
                </button>
              </div>
              <span v-else-if="u.username === 'admin' && auth.username !== 'admin'" class="help">仅管理员本人可修改</span>
              <button v-else class="text-button" @click="openPassword">
                <KeyRound :size="14" />修改密码
              </button>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </section>
  <Modal v-if="passwordOpen" title="修改我的密码" @close="closePassword">
    <form
      id="own-password-editor"
      class="form-stack"
      :aria-busy="busy"
      @submit.prevent="change"
    >
      <p class="help">为当前账号 {{ auth.username }} 设置新密码。</p>
      <label
        >当前密码<CredentialInput
          ref="currentPasswordInput"
          v-model="own.currentPassword"
          required
          :disabled="busy"
      /></label>
      <label
        >新密码<CredentialInput
          v-model="own.password"
          required
          minlength="10"
          maxlength="128"
          :disabled="busy"
      /></label>
      <label
        >再次输入新密码<CredentialInput
          v-model="own.repeat"
          required
          minlength="10"
          maxlength="128"
          :disabled="busy"
      /></label>
      <StatusNotice v-if="passwordError" variant="error">{{
        passwordError
      }}</StatusNotice>
      <p class="help">
        密码需为 10–128 个字符。保存后所有旧会话失效，需要重新登录。
      </p>
    </form>
    <template #footer>
      <button
        type="button"
        class="button"
        :disabled="busy"
        @click="closePassword"
      >
        取消
      </button>
      <button
        form="own-password-editor"
        type="submit"
        class="button primary"
        :disabled="busy"
      >
        <Save :size="16" />{{ busy ? "正在保存…" : "保存新密码" }}
      </button>
    </template>
  </Modal>
  <Modal
    v-if="show"
    :title="editing ? '编辑访问账号' : '新增访问人员'"
    @close="closeUser"
    ><form id="user-editor" class="form-stack" @submit.prevent="save">
      <label
        >账号<input
          v-model="form.username"
          required
          :disabled="editing"
          minlength="3"
          maxlength="64"
          pattern="[A-Za-z0-9][A-Za-z0-9._-]{2,63}"
          autocomplete="off" /></label
      ><label
        >{{ editing ? "重置密码（留空不修改）" : "初始密码"
        }}<CredentialInput
          v-model="form.password"
          :required="!editing"
          minlength="10"
          maxlength="128" /></label
      ><label class="checkbox-label"
        ><input v-model="form.enabled" type="checkbox" />允许登录</label
      >
      <p class="help">
        新建或重置密码后，访问人员首次登录必须改密。停用和重置密码会撤销旧会话。
      </p>
    </form>
    <template #footer
      ><button class="button" :disabled="busy" @click="closeUser">取消</button
      ><button form="user-editor" class="button primary" :disabled="busy">
        保存账号
      </button></template
    ></Modal
  >
</template>
