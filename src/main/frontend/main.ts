import "./browserCompatibility";
import { createApp } from "vue";
import { createRouter, createWebHashHistory } from "vue-router";
import App from "./App.vue";
import Overview from "./pages/Overview.vue";
import { confirmDiscardChanges, guardBrowserUnload, hasUnsavedChanges } from "./unsavedChanges";
import "./style.css";
const router = createRouter({
  history: createWebHashHistory(),
  routes: [
    {
      path: "/",
      component: Overview,
      meta: { title: "概览", description: "服务器运行状态，一目了然" },
    },
    {
      path: "/projects",
      component: () => import("./pages/Projects.vue"),
      meta: { title: "项目与服务", description: "管理项目、服务与部署资源" },
    },
    {
      path: "/service-proxy",
      component: () => import("./pages/ServiceProxy.vue"),
      meta: { title: "服务代理", description: "在平台入口访问本机业务服务" },
    },
    { path: "/dependencies", component: () => import("./pages/DependencyRepository.vue"), meta: { title: "依赖仓库", description: "管理 Python 依赖资源、共享缓存与离线检测" } },
    {
      path: "/docker-images",
      component: () => import("./pages/DockerImages.vue"),
      meta: { title: "镜像仓库", description: "查看和管理当前服务器的 Docker 镜像" },
    },
    {
      path: "/nacos",
      component: () => import("./pages/Nacos.vue"),
      meta: { title: "Nacos 配置管理", description: "连接多个 Nacos 源，浏览和发布配置" },
    },
    { path: "/databases", redirect: "/databases/connections" },
    {
      path: "/databases/connections",
      component: () => import("./pages/Databases.vue"),
      meta: {
        title: "连接管理",
        description: "管理 MySQL、PostgreSQL 与 Oracle 数据源",
      },
    },
    {
      path: "/databases/executor",
      component: () => import("./pages/SqlExecutor.vue"),
      meta: {
        title: "SQL 执行器",
        description: "独立标签页选择数据源与 Schema，查询或执行服务器 SQL 脚本",
      },
    },
    {
      path: "/databases/dbx",
      component: () => import("./pages/Dbx.vue"),
      meta: { title: "DBX 工作台", description: "通过 Shipyard 代理访问本机 DBX" },
    },
    {
      path: "/system/files",
      component: () => import("./pages/Files.vue"),
      meta: { title: "文件管理", description: "浏览与管理服务器上的文件" },
    },
    {
      path: "/system/disks",
      component: () => import("./pages/Disks.vue"),
      meta: { title: "磁盘管理", description: "查看物理磁盘、分区与挂载空间" },
    },
    {
      path: "/system/firewall",
      component: () => import("./pages/Firewall.vue"),
      meta: {
        title: "防火墙",
        description: "查看网络访问规则，安全管理入站端口",
      },
    },
    {
      path: "/system/processes",
      component: () => import("./pages/Processes.vue"),
      meta: { title: "进程管理", description: "查看服务器进程与资源占用" },
    },
    {
      path: "/history",
      component: () => import("./pages/History.vue"),
      meta: { title: "发布记录", description: "追踪每一次发布及其结果" },
    },
    {
      path: "/settings",
      component: () => import("./pages/Settings.vue"),
      meta: {
        title: "环境准备",
        description: "检查 Docker、准备基础镜像并配置发布环境",
      },
    },
    {
      path: "/users",
      component: () => import("./pages/Users.vue"),
      meta: {
        title: "用户管理",
        description: "管理访问人员账号，所有启用账号拥有相同权限",
      },
    },
    { path: "/:pathMatch(.*)*", redirect: "/" },
  ],
});
router.beforeEach((to, from) =>
  to.path === from.path || confirmDiscardChanges(hasUnsavedChanges.value, "离开页面后，当前修改将丢失。确定要离开吗？"),
);
guardBrowserUnload();
createApp(App).use(router).mount("#app");
