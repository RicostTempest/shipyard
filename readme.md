# Shipyard · 发布工坊

Shipyard（发布工坊）是基于 Spring Boot 的轻量制品发布平台，支持后端 JAR、前端 ZIP、异步部署、实时日志、平台自更新和配套 VS Code 插件。

项目的 Maven 坐标为 `com.windsoft:shipyard-server`，Java 基础包为 `com.windsoft.shipyard`，启动类为 `ShipyardApplication`，构建产物为 `target/shipyard-server.jar`。

## 配套客户端

| 组件 | 源码目录 | 当前版本 | 用途 |
| --- | --- | --- | --- |
| Windows 桌面工作台 | `desktop/` | `0.3.0` | 本机项目打包、多发布中心、分支工作树构建与发布跟踪 |
| VS Code 插件 | `vscode-quick-deploy/` | `0.5.0` | 在编辑器中构建和发布前端制品 |

两个客户端均支持新平台 v2 管理接口和旧版接口协商。桌面端开发、构建与配置导入说明见 `desktop/README.md`，插件安装和项目配置说明见 `vscode-quick-deploy/README.md`。

## 当前实现概览

- 后端框架：Spring Boot 2.7.15
- 数据访问：MyBatis-Plus 3.5.3.1
- 数据库：SQLite
- 前端页面：Thymeleaf + Tailwind CSS + Chart.js + Font Awesome
- 构建工具：Maven
- 默认端口：`8210`

## 主要功能

- 上传部署包
  - 页面支持拖拽、文件选择和粘贴上传
  - 支持后端 JAR 与前端 ZIP 发布包
- 管理部署配置
  - 支持新增、编辑、删除部署配置
  - 支持通过正则表达式匹配文件名
- 平台自身更新
  - 右上角齿轮动态配置平台包名称、上传位置和启动脚本
  - 新平台包复制完成后异步调用启动脚本，页面自动监听重启与恢复
- 执行部署
  - 根据选中的文件和配置创建部署记录
  - 后端保持复制部署包并执行命令的稳定流程
  - 前端使用预发布目录、服务器保护文件、目录切换和失败回滚
- 查看部署历史
  - 首页展示最近 10 条部署记录
  - API 可查询全部部署记录
- 查看系统状态
  - 首页展示 CPU、内存、磁盘使用率

## 项目结构

```text
src/main/java/com/windsoft/shipyard/
├── config/        # MyBatis-Plus 自动填充、时间类型处理
├── controller/    # 页面、兼容 API 与框架错误处理
├── controller/v2/ # 按配置、制品、部署、平台更新划分的管理接口
├── dto/           # 请求、响应、分页、任务与日志事件模型
├── exception/     # 业务资源缺失异常
├── entity/        # 实体类
├── mapper/        # 数据访问层
├── service/       # 服务接口
├── service/impl/  # 服务实现与部署结果短事务持久化
└── service/frontend/ # 前端制品校验、保护文件与切换回滚
```

公共响应与分页请求位于 `src/main/java/com/windsoft/base/core/response/`，由本项目实现，统一使用 `com.windsoft` 命名空间。

`vscode-quick-deploy/` 为 Shipyard VS Code 插件源码，`docker/linux-all-in-one/` 为 Linux 联调镜像。插件命令前缀 `quickDeploy`、项目配置文件 `.vscode/quick-deploy.json`、`QUICK_DEPLOY_*` 环境变量和内部配置编码 `quick-deploy-platform` 继续作为已发布客户端的兼容标识。

临时方案、报告、脚本和交付包统一放在 `outputs/<YYYY-MM-DD>-<任务主题>/`。本地 `.codex/` 配置、运行数据和构建输出由 Git 忽略。新增根目录默认忽略，正式源码位于 `src/`，配套技能位于 `skill/`。

## 运行要求

- JDK 8+
- Maven 3.6+
- Windows 或 Linux / Unix 环境，具备部署配置指定的命令执行器

说明：

- 项目当前使用 `SQLite`。
- 后端制品通过 Java NIO 复制。命令执行支持自动选择系统 shell、直接执行、CMD 和 PowerShell，执行环境需要安装所选执行器及部署命令依赖。

## 配置说明

