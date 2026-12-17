import { test, expect } from "@playwright/test";
import { resolve } from "node:path";
import { mkdir, readdir, readFile, stat, unlink, writeFile } from "node:fs/promises";
const api = process.env.E2E_API_URL || "http://127.0.0.1:18210/api/v2";
const pageErrors = new WeakMap<object, string[]>();
const directory = (
  process.env.E2E_SERVER_FILES_DIR ||
  resolve(
    process.cwd(),
    "../../../outputs/2026-11-17-vue3-console-refactor/tmp/browser-files",
  )
)
  .split(String.fromCharCode(92))
  .join("/");
test.beforeEach(async ({ page }) => {
  const errors: string[] = [];
  pageErrors.set(page, errors);
  page.on("pageerror", (error) => errors.push(error.message));
  const username = process.env.E2E_USERNAME || "admin";
  const password = process.env.E2E_PASSWORD;
  if (!password)
    throw new Error("Set E2E_PASSWORD for an isolated acceptance server");
  const response = await page.request.post(api + "/auth/login", {
    data: { username, password },
  });
  expect(response.ok()).toBe(true);
  const session = (await response.json()).data;
  expect(
    session.mustChangePassword,
    "Change the bootstrap password before running acceptance tests",
  ).toBe(false);
  expect(session.authenticated).toBe(true);
});
test.afterEach(async ({ page }) => {
  expect(pageErrors.get(page)).toEqual([]);
});
test("overview displays real samples, switches series, pauses, and has no JavaScript errors", async ({
  page,
}) => {
  const errors: string[] = [];
  page.on("pageerror", (e) => errors.push(e.message));
  await page.goto("./");
  await expect(page.getByText("资源状态", { exact: true })).toBeVisible();
  await expect(page.locator(".host-title strong")).not.toHaveText("读取中");
  await page.getByRole("button", { name: "磁盘 IO", exact: true }).click();
  await expect(
    page.getByRole("img", { name: "读取、写入实时趋势图" }),
  ).toBeVisible();
  await page.getByRole("button", { name: "暂停刷新" }).click();
  await expect(page.getByText("已暂停刷新", { exact: true })).toBeVisible();
  await page.getByRole("button", { name: "恢复刷新" }).click();
  await expect(page.getByText("每 3 秒更新", { exact: true })).toBeVisible();
  expect(errors).toEqual([]);
});
test("mobile navigation works without page overflow", async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  await page.goto("./");
  await expect(
    page.getByRole("heading", { name: "概览", exact: true }),
  ).toBeVisible();
  await expect
    .poll(() =>
      page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),
    )
    .toBe(true);
  await page.getByRole("button", { name: "展开导航" }).click();
  await page
    .getByRole("link", { name: "文件管理", exact: true })
    .first()
    .click();
  await expect(
    page.getByRole("heading", { name: "文件管理", exact: true }),
  ).toBeVisible();
  await expect
    .poll(() =>
      page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),
    )
    .toBe(true);
});
test("service CRUD keeps deployment resources as a sibling tab", async ({
  page,
}) => {
  await page.goto("./#/projects");
  await page
    .getByRole("button", { name: "创建服务", exact: true })
    .first()
    .click();
  const dialog = page.getByRole("dialog", { name: "创建服务" });
  const code = "browser-smoke-" + Date.now();
  await dialog.getByLabel("服务名称", { exact: true }).fill(code);
  await dialog.getByLabel("配置编码", { exact: true }).fill(code);
  await dialog.getByLabel("发布机制", { exact: true }).selectOption("FREE_SCRIPT");
  await dialog
    .getByLabel("部署路径", { exact: true })
    .fill(directory + "/deploy");
  await dialog
    .getByLabel("发布命令", { exact: true })
    .fill("echo browser-smoke");
  await dialog.getByRole("button", { name: "创建服务", exact: true }).click();
  await expect(
    page.getByRole("heading", { name: code, exact: true }),
  ).toBeVisible();
  const card = page.locator(".project-card").filter({ hasText: code });
  await expect(card).not.toContainText(directory + "/deploy");
  await expect(card.locator(".project-path")).toHaveCount(0);
  await expect(card.getByRole("button", { name: "0 个资源包" })).toBeVisible();
  await card.getByRole("button", { name: "服务配置", exact: true }).click();
  await expect(
    page.getByRole("dialog").getByLabel("部署路径", { exact: true }),
  ).toHaveValue(directory + "/deploy");
  await page
    .getByRole("dialog")
    .getByLabel("服务名称", { exact: true })
    .fill(code + "-edited");
  await page.getByRole("button", { name: "保存服务" }).click();
  await expect(
    page.getByRole("heading", { name: code + "-edited", exact: true }),
  ).toBeVisible();
  await page.getByRole("button", { name: /部署资源/ }).click();
  await expect(
    page.getByRole("button", { name: "上传资源" }).first(),
  ).toBeVisible();
  await page.getByRole("button", { name: /^服务 \d/ }).click();
  await page
    .getByRole("button", { name: "删除服务 " + code + "-edited" })
    .click();
  await page
    .getByRole("dialog", { name: "删除服务" })
    .getByRole("button", { name: "删除服务", exact: true })
    .click();
  await expect(
    page.getByRole("heading", { name: code + "-edited", exact: true }),
  ).toHaveCount(0);
});
test("service parameters can import from a server file or text and use one horizontal scrollbar", async ({ page }) => {
  const folder = directory + "/parameter-import-" + Date.now();
  await mkdir(folder, { recursive: true });
  await writeFile(folder + "/.env", "APP_MODE=from-file\nSERVER_PORT=8080\n", "utf8");
  await page.goto("./#/projects");
  await page.getByRole("button", { name: "创建服务", exact: true }).first().click();
  const service = page.getByRole("dialog", { name: "创建服务" });
  await service.getByRole("combobox", { name: "发布机制", exact: true }).selectOption("FREE_SCRIPT");
  await service.getByLabel("部署路径", { exact: true }).fill(folder);
  await service.getByRole("button", { name: "选择服务器文件" }).click();
  await page.getByRole("dialog", { name: "选择服务器参数文件" })
    .getByRole("button", { name: ".env", exact: true }).click();
  await expect(service.getByLabel("APP_MODE服务值")).toHaveValue("from-file");
  await expect(service.getByLabel("SERVER_PORT服务值")).toHaveValue("8080");

  await service.getByRole("button", { name: "粘贴参数文本" }).click();
  const inputDialog = page.getByRole("dialog", { name: "粘贴参数文本" });
  await inputDialog.getByLabel("参数文本").fill("invalid");
  await inputDialog.getByRole("button", { name: "解析并填入" }).click();
  await expect(inputDialog.getByRole("alert")).toContainText("第 1 行缺少等号");
  await inputDialog.getByLabel("参数文本").fill("APP_MODE=from-text\nAPP_REGION=上海");
  await inputDialog.getByRole("button", { name: "解析并填入" }).click();
  await expect(inputDialog).toHaveCount(0);
  await expect(service.getByLabel("APP_MODE服务值")).toHaveValue("from-text");
  await expect(service.getByLabel("APP_REGION服务值")).toHaveValue("上海");
  await expect(service.getByLabel("SERVER_PORT服务值")).toHaveValue("8080");

  const region = service.getByRole("region", { name: "启动参数表格，可左右滚动" });
  const slider = service.getByRole("slider", { name: "横向滚动参数表" });
  await expect(slider).toHaveCount(1);
  for (const viewport of [{ width: 1440, height: 980 }, { width: 390, height: 844 }]) {
    await page.setViewportSize(viewport);
    await expect.poll(() => region.evaluate((element) => {
      const style = getComputedStyle(element);
      const borders = parseFloat(style.borderTopWidth) + parseFloat(style.borderBottomWidth);
      return element.scrollWidth > element.clientWidth && (element as HTMLElement).offsetHeight - element.clientHeight === borders;
    })).toBe(true);
    await slider.press("Home");
    await slider.press("End");
    await expect.poll(() => region.evaluate((element) => element.scrollLeft)).toBeGreaterThan(0);
  }
});
test("file manager creates, edits, renames, downloads, and deletes an isolated test file", async ({
  page,
}) => {
  await mkdir(directory, { recursive: true });
  await page.goto("./#/system/files?path=" + encodeURIComponent(directory));
  await page.getByRole("button", { name: "新建", exact: true }).click();
  await page
    .getByRole("dialog")
    .getByLabel("名称", { exact: true })
    .fill("browser-created.txt");
  await page
    .getByRole("dialog")
    .getByRole("button", { name: "创建", exact: true })
    .click();
  await page
    .getByRole("button", { name: "browser-created.txt", exact: true })
    .click();
  await page
    .getByLabel("文件内容", { exact: true })
    .fill("Shipyard Vue 3 real filesystem verification");
  await page.getByRole("button", { name: "保存修改" }).click();
  await page
    .getByRole("dialog", { name: "覆盖保存文件" })
    .getByRole("button", { name: "保存文件", exact: true })
    .click();
  await expect(page.getByRole("status")).toContainText("文件已保存");
  await page
    .getByRole("dialog")
    .getByRole("button", { name: "关闭", exact: true })
    .click();
  await page
    .getByRole("button", { name: "重命名 browser-created.txt" })
    .click();
  await page.getByLabel("新名称", { exact: true }).fill("browser-renamed.txt");
  await page.getByRole("button", { name: "保存名称" }).click();
  const download = page.waitForEvent("download");
  await page.getByRole("button", { name: "下载 browser-renamed.txt" }).click();
  expect((await download).suggestedFilename()).toBe("browser-renamed.txt");
  await page.getByRole("button", { name: "删除 browser-renamed.txt" }).click();
  await page
    .getByRole("dialog", { name: "删除文件" })
    .getByRole("button", { name: "删除", exact: true })
    .click();
  await expect(
    page.getByRole("button", { name: "browser-renamed.txt", exact: true }),
  ).toHaveCount(0);
});
test("one login opens processes and firewall without module tokens", async ({
  page,
}) => {
  await page.goto("./#/system/processes");
  await expect(page.locator("tbody tr").first()).toBeVisible();
  await expect(page.getByText("已保护", { exact: true }).first()).toBeVisible();
  await expect(page.getByLabel("系统管理令牌", { exact: true })).toHaveCount(0);
  await page.getByRole("link", { name: "防火墙", exact: true }).first().click();
  await expect(page.getByText("只读保护", { exact: true })).toBeVisible();
  await expect(
    page.getByRole("button", { name: "添加入站规则" }),
  ).toBeDisabled();
});
test("overview retains last sample and shows retry when monitoring becomes unavailable", async ({
  page,
}) => {
  await page.goto("./");
  await expect(page.locator(".host-title strong")).not.toHaveText("读取中");
  await page.route("**/api/v2/system/metrics", (route) =>
    route.fulfill({
      status: 503,
      contentType: "application/json",
      body: JSON.stringify({ code: 503, message: "测试：采样暂不可用" }),
    }),
  );
  await page.getByRole("button", { name: "刷新", exact: true }).click();
  await expect(page.getByRole("alert")).toContainText("测试：采样暂不可用");
  await expect(page.locator(".host-title strong")).not.toHaveText("读取中");
});

