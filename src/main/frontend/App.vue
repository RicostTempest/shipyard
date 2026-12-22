<script setup lang="ts">
import { ref, watch, onMounted, onBeforeUnmount } from "vue";
import LoginGate from "./components/LoginGate.vue";
import DeploymentQueue from "./components/DeploymentQueue.vue";
import { auth, logout, errorText, refreshSession } from "./api";
import { clearSqlSession } from "./databaseTabs";
import { useRoute, useRouter } from "vue-router";
import { deploymentQueue } from "./deploymentQueue";
import { environmentPaste, isEnvironmentZip } from "./environmentPaste";
import {
  Anchor,
  Database,
  Terminal,
  LayoutDashboard,
  Boxes,
  Layers,
  Package,
  Rocket,
  Plug,
  FolderOpen,
  HardDrive,
  ShieldCheck,
  Activity,
  History,
  Settings,
  ChevronDown,
  PanelLeftClose,
  PanelLeftOpen,
  Menu,
  ArrowUpRight,
  Server,
  LogOut,
  X,
  CheckCircle2,
  AlertCircle,
} from "@lucide/vue";
import Modal from "./components/Modal.vue";
import { ui, resolveConfirm, notify } from "./ui";
import { confirmDiscardChanges, hasUnsavedChanges } from "./unsavedChanges";
const route = useRoute();
const router = useRouter();
async function routeEnvironmentPaste(event: ClipboardEvent) {
  const target = event.target instanceof Element ? event.target : null;
  const editing = target?.closest('input:not([type="radio"]):not([type="checkbox"]):not([type="file"]), textarea, [contenteditable]:not([contenteditable="false"])');
  if (!auth.authenticated || auth.mustChangePassword || event.defaultPrevented || ui.confirm || deploymentQueue.open
    || document.querySelector('[role="dialog"]') || editing) return;
  const files = Array.from(event.clipboardData?.files || []);
  if (files.length !== 1) return;
  const file = files[0];
  if (route.path === "/projects" && !/^shipyard(?:-server)?(?:-\d[\w.-]*)?\.jar$/i.test(file.name)) return;
  const zip = /\.zip$/i.test(file.name);
  const jar = /\.jar$/i.test(file.name) && auth.enabled && auth.username === "admin";
  if (!zip && !jar) return;
  if (zip && route.path !== "/settings" && !(await isEnvironmentZip(file).catch(() => false))) return;
  if (!auth.authenticated || document.querySelector('[role="dialog"]') || deploymentQueue.open) return;
  event.preventDefault();
  if (route.path !== "/settings" && await router.push("/settings")) return;
  environmentPaste.value = { file, kind: jar ? "jar" : "zip" };
}
const onPaste = (event: ClipboardEvent) => { void routeEnvironmentPaste(event).catch((error) => notify(errorText(error), true)); };
function syncSessionOnFocus() {
  if (auth.ready && auth.authenticated) void refreshSession().catch(() => {});
}
onMounted(() => {
  document.addEventListener("paste", onPaste, true);
  window.addEventListener("focus", syncSessionOnFocus);
});
onBeforeUnmount(() => {
  document.removeEventListener("paste", onPaste, true);
  window.removeEventListener("focus", syncSessionOnFocus);
});
const groups = [
  {
    id: "publish",
    label: "发布",
    icon: Rocket,
    links: [
      { path: "/projects", label: "项目与服务", icon: Boxes },
      { path: "/service-proxy", label: "服务代理", icon: Plug },
      { path: "/history", label: "发布记录", icon: History },
    ],
  },
  {
    id: "artifacts",
    label: "制品",
    icon: Package,
    links: [
      { path: "/dependencies", label: "依赖仓库", icon: Package },
      { path: "/docker-images", label: "镜像仓库", icon: Layers },
    ],
  },
  {
    id: "database",
    label: "数据库",
    icon: Database,
    links: [
      { path: "/databases/connections", label: "连接器", icon: Plug },
      { path: "/databases/executor", label: "执行器", icon: Terminal },
      { path: "/databases/dbx", label: "DBX 工作台", icon: ArrowUpRight },
    ],
  },
  {
    id: "system",
    label: "操作系统",
    icon: Server,
    links: [
      { path: "/system/files", label: "文件管理", icon: FolderOpen },
      { path: "/system/disks", label: "磁盘管理", icon: HardDrive },
      { path: "/system/firewall", label: "防火墙", icon: ShieldCheck },
      { path: "/system/processes", label: "进程管理", icon: Activity },
    ],
  },
  {
    id: "settings",
    label: "设置",
    icon: Settings,
    links: [
      { path: "/nacos", label: "Nacos 配置管理", icon: Plug },
      { path: "/settings", label: "环境准备", icon: Settings },
      { path: "/users", label: "用户管理", icon: ShieldCheck },
    ],
  },
];
const navigationKey = "shipyard.sidebar";
function readNavigation(): {
  collapsed: boolean;
  groups: Record<string, boolean>;
} {
  try {
    const saved = JSON.parse(localStorage.getItem(navigationKey) || "{}");
    return {
      collapsed: saved?.collapsed === true,
      groups: Object.fromEntries(
        groups.map((group) => [group.id, saved?.groups?.[group.id] !== false]),
      ),
    };
  } catch {
    return {
      collapsed: false,
      groups: Object.fromEntries(groups.map((group) => [group.id, true])),
    };
  }
}
const navigation = readNavigation();
const collapsed = ref(navigation.collapsed);
const expanded = ref(navigation.groups);
watch(
  [collapsed, expanded],
  () => {
    try {
      localStorage.setItem(
        navigationKey,
        JSON.stringify({ collapsed: collapsed.value, groups: expanded.value }),
      );
    } catch {
      /* Navigation remains usable when browser storage is unavailable. */
    }
  },
  { deep: true },
);
watch(
  () => route.path,
  (path) => {
    const group = groups.find((item) =>
      item.links.some((link) => link.path === path),
    );
    if (group) expanded.value[group.id] = true;
    mobile.value = false;
  },
);
const mobile = ref(false);
const shellReady = ref(false);
// Header teleport targets must exist before routed pages are mounted.
watch(
  () => auth.ready && auth.authenticated && !auth.mustChangePassword,
  (active) => {
    shellReady.value = active;
  },
  { flush: "post" },
);
// Do not retain SQL/results if a session expires or another user signs in.
watch(
  () => auth.authenticated,
  (active, previous) => {
    if (!active && previous) {
      clearSqlSession();
      environmentPaste.value = undefined;
    }
  },
);
async function signOut() {
  if (!(await confirmDiscardChanges(hasUnsavedChanges.value, "退出登录后，当前修改将丢失。确定要退出吗？"))) return;
  try {
    await logout();
  } catch (error) {
    notify(errorText(error), true);
  }
}
</script>
<template>
  <LoginGate
    v-if="!auth.ready || !auth.authenticated || auth.mustChangePassword"
  />
  <template v-else>
    <a class="skip-link" href="#main-content">跳到主要内容</a>
    <div
      class="app-shell"
      :class="{ 'is-collapsed': collapsed, 'mobile-open': mobile }"
    >
      <button
        v-if="mobile"
        class="sidebar-scrim"
        aria-label="关闭导航"
        @click="mobile = false"
      ></button>
      <aside class="sidebar">
          <RouterLink to="/" class="brand" @click="mobile = false"
          ><span class="brand-symbol"><Anchor :size="25" /></span
          ><span class="brand-name"
            >Shipyard<small>服务器工作台</small></span
          ></RouterLink
        >
        <nav aria-label="主导航">
          <RouterLink
            to="/"
            class="nav-item"
            :title="collapsed ? '概览' : undefined"
            @click="mobile = false"
          >
            <LayoutDashboard :size="19" /><span>概览</span>
          </RouterLink>
          <section v-for="group in groups" :key="group.id" class="nav-group">
            <button
              type="button"
              class="nav-group-toggle"
              :class="{
                'is-active': group.links.some(
                  (link) => link.path === route.path,
                ),
              }"
              :aria-expanded="expanded[group.id]"
              :aria-controls="'navigation-' + group.id"
              @click="expanded[group.id] = !expanded[group.id]"
            >
              <component :is="group.icon" :size="18" aria-hidden="true" />
              <span>{{ group.label }}</span>
              <ChevronDown
                :size="15"
                class="nav-group-chevron"
                :class="{ 'is-folded': !expanded[group.id] }"
                aria-hidden="true"
              />
            </button>
            <div
              :id="'navigation-' + group.id"
              class="nav-group-children"
              :class="{ 'is-closed': !expanded[group.id] }"
            >
              <RouterLink
                v-for="link in group.links"
                :key="link.path"
                :to="link.path"
                class="nav-item sub"
                :title="collapsed ? link.label : undefined"
                @click="mobile = false"
              >
                <component :is="link.icon" :size="18" /><span>{{
                  link.label
                }}</span>
              </RouterLink>
            </div>
          </section>
        </nav>
        <div class="sidebar-bottom">
          <a href="/legacy" class="legacy-link" title="切换旧版工作台"
            ><ArrowUpRight :size="17" /><span>旧版工作台</span></a
          >
          <div class="node-label">
            <Server :size="16" /><span>{{ auth.centerRole === 'RELEASE_EXECUTION' ? '发布执行中心' : '全能力中心' }}</span
            ><i class="dot neutral"></i>
          </div>
          <button
            class="collapse-button"
            @click="collapsed = !collapsed"
            :aria-label="collapsed ? '展开侧栏' : '收起侧栏'"
          >
            <PanelLeftOpen v-if="collapsed" :size="18" /><PanelLeftClose
              v-else
              :size="18"
            /><span>收起侧栏</span>
          </button>
        </div>
      </aside>
      <div class="workspace">
        <header class="topbar">
          <div class="breadcrumb">
            <button
              class="icon-button mobile-menu"
              aria-label="展开导航"
              @click="mobile = true"
            >
              <Menu :size="20" /></button
            ><span class="breadcrumb-root">工作空间</span
            ><span class="breadcrumb-separator">/</span
            ><strong>{{ route.meta.title }}</strong>
          </div>
          <div class="topbar-right">
            <DeploymentQueue />
            <button
              class="topbar-action logout-action"
              aria-label="退出登录"
              :title="`退出登录 · ${auth.username}`"
              @click="signOut"
            >
              <LogOut :size="16" aria-hidden="true" />
            </button>
          </div>
        </header>
        <main id="main-content" tabindex="-1">
          <h1 class="page-title-sr-only">{{ route.meta.title }}</h1>
          <div class="page-heading"><div id="page-actions"></div></div>
          <RouterView v-if="shellReady" :key="route.path" />
        </main>
        <footer class="page-footer">
          <span>Shipyard · 让每一次发布井然有序</span><span>Vue 3 控制台</span>
        </footer>
      </div>
    </div>
    <Transition name="toast"
      ><div
        v-if="ui.toast"
        class="toast"
        :class="{ error: ui.error }"
        :role="ui.error ? 'alert' : 'status'"
        :aria-live="ui.error ? 'assertive' : 'polite'"
        aria-atomic="true"
      >
        <AlertCircle
          v-if="ui.error"
          :size="19"
          aria-hidden="true"
        /><CheckCircle2 v-else :size="19" aria-hidden="true" /><span>{{
          ui.toast
        }}</span
        ><button
          class="icon-button"
          aria-label="关闭提示"
          @click="ui.toast = ''"
        >
          <X :size="16" />
        </button></div></Transition
    ><Modal
      v-if="ui.confirm"
      :title="ui.confirm.title"
      :warning="ui.confirm.warning"
      described-by="action-confirmation-message"
      @close="resolveConfirm(false)"
      ><p id="action-confirmation-message" class="confirm-message">{{ ui.confirm.message }}</p>
      <template #footer
        ><button
          class="button"
          :data-modal-initial-focus="ui.confirm.warning ? '' : undefined"
          @click="resolveConfirm(false)"
        >{{ ui.confirm.cancelLabel }}</button
        ><button
          class="button"
          :class="ui.confirm.danger ? 'danger' : 'primary'"
          @click="resolveConfirm(true)"
        >
          {{ ui.confirm.label }}
        </button></template
      ></Modal
    >
  </template>
</template>