主配置文件：`src/main/resources/application.yml`

默认配置如下：

- 服务端口：`8210`
- SQLite 数据库：`${QUICK_DEPLOY_DB_PATH}`；未配置时兼容使用 `${user.dir}/db/deploy.db`
- 上传目录：`${QUICK_DEPLOY_UPLOAD_DIR}`；未配置时兼容使用 `${user.dir}/uploads`
- 文件上传大小限制：`500MB`
- 文件管理文本编辑上限：默认 `2MB`
- 每个部署配置的制品保留数量：`5`
- 部署历史展示数量：`10`

数据库表结构位于：`src/main/resources/db/schema.sql`

应用启动时会按配置自动执行 schema 初始化。

## 快速开始

1. 克隆项目

```bash
git clone https://github.com/RicostTempest/shipyard.git
cd shipyard
```

2. 构建项目

```bash
mvn clean package
```

3. 启动项目

```bash
java -jar target/shipyard-server.jar
```

生产环境必须将数据库放在发布目录之外，并在升级时开启旧库存在校验：

```bash
export QUICK_DEPLOY_DB_PATH=/var/lib/quick-deploy/deploy.db
export QUICK_DEPLOY_DB_REQUIRE_EXISTING=true
export QUICK_DEPLOY_UPLOAD_DIR=/var/lib/quick-deploy/uploads
java -jar shipyard-server.jar
```

`QUICK_DEPLOY_DB_REQUIRE_EXISTING=true` 时，如果数据库路径错误、文件丢失或持久卷未挂载，应用会拒绝启动，不会创建空 SQLite。应用 JAR 不包含任何 `.db` 文件，升级只会对外置数据库执行幂等表结构迁移。

该保护默认开启。仅首次安装、确认目标路径还没有数据库时，临时设置 `QUICK_DEPLOY_DB_REQUIRE_EXISTING=false` 完成建库；后续升级必须恢复为 `true`。

4. 访问页面

```text
http://localhost:8210
```

网络端口只需要放行应用实际监听的端口。直接运行 JAR 时默认是 `8210`。Linux all-in-one 示例通过 Nginx 使用 `8088`，同时把 Spring Boot 直连端口映射为 `18210`。文件管理不会额外监听端口，经过 Nginx 时仍使用同一个 `/api/` 入口。Nginx 配置已将上传请求体上限设为 `500MB`，并将代理读写超时设为 `600s`。云主机还需要在安全组和系统防火墙中放行实际对外端口。

## 使用说明

### 1. 上传文件

进入首页后，可以通过以下方式上传文件：

- 拖拽文件到上传区域
- 点击“选择文件”
- 在页面中使用 `Ctrl+V` 粘贴文件

上传成功后，文件会保存到配置的上传目录下的 `yyyyMMdd/` 子目录，并写入数据库。未配置上传目录时使用 `${user.dir}/uploads`。

### 2. 管理部署配置

每条部署配置包含以下字段：

- `name`：配置名称
- `filePattern`：用于匹配文件名的正则表达式
- `command`：部署时执行的命令
- `deployPath`：部署目标目录
- `deployType`：`BACKEND` 或 `FRONTEND`
- `frontendPreservePaths`：前端发布时保留服务器现有内容的相对文件路径列表

系统可根据 `filePattern` 自动推荐匹配的配置。

### 3. 管理服务器文件

首页的“服务器文件”区域可以浏览服务账号可访问的文件系统根目录，支持上传、下载、重命名、删除和 UTF-8 文本编辑。删除操作只允许删除文件或空目录，文本编辑默认限制为 `2MB`。服务进程必须具备目标目录的读写权限。

文件管理接口位于 `/api/v2/file-manager`。默认令牌为空，接口不要求令牌。生产环境建议设置 `QUICK_DEPLOY_FILE_MANAGER_TOKEN`，浏览器页面会在会话内携带 `X-File-Manager-Token` 请求头。也可以通过 `QUICK_DEPLOY_FILE_MANAGER_TEXT_MAX_BYTES` 调整文本编辑大小上限。

### 4. 执行部署

后端部署会：