test("artifact upload publishes a real isolated resource and records the result", async ({
  page,
}) => {
  const request = page.request;
  const session = (await (await request.get(api + "/auth/session")).json())
    .data;
  const headers = { "X-CSRF-Token": session.csrfToken };
  const oldConfigs = (await (await request.get(api + "/configs")).json()).data;
  const oldArtifacts = (await (await request.get(api + "/files")).json()).data;
  for (const item of oldArtifacts.filter(
    (item: { name: string }) => item.name === "browser-release.txt",
  ))
    await request.delete(api + "/files/" + item.id, { headers });
  for (const item of oldConfigs.filter(
    (item: { code: string }) => item.code === "browser-release",
  ))
    await request.delete(api + "/configs/" + item.id, { headers });
  const configResponse = await request.post(api + "/configs", {
    headers,
    data: {
      code: "browser-release",
      name: "浏览器发布验证",
      deployType: "BACKEND",
      deployPath: directory + "/release",
      filePattern: ".*\\.txt$",
      command: "echo shipyard-browser-release-ok",
      commandExecutor: "CMD",
      workingDirectory: "",
    },
  });
  const config = (await configResponse.json()).data;
  expect(configResponse.status()).toBe(201);
  try {
    await page.goto("./#/projects?tab=resources");
    await page
      .getByRole("combobox", { name: "上传资源关联服务" })
      .selectOption(String(config.id));
    await page.locator("input[type=file]").setInputFiles({
      name: "browser-release.txt",
      mimeType: "text/plain",
      buffer: Buffer.from("isolated release payload"),
    });
    await expect(
      page.getByText("browser-release.txt", { exact: true }).first(),
    ).toBeVisible();
    const resourceRow = page
      .getByRole("row")
      .filter({ hasText: "browser-release.txt" })
      .first();
    const [download] = await Promise.all([
      page.waitForEvent("download"),
      resourceRow.getByRole("link", { name: "下载资源 browser-release.txt" }).click(),
    ]);
    expect(download.suggestedFilename()).toBe("browser-release.txt");
    expect(await readFile(await download.path(), "utf8")).toBe("isolated release payload");
    await resourceRow.getByRole("button", { name: "发布", exact: true }).click();
    await page
      .getByRole("dialog", { name: "确认发布" })
      .getByRole("button", { name: "开始发布" })
      .click();
    const queue = page.getByRole("region", { name: "后台任务面板" });
    const task = queue
      .locator(".queue-task")
      .filter({ hasText: "browser-release.txt" })
      .first();
    await expect(task).toContainText("已完成", { timeout: 20000 });
    await task.click();
    const logs = page.getByRole("dialog", {
      name: "browser-release.txt · 部署日志",
    });
    await expect(logs).toContainText("100%");
    await expect(logs.getByLabel("部署日志内容")).toContainText(
      "shipyard-browser-release-ok",
    );
    await logs.getByRole("button", { name: "关闭", exact: true }).click();
    await page
      .getByRole("link", { name: "发布记录", exact: true })
      .first()
      .click();
    await expect(
      page.getByText("browser-release.txt", { exact: true }).first(),
    ).toBeVisible();
    await page.getByRole("button", { name: "查看详情" }).first().click();
    await expect(page.getByRole("dialog", { name: "发布详情" })).toContainText(
      "shipyard-browser-release-ok",
    );
  } finally {
    const files = (await (await request.get(api + "/files")).json()).data;
    for (const item of files.filter(
      (item: { configId: number }) => item.configId === config.id,
    ))
      await request.delete(api + "/files/" + item.id, { headers });
    await request.delete(api + "/configs/" + config.id, { headers });
  }
});

