import { defineConfig } from "@playwright/test";
export default defineConfig({
  testDir: ".",
  testMatch: "**/*.e2e.ts",
  workers: 1,
  fullyParallel: false,
  retries: 0,
  timeout: 30000,
  outputDir: "../../../outputs/2026-11-17-vue3-console-refactor/tmp/playwright",
  reporter: [
    ["list"],
    [
      "json",
      {
        outputFile:
          "../../../outputs/2026-11-17-vue3-console-refactor/reports/playwright.json",
      },
    ],
  ],
  use: {
    baseURL: process.env.CONSOLE_URL || "http://127.0.0.1:15176/console/",
    headless: true,
    channel: "chrome",
    viewport: { width: 1440, height: 980 },
  },
});