1. 根据文件名尝试自动匹配配置
2. 将上传文件复制到 `deployPath/原始文件名`
3. 解析命令占位符并执行配置中的 `command`
4. 写入部署历史，并将文件状态更新为“已部署”

前端部署会：

1. 校验上传文件所属 `configId` 与前端部署配置
2. 完整扫描 ZIP 并阻断越界路径、重复条目和超限内容
3. 解压到同一文件系统的预发布目录，跳过 ZIP 中的服务器保护文件
4. 从现网目录复制 `config.js` 等保护文件并校验 SHA-256
5. 将现网目录备份后切换新版本
6. 后置命令失败时自动恢复上一版本

注意：

- `DeployHistory.logPath` 字段当前保存的是命令执行输出内容，而不是日志文件路径。

## 管理 API

管理页面和配套插件使用 `/api/v2`。JSON 成功响应包含 `code`、`message` 与 `data`，成功编码为 `0`。失败编码对应 HTTP 状态码，HTTP 状态同时反映失败原因。

```json
{"code":0,"message":"成功","data":{"id":1,"code":"web-prod","name":"生产前端"}}
```

删除成功时使用 HTTP 200，响应为 `{"code":0,"message":"成功","data":null}`。创建配置和上传制品成功使用 HTTP 201，异步任务受理使用 HTTP 202。参数无效为 400，资源缺失为 404，方法不支持为 405，制品超限为 413，媒体类型不支持为 415，服务异常为 500。

| 方法 | 路径 | 请求与响应数据 |
| --- | --- | --- |
| GET | `/api/v2/configs` | 全部配置响应列表 |
| GET | `/api/v2/configs/{id}` | 配置响应 |
| POST | `/api/v2/configs` | JSON 配置请求，返回已创建配置 |
| PUT | `/api/v2/configs/{id}` | JSON 配置请求，返回已修改配置 |
| DELETE | `/api/v2/configs/{id}` | 无数据成功响应 |
| GET | `/api/v2/configs/{id}/files` | 最近五个有效制品响应 |
| POST | `/api/v2/configs/{id}/deployments/page` | JSON 分页请求，返回记录和分页元数据 |
| GET | `/api/v2/frontend/configs/resolve/{code}` | 前端配置编码解析结果，兼容数字主键 |
| POST | `/api/v2/files` | multipart 的 `file` 和可选 `configId`，返回制品响应 |
| POST | `/api/v2/frontend/files` | multipart 的 `file` 与 `deployConfigCode`，返回前端制品响应 |
| DELETE | `/api/v2/files/{id}` | 无数据成功响应 |
| GET | `/api/v2/file-manager/roots` | 文件系统根目录 |
| GET | `/api/v2/file-manager/entries?path=...` | 目录条目列表 |
| GET | `/api/v2/file-manager/content?path=...` | UTF-8 文本内容 |
| PUT | `/api/v2/file-manager/content` | JSON 的 `path`、`content`，保存文本 |
| POST | `/api/v2/file-manager/upload` | multipart 的 `path`、`file` |
| GET | `/api/v2/file-manager/download?path=...` | 下载文件流 |
| POST | `/api/v2/file-manager/rename` | JSON 的 `path`、`newName` |
| DELETE | `/api/v2/file-manager/entry?path=...` | 删除文件或空目录 |
| POST | `/api/v2/deploy` | JSON 的 `fileId`、`configId`，返回同步部署历史 |
| POST | `/api/v2/deploy/async` | JSON 的 `fileId`、`configId`，返回异步任务 |
| POST | `/api/v2/frontend/deploy/async` | JSON 的 `fileId`、`deployConfigCode`，返回前端异步任务 |
| GET | `/api/v2/deploy/tasks/{taskId}` | 当前或最终任务状态 |
| GET | `/api/v2/deployments` | 部署历史响应列表 |
| POST | `/api/v2/test-pattern` | JSON 的 `pattern`、`filename`，返回 `match` |
| GET | `/api/v2/platform-update/settings` | 平台更新设置 |
| PUT | `/api/v2/platform-update/settings` | JSON 设置请求，返回生效后的设置 |

