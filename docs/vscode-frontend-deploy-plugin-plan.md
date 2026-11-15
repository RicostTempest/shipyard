# VS Code 前端打包部署插件开发方案

> 平台改造详见 [前端部署平台改造方案](./frontend-platform-refactor-plan.md)。当前契约为：ZIP 保留 `config.js`，由平台展开时过滤；本期不引入 Token 或权限控制。

## 1. 建设目标

开发一个兼容 Windows 与 macOS 的 VS Code 插件，在当前工作区内完成以下流程：

1. 读取项目部署配置。
2. 执行本地前端打包命令。
3. 校验打包目标目录。
4. 按普通忽略规则生成 ZIP，同时强制保留 `config.js` 等平台保护文件。
5. 上传 ZIP 到部署平台。
6. 触发异步部署并展示实时进度与日志。

插件负责本地构建、制品整理和平台调用；服务器路径、解压覆盖、后置命令及部署历史仍由平台负责。

## 2. 当前平台能力与约束

### 2.1 可直接复用的能力

当前后端已具备插件 MVP 所需的基本链路：

| 能力 | 接口/实现 | 插件使用方式 |
| --- | --- | --- |
| 获取部署配置 | `GET /api/configs`、`GET /api/configs/{id}` | 选择并校验 `FRONTEND` 配置 |
| 上传 ZIP | `POST /api/files?configId={id}`，字段名 `file` | 显式绑定配置并上传插件生成的制品 |
| 异步部署 | `POST /api/deploy/async?fileId={id}&configId={id}` | 获取 `taskId` |
| 实时进度与日志 | `GET /api/deploy/progress/{taskId}` | 通过 SSE 展示 `progress`、`log`、`heartbeat` 事件 |
| 任务状态兜底 | `GET /api/deploy/tasks/{taskId}` | SSE 断线后查询持久化任务状态 |
| 前端发布 | `deployType=FRONTEND` | ZIP 在预发布目录展开，平台过滤保护文件后切换目录 |
| 后置命令 | `command` 可选 | 可用于刷新 Nginx、执行发布后脚本等 |

服务端先校验 ZIP，在预发布目录展开普通文件，跳过 ZIP 中的保护文件，并从现网复制保护文件后切换目录。插件必须把 `config.js` 和平台返回的其他保护文件正常放入 ZIP，过滤责任只在平台端。

### 2.2 当前约束

1. 平台目前没有认证与授权机制，只能部署在可信网络内，不适合直接暴露到公网。
2. 当前接口没有稳定的 API 版本前缀，也没有提供能力探测接口。
3. SSE 日志只在任务进程内保留；重启后能查询任务最终状态，但不能恢复完整实时日志。
4. 平台暂未提供任务取消、手工回滚和部署日志分页接口。

## 3. 总体设计

```text
VS Code Command / Status Bar
            |
     Configuration Loader
            |
     Build Command Runner
            |
      Artifact Validator
            |
       ZIP Packager
            |
       Platform Client
       |             |
   HTTP Upload    SSE Progress
       |             |
       +------ Deployment Platform ------+
              upload -> unzip -> history
```

插件采用 TypeScript 开发，使用 VS Code Extension API 提供命令、进度通知、输出日志和配置管理。ZIP 在 Node.js 进程内生成，不调用系统自带的 `zip`、PowerShell `Compress-Archive` 或其他平台命令，以消除 Win/macOS 差异。

## 4. 配置设计

### 4.1 项目配置

建议在项目中保存 `.vscode/quick-deploy.json`，允许团队共享构建与制品规则：

```json
{
  "$schema": "./quick-deploy.schema.json",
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
      "deployConfigId": 12,
      "exclude": [
        "**/*.map",
        "**/.DS_Store",
        "**/Thumbs.db"
      ]
    }
  ]
}
```

字段定义：

