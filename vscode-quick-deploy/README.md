# Shipyard

`0.5.0` 为 Shipyard 新平台对接版本，插件发布标识为 `windsoft.shipyard`。

Shipyard 是配套当前部署平台的 VS Code 前端发布插件。它在本地执行项目构建命令，将产物目录直接打成 ZIP，通过人工可读的 `deployConfigCode` 绑定前端部署配置，并跟踪异步部署状态。

插件通过 `/api/capabilities` 协商管理接口版本。支持 v2 的平台使用 `/api/v2` 和统一 `code/message/data` 响应，旧平台使用原 `/api` 接口。任务 SSE 和断线后的状态查询共同提供进度恢复能力。

## 功能

- Windows 10/11 与 macOS 13+ 使用同一套插件代码和项目配置。
- Activity Bar 提供独立的 Shipyard 部署中心，可直接选择项目并点击按钮执行构建或部署。
- 支持保存多个命名平台地址；部署中心通过下拉框选择本次构建或部署使用的平台。
- 侧边栏集成任务状态、部署进度和实时日志；VS Code Output Channel 仍保留完整日志副本。
- 构建、ZIP 打包、上传和平台发布失败时展示具体阶段、原始原因及最近诊断输出。
- ZIP 由 Node.js 库生成，不依赖系统 `zip`、PowerShell 或 Bash 压缩命令。
- 平台保护文件（至少包含 `config.js`）必须进入 ZIP，即使命中本地 `exclude` 也不会被移除。
- 只允许部署到平台 `FRONTEND` 配置，不会进入稳定的后端部署路径。
- 上传显式携带 `deployConfigCode`；平台解析为内部 ID，SSE 中断后使用任务查询接口恢复最终状态。
- 生产环境展示目标目录、制品摘要和保护文件清单并要求确认。

## 使用

1. 点击 VS Code Activity Bar 中的 Shipyard 图标打开“部署中心”。
2. 点击“初始化项目配置”，或执行 `Shipyard: 初始化项目配置`。
3. 点击部署中心标题栏的齿轮按钮，选择“管理平台地址”，新增一个或多个测试、预发或生产平台。
4. 在面板中选择项目和本次使用的部署平台，并检查配置标识、构建命令和 ZIP 文件名。
5. 点击“构建并部署”，在面板中查看任务进度和实时日志。

部署前仍需确保构建产物中存在 `config.js` 以及平台配置的其他保护文件。

也可以点击“仅构建 ZIP”在本地保存制品但不上传，或者点击“历史 ZIP 部署”选择已有压缩包直接发布。历史包仍会执行平台配置、文件名规则和生产环境确认校验，不会绕过前端专用部署路径。

## 项目配置

项目配置保存在 `.vscode/quick-deploy.json`，适合提交到项目仓库：

```json
{
  "version": 1,
  "projects": [
    {
      "id": "admin-web",
      "name": "运营管理前端",
      "root": ".",
      "buildCommand": "npm run build",
      "outputDir": "dist",
      "artifactName": "admin-web.zip",
      "platformProfile": "test",
      "deployConfigCode": "web-production",
      "exclude": [
        "**/*.map",
        "**/.DS_Store",
        "**/Thumbs.db"
      ]
    }
  ]
}
```

`platformProfile` 是部署平台下拉框的默认选项，而不是唯一可用平台。用户可在每次构建或部署前切换为其他已配置平台。`deployConfigCode` 是插件项目的必填配置，必须与所选平台的前端部署配置编码一致，不能包含空格或使用纯数字。平台仅在接口层保留纯数字 ID 降级解析，用于兼容历史调用，不作为当前插件项目配置方式。

`root` 和 `outputDir` 必须是工作区内的相对路径。产物目录中的符号链接会阻止打包，避免跨目录读取文件。

## 平台设置

平台地址保存在 VS Code 用户设置，不进入项目仓库：

```json
{
  "quickDeploy.platformProfiles": {
    "test": {
      "baseUrl": "http://localhost:8210",
      "production": false
    },
    "prod": {
      "baseUrl": "https://deploy.example.com",
      "production": true
    }
  }
}
```

部署中心标题栏的齿轮按钮集中提供“管理平台地址”“查看最近部署”和“初始化项目配置”。也可通过“Shipyard: 管理平台地址”新增、编辑或删除平台。删除仍被项目作为默认项的平台时，插件会在确认框中列出受影响项目；删除后这些项目仍可选择其他平台，但应同步修正项目配置中的 `platformProfile`。部署中心会列出全部配置，并将项目的 `platformProfile` 标为默认项；命令面板启动部署时会显示同样的平台选择列表。

当前版本按平台约定不使用 Token。需要代理时可设置 `quickDeploy.httpProxy`；为空时读取 VS Code 的 `http.proxy`。

## 构建插件

```bash
npm install
npm run package
```

生成的 `.vsix` 同时适用于 Windows 和 macOS；插件不包含平台原生二进制依赖。
