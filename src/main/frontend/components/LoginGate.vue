<script setup lang="ts">
import StatusNotice from "./StatusNotice.vue";
import CredentialInput from "./CredentialInput.vue";
import { ref, onMounted } from "vue";
import { Anchor, LogIn, RefreshCw } from "@lucide/vue";
import { api, json, auth, refreshSession, errorText } from "../api";
const username = ref("admin"),
  password = ref(""),
  currentPassword = ref(""),
  repeat = ref(""),
  busy = ref(false),
  error = ref("");
async function check() {
  try {
    await refreshSession();
    error.value = "";
  } catch (e) {
    error.value = errorText(e);
  }
}
async function submit() {
  busy.value = true;
  error.value = "";
  try {
    if (auth.authenticated && auth.mustChangePassword) {
      if (password.value !== repeat.value) throw Error("两次输入的密码不一致");
      await api(
        "/auth/password",
        json("POST", {
          currentPassword: currentPassword.value,
          password: password.value,
        }),
      );
      password.value = "";
      repeat.value = "";
      currentPassword.value = "";
      await refreshSession();
    } else {
      Object.assign(
        auth,
        await api(
          "/auth/login",
          json("POST", { username: username.value, password: password.value }),
        ),
      );
      currentPassword.value = password.value;
      password.value = "";
    }
  } catch (e) {
    error.value = errorText(e);
  } finally {
    busy.value = false;
  }
}
onMounted(check);
</script>
<template>
  <slot v-if="auth.ready && auth.authenticated && !auth.mustChangePassword" />
  <div v-else class="login-screen">
    <section class="login-panel">
      <div class="login-brand">
        <Anchor :size="28" /><strong>Shipyard</strong>
      </div>
      <h1>
        {{ auth.mustChangePassword ? "设置你的新密码" : "登录服务器工作台" }}
      </h1>
      <p class="help">
        {{
          auth.mustChangePassword
            ? "首次登录或管理员重置后，请先修改密码。"
            : "使用统一账号访问项目、文件和系统管理。所有访问人员拥有相同操作权限。"
        }}
      </p>
      <StatusNotice v-if="error" variant="error">{{ error }}</StatusNotice>
      <form
        v-if="auth.ready"
        :key="auth.mustChangePassword ? 'password-change' : 'login'"
        class="form-stack"
        @submit.prevent="submit"
      >
        <template v-if="auth.mustChangePassword">
          <label>
            当前密码<CredentialInput v-model="currentPassword" required />
          </label>
          <label>
            新密码<CredentialInput
              v-model="password"
              required
              minlength="10"
              maxlength="128"
            />
          </label>
          <label>
            再次输入新密码<CredentialInput
              v-model="repeat"
              required
              minlength="10"
            />
          </label>
        </template>
        <template v-else>
          <label>
            账号<input
              v-model="username"
              name="username"
              required
              autocomplete="username"
              autofocus
            />
          </label>
          <label>
            密码<input
              v-model="password"
              name="password"
              type="password"
              required
              maxlength="128"
              autocomplete="current-password"
            />
          </label>
        </template>
        <button class="button primary" :disabled="busy">
          <LogIn :size="16" />{{
            busy
              ? "正在处理…"
              : auth.mustChangePassword
                ? "保存新密码并重新登录"
                : "登录"
          }}
        </button>
      </form>
      <button v-else class="button" @click="check">
        <RefreshCw :size="16" />{{ error ? "重新连接" : "正在连接服务器…" }}
      </button>
      <p class="help">
        登录状态自动保存在此浏览器中，退出登录或修改密码后失效。请通过可信网络访问，正式部署应启用
        HTTPS。
      </p>
    </section>
  </div>
</template>