配置请求包含 `code`、`name`、`filePattern`、`command`、`deployPath`、`commandExecutor`、`workingDirectory`、`deployType` 与 `frontendPreservePaths`。编码使用字母、数字、点、下划线和短横线，首位为字母或数字，长度为 1 至 64，且包含至少一个非数字字符。名称、文件匹配规则与发布路径必填，后端发布需要启动命令。默认执行器为 `AUTO`，默认类型为 `BACKEND`。请求模型和响应模型分别维护。

分页示例使用 `POST /api/v2/configs/1/deployments/page`，请求体为 `{"current":1,"size":10}`。`current` 从 1 开始，上限为 2147483647，`size` 范围为 1 至 100。省略时默认第一页和每页 10 条。分页通过 SQLite 方言的 MyBatis-Plus 拦截器执行，并按发布时间及主键倒序排列。

```json
{"code":0,"message":"成功","data":{"items":[],"current":1,"size":10,"total":0,"pages":0,"hasMore":false}}
```

部署任务受理后，通过任务查询或 SSE 跟踪结束状态。`SUCCESS` 表示成功，`FAILED` 与 `INTERRUPTED` 表示失败或服务重启中断，`completed` 表示已经结束。SSE 仍使用 `/api/deploy/progress/{taskId}`，其 `progress` 和 `log` 事件携带原任务或日志数据。断线后可通过 v2 任务查询恢复最终状态。

`GET /api/capabilities` 保持能力协商协议，并通过 `managementApiVersion=2` 和 `managementApiBasePath=/api/v2` 声明管理接口。配套插件优先选择 v2，面对未声明该能力或能力接口返回 404 的平台时使用兼容入口。

## 兼容 API 列表

当前项目实际提供的接口如下：

以下 `/api` 接口继续支持已接入客户端的原始响应格式。其分页查询由数据库执行，兼容零基 `page` 与 `items/hasMore` 响应。自动化制品发布、能力协商和 SSE 使用各自既定协议。

### 自动化发布能力

- `GET /api/capabilities`：查询平台支持的自动化发布能力和接口版本
- `POST /api/releases`：上传制品、校验客户端提供的 SHA-256，并创建异步部署任务
- `GET /api/releases/events`：订阅智能体或自动化客户端创建的发布任务

`POST /api/releases` 使用 `multipart/form-data`，字段为 `file`、`deployConfig`、`sha256` 和可选的 `source`。
`deployConfig` 支持稳定配置编码、兼容数字 ID 或唯一配置名称；成功时返回 `202 Accepted`
及可直接轮询的任务信息。`source=codex` 时，已打开的平台首页会显示发布悬浮球并订阅任务日志。
摘要不一致时不会保存制品，任务创建失败时会清理已保存制品。

平台自身更新通过首页右上角齿轮设置，只需填写：

- `平台包名称`：例如 `shipyard-server.jar`
- `上传位置`：例如 `/home/ktwork/java/sources`
- `启动脚本`：例如 `/home/ktwork/java/bin/start-jdk17.sh`

保存后平台自动维护编码为 `quick-deploy-platform` 的内部部署配置。更新时先将 JAR 复制到上传位置，
发布结果落库后再异步执行启动脚本。脚本参数依次为去掉 `.jar` 的应用名和新 JAR 绝对路径，例如：

```bash
sh /home/ktwork/java/bin/start-jdk17.sh shipyard-server /home/ktwork/java/sources/shipyard-server.jar
```

只读取第一个参数的现有启动脚本可以继续使用。首页会将该任务展示为平台更新；重启期间状态保存在
浏览器中，服务恢复且实例 ID 变化后页面自动刷新并显示“平台更新完成”。启动脚本需要负责停止旧进程
并启动新进程，生产环境也可以在脚本中调用 systemd、Supervisor 或容器编排命令。

项目内 `.codex/deploy.json` 已将环境 `132` 映射到 `quick-deploy-platform`。在平台完成上述设置后，
可以直接对 Codex 说“将 jar 发布到 132”。

### 配置相关

- `GET /api/platform-update/settings`：读取平台自身更新设置
- `PUT /api/platform-update/settings`：保存平台自身更新设置并维护固定内部配置