| 字段 | 必填 | 说明 |
| --- | --- | --- |
| `id` | 是 | 工作区内稳定且唯一的项目标识 |
| `name` | 是 | VS Code 中展示的项目名称 |
| `root` | 是 | 相对工作区目录；构建命令的工作目录 |
| `buildCommand` | 是 | 本地构建命令，如 `npm run build`、`pnpm build` |
| `outputDir` | 是 | 相对 `root` 的打包产物目录 |
| `artifactName` | 是 | 上传 ZIP 名称，必须匹配平台 `filePattern` |
| `platformProfile` | 是 | 平台环境标识，如 `test`、`prod` |
| `deployConfigId` | 是 | 平台上的前端部署配置 ID |
| `exclude` | 否 | 不纳入制品的普通无用文件规则，不能用于排除平台保护文件 |

`config.js` 等环境文件必须正常进入 ZIP，由平台返回的 `frontendPreservePaths` 决定展开时过滤哪些文件。插件只展示平台保护清单，不能在客户端取消或覆盖。

所有路径和 glob 均相对 `outputDir`，内部统一转换为 `/` 分隔符。禁止绝对路径、`..` 越界路径以及指向 `outputDir` 外部的符号链接。

### 4.2 平台配置

平台地址属于用户/环境配置，不建议提交到项目仓库。通过 VS Code Settings 配置：

```json
{
  "quickDeploy.platformProfiles": {
    "test": {
      "baseUrl": "https://deploy-test.example.com"
    },
    "prod": {
      "baseUrl": "https://deploy.example.com"
    }
  },
  "quickDeploy.confirmBeforeProduction": true
}
```

本期平台不使用 Token。配置优先级为：用户设置中的平台信息 > 工作区项目配置。

## 5. 核心发布流程

### 5.1 入口命令

首版提供四个命令：

- `Shipyard: 构建并部署`
- `Shipyard: 仅构建 ZIP`
- `Shipyard: 查看最近部署`
- `Shipyard: 设置平台地址`

多项目工作区先用 Quick Pick 选择项目；单项目直接进入流程。状态栏只放一个部署图标与当前状态，不常驻展示大段文字。

### 5.2 构建

1. 解析 `${workspaceFolder}` 和项目 `root` 的真实路径。
2. 校验 `root`、`outputDir` 均位于工作区内。
3. 使用 `child_process.spawn(buildCommand, { cwd: root, shell: true })` 执行命令。
4. Windows 使用系统命令解释器，macOS 使用系统 shell；推荐项目命令保持为 `npm run build` 这类跨平台形式。
5. stdout/stderr 实时写入独立的 `Shipyard` Output Channel。
6. 非零退出码立即停止，不生成或上传 ZIP。

可选增强：构建前记录 `outputDir` 状态，构建后确认目录确实被更新，避免误传上一次的旧产物。

### 5.3 制品校验与 ZIP 生成

1. 确认 `outputDir` 存在、为目录且至少包含一个可发布文件。
2. 遍历产物并应用普通 `exclude` glob，但不得排除平台保护文件。
3. 从平台配置输出服务器保护文件清单，让用户在发布确认框中核对。
4. ZIP 根目录直接放置 `outputDir` 的内容，不能额外包一层 `dist/`。
5. 生成到插件的临时目录，文件名固定使用 `artifactName`。
6. 计算 SHA-256、文件数量、原始大小、ZIP 大小，并写入日志。
7. 上传完成或失败后清理临时 ZIP；“仅构建 ZIP”时由用户选择保存位置。

建议使用 `archiver` 生成 ZIP、`fast-glob`/`minimatch` 处理规则，并通过 esbuild 打包插件依赖。不要依赖本机是否安装 `zip`。

### 5.4 平台预检

上传前执行：

1. 请求 `GET /api/configs/{deployConfigId}`。
2. 校验配置存在且 `deployType` 为 `FRONTEND`。
3. 在插件侧用平台返回的 `filePattern` 校验 `artifactName`。
4. 校验配置 ID、平台名称、目标 `deployPath`，在生产环境二次确认。
5. 检查 `baseUrl` 协议；正式环境默认拒绝 HTTP 和无效 TLS 证书。