test("overview removes duplicate shortcuts and aligns column bottoms", async ({
  page,
}) => {
  await page.goto("./");
  await expect(page.locator(".host-title strong")).not.toHaveText("读取中");
  await expect(
    page.getByRole("heading", { name: "系统工具", exact: true }),
  ).toHaveCount(0);
  const bottom = await page.evaluate(() => {
    const main = document
      .querySelector(".overview-main > :last-child")!
      .getBoundingClientRect();
    const side = document
      .querySelector(".overview-side > :last-child")!
      .getBoundingClientRect();
    return Math.abs(main.bottom - side.bottom);
  });
  expect(bottom).toBeLessThan(2);
});
test("disk management authenticates and shows real filesystems and devices", async ({
  page,
}) => {
  await page.goto("./#/system/disks");
  await expect(
    page.getByRole("heading", { name: "物理磁盘与分区", exact: true }),
  ).toBeVisible();
  await expect(page.locator("tbody tr").first()).toBeVisible();
  await expect(
    page.getByRole("button", { name: /格式化|卸载|挂载磁盘/ }),
  ).toHaveCount(0);
  await page.getByLabel("搜索磁盘").fill("no-device-matches-unique");
  await expect(
    page.getByText("没有匹配的挂载点", { exact: true }),
  ).toBeVisible();
  await page.getByLabel("搜索磁盘").fill("");
  const browse = page
    .getByRole("link", { name: "浏览文件", exact: true })
    .first();
  const href = await browse.getAttribute("href");
  expect(href).toContain("/system/files?path=");
  await page.setViewportSize({ width: 390, height: 844 });
  await expect
    .poll(() =>
      page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),
    )
    .toBe(true);
});

test("users share access, forced password change and logout revoke the session", async ({
  page,
  browser,
}) => {
  const username = "e2e-" + Date.now();
  await page.goto("./#/users");
  await page.getByRole("button", { name: "新增访问人员", exact: true }).click();
  const dialog = page.getByRole("dialog", { name: "新增访问人员" });
  await dialog.getByLabel("账号", { exact: true }).fill(username);
  await dialog.getByLabel("初始密码").fill("TemporaryPassword2026!");
  await dialog.getByRole("button", { name: "保存账号" }).click();
  const row = page.getByRole("row").filter({ hasText: username });
  await expect(row).toContainText("下次登录须改密");
  const other = await browser.newContext();
  try {
    const guest = await other.newPage();
    await guest.goto("./");
    await guest.getByLabel("账号", { exact: true }).fill(username);
    await guest
      .getByLabel("密码", { exact: true })
      .fill("TemporaryPassword2026!");
    await guest.getByRole("button", { name: "登录", exact: true }).click();
    await expect(
      guest.getByRole("heading", { name: "设置你的新密码" }),
    ).toBeVisible();
    await guest
      .getByLabel("新密码", { exact: true })
      .fill("UpdatedPassword2026!");
    await guest.getByLabel("再次输入新密码").fill("UpdatedPassword2026!");
    await guest.getByRole("button", { name: "保存新密码并重新登录" }).click();
    await expect(
      guest.getByRole("heading", { name: "登录服务器工作台" }),
    ).toBeVisible();
    await guest
      .getByLabel("密码", { exact: true })
      .fill("UpdatedPassword2026!");
    await guest.getByRole("button", { name: "登录", exact: true }).click();
    await expect(
      guest.getByRole("heading", { name: "概览", exact: true }),
    ).toBeVisible();
    await guest.getByRole("link", { name: "用户管理", exact: true }).click();
    await expect(
      guest.getByRole("button", { name: "新增访问人员", exact: true }),
    ).toBeVisible();
    await guest.getByRole("button", { name: "修改密码", exact: true }).click();
    const passwordDialog = guest.getByRole("dialog", { name: "修改我的密码" });
    await passwordDialog
      .getByLabel("当前密码", { exact: true })
      .fill("UpdatedPassword2026!");
    await passwordDialog
      .getByLabel("新密码", { exact: true })
      .fill("ModalPassword2026!");
    await passwordDialog
      .getByLabel("再次输入新密码")
      .fill("ModalPassword2026!");
    await passwordDialog
      .getByRole("button", { name: "保存新密码", exact: true })
      .click();
    await expect(
      guest.getByRole("heading", { name: "登录服务器工作台" }),
    ).toBeVisible();
    await guest.getByLabel("账号", { exact: true }).fill(username);
    await guest.getByLabel("密码", { exact: true }).fill("ModalPassword2026!");
    await guest.getByRole("button", { name: "登录", exact: true }).click();
    await expect(
      guest.getByRole("heading", { name: "用户管理", exact: true }),
    ).toBeVisible();
    await row.getByRole("button", { name: "编辑 / 重置密码" }).click();
    const edit = page.getByRole("dialog", { name: "编辑访问账号" });
    await edit.getByLabel("允许登录").uncheck();
    await edit.getByRole("button", { name: "保存账号" }).click();
    await expect(row).toContainText("已停用");
    await guest.reload();
    await expect(
      guest.getByRole("heading", { name: "登录服务器工作台" }),
    ).toBeVisible();
  } finally {
    await other.close();
    await page.getByRole("button", { name: "删除账号 " + username }).click();
    await page
      .getByRole("dialog", { name: "删除访问账号" })
      .getByRole("button", { name: "删除", exact: true })
      .click();
    await expect(row).toHaveCount(0);
  }
  await page.getByRole("button", { name: "退出登录", exact: true }).click();
  await expect(
    page.getByRole("heading", { name: "登录服务器工作台" }),
  ).toBeVisible();
  expect((await page.request.get(api + "/users")).status()).toBe(401);
});

