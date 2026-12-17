<script setup lang="ts">
import StatusNotice from "../components/StatusNotice.vue";
import { ref, computed, onMounted } from "vue";
import {
  ShieldCheck,
  RefreshCw,
  Plus,
  Trash2,
  Search,
  LockKeyhole,
} from "@lucide/vue";
import { api, json, errorText, credentials } from "../api";
import { confirmAction, notify } from "../ui";
import type { Firewall } from "../types";
import Modal from "../components/Modal.vue";
import { confirmDiscardChanges, trackUnsavedChanges, useFormDraft } from "../unsavedChanges";
const status = ref<Firewall>();
const error = ref("");
const busy = ref(false);
const search = ref("");
const show = ref(false);
const port = ref(8080);
const protocol = ref("tcp");
const source = ref("0.0.0.0/0");
const action = ref("allow");
const ruleDraft = useFormDraft(() => [port.value, protocol.value, source.value, action.value]);
trackUnsavedChanges(() => show.value && ruleDraft.dirty.value);
function openRule() {
  port.value = 8080;
  protocol.value = "tcp";
  source.value = "0.0.0.0/0";
  action.value = "allow";
  show.value = true;
}
async function closeRule() {
  if (busy.value || !(await confirmDiscardChanges(ruleDraft.dirty.value))) return;
  show.value = false;
}
const filtered = computed(
  () =>
    status.value?.rules.filter((r) =>
      r.description.toLowerCase().includes(search.value.toLowerCase()),
    ) ?? [],
);
const stateName = computed(
  () =>
    ({
      ACTIVE: "运行中",
      INACTIVE: "未启用",
      UNKNOWN: "状态未知",
      UNAVAILABLE: "不可用",
      AVAILABLE: "可读取",
    })[status.value?.state ?? ""] ?? "未连接",
);
async function load() {
  if (busy.value) return;
  busy.value = true;
  try {
    status.value = await api<Firewall>("/system/firewall", {}, "system");
    error.value = "";
  } catch (e) {
    error.value = errorText(e);
  } finally {
    busy.value = false;
  }
}
async function save() {
  if (
    !(await confirmAction(
      "确认防火墙变更",
      `为 ${source.value} ${action.value === "allow" ? "允许" : "拒绝"}入站 ${port.value}/${protocol.value}。错误配置可能中断网络访问。平台不会开启/关闭防火墙，也不会批量清理规则。`,
      "添加规则",
    ))
  )
    return;
  busy.value = true;
  try {
    status.value = await api(
      "/system/firewall/rules",
      json("POST", {
        port: port.value,
        protocol: protocol.value,
        source: source.value,
        action: action.value,
        confirmed: true,
      }),
      "system",
    );
    show.value = false;
    notify("防火墙规则已提交");
  } catch (e) {
    notify(errorText(e), true);
  } finally {
    busy.value = false;
  }
}
async function remove(id: string, description: string) {
  if (
    !(await confirmAction(
      "删除平台规则",
      description + "\n仅删除此条 Shipyard 标记的规则。",
      "删除规则",
    ))
  )
    return;
  busy.value = true;
  try {
    status.value = await api(
      "/system/firewall/rules/" + encodeURIComponent(id) + "?confirmed=true",
      json("DELETE"),
      "system",
    );
    notify("规则已删除");
  } catch (e) {
    notify(errorText(e), true);
  } finally {
    busy.value = false;
  }
}
onMounted(() => {
  void load();
});
</script>
<template>
  <Teleport to="#page-actions"
    ><div class="actions">
      <button class="button" :disabled="busy" @click="load">
        <RefreshCw :size="15" />刷新</button
      ><button
        class="button primary"
        :disabled="!status?.writable || busy"
        @click="openRule"
      >
        <Plus :size="16" />添加入站规则
      </button>
    </div></Teleport
  >
  <StatusNotice v-if="error" variant="error"
    >{{ error
    }}<template #actions
      ><button class="text-button" @click="load">重试</button></template
    ></StatusNotice
  >
  <section class="panel firewall-overview">
    <span class="security-icon"><ShieldCheck :size="30" /></span>
    <div>
      <h2>
        {{ status?.backend || "服务器防火墙" }}
        <span
          class="badge"
          :class="
            status?.state === 'ACTIVE'
              ? 'good'
              : status?.state === 'UNKNOWN'
                ? 'bad'
                : ''
          "
          >{{ stateName }}</span
        >
      </h2>
      <p>
        {{
          status?.scope || "仅管理当前操作系统可见的防火墙，不影响云厂商安全组"
        }}
      </p>
    </div>
    <span class="read-only" v-if="!status?.writable"
      ><LockKeyhole :size="15" />只读保护</span
    >
  </section>
  <StatusNotice variant="info"
    >防火墙写入默认关闭。Linux UFW / firewalld 支持受控入站规则；Windows
    只读。禁止拒绝 SSH 22 和平台端口，禁止删除非 Shipyard
    规则。不提供全局启停。</StatusNotice
  >
  <section class="panel">
    <div class="table-toolbar">
      <h2>访问规则</h2>
      <div class="search-box">
        <Search :size="17" /><input
          v-model="search"
          placeholder="搜索端口、协议或来源"
          aria-label="搜索防火墙规则"
        />
      </div>
    </div>
    <div v-if="busy && !status" class="loading-panel">正在探测系统防火墙…</div>
    <div v-else-if="filtered.length" class="table-wrap">
      <table>
        <thead>
          <tr>
            <th>原生规则</th>
            <th>管理归属</th>
            <th class="right">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="rule in filtered" :key="rule.id">
            <td>
              <code class="rule-text">{{ rule.description }}</code>
            </td>
            <td>
              <span class="badge" :class="rule.managed ? '' : 'neutral'">{{
                rule.managed ? "Shipyard" : "系统 / 外部"
              }}</span>
            </td>
            <td>
              <div class="row-actions">
                <button
                  v-if="rule.managed"
                  class="icon-button danger-text"
                  :disabled="!status?.writable || busy"
                  aria-label="删除平台规则"
                  @click="remove(rule.id, rule.description)"
                >
                  <Trash2 :size="16" /></button
                ><span v-else class="muted">受保护</span>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <div v-else class="empty">
      <ShieldCheck :size="38" /><strong>{{
        status ? "没有可显示的规则" : "尚未读取防火墙"
      }}</strong>
      <p>
        {{
          status
            ? "请结合原生状态详情检查服务、端口或平台权限；空列表不代表没有防护。"
            : "刷新以读取服务器规则。"
        }}
      </p>
    </div>
    <div class="table-footer">
      <span>{{ filtered.length }} 条原生规则</span
      ><span>云安全组请在云平台单独管理</span>
    </div>
  </section>
  <section v-if="status" class="panel details-panel">
    <h2>原生状态与能力说明</h2>
    <pre class="native-output">{{ status.message }}</pre>
    <p class="help" v-if="!status.writable">
      Linux 规则管理需要运行中的 UFW 或 firewalld，以及 Shipyard 服务账号的相应权限。
      若部署时关闭了规则管理，请管理员检查 QUICK_DEPLOY_FIREWALL_WRITE_ENABLED。
    </p>
  </section>
  <Modal v-if="show" title="添加入站规则" @close="closeRule"
    ><form id="firewall-rule" class="form-grid" @submit.prevent="save">
      <label
        >端口<input
          v-model.number="port"
          type="number"
          min="1"
          max="65535"
          required /></label
      ><label
        >协议<select v-model="protocol">
          <option>tcp</option>
          <option>udp</option>
        </select></label
      ><label
        >动作<select v-model="action">
          <option value="allow">允许</option>
          <option value="deny">拒绝</option>
        </select></label
      ><label
        >来源 IP / CIDR<input
          v-model="source"
          required
          placeholder="例如 192.168.1.0/24"
      /></label>
      <p class="help full">
        建议限制来源地址，0.0.0.0/0 表示全部 IPv4。firewalld
        规则为运行期规则；UFW 由系统持久保存。
      </p>
    </form>
    <template #footer
      ><button class="button" :disabled="busy" @click="closeRule">取消</button
      ><button class="button primary" form="firewall-rule" :disabled="busy">
        确认规则
      </button></template
    ></Modal
  >
</template>