### 5.5 上传与部署

1. 以 `multipart/form-data` 调用 `POST /api/files`，字段名为 `file`。
2. 读取响应中的文件 `id`，并确认响应 `configId` 等于预期配置 ID。
3. 调用 `POST /api/deploy/async?fileId={fileId}&configId={deployConfigId}`。
4. 读取 `taskId`，连接 `/api/deploy/progress/{taskId}`。
5. 将 `progress` 事件映射到 `vscode.window.withProgress`。
6. 将 `log` 事件追加到 Output Channel；忽略 `heartbeat` 的可视化输出。
7. 收到 `SUCCESS` 后显示部署 ID；收到 `FAILED` 后显示可操作的错误并保留完整日志。

VS Code 扩展宿主不是浏览器，不受浏览器 CORS 限制，但仍必须正确处理代理、超时、TLS 和 HTTP 状态码。上传与 SSE 分别设置超时；构建、上传和部署阶段都支持取消，取消只停止本地等待，服务端任务一旦开始不能假定已撤销。

## 6. `config.js` 保留策略

平台采用服务端过滤策略：

```text
dist/config.js              -- 正常进入 ZIP
ZIP/config.js               -- 平台展开时跳过
服务器目标目录/config.js    -- 从当前线上版本复制到 staging
dist/assets/index.js        -- 展开到 staging 并随新版本切换
```

该策略与当前平台行为兼容，但必须明确以下边界：

1. 首次部署时服务器根目录不存在 `config.js`，平台采用 ZIP 内全部保护文件初始化环境。
2. 插件生成 ZIP 后应确认平台保护文件仍在 ZIP 中，避免产物与普通流水线不一致。
3. 平台使用精确相对路径并按大小写不敏感方式匹配保护文件。
4. 服务端规则优先且不可被客户端取消。

## 7. 插件工程结构

```text
vscode-quick-deploy/
├── package.json
├── tsconfig.json
├── esbuild.js
├── src/
│   ├── extension.ts
│   ├── commands/
│   │   ├── buildAndDeploy.ts
│   │   ├── buildArtifact.ts
│   │   └── configureCredential.ts
│   ├── config/
│   │   ├── configLoader.ts
│   │   ├── configSchema.ts
│   │   └── configValidator.ts
│   ├── services/
│   │   ├── buildRunner.ts
│   │   ├── artifactPackager.ts
│   │   ├── platformClient.ts
│   │   └── sseClient.ts
│   ├── ui/
│   │   ├── output.ts
│   │   └── statusBar.ts
│   └── types/
│       ├── project.ts
│       └── platform.ts
└── test/
    ├── configValidator.test.ts
    ├── artifactPackager.test.ts
    └── platformClient.test.ts
```

不建议首版做复杂 Webview。命令面板、Quick Pick、进度通知、状态栏和 Output Channel 已能覆盖高频工作流，维护成本更低。

## 8. 平台能力状态与后续建议

### 已完成的插件前置能力

1. 上传接口显式接收 `configId`，服务端校验配置、类型、文件名和 ZIP 格式。
2. 部署前校验前端 `uploaded_file.config_id == configId`。
3. 使用 `frontendPreservePaths` 在服务端强制过滤保护文件。
4. 增加持久化任务状态查询、前端预发布目录、保护文件合并、目录切换、部署锁和失败回滚。

推荐的兼容式接口：

```http
POST /api/files?configId=12
Content-Type: multipart/form-data

file=<admin-web.zip>
sha256=<hex>
projectId=admin-web
```

### 后续建议

1. 增加 `GET /api/capabilities` 或 `/api/version`，让插件判断平台能力。
2. 持久化部署日志，并提供分页或下载接口。
3. 返回统一的结构化错误码，而不是仅返回中文 `message`。
4. 增加上传包 SHA-256、插件版本、Git 分支和 Commit SHA 等审计信息。
5. 提供部署取消、手工回滚和统一“上传并部署”接口。