test("own password form stays in a dismissible modal and clears secrets without changing the account", async ({
  page,
}) => {
  await page.goto("./#/users");
  const trigger = page.getByRole("button", { name: "修改密码", exact: true });
  await expect(page.getByLabel("当前密码", { exact: true })).toHaveCount(0);
  await expect(page.locator(".password-panel")).toHaveCount(0);
  await trigger.click();
  const dialog = page.getByRole("dialog", { name: "修改我的密码" });
  await expect(dialog.getByLabel("当前密码", { exact: true })).toBeFocused();
  await dialog
    .getByLabel("当前密码", { exact: true })
    .fill("NotTheCurrentPassword");
  await dialog.getByLabel("新密码", { exact: true }).fill("NewPassword2026!");
  await dialog.getByLabel("再次输入新密码").fill("DifferentPassword2026!");
  await dialog.getByRole("button", { name: "保存新密码", exact: true }).click();
  await expect(dialog.getByRole("alert")).toHaveText("两次输入的密码不一致");
  await dialog.getByRole("button", { name: "取消", exact: true }).click();
  const discard = page.getByRole("dialog", { name: "有未保存的更改" });
  const keepEditing = discard.getByRole("button", { name: "继续编辑" });
  await expect(keepEditing).toBeFocused();
  await keepEditing.click();
  await expect(dialog.getByLabel("新密码", { exact: true })).toHaveValue(
    "NewPassword2026!",
  );
  await expect(dialog.getByRole("button", { name: "取消", exact: true })).toBeFocused();
  await dialog.getByRole("button", { name: "取消", exact: true }).click();
  await discard.getByRole("button", { name: "放弃更改" }).click();
  await expect(dialog).toHaveCount(0);
  await expect(trigger).toBeFocused();
  await trigger.click();
  for (const label of ["当前密码", "新密码", "再次输入新密码"])
    await expect(dialog.getByLabel(label, { exact: true })).toHaveValue("");
  await expect(dialog.getByRole("alert")).toHaveCount(0);
  await dialog
    .getByLabel("当前密码", { exact: true })
    .fill("WrongPassword2026!");
  await dialog.getByLabel("新密码", { exact: true }).fill("NewPassword2026!");
  await dialog.getByLabel("再次输入新密码").fill("NewPassword2026!");
  await page.route("**/api/v2/auth/password", (route) =>
    route.fulfill({
      status: 400,
      contentType: "application/json",
      body: JSON.stringify({ code: 400, message: "当前密码不正确" }),
    }),
  );
  await dialog.getByRole("button", { name: "保存新密码", exact: true }).click();
  await expect(dialog.getByRole("alert")).toHaveText("当前密码不正确");
  await expect(dialog.getByLabel("新密码", { exact: true })).toHaveValue(
    "NewPassword2026!",
  );
  await page.keyboard.press("Escape");
  await expect(discard).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(discard).toHaveCount(0);
  await expect(dialog.getByLabel("新密码", { exact: true })).toHaveValue(
    "NewPassword2026!",
  );
  await page.keyboard.press("Escape");
  await discard.getByRole("button", { name: "放弃更改" }).click();
  await expect(dialog).toHaveCount(0);
  await trigger.click();
  await expect(dialog.getByLabel("当前密码", { exact: true })).toHaveValue("");
  await dialog.getByRole("button", { name: "关闭对话框" }).click();
  await expect(dialog).toHaveCount(0);
  await trigger.click();
  await page.locator(".modal-backdrop").click({ position: { x: 5, y: 5 } });
  await expect(dialog).toHaveCount(0);
});

test("project parameters preserve defaults, literal values and secret-free JSON exports", async ({
  page,
}) => {
  const session = (await (await page.request.get(api + "/auth/session")).json())
    .data;
  const headers = { "X-CSRF-Token": session.csrfToken };
  const code = "parameters-" + Date.now();
  const created = await page.request.post(api + "/configs", {
    headers,
    data: {
      code,
      name: code,
      deployType: "BACKEND",
      deployPath: directory + "/parameters",
      filePattern: ".*",
      command: "echo acceptance",
      commandExecutor: "CMD",
    },
  });
  expect(created.ok()).toBe(true);
  const config = (await created.json()).data;
  try {
    await page.goto("./#/projects");
    const card = page.locator(".project-card").filter({ hasText: code });
    await card.getByRole("button", { name: "参数配置" }).click();
    const dialog = page.getByRole("dialog", { name: code + " · 参数配置" });
    for (const [name, value] of [
      ["SERVER_PORT", "18080"],
      ["LITERAL", "$(not-a-command)"],
      ["DB_PASSWORD", "HiddenValue2026!"],
    ]) {
      await dialog.getByRole("button", { name: "添加参数" }).click();
      const row = dialog.locator(".parameter-row").last();
      await row.getByLabel("参数名", { exact: true }).fill(name);
      await row.getByLabel("默认值", { exact: true }).fill(value);
    }
    await dialog.getByRole("button", { name: "保存参数" }).click();
    await expect(dialog).toHaveCount(0);
    await card.getByRole("button", { name: "参数配置" }).click();
    const rows = page.getByRole("dialog").locator(".parameter-row");
    await expect(rows.nth(0).getByLabel("默认值", { exact: true })).toHaveValue(
      "18080",
    );
    await expect(rows.nth(1).getByLabel("默认值", { exact: true })).toHaveValue(
      "$(not-a-command)",
    );
    await expect(rows.nth(2).getByLabel("默认值", { exact: true })).toHaveValue(
      "",
    );
    await expect(rows.nth(2).getByLabel("敏感值（导出时排除）")).toBeChecked();
    await page
      .getByRole("dialog")
      .getByRole("button", { name: "取消", exact: true })
      .click();
    const downloading = page.waitForEvent("download");
    await card.getByRole("button", { name: "导出 JSON" }).click();
    const downloaded = await downloading;
    expect(downloaded.suggestedFilename()).toBe(code + ".json");
    const exported = await (
      await page.request.get(api + "/configs/" + config.id + "/export")
    ).json();
    expect(exported.data.format).toBe("shipyard-project");
    expect(JSON.stringify(exported)).not.toContain("HiddenValue2026!");
    expect(exported.data.profile.parameters[0].defaultValue).toBe("18080");
  } finally {
    expect(
      (
        await page.request.delete(api + "/configs/" + config.id, { headers })
      ).ok(),
    ).toBe(true);
  }
});

