import { defineConfig } from "vite";
import vue from "@vitejs/plugin-vue";
export default defineConfig({
  plugins: [vue()],
  base: "/console/",
  build: {
    // Lower optional chaining and nullish coalescing for older module-capable browsers.
    target: "es2019",
    outDir: "../resources/static/console",
    emptyOutDir: true,
    rollupOptions: {
      output: {
        manualChunks(id) {
          if (id.includes("/node_modules/zrender/")) return "vendor-zrender";
          if (id.includes("/node_modules/echarts/")) return "vendor-echarts";
          if (
            id.includes("/node_modules/@vue/") ||
            id.includes("/node_modules/vue/") ||
            id.includes("/node_modules/vue-router/")
          )
            return "vendor-vue";
        },
      },
    },
  },
  server: {
    port: 5176,
    proxy: {
      "/api": {
        target: process.env.SHIPYARD_API_TARGET || "http://127.0.0.1:8210",
        // Keep the browser authority (including port) for login origin validation.
        changeOrigin: false,
      },
      "/legacy": process.env.SHIPYARD_API_TARGET || "http://127.0.0.1:8210",
    },
  },
});