## 9. Win/macOS 兼容要点

| 项目 | 方案 |
| --- | --- |
| 路径解析 | 使用 Node `path` 和 `fs.realpath`，配置路径保持相对路径 |
| ZIP 生成 | 纯 Node 库，不调用系统压缩命令 |
| glob | ZIP 内统一使用 `/`，不依赖本机路径分隔符 |
| 构建命令 | `spawn(..., shell: true)`；推荐 npm script 屏蔽平台差异 |
| 临时文件 | 使用 `os.tmpdir()` 下的随机目录 |
| 文件清理 | 关闭文件流后再删除，兼容 Windows 文件锁 |
| 大小写 | 保护规则默认按 ZIP 条目精确匹配，并提供跨平台一致的测试 |
| 符号链接 | 默认不跟随指向产物目录外部的符号链接 |
| 换行与编码 | 日志按 UTF-8 处理，同时兼容 `CRLF/LF` |
| 代理/TLS | 读取 VS Code 代理配置，令牌存 SecretStorage，正式环境不跳过证书校验 |

最低建议兼容范围：当前 VS Code 稳定版及前两个大版本、Windows 10/11、macOS 13 及以上、Node/npm/pnpm/yarn 由项目自行声明。

## 10. 测试方案

### 10.1 单元测试

- 配置 schema、必填项、路径越界与多项目选择。
- Windows/macOS 路径规范化。
- 普通 `exclude` glob 与平台保护文件不可被排除的校验。
- ZIP 根层级、空目录、中文文件名、大文件和符号链接。
- API 成功、4xx/5xx、超时、断线、无效 JSON 和 SSE 分片解析。

### 10.2 集成测试

- Windows：npm 构建、ZIP、上传、部署、日志闭环。
- macOS：同一套测试项目与配置完成闭环。
- 服务器已有 `config.js` 时发布后内容不变。
- 首次部署 ZIP 缺少 `config.js` 等任一保护文件时给出明确错误。
- 构建失败、上传失败、部署失败均不会误报成功。
- 重叠 `filePattern`、错误配置 ID、非 `FRONTEND` 配置被阻断。
- SSE 中断后，平台具备任务查询接口时能够恢复最终状态。

## 11. 迭代计划

### 第一阶段：MVP

- 搭建 TypeScript 插件工程与 VSIX 构建。
- 实现项目/平台配置、构建命令、ZIP 排除规则。
- 对接现有上传、异步部署和 SSE 接口。
- 提供进度、日志、错误提示及 Win/macOS 基础测试。

MVP 直接使用显式 `configId` 对接当前平台；在未引入鉴权前，平台必须运行在可信网络内。

### 第二阶段：生产增强

- 增加平台能力探测、持久化日志和结构化错误码。
- 加入上传摘要、插件版本与 Git 元数据审计。
- 在平台引入鉴权后使用 SecretStorage 保存凭证。

### 第三阶段：可靠发布

- 原子部署、版本保留与一键回滚。
- Git 元数据、历史视图、制品复用和多环境流水线。

## 12. MVP 验收标准

1. Windows 与 macOS 均可从 VS Code 一次操作完成构建、打包、上传、部署。
2. 用户可配置项目名称、打包指令、目标文件夹、平台地址和平台配置 ID。
3. `config.js` 等保护文件必须进入 ZIP，由平台展开时过滤，服务器原文件发布后保持不变。
4. ZIP 内容位于根层级，无多余 `dist/` 目录。
5. 构建、上传、部署日志可追踪，任一步失败均明确终止并提示原因。
6. 生产发布展示平台、项目、目标路径、制品摘要和保护文件清单并要求确认。
7. 平台地址不进入项目仓库；当前版本不引入 Token 或权限逻辑。