test("environment preparation groups Docker, images, roots and updates and backs up modified builtin scripts", async ({
  page,
}) => {
  const root = directory + "/scripts-" + Date.now();
  const javaRoot = root + "/java/nested",
    pythonRoot = root + "/python";
  await mkdir(root, { recursive: true });
  await page.goto("./#/settings");
  await expect(page.locator(".settings-layout > .panel h2")).toHaveText([
    "平台自更新", "Docker 与 Compose", "Java 基础镜像", "Python 基础镜像", "发布工作目录",
  ]);
  await expect(page.getByRole("heading", { name: "账号与访问" })).toHaveCount(
    0,
  );
  await expect(page.getByRole("heading", { name: "安全与兼容" })).toHaveCount(
    0,
  );
  await expect(
    page.getByRole("button", { name: "安装 Java 脚本" }),
  ).toHaveCount(0);
  const nativePath = (value: string) => process.platform === "win32" ? value.replaceAll("/", "\\") : value;
  const javaField = page.getByLabel("Java 部署目录", { exact: true });
  const pythonField = page.getByLabel("Python 部署目录", { exact: true });
  await javaField.fill(javaRoot);
  await pythonField.fill(root);
  await page.getByRole("button", { name: "浏览Python 部署目录" }).click();
  const picker = page.getByRole("dialog", { name: "选择 Python 部署目录" });
  await picker.getByRole("button", { name: "新建文件夹" }).click();
  await picker.getByLabel("文件夹名称").fill("python");
  await picker.getByRole("button", { name: "创建", exact: true }).click();
  await picker.getByRole("button", { name: "选择此目录" }).click();
  await expect(pythonField).toHaveValue(nativePath(pythonRoot));
  expect((await stat(pythonRoot)).isDirectory()).toBe(true);

  const session = (await (await page.request.get(api + "/auth/session")).json()).data;
  const rejected = await page.request.put(api + "/project-settings", {
    headers: { "X-CSRF-Token": session.csrfToken }, data: { javaRoot, pythonRoot },
  });
  expect((await rejected.json()).code).not.toBe(0);
  await expect(stat(javaRoot)).rejects.toMatchObject({ code: "ENOENT" });

  const saveRoots = page.getByRole("button", { name: "保存工作目录", exact: true });
  await saveRoots.click();
  const confirmation = page.getByRole("dialog", { name: "创建发布工作目录" });
  await expect(confirmation).toContainText(nativePath(javaRoot));
  await confirmation.getByRole("button", { name: "取消", exact: true }).click();
  await expect(javaField).toHaveValue(javaRoot);
  await expect(stat(javaRoot)).rejects.toMatchObject({ code: "ENOENT" });
  await saveRoots.click();
  await confirmation.getByRole("button", { name: "创建并保存" }).click();
  await expect(page.getByRole("status")).toContainText("工作目录已保存");
  expect(await readFile(javaRoot + "/scripts/shipyard-java-start.sh", "utf8")).toContain(
    "SHIPYARD_JAVA_ROOT",
  );
  expect(
    await readFile(pythonRoot + "/scripts/runtime-tools.py", "utf8"),
  ).toContain("python");
  expect(
    await readFile(pythonRoot + "/scripts/shipyard-python-start.sh", "utf8"),
  ).toContain("SHIPYARD_PYTHON_ROOT");
  expect(await readFile(javaRoot + "/scripts/shipyard-java-start.sh", "utf8")).toContain(
    "$root/sources/",
  );
  expect(
    await readFile(pythonRoot + "/scripts/shipyard-python-start.sh", "utf8"),
  ).toContain("$root/sources");
  const builtin = await readFile(javaRoot + "/scripts/shipyard-java-start.sh", "utf8");
  const custom = "#!/bin/bash\necho custom-file-manager-change\n";
  await writeFile(javaRoot + "/scripts/shipyard-java-start.sh", custom);
  const saved = page.waitForResponse(
    (r) =>
      r.url().endsWith("/project-settings") && r.request().method() === "PUT",
  );
  await page.getByRole("button", { name: "保存工作目录", exact: true }).click();
  expect((await saved).ok()).toBe(true);
  expect(await readFile(javaRoot + "/scripts/shipyard-java-start.sh", "utf8")).toBe(builtin);
  const backups = javaRoot + "/scripts/.shipyard-backups";
  const [backup] = await readdir(backups);
  expect(await readFile(backups + "/" + backup, "utf8")).toBe(custom);
  await page.reload();
  await expect(page.getByLabel("Java 部署目录", { exact: true })).toHaveValue(
    process.platform === "win32" ? javaRoot.replaceAll("/", "\\") : javaRoot,
  );
  await expect(
    page.getByRole("link", { name: "打开文件管理" }),
  ).toHaveAttribute("href", "#/system/files");
  await page.setViewportSize({ width: 390, height: 844 });
  await page.getByRole("button", { name: "浏览Python 部署目录" }).click();
  await expect(picker).toContainText(nativePath(pythonRoot));
  await expect(picker.getByRole("button", { name: "选择此目录" })).toBeEnabled();
  await expect.poll(() => picker.evaluate((dialog) => dialog.scrollWidth <= dialog.clientWidth)).toBe(true);
});

test("platform update supports picker, drop and paste confirmations and blocks busy or unsaved uploads", async ({
  page,
}) => {
  let busy = false;
  let writes = 0;
  await page.route("**/api/v2/platform-update/settings", (route) =>
    route.fulfill({
      json: {
        code: 0,
        data: {
          artifactName: "shipyard-test.jar",
          uploadDirectory: "/srv/platform",
          startupCommand: "sh /srv/platform/start.sh shipyard-test",
        },
      },
    }),
  );
  await page.route("**/api/v2/platform-update/status", (route) =>
    route.fulfill({
      json: {
        code: 0,
        data: {
          activeCount: busy ? 2 : 0,
          updateAllowed: !busy,
          restarting: false,
          configured: true,
          message: busy ? "仍有两个发布任务，请稍后更新" : "可以更新",
        },
      },
    }),
  );
  await page.route("**/api/v2/platform-update/upload", (route) => {
    writes++;
    return route.abort();
  });
  await page.goto("./#/settings");
  const zone = page.locator(".platform-update-dropzone");
  await expect(zone).toBeHidden();
  await page.getByRole("button", { name: "上传更新包", exact: true }).click();
  await expect(zone).toBeVisible();
  await expect(zone).toBeEnabled();
  const cancel = async () => {
    const dialog = page.getByRole("dialog", { name: "更新并重启平台" });
    await expect(dialog).toBeVisible();
    await expect(dialog).toContainText("排队或运行中的发布任务");
    await dialog.getByRole("button", { name: "取消", exact: true }).click();
  };
  await page.getByLabel("选择平台更新包").setInputFiles({
    name: "shipyard-test.jar",
    mimeType: "application/java-archive",
    buffer: Buffer.from("never submitted"),
  });
  await cancel();
  await zone.evaluate((element) => {
    const data = new DataTransfer();
    data.items.add(new File(["fixture"], "shipyard-test.jar"));
    element.dispatchEvent(
      new DragEvent("drop", {
        bubbles: true,
        cancelable: true,
        dataTransfer: data,
      }),
    );
  });
  await cancel();
  await page.locator("h1").click();
  await page.evaluate(() => {
    const data = new DataTransfer();
    data.items.add(new File(["fixture"], "shipyard-test.jar"));
    document.dispatchEvent(
      new ClipboardEvent("paste", {
        bubbles: true,
        cancelable: true,
        clipboardData: data,
      }),
    );
  });
  await cancel();
  await page.getByLabel("启动包名", { exact: true }).fill("changed.jar");
  await expect(zone).toBeDisabled();
  await expect(page.locator(".settings-update-rule")).toContainText("先保存");
  await page.getByLabel("启动包名", { exact: true }).fill("shipyard-test.jar");
  // 确认弹窗打开后，服务端状态改变；确认时必须重新核验，不发送更新请求。
  await page.getByLabel("选择平台更新包").setInputFiles({
    name: "shipyard-test.jar",
    mimeType: "application/java-archive",
    buffer: Buffer.from("fixture"),
  });
  busy = true;
  await page
    .getByRole("dialog", { name: "更新并重启平台" })
    .getByRole("button", { name: "上传并更新", exact: true })
    .click();
  await expect(page.locator(".settings-update-rule")).toContainText(
    "两个发布任务",
  );
  await expect(zone).toBeDisabled();
  await expect(
    page.getByRole("button", { name: "保存更新配置", exact: true }),
  ).toBeDisabled();
  expect(writes).toBe(0);
});