- `GET /api/configs`：获取全部部署配置
- `GET /api/configs/{id}`：获取单个部署配置
- `POST /api/configs`：创建部署配置
- `PUT /api/configs/{id}`：更新部署配置
- `DELETE /api/configs/{id}`：删除部署配置
- `GET /api/configs/match/{fileName}`：根据文件名匹配配置

### 文件相关

- `POST /api/files`：上传文件，可选查询参数 `configId`
- `DELETE /api/files/{id}`：删除文件

说明：

- 当前后端没有提供 `GET /api/files` 文件列表接口，首页文件列表由服务端渲染。

### 部署相关

- `POST /api/deploy`：同步执行部署
- `POST /api/deploy/async`：创建异步部署任务
- `GET /api/deploy/progress/{taskId}`：订阅 SSE 进度与实时日志
- `GET /api/deploy/tasks/{taskId}`：查询持久化任务状态
- `GET /api/deployments`：获取部署历史

说明：

- 当前后端没有提供 `DELETE /api/deployments/{id}` 接口。

### 正则测试

- `POST /api/test-pattern`：测试正则表达式是否匹配文件名

## 数据存储

项目默认使用 SQLite。本地开发兼容路径为：

- `db/deploy.db`

生产环境应通过 `QUICK_DEPLOY_DB_PATH` 使用固定绝对路径，不要将数据库存放在每次发布都会覆盖或切换的应用目录中。

主要数据表：

- `deploy_config`：部署配置
- `uploaded_file`：上传文件
- `deploy_history`：部署历史
- `deployment_task`：可断线查询的异步部署任务

## 项目运行管理

- 后端项目列表的“运行”入口支持绑定实例、读取状态/健康、启动和停止；平台自身更新配置不开放此功能。
- 设置 `QUICK_DEPLOY_RUNTIME_TOKEN` 后重启生效；页面输入同一令牌（仅当前页面内存保存）。未配置令牌时管理接口禁用。
- 成功部署的脚本可单独输出 `SHIPYARD_PID=12345`、`SHIPYARD_CONTAINER_ID=<ID>` 或 `SHIPYARD_CONTAINER_NAME=my-app`。Docker 的完整 64 位 ID 输出也支持；普通日志数字不作为 PID。
- **未识别到唯一标识、实例校验失败或出现多个标识时，启动/停止均禁用，不沿用旧绑定；不影响部署结果。** 验证新绑定或再次部署成功识别后恢复。也可手动绑定已验证的 PID/容器名称。
- 绑定保存在 `QUICK_DEPLOY_RUNTIME_STORE` 指定文件，默认 `db/project-runtime.json`；部署时应使用固定可写路径并保留该文件，不修改现有 SQLite 表结构。
- 容器名称会解析为完整 ID 后保存，启停前核对身份，不按名称批量停止。Docker CLI/daemon 需在平台进程内可用且有权限；仅管理同一运行环境可见的实例，容器内 PID 不等于宿主机 PID。
- 进程重新启动必须另配独立启动命令，不会重放部署命令；启动脚本应输出新 PID，并重定向后台标准输入输出。启动结果不明确会禁用启停，避免重复启动。
- 健康读取优先使用可选的本机 loopback HTTP 地址，否则使用 Docker HEALTHCHECK；单纯进程存活不代表应用健康。未配健康探针时显示健康未知，不跟随 HTTP 跳转。

## 已知行为与限制

- 上传历史清理发生在文件上传后，每个部署配置保留最近 `5` 个有效制品，较早制品文件会被清理，数据库记录标记为已删除。
- 首页只展示最近 `10` 条部署记录，但 `GET /api/deployments` 会返回全部部署历史。
- 前端部署要求 ZIP 格式；配置的服务器保护文件在现网不存在时会阻止发布。
- 系统状态中的 CPU / 磁盘使用率为运行时估算值，不保证在所有平台都能准确反映真实负载。

## 测试

测试覆盖应用上下文、API、显式配置上传、后端部署回归、前端保护文件、ZIP 安全、目录切换回滚和任务持久化。

```bash
mvn clean test
cd vscode-quick-deploy
npm ci
npm run check
npm test
npm run compile
```

应用上下文和 Mapper 回归测试使用 `target/test-data/shipyard-tests.db`，测试数据通过事务回滚。

## 许可证

MIT License