test("global upload queue accepts file selection, drop and paste, shows recent tasks and opens logs", async ({
  page,
}) => {
  const session = (await (await page.request.get(api + "/auth/session")).json())
    .data;
  const headers = { "X-CSRF-Token": session.csrfToken };
  const code = "queue-interactions-" + Date.now();
  const created = await page.request.post(api + "/configs", {
    headers,
    data: {
      code,
      name: code,
      deployType: "BACKEND",
      deployPath: directory + "/" + code,
      filePattern: "^queue-.*\\.txt$",
      command: "echo queue-log-marker",
      commandExecutor: "CMD",
    },
  });
  expect(created.ok()).toBe(true);
  const config = (await created.json()).data;
  const uploaded: number[] = [];
  try {
    await page.goto("./#/history");
    await page
      .getByRole("button", { name: "后台任务", exact: true })
      .click();
    const panel = page.getByRole("region", { name: "后台任务面板" });
    await expect(panel.getByRole("combobox")).toHaveCount(0);
    await expect(panel.getByRole("checkbox")).toHaveCount(0);
    await expect(panel).toContainText("按文件名自动匹配服务");
    const input = panel.getByLabel("选择上传文件");
    const unmatched = page.waitForResponse(
      (r) =>
        r.url().includes("/api/v2/files") && r.request().method() === "POST",
    );
    await input.setInputFiles({
      name: "unmatched-shortcut-" + Date.now() + ".unknown",
      mimeType: "text/plain",
      buffer: Buffer.from("must not publish"),
    });
    expect((await unmatched).status()).toBe(400);
    await expect(
      panel.getByRole("alert", { name: "未发布文件" }),
    ).toContainText("未上传、未发布");
    await expect(
      panel.getByRole("link", { name: "部署资源", exact: true }),
    ).toHaveAttribute("href", "#/projects?tab=resources");

    async function recordUpload(action: () => Promise<unknown>) {
      const response = page.waitForResponse(
        (response) =>
          response.url().includes("/api/v2/files") &&
          response.request().method() === "POST",
      );
      await action();
      const result = await response;
      expect(result.status()).toBe(201);
      expect(new URL(result.url()).searchParams.has("configId")).toBe(false);
      uploaded.push((await result.json()).data.id);
      await expect(panel.locator(".queue-transfer")).toHaveCount(0);
    }
    await recordUpload(() =>
      input.setInputFiles({
        name: "queue-click.txt",
        mimeType: "text/plain",
        buffer: Buffer.from("click payload"),
      }),
    );
    await recordUpload(() =>
      panel.locator(".queue-dropzone").evaluate((element) => {
        const data = new DataTransfer();
        data.items.add(
          new File(["drop payload"], "queue-drop.txt", { type: "text/plain" }),
        );
        element.dispatchEvent(
          new DragEvent("drop", {
            dataTransfer: data,
            bubbles: true,
            cancelable: true,
          }),
        );
      }),
    );
    await recordUpload(() =>
      page.evaluate(() => {
        const data = new DataTransfer();
        data.items.add(
          new File(["paste payload"], "queue-paste.txt", {
            type: "text/plain",
          }),
        );
        document.dispatchEvent(
          new ClipboardEvent("paste", {
            clipboardData: data,
            bubbles: true,
            cancelable: true,
          }),
        );
      }),
    );
    await recordUpload(() =>
      input.setInputFiles({
        name: "queue-auto.txt",
        mimeType: "text/plain",
        buffer: Buffer.from("automatic release"),
      }),
    );
    for (const name of [
      "queue-click.txt",
      "queue-drop.txt",
      "queue-paste.txt",
    ]) {
      await expect(
        panel.locator(".queue-task").filter({ hasText: name }).first(),
      ).toContainText("已完成", { timeout: 20000 });
    }
    const automatic = panel
      .locator(".queue-task")
      .filter({ hasText: "queue-auto.txt" })
      .first();
    await expect(automatic).toContainText("已完成", { timeout: 20000 });
    await automatic.click();
    const logDialog = page.getByRole("dialog", {
      name: "queue-auto.txt · 部署日志",
    });
    await expect(logDialog.getByLabel("部署日志内容")).toContainText(
      "queue-log-marker",
    );
    await logDialog.getByRole("button", { name: "关闭", exact: true }).click();
    const pending: string[] = [];
    for (let i = 0; i < 6; i++) {
      const response = await page.request.post(api + "/deploy/async", {
        headers,
        data: { fileId: uploaded[0], configId: config.id },
      });
      expect(response.status()).toBe(202);
      pending.push((await response.json()).data.taskId);
    }
    await expect
      .poll(
        async () => {
          const results = await Promise.all(
            pending.map(
              async (id) =>
                (
                  await (
                    await page.request.get(api + "/deploy/tasks/" + id)
                  ).json()
                ).data,
            ),
          );
          return results.every((task) => task.completed);
        },
        { timeout: 20000 },
      )
      .toBe(true);
    const tasks = (await (await page.request.get(api + "/deploy/tasks")).json())
      .data;
    const completed = tasks.filter(
      (task: { completed: boolean }) => task.completed,
    );
    expect(completed.length).toBeGreaterThanOrEqual(6);
    await page
      .getByRole("button", { name: "后台任务", exact: true })
      .click();
    await expect(panel.locator(".queue-history")).toHaveCount(completed.length);
    await page.reload();
    await page
      .getByRole("button", { name: "后台任务", exact: true })
      .click();
    await expect(panel.locator(".queue-history")).toHaveCount(completed.length);
    await page.keyboard.press("Escape");
    await expect(panel).toHaveCount(0);
  } finally {
    for (const id of uploaded)
      await page.request.delete(api + "/files/" + id, { headers });
    await page.request.delete(api + "/configs/" + config.id, { headers });
  }
});

test("header actions use equal icon controls without node or placeholder avatar", async ({
  page,
}) => {
  await page.goto("./#/history");
  const header = page.locator(".topbar-right");
  await expect(header.getByText("本机节点", { exact: true })).toHaveCount(0);
  await expect(header.locator(".avatar")).toHaveCount(0);
  const logout = header.getByRole("button", { name: "退出登录", exact: true });
  await expect(logout).toHaveText("");
  await expect(logout).toHaveAttribute("title", /退出登录/);
  for (const width of [1440, 390]) {
    await page.setViewportSize({ width, height: 900 });
    const orbRect = await header
      .getByRole("button", { name: "后台任务", exact: true })
      .boundingBox();
    const logoutRect = await logout.boundingBox();
    expect(orbRect?.width).toBe(32);
    expect(orbRect?.height).toBe(32);
    expect(orbRect?.width).toBe(logoutRect?.width);
    expect(orbRect?.height).toBe(logoutRect?.height);
    expect(orbRect?.y).toBe(logoutRect?.y);
    await header
      .getByRole("button", { name: "后台任务", exact: true })
      .click();
    const panel = page.getByRole("region", { name: "后台任务面板" });
    const panelRect = await panel.boundingBox();
    expect(panelRect).not.toBeNull();
    expect(panelRect!.width).toBeLessThanOrEqual(400);
    expect(panelRect!.height).toBeLessThanOrEqual(560);
    expect(panelRect!.x).toBeGreaterThanOrEqual(0);
    expect(panelRect!.x + panelRect!.width).toBeLessThanOrEqual(width);
    await page.keyboard.press("Escape");
    await expect(panel).toBeHidden();
    expect(
      await page.evaluate(
        () => document.documentElement.scrollWidth <= innerWidth,
      ),
    ).toBe(true);
  }
});

test("browser keeps an HttpOnly login across reopen without exposing secrets and logout revokes it", async ({
  page,
  browser,
}) => {
  const initial = await page.context().cookies();
  const remembered = initial.find((cookie) => cookie.name === "SHIPYARD_LOGIN");
  expect(remembered).toBeDefined();
  expect(remembered!.httpOnly).toBe(true);
  expect(remembered!.sameSite).toBe("Strict");
  expect(remembered!.expires).toBeGreaterThan(Date.now() / 1000 + 29 * 86400);
  // 不复制 JSESSIONID，模拟关闭浏览器后只剩持久登录 Cookie。
  const reopened = await browser.newContext();
  const rememberedPage = await reopened.newPage();
  try {
    await reopened.addCookies([remembered!]);
    await rememberedPage.goto(process.env.CONSOLE_URL + "#/history");
    await expect(
      rememberedPage.getByRole("heading", { name: "发布记录", exact: true }),
    ).toBeVisible();
    expect(await rememberedPage.evaluate(() => localStorage.length)).toBe(0);
    expect(await rememberedPage.evaluate(() => document.cookie)).not.toContain(
      "SHIPYARD_LOGIN",
    );
    await rememberedPage.reload();
    await expect(
      rememberedPage.getByRole("heading", { name: "发布记录", exact: true }),
    ).toBeVisible();
    await rememberedPage
      .getByRole("button", { name: "退出登录", exact: true })
      .click();
    await expect(
      rememberedPage.getByRole("heading", {
        name: "登录服务器工作台",
        exact: true,
      }),
    ).toBeVisible();
    expect(
      (await reopened.cookies()).some(
        (cookie) => cookie.name === "SHIPYARD_LOGIN",
      ),
    ).toBe(false);
  } finally {
    await reopened.close();
  }
  const replay = await browser.newContext();
  try {
    await replay.addCookies([remembered!]);
    const state = await (
      await replay.request.get(api + "/auth/session")
    ).json();
    expect(state.data.authenticated).toBe(false);
  } finally {
    await replay.close();
  }
});

test("database manager saves masked connections and selects server SQL without executing before confirmation", async ({
  page,
}) => {
  const session = (await (await page.request.get(api + "/auth/session")).json())
    .data;
  const headers = { "X-CSRF-Token": session.csrfToken };
  const name = "database-browser-" + Date.now();
  const scriptPath = directory + "/database-preview.sql";
  let connectionId = "";
  await mkdir(directory, { recursive: true });
  await writeFile(scriptPath, "SELECT 42 AS answer;", "utf8");
  try {
    await page.goto("./#/databases");
    await page.getByRole("button", { name: "新增连接", exact: true }).click();
    const form = page.getByRole("dialog");
    await form.getByLabel("连接名称", { exact: true }).fill(name);
    await form.getByLabel("数据库名称", { exact: true }).fill("isolated_test");
    await form.getByLabel("用户名", { exact: true }).fill("test_operator");
    await form.getByLabel("密码", { exact: true }).fill("must-not-be-returned");
    await form.getByRole("button", { name: "保存连接", exact: true }).click();
    await expect(page.getByRole("dialog")).toHaveCount(0);
    await expect(
      page.locator(".database-connection-main").filter({ hasText: name }),
    ).toBeVisible();
    const connections = (
      await (await page.request.get(api + "/databases")).json()
    ).data;
    const saved = connections.find(
      (value: { name: string }) => value.name === name,
    );
    connectionId = saved.id;
    expect(saved.passwordSet).toBe(true);
    expect(saved.password).toBeUndefined();
    expect(saved.encryptedPassword).toBeUndefined();
    await page
      .getByRole("button", { name: "编辑连接 " + name, exact: true })
      .click();
    await expect(
      page.getByRole("dialog").getByLabel("密码", { exact: true }),
    ).toHaveValue("");
    await page
      .getByRole("dialog")
      .getByRole("button", { name: "取消", exact: true })
      .click();
    await page.route(
      "**/api/v2/databases/" + connectionId + "/schemas",
      (route) =>
        route.fulfill({
          json: {
            code: 0,
            data: { schemas: ["browser_test"], defaultSchema: "browser_test" },
          },
        }),
    );
    await page
      .locator(".database-connection")
      .filter({ hasText: name })
      .getByRole("button", { name: "打开执行器", exact: true })
      .click();
    await expect(
      page.getByRole("button", { name: "Schema", exact: true }),
    ).toHaveText("browser_test");
    await page
      .getByRole("tab", { name: "服务器 SQL 脚本", exact: true })
      .click();
    await page
      .getByRole("button", { name: "选择服务器文件", exact: true })
      .click();
    await page
      .getByLabel("服务器 SQL 文件路径", { exact: true })
      .fill(scriptPath);
    await page.getByRole("button", { name: "预览文件", exact: true }).click();
    await expect(page.getByRole("dialog")).toHaveCount(0);
    await expect(page.locator(".database-script-bar strong")).toHaveText(
      "database-preview.sql",
    );
    await expect(page.locator(".cm-content")).toContainText(
      "SELECT 42 AS answer",
    );
    for (const width of [1440, 390]) {
      await page.setViewportSize({ width, height: 900 });
      expect(
        await page.evaluate(
          () => document.documentElement.scrollWidth <= innerWidth,
        ),
      ).toBe(true);
      expect(
        await page
          .getByRole("heading", { name: "SQL 执行器", exact: true })
          .count(),
      ).toBe(1);
    }
    await page
      .getByRole("button", { name: "执行服务器脚本", exact: true })
      .click();
    await expect(page.getByRole("dialog")).toContainText(name);
    await page
      .getByRole("dialog")
      .getByRole("button", { name: "取消", exact: true })
      .click();
    await expect(page.getByRole("dialog")).toHaveCount(0);
    await page.goto("./#/");
    await expect(page.locator(".summary-item")).toHaveCount(4);
    await expect(
      page.locator(".summary-item").filter({ hasText: "数据库" }),
    ).toBeVisible();
    await expect(page.getByText("后端应用", { exact: true })).toHaveCount(0);
    await expect(page.getByText("前端站点", { exact: true })).toHaveCount(0);
  } finally {
    if (connectionId)
      await page.request.delete(api + "/databases/" + connectionId, {
        headers,
      });
    await unlink(scriptPath).catch(() => {});
  }
});

test("SQL work tabs isolate datasource, schema, text and results and discard stale schema responses", async ({
  page,
}) => {
  const dataSources = [
    {
      id: "tab-mysql",
      name: "Tab MySQL",
      type: "MYSQL",
      host: "localhost",
      port: 3306,
      database: "app",
    },
    {
      id: "tab-pg",
      name: "Tab PostgreSQL",
      type: "POSTGRESQL",
      host: "localhost",
      port: 5432,
      database: "postgres",
    },
  ];
  await page.route("**/api/v2/databases", (route) =>
    route.fulfill({ json: { code: 0, data: dataSources } }),
  );
  await page.route("**/api/v2/databases/*/schemas", async (route) => {
    const mysql = route.request().url().includes("tab-mysql");
    if (mysql) await new Promise((resolve) => setTimeout(resolve, 450));
    await route.fulfill({
      json: {
        code: 0,
        data: {
          schemas: mysql ? ["app", "audit"] : ["public", "reporting"],
          defaultSchema: mysql ? "app" : "public",
        },
      },
    });
  });
  let request: any;
  await page.route("**/api/v2/databases/executions", async (route) => {
    request = route.request().postDataJSON();
    await route.fulfill({
      json: {
        code: 0,
        data: {
          id: "tab-execution",
          connectionId: request.connectionId,
          connectionName: "Tab PostgreSQL",
          schema: request.schema,
          source: "SQL 编辑器",
          state: "SUCCESS",
          transactionState: "AUTOCOMMIT",
          createdAt: Date.now(),
          startedAt: Date.now(),
          finishedAt: Date.now(),
          totalStatements: 1,
          completedStatements: 1,
          results: [
            {
              index: 1,
              sql: request.sql,
              columns: ["current_schema"],
              columnTypes: ["text"],
              rows: [["reporting"]],
              durationMs: 1,
              affectedRows: -1,
            },
          ],
          warnings: [],
        },
      },
    });
  });
  await page.route("**/api/v2/databases/executions/tab-execution", (route) =>
    route.fulfill({
      json: {
        code: 0,
        data: {
          id: "tab-execution",
          connectionId: "tab-pg",
          connectionName: "Tab PostgreSQL",
          schema: "reporting",
          source: "SQL 编辑器",
          state: "SUCCESS",
          transactionState: "AUTOCOMMIT",
          createdAt: Date.now(),
          startedAt: Date.now(),
          finishedAt: Date.now(),
          totalStatements: 1,
          completedStatements: 1,
          results: [
            {
              index: 1,
              sql: "SELECT current_schema()",
              columns: ["current_schema"],
              columnTypes: ["text"],
              rows: [["reporting"]],
              durationMs: 1,
              affectedRows: -1,
            },
          ],
          warnings: [],
        },
      },
    }),
  );
  await page.goto("./#/databases/executor");
  const panel = () => page.locator("[role=tabpanel]:visible");
  await expect(
    panel().getByRole("button", { name: "数据源", exact: true }),
  ).toContainText("Tab MySQL");
  await panel().getByRole("button", { name: "数据源", exact: true }).click();
  await expect(panel().getByRole("listbox").locator("img")).toHaveCount(2);
  await panel()
    .getByRole("listbox")
    .getByRole("option")
    .filter({ hasText: "Tab PostgreSQL" })
    .click();
  await expect(
    panel().getByRole("button", { name: "Schema", exact: true }),
  ).toHaveText("public");
  await page.waitForTimeout(500);
  await expect(
    panel().getByRole("button", { name: "Schema", exact: true }),
  ).toHaveText("public");
  await panel().getByRole("button", { name: "Schema", exact: true }).click();
  await panel().getByRole("combobox", { name: "搜索Schema" }).fill("report");
  await panel().getByRole("combobox", { name: "搜索Schema" }).press("Enter");
  await panel().locator(".cm-content").fill("SELECT current_schema()");
  await page
    .getByRole("button", { name: "新建 SQL 标签页", exact: true })
    .click();
  await expect(panel().locator(".cm-content")).not.toContainText("SELECT current_schema()");
  await expect(
    panel().getByRole("button", { name: "Schema", exact: true }),
  ).toHaveText("app");
  await panel().locator(".cm-content").fill("SELECT 2");
  await page.getByRole("tab", { name: "SQL 1", exact: true }).click();
  await expect(panel().locator(".cm-content")).toContainText(
    "SELECT current_schema()",
  );
  await expect(
    panel().getByRole("button", { name: "Schema", exact: true }),
  ).toHaveText("reporting");
  await panel().getByRole("button", { name: "执行 SQL", exact: true }).click();
  await expect(page.getByRole("dialog")).toContainText("Schema：reporting");
  await page
    .getByRole("dialog")
    .getByRole("button", { name: "执行 SQL", exact: true })
    .click();
  await expect(
    panel().getByRole("cell", { name: "reporting", exact: true }),
  ).toBeVisible();
  expect(request.schema).toBe("reporting");
  expect(request.connectionId).toBe("tab-pg");
  await page.getByRole("tab", { name: "SQL 2", exact: true }).click();
  await expect(panel().locator(".cm-content")).toContainText("SELECT 2");
  await expect(
    panel().getByRole("cell", { name: "reporting", exact: true }),
  ).toHaveCount(0);
});
