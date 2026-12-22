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

平台 SQLite 结构由 `src/main/resources/db/` 下的版本化脚本定义。应用在业务服务读取 SQLite 前执行待升级版本。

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

`QUICK_DEPLOY_DB_REQUIRE_EXISTING=true` 时，数据库文件缺失会导致应用拒绝启动。平台升级使用固定路径下的外置 SQLite。

首次安装可使用默认的 `QUICK_DEPLOY_DB_REQUIRE_EXISTING=false` 创建 SQLite 文件及父目录，在账号和登录服务读取数据库前应用随 JAR 发布的迁移。首次管理员由 `SHIPYARD_ADMIN_USERNAME` 和 `SHIPYARD_ADMIN_PASSWORD` 创建，默认账号和密码均为 `admin`，首次登录要求修改密码。

4. 访问页面

```text
http://localhost:8210
```

网络端口只需要放行应用实际监听的端口。直接运行 JAR 时默认是 `8210`。Linux all-in-one 示例通过 Nginx 使用 `8088`，同时把 Spring Boot 直连端口映射为 `18210`。文件管理不会额外监听端口，经过 Nginx 时仍使用同一个 `/api/` 入口。Nginx 配置已将 API 上传请求体上限设为 `4097 MiB`，并将代理读写超时设为 `600s`。云主机还需要在安全组和系统防火墙中放行实际对外端口。

### Linux 专用启动与服务代理

安装目录可自由指定。将 `shipyard-server.jar` 放到 `<安装目录>/app/`，将 JAR 内的 `BOOT-INF/classes/runtime/shipyard.sh` 提取到 `<安装目录>/bin/shipyard.sh`。脚本以自身所在位置确定安装目录，支持从其他目录调用。已有实例接入时，先在 `<安装目录>/conf/runtime.env` 设置现有数据库和上传目录的绝对路径（`QUICK_DEPLOY_DB_PATH` 和 `QUICK_DEPLOY_UPLOAD_DIR`），再停止原进程并交给脚本启动。

```bash
bash <安装目录>/bin/shipyard.sh start --mode direct --access-port 8210
bash <安装目录>/bin/shipyard.sh status
bash <安装目录>/bin/shipyard.sh stage-proxy 18211
bash <安装目录>/bin/shipyard.sh switch-mode --mode nginx --access-port 8210 --service-port 18210
bash <安装目录>/bin/shipyard.sh restart
```

直连模式下两个端口一致。代理模式下 Nginx 使用访问端口，将 `/` 和平台路径转发到仅监听 `127.0.0.1` 的 JAR 服务端口。`stage-proxy` 只在环回地址预览。代理模式使用 Linux Docker host 网络，运行账号需有 Docker 权限。离线环境提前导入镜像，并可在 `conf/runtime.env` 通过 `SHIPYARD_NGINX_IMAGE` 指定已导入的镜像标签。控制台「服务代理」将 `/apps/<服务标识>/` 转给本机指定端口，平台登录用户可以访问。业务页面须支持对应子路径，且应由信任的团队维护。

### 迁移发布工作目录

使用 admin 登录已解锁的 Linux 发布中心，在「环境准备 → 发布工作目录 → 迁移工作目录」选择 Java 或 Python，填写目标绝对路径。目标目录须尚未创建，上级目录须已存在。平台停止受影响、原来运行的内置脚本托管服务，复制完整发布目录，更新关联项目配置和参数，再按当前制品恢复原运行服务。Python 容器使用复制后的代码与虚拟环境重新创建挂载，宿主机无需安装 Python。迁移失败时尝试恢复原配置和服务，源目录始终保留。未能验证运行归属的项目需先处理冲突。

迁移成功后，在同一张卡片的迁移记录中点击「删除源目录」，输入完整源目录确认。平台核对源目录身份、当前工作目录、项目配置、进程和 Docker 挂载后执行清理。源目录仍被实例或其他配置使用时，先解除其引用再重新操作。
### 迁移已有 Linux 安装

在原目录放置 `shipyard-migrate.sh` 和新版 JAR。新版 JAR 使用独立文件名，保留当前进程使用的 JAR。迁移使用 Java 8+、Bash、`flock` 和 `curl`，SQLite 驱动随新版 JAR 提供，使用有权限停止原进程并写入目标父目录的账号执行。

```bash
cd /home/shipyard/java/run/shipyard-server
bash shipyard-migrate.sh --jar ./shipyard-server-next.jar \
  --target /ktwork/shipyard-server --mode direct --access-port 8210
```

脚本以所在目录为源。目标目录须尚未创建，上级目录须已存在。目标通过健康检查后继续在新目录维护，源文件留作备份。若目标启动失败，脚本恢复原实例并保留目标目录供排查。由 systemd 等外部守护程序管理的旧进程需先关闭自动重启，再迁移。

使用 `shipyard.sh` 管理的 Linux 实例，可在「环境准备 → 平台更新 → 迁移平台工作目录」输入目标目录并重启，沿用当前模式和访问端口。代理模式会在新目录重新创建平台 Nginx 容器。平台目录内的依赖仓库随平台迁移。独立存放的依赖仓库可在「依赖仓库 → 迁移仓库目录」执行，包资源、镜像制品、索引和 uv 缓存复制完成后自动切换。位于平台目录内的受管 DBX 容器随平台复制数据并重新绑定目标目录。独立 DBX 数据目录可通过 DBX 工作台迁移。


「环境准备 → 平台更新」支持设置下次更新使用的工作目录、启动模式、访问端口和服务端口。保存后上传配套的 `shipyard-server.jar` 即可执行。迁移时选择上级目录已存在、目标目录尚未创建的路径。脚本会停止旧实例，复制原目录，在目标目录替换 JAR 并验证新入口。原目录交由运维处理。安装目录外配置的数据库与上传目录继续使用原路径。访问端口发生改变时，通过界面提供的新地址重新进入平台。平台更新在停止旧实例后备份 SQLite 数据库及其日志文件，无需 Python。

以 Shipyard `admin` 登录「数据库 → DBX 工作台」，通过点击选择、拖拽或粘贴上传 Docker save 生成的 DBX 镜像归档（`.tar`、`.tar.gz`、`.tgz`），或选择已经导入的 `t8y2/dbx`、`docker.cnb.cool/dbxio.com/dbx`、`shipyard-dbx` 镜像。官方镜像内置 MySQL 和 PostgreSQL 驱动，需要完全离线使用 Oracle 时导入预装 Oracle Agent 的镜像。镜像必须与 Linux Docker 宿主机架构一致。首次安装默认数据目录为平台安装目录下的 `dbx`，默认端口 4224，设置登录密码后点击安装并启动容器。启动过程仅使用本地镜像。

数据和备份存放于所选目录下的 `data` 和 `backups` 子目录。Nginx 模式绑定宿主机回环端口并自动配置 `/apps/dbx/`，直连模式通过宿主机发布端口访问 DBX 登录界面。DBX 工作台按固定容器名称 `shipyard-dbx` 查询实际运行状态和端口映射，提供打开 DBX、启动、停止、重启、修改数据目录与端口、卸载及实时日志。应用新端口会重新创建容器。目录迁移要求空的目标目录，容器就绪后保留源目录作为备份，卸载保留镜像及持久化目录。以前安装的 systemd 版可继续通过工作台管理。


## 平台发布与数据库升级

1. **追加版本**。在 `src/main/resources/db/` 按 `V0001__platform_baseline.sql`、`V0002__service_sql_repository.sql`、`V0003__<变更说明>.sql` 的顺序追加脚本。数据库迁移版本独立于 Maven 构建版本。发布过的脚本原样保留，后续修正使用新版本。
2. **更新清单**。在同目录的 `platform-migrations.sha256` 追加一行「文件 SHA-256 小写十六进制 + 两个空格 + 文件名」。脚本使用 UTF-8 和 LF。表结构 SQL 和所需回填按项目约定记录在 `.codex/database/changes/`，随 JAR 执行的版本脚本属于应用运行资源。脚本使用 SQLite DDL 和 DML，事务与版本水位由平台统一管理。
3. **验证并打包**。用旧版数据库的隔离副本验证跨版本迁移，确认数据保留、重复启动跳过已执行脚本、任一步失败时事务回滚。用 `mvn clean package` 构建。JAR 必须携带完整且连续的脚本和清单。
4. **上传和替换**。平台收到自升级 JAR 后核对脚本版本、校验和及既有脚本前缀。实际替换前，使用 SQLite 在线备份取得包含 WAL 已提交数据的一致副本，在另一份副本上执行候选迁移。试跑成功才备份原 JAR、原子替换和安排重启。平台更新日志会记录试跑完成的脚本和数据库备份路径。
5. **确认完成**。新版启动时从 SQLite 的 `PRAGMA user_version` 读取最后提交的迁移版本，在同一事务中执行所有待升级脚本并更新版本。未登记的旧库从版本 0 进入。当前首个标准化版本执行到 V0002 后，查询 `PRAGMA user_version` 应返回 `2`，启动日志应显示 `V0002__service_sql_repository.sql`。

自升级沿用固定的生产 SQLite 路径和持久卷配置。升级失败时，可在停止实例后使用同一次升级日志记录的 SQLite 在线备份及原 JAR 恢复。恢复时将现有数据库和对应的 WAL、SHM 一并隔离，避免把旧日志应用到恢复后的库。

首次接入这套标准时，先为旧平台准备 SQLite 一致性备份，停服后替换首个标准化 JAR。新版启动负责接管旧库并登记版本；后续自升级由运行中的新版执行上传预检。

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

文件管理接口位于 `/api/v2/file-manager`，与项目、系统管理共用账号会话，浏览器不再填写独立令牌。`QUICK_DEPLOY_FILE_MANAGER_TEXT_MAX_BYTES` 可调整文本编辑大小上限。旧令牌只在显式停用统一登录时按原规则兼容，不能绕过已启用的登录。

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

平台自身更新位于「设置 → 环境准备」第一张卡片，填写：

- `启动包名`：例如 `shipyard-server.jar`
- `上传目录`：例如 `/home/ktwork/java/sources`，用于保存新上传的 JAR，不是启动脚本所在目录
- `启动命令`：完整的服务器命令，参数由管理员明确填写，例如：

```bash
sh /home/ktwork/java/bin/shipyard-java-start.sh shipyard-server
```

保存后平台使用数据库中的 `quick-deploy-platform` 内部部署配置。只有没有排队或执行中的发布任务时，
才允许保存设置或上传更新。更新时备份已有同名 JAR、将新包复制到上传目录，发布结果落库后延迟异步执行启动命令。
Linux 使用 `/bin/sh -c`，Windows 使用 `cmd.exe /d /s /c`，工作目录为上传目录；不会在新命令后自动追加应用名或 JAR 参数。
命令中的路径含空格时请按服务器 Shell 规则加引号。启动命令或脚本需负责停止旧平台进程并启动新实例，
也可调用 systemd、Supervisor 等进程管理器；平台不会自动停止自身进程。执行输出追加到上传目录的 `quick-deploy-self-update.log`。

原有 `DIRECT` 脚本路径配置在读取和执行时兼容转换，保留旧版应用名与 JAR 位置参数，保存后使用完整命令。
初次启动可通过 `app.platform-update.startup-command` 或 `SHIPYARD_STARTUP_COMMAND` 指定默认命令，
仍兼容旧 `startup-script` 配置；后续启动不会覆盖已保存的设置。此调整复用既有数据库字段，无需执行结构升级。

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

## 统一账号与项目脚本发布

### 账号初始化与访问人员

- 默认开启统一登录，首次账号来自 `SHIPYARD_ADMIN_USERNAME`（默认 `admin`）和 `SHIPYARD_ADMIN_PASSWORD`（默认 `admin`）。正式环境务必覆盖默认密码。首次登录及管理员重置后必须改密，之后重新登录。
- 「用户管理」支持新增、编辑、停用、删除访问人员和重置密码，不划分角色，所有启用账号拥有同样的管理能力；不能停用或删除当前账号。仅添加可信人员。
- 密码使用 PBKDF2-HMAC-SHA256 加盐散列；账号及登录摘要分别保存在 SQLite 的 `console_account`、`console_login_token`。已有账号不会被启动默认值覆盖；停用、删除、改密均撤销对应旧凭证。旧 `SHIPYARD_USERS_STORE` 仅用于一次性导入，不再写入 JSON。

#### 控制台关系存储与旧版本迁移

- 平台现有 SQLite 是唯一业务持久化来源：账号、登录摘要、工作目录、项目配置/参数、数据库连接/密钥、运行安全绑定、平台首次启动默认值和迁移状态按领域拆为 10 张表，不把整份 JSON 放入数据库字段。发布项目、文件、部署历史和队列继续使用原表。
- 升级前停止旧实例并备份 SQLite 和所有旧 JSON。首次启动先幂等创建规范表，再在**同一事务**内校验并迁移原 `app.*.store` 路径中的旧文件；原文件不修改、不删除。损坏文件、重复业务键、缺失/不匹配的密钥导致启动失败并回滚；修复旧文件后可重试。迁移不会重置已有密码或主动使有效登录凭证失效。
- `console_storage_migration` 中 `legacy-json-v1` 是完成标记；成功后忽略全部旧 JSON，不再读取或写入。全新安装也会建立此标记，之后再放入旧 JSON 不会被静默导入；不得手工删除标记强制覆盖现有数据。
- 主键采用雪花 ID，布尔字段为数值并带约束，业务键唯一，逻辑关联与查询字段建索引，时间沿用项目毫秒时间戳。历史遗留但已删除发布项目对应的参数/运行绑定原样保留，不擅自丢弃；当前为单实例 SQLite，不支持多实例并发修改配置。
- 升级完成后只需备份稳定路径下的 SQLite（含同库密钥）；运行中使用 SQLite 在线备份，不直接复制可能含 WAL 的活动库。回退须停止新版本，恢复升级前数据库与配套旧版本 JAR/JSON；新版本新增配置不能靠旧 JSON 回放恢复。

- 程序接入先 `POST /api/v2/auth/login`（JSON 的 `username`、`password`），保存返回的会话 Cookie；后续写请求同时携带响应中的 `data.csrfToken` 作为 `X-CSRF-Token`。`GET /api/v2/auth/session` 可恢复会话状态；`POST /api/v2/auth/logout` 退出并撤销浏览器凭证。登录状态默认保留 30 天（`SHIPYARD_REMEMBER_DAYS`），刷新、关闭浏览器和服务重启后可恢复；浏览器使用 HttpOnly / SameSite Cookie，不把密码或令牌写入 localStorage，服务端仅保存令牌摘要。浏览器登录时校验 Origin 与 Host，代理应保留完整 Host（含端口）。
- 新版工作台在 `GET /api/v2/auth/session` 返回 `workbenchTokenSupported: true` 时，通过 `POST /api/v2/auth/workbench/login` 提交 `username`、`password` 和 `installationId`（本机安装 UUID）。成功响应的 `data` 包含 `token` 和 `expiresAt`（Unix 毫秒）。首次改密前拒绝签发，验证失败沿用统一登录的错误响应和限速规则。后续以 `Authorization: Bearer <token>` 访问，`POST /api/v2/auth/logout` 撤销当前令牌。平台以既有登录凭证表保存令牌摘要，浏览器 Cookie 继续独立使用。
- **客户端兼容变化：** 受保护 API 需要有效的工作台令牌或登录 Cookie。Cookie 客户端的写请求还需携带 CSRF 标识。旧表单尚未迁移写入校验，使用 Vue 控制台进行管理。
- `SHIPYARD_AUTH_ENABLED=false` 仅供明确隔离的旧集成兼容；原文件/系统/运行令牌检查继续有效，不能视作安全登录方案。

### 工作目录、启动参数与 JSON

1. 在服务器准备 Java / Python 工作目录，在「环境准备 → 发布工作目录」保存；目录必须已存在且不是符号链接。目录、项目运行配置和参数分别保存在 `console_work_directory`、`console_project_profile`、`console_project_parameter`，随同一个 SQLite 库持久化。旧 `SHIPYARD_PROJECT_SETTINGS_STORE` 仅用于一次性导入。
2. 保存工作目录时自动展开内置 `shipyard-java-start.sh`、`shipyard-python-start.sh` 和 `runtime-tools.py`。安装不会覆盖已有脚本；修改脚本通过文件管理先备份再保存。保存脚本不会启动项目。脚本在项目发布时以平台进程权限运行。
3. 「服务」页以卡片管理可独立发布的服务，默认使用「资源包 + 启动脚本」，兼容静态目录发布。使用启动脚本的服务，部署路径必须为对应工作目录下的 `sources`，命令执行器选择 `BASH`。运行服务器需要 Bash，Java 运行脚本还需 Java、python3，Python 容器脚本需要 Docker 和已加载的运行镜像，受管发布从 Wheel 仓库或制品内准备依赖。
4. 「参数配置」选择运行环境、启动脚本，维护环境变量名、默认值、服务覆盖值、必填及敏感标记。参数经进程环境传递。配置保存后在下一次发布或进程启动生效，已有容器需重新发布更新环境。
   可在参数表点击「导入 .env」上传 UTF-8 dotenv 文件。平台支持 `KEY=value`、`export KEY=value`、单引号和双引号值，导入后合并已有参数并立即保存；新参数按环境变量名创建，密码、Token、API Key 等敏感值只写入服务端，查询和导出均不回显。导入接口为 `POST /api/v2/configs/{id}/parameters/import-env`，发布执行中心需先解锁维护能力。
5. 每个服务可「导出 JSON」，包含格式版本、服务字段和脱敏参数，不含资源包、账号及敏感参数值。密码/Token 等名称自动视为敏感。可在「发布」弹窗通过 JSON 创建服务。

脚本目录结构：`sources/` 存资源，`scripts/` 存启动脚本，`run/` 存运行实例。Java 脚本已去除 KT/ktqy 绑定，按项目独立日志、PID 及启动身份，身份不匹配拒绝停止，不强杀；JVM/应用参数接受 JSON 字符串数组。Python 使用预置镜像和每次发布的独立 venv，按容器标签确认归属，验证完成后切换。受管的 `uv.lock` 项目在目标镜像中按平台标签、锁定版本和摘要检查 Wheel 仓库，随后只读挂载选定的 Wheel 集合并断网安装。直接上传代码包和未声明包内依赖的登记版本均先离线检查共享仓库。有效策略允许联网时，只下载缺少的锁定依赖并校验后收录到仓库。未允许联网或补齐失败时，发布在覆盖代码包前停止。旧共享缓存仅作为升级整理的只读输入。简单的 requirements.txt 固定版本清单也走 Wheel 收集和离线安装，包含范围、嵌套引用、路径或直链的项目沿用兼容安装流程。具体脚本选项见 `src/main/resources/runtime/` 中的脚本说明。

运行 ZIP 中的 FULL 或 DELTA 版本时，Shipyard 将兼容目标镜像且摘要匹配 `uv.lock` 的 Wheel 收录到目标中心共享仓库，供后续代码更新离线使用。仓库里已有同名异摘要文件时保留原文件并记录冲突。仅能通过版本包清单验证的 Wheel 继续供该项目的版本包使用。

增量依赖 ZIP 保留完整业务资源，只携带无法从前置版本复用的 Wheel。选用未携带依赖的前置版本时，打包器按其 `uv.lock` 确认可复用的 Wheel 摘要。接收中心须已部署所选前置版本，并从项目 Wheel 缓存或共享仓库取得与包内清单完全匹配的文件。发布前离线核对基线和摘要。

Python 业务容器使用固定代码根目录和工作目录 `/srv/project`，虚拟环境固定为 `/opt/pywork/venv`。宿主机 `run/<项目编码>/releases/<发布标识>/code` 和 `venv` 分别挂载到上述位置，版本目录用于发布隔离及失败回滚，不进入业务容器的代码路径；成功发布后会清理不再被受控容器引用的历史版本目录。通用环境文件 `run/<项目编码>/config/.env` 挂载到 `/srv/project/.env`；包内业务配置文件保留。脚本不解释业务配置，不预设业务数据目录，不按目录名清理包内业务数据，也不为业务目录建立软链接。应用决定相对路径的含义；需跨发布保留的资源由项目通过 `PYTHON_MOUNTS_JSON`（或 CLI `--mount`）显式声明。显式挂载的宿主机源路径不存在时，部署和验证都会自动创建目录（支持多级路径，`ro`/`rw` 均适用），并记录 `MOUNT_SOURCE_CREATED`；已有文件或目录保持原样，文件挂载须提前提供真实文件，失效软链接仍会报错。自动创建空目录不会补齐浏览器、动态库等资源内容。禁止覆盖容器的系统可执行文件与动态库目录（如 `/lib`、`/lib64`、`/usr/lib` 及其子目录），系统依赖应安装在运行镜像中。脚本会先执行不带项目挂载和参数的镜像 Python 检查，再执行带项目配置的检查；日志通过 `STEP=image-python`、`IMAGE_PYTHON_READY` 及后续 `STEP=platform` 区分镜像与挂载故障。发布失败时旧容器仍使用原版本挂载及虚拟环境恢复。脚本的标准输出与错误输出通过 `tee` 全量同步到实时发布输出和 `deploy.log`，并明确输出 `DEPLOY_LOG` 文件路径；发布过程、失败诊断及回滚信息都会显示在发布日志中。新容器启动失败时，脚本会在清理和回滚前将最近 120 行应用日志直接写入发布输出，同时给出 `failed-container.log` 路径；这部分内容也随发布输出保留在部署历史中。

平台创建的 Docker 镜像容器和内置 Python 启动脚本创建的业务容器默认使用 GMT+8（UTC+08:00），平台默认值为 POSIX 格式的 `TZ=UTC-8`。显式指定 `TZ` 时以用户配置为准。Docker 镜像启动沿用 Docker 的环境变量优先级，命令中的 `--env TZ=...` 优先于项目参数和 `--env-file`。Python 启动的项目参数优先于脚本的 `--env TZ=...`。Python 发布的 `STEP=platform` 会输出实际偏移 `OFFSET`，默认显示 `+0800`。已有容器在按新配置重建后应用时区。

### 环境准备与平台版本

中心角色由服务启动配置决定。`app.center.role`（`SHIPYARD_CENTER_ROLE`）默认是 `RELEASE_EXECUTION`，即发布执行中心。锁定时，项目和服务设置仅允许修改已有参数值，创建版本包、为版本包打包依赖和向服务 SQL 仓库上传脚本需要解锁。已生成的版本包可直接下载，已有 SQL 脚本可查看和执行。设为 `FULL_CAPABILITY` 可启用全能力中心。

在发布执行中心的「环境准备」点击「解锁维护能力」或「锁定维护能力」，输入 `app.center.unlock-key`（`SHIPYARD_CENTER_UNLOCK_KEY`）配置的密钥，默认为 `admin`。维护状态对本中心所有会话生效，服务重启后从 SQLite 数据库同目录的 `<数据库文件名>.center-state` 恢复。首次使用时默认锁定。

「设置 → 环境准备」的第一张卡片展示当前进程的版本、构建时间、启动时间和上次成功处理更新包的时间。Maven 生成的构建信息随平台 JAR 一同交付，版本来自 `pom.xml` 的 `project.version`。旧 JAR 如果缺少构建元数据，界面会显示对应字段未记录。

右上角「导出环境」可勾选 Docker 宿主机安装脚本、Java 基础镜像、Python 基础镜像、已保存的发布目录和平台 JAR。镜像由卡片中的选择决定。Java 默认检查 `eclipse-temurin:8-jre`，也可选择 Java 17、21 或自定义镜像。Python 镜像应与项目的 `PYTHON_IMAGE` 一致。

从右上角选择标准环境 ZIP，或直接在工作台粘贴它。平台校验组件清单和 SHA-256 后显示预览，允许在确认时调整目标工作目录。Docker 安装脚本可在预览时下载到宿主机执行。确认后依次导入 Java 镜像、Python 镜像、工作目录，最后将平台 JAR 交给原自更新队列。组件发生错误时停止后续步骤，已经完成的组件保留。环境 ZIP 上限为 4 GB，超过上限可分包。平台 JAR 的交换限 `admin` 账号，单独粘贴与目标更新配置同名的 JAR 仍进入原自更新确认。

「环境准备 → Docker 与 Compose」单独显示平台进程架构和 Docker 服务端运行平台。容器启动、Python 离线依赖检测、收集和缓存迁移以 Docker 服务端的 `linux/arm64` 或 `linux/amd64` 为准。新导出的环境 ZIP 标记镜像平台，目标架构不一致时会在导入组件前提示。

Ubuntu 和 Debian 使用宿主机发行版、版本代号和原生包架构选择 Docker Engine、Compose 和 Buildx 的软件包。联网安装时可先运行 `bash shipyard-docker.sh plan` 查看将安装的版本。离线仓库须与目标的发行版、代号和架构一致。

### 统一制品仓库

在「制品 → 依赖仓库」搜索 `numpy==2.3.5` 可直接按包名和版本查询，跳过模糊目录。点击「本地」「外部查询」或入库来源标签可筛选，再点一次取消。外部查询标签表示本次查询的来源，文件详情中的入库来源记录实际取得文件的途径。

主索引由 `SHIPYARD_WHEELHOUSE_UPSTREAM` 指定。可在 `SHIPYARD_WHEELHOUSE_MIRRORS` 中按优先级追加用英文逗号分隔的 HTTPS Simple 地址，修改后重启平台生效。默认不追加公共镜像。开启联网后，包名和构建依赖名会发往配置的各索引，仅配置可信站点。列表按文件名和 SHA-256 归并，摘要冲突时分开显示。pip 同名上游文件优先使用排在前面的源，切换下载站点时仍校验文件名和摘要。

仅有源码时，管理员可点击版本，选择 X86_64 或 ARM64 并执行「构建 Wheel」。平台先使用目标镜像自带工具及本地 Wheel。联网搜索和仓库自动拉取均开启时，可暂存上游提供的构建依赖 Wheel。构建工具只在此次任务使用。源码在断网容器内执行，产物通过架构和元数据检查后关联源码摘要，仅供内部锁定依赖使用。当前解析静态声明的 Python 构建依赖，不自动安装系统库、动态构建依赖或应用运行依赖。缺少源码及 Wheel 时可重查各源或查找相近包名。

从「制品 → 依赖仓库」管理 Python 包。用同一搜索框筛选本地包名、版本或平台标签。仓库允许自动拉取时打开「联网搜索」，输入部分包名即可在原列表补充上游结果。上游 Simple 目录缓存 15 分钟，按包名匹配最多 100 项，每页按需查询版本。每个包一行，绿色圆点表示本地已有文件。点击版本号查看各架构、Python 标签和摘要，可选择具体文件入库。单文件操作不会递归下载依赖。

仓库首次访问时自动把旧索引转换到根目录的 `wheelhouse.sqlite`。依赖包、版本、文件和来源摘要分别对应 `wheel_package`、`wheel_release`、`wheel_file` 和 `wheel_source`。列表和 pip 按包查询使用 SQLite。保留 JSON 索引以支持迁移和写入中断重放。请在仓库空闲时整体备份。

管理员在「仓库设置 → 从文件重建依赖目录」可校验索引、摘要和包内元数据，补录 `packages/` 根目录的可信 Wheel 与源码包。缺失来源的变体不会自动转为可公开下载的 Wheel，异常文件保留原位并列出。请核对后从正式环境补齐。

勾选本地 Wheel 后可导出单批合计不超过 1 GiB 的 ZIP。目标仓库用「导入 Wheel ZIP」导入可信平台导出的文件，校验清单、文件名和 SHA-256，保留构建和缓存重建来源。普通多文件上传继续用于单独的 Wheel 和源码包。

「项目与服务」页面和发布弹窗支持 Ctrl+V 粘贴项目配置文本或 JSON 文件、代码包和版本 ZIP。版本 ZIP 通过根目录的 `manifest.json` 与 `project.json` 识别，选定操作后仍需手动确认提交。

「依赖仓库」沿用现有存储根目录。Python 包和索引分别保存在 `packages/` 和 `index/`，同名不同摘要的受管 Wheel 可在 `packages/.variants/<sha256>/` 并存。旧版 `cache/` 仅在整理校验期间只读挂载，全部通过后清理 uv 缓存。仅处理可识别的 uv 版本目录。独立的 `cache/pip/`、`cache/cache/` 和根目录标记不参与清理和统计。`install-cache/linux-<架构>/<镜像摘要>/` 由 uv 在断网安装期间复用，服务容器不挂载此目录。`images/` 按 SHA-256 保存单标签 Docker TAR 与 JSON 索引。迁移仓库目录会复制上述内容并保留源目录。备份时请在任务空闲时复制整个根目录和仓库设置文件。环境 ZIP 仍按勾选的组件导出，跨中心可在「镜像仓库 → 镜像归档」单独下载归档。

配置仓库后，平台启动时补录本机已有的默认 Python 镜像和独立的 -arm64 标签。通过平台导入的带标签镜像自动归档，其他已加载的镜像可在「镜像仓库」选择保存。删除本机标签会保留归档。打包或检测缺少标签时，平台按标签及目标架构选择最近保存的匹配制品，校验摘要再加载，不覆盖同名镜像。手动恢复指定版本前应确认本机标签没有指向其他内容。

在 X86 上打包 ARM64 时，使用 ARM64 专用入口导入与宿主模拟环境匹配的镜像。内置的 QEMU 随镜像层归档。平台在断网容器内实际启动 Python 后才收集依赖。使用「检查离线发布」选择相同目标架构，确认锁定的 Wheel 离线可用。联网导出失败时，已完成校验且有完整记录的 Wheel 会在任务清理前尝试入库，重试可复用。

可为任一架构构建同名的 Python 基础镜像。以下命令用于 ARM64 服务器，X86_64 将 `linux/arm64` 改为 `linux/amd64`。

```bash
docker buildx build --platform linux/arm64 --load \
  -f docker/Dockerfile.python-runtime \
  -t pywork/python-runtime:3.11.14-uv0.13.7-bookworm-20261110 docker
```

Python 依赖版本由项目 `uv.lock` 和运行镜像决定。需要分架构锁定不同版本时，可在 `pyproject.toml` 用 `platform_machine == 'aarch64'` 和 `platform_machine == 'x86_64'` 声明条件。带二进制依赖的离线包应在对应架构的目标镜像内分别收集和检测。只有 X86_64 Wheel 的固定版本需要准备同版本 ARM64 分发包，或在确认依赖支持后更新锁文件。

- 检查显示 Docker 可用性、镜像架构和大小；内置脚本使用的镜像需满足 Linux、PYWORK runtime v2、UV 0.13.7，并匹配目标服务器 CPU 架构。
- 导入支持 Docker save 格式的 `.tar`、`.tar.gz`、`.tgz`，最大 4GB。导入会加载归档中的全部镜像，同名标签可能更新；完成后校验指定镜像，未就绪时保留 Docker 输出供排查。
- 导入、导出在后台执行，同一时间最多一个镜像任务；页面刷新后可继续查看。导出归档通过浏览器直接下载，最多保留五个任务、24小时或至平台正常重启，暂存于平台资源目录的 `.import-staging`，请及时下载。
- 平台默认 multipart 文件上限为 4GB，请求上限为 4097MB，可分别通过 `SHIPYARD_MAX_FILE_SIZE`、`SHIPYARD_MAX_REQUEST_SIZE` 覆盖。自带 Nginx 的 API 请求上限同步为 4097MB；外部代理也需要允许相应大小的上传。

#### Wheelhouse 升级和离线恢复

首次启动或切换到带有旧缓存的仓库时，系统使用本机运行镜像在断网容器中自动整理。校验来源摘要和 RECORD 后重建 Wheel。报告保存在 `maintenance/wheelhouse-v2.json`，已有成功记录但仍有旧缓存时重新校验，核对全部归档与入库摘要后清空旧缓存。部分成功时保留旧缓存供人工重试。任务失败时请核对运行镜像和目录权限，可在「依赖仓库 → 整理依赖缓存」指定镜像重试。

实施人员应核对未恢复条目的包名、版本和平台标签，在正式环境按目标架构重新导出全依赖包（FULL），导入目标环境并重新发布。共享仓库只从发布包收录与原始锁定摘要一致的 Wheel。核对通过的同名原件自动解除提示，缺少可信来源的记录需人工核对。安装缓存按需生成，首次安装或切换镜像后会冷启动。

源码包只作为受管构建的输入。平台在目标镜像中优先匹配已有兼容 Wheel，缺失时尝试从已锁定的本地源码包断网构建，构建依赖也须本地可用。允许自动拉取后才能在线补齐。仅含源码的上游项目需要先通过平台受管构建，外部 pip 请求不会触发任意源码执行。

#### 作为 pip 安装源使用

先在「依赖仓库」配置可用目录，由 admin 点击「启用 pip 安装源」并保存仅显示一次的令牌，立即生效。重置或停用会撤销平台生成的旧令牌，服务端仅在仓库设置文件旁保存凭据摘要和开关状态。已配置 `SHIPYARD_WHEELHOUSE_TOKEN` 时沿用该令牌，通过环境变量更换。停用状态跨重启保留。控制台登录状态和管理员密码都不能替代令牌。对外使用 HTTPS，将整个 `/wheelhouse/` 路径代理到 Shipyard，并保留 Authorization 请求头。

客户端在受保护的 `~/.netrc`（Windows 可用 `%USERPROFILE%\_netrc`）配置以下内容，替换域名和令牌。Unix 下将文件权限设为 600。

```text
machine shipyard.example.com
login __token__
password REPLACE_WITH_TOKEN
```

```bash
python -m pip install --index-url https://shipyard.example.com/wheelhouse/simple/ --only-binary=:all: openpyxl
```

- 默认源 `/wheelhouse/simple/` 按规范化包名优先返回本地 Wheel。仓库关闭自动拉取时不请求上游。开启后，仅在本地没有该项目的 Wheel 时查询上游。根目录只列出本地项目。
- pip 请求项目索引时不携带版本限制或目标平台。如果已有同名包但缺少指定版本或架构，可将上述地址替换为 `/wheelhouse/resolve/simple/`。此入口在允许拉取时合并本地与上游候选，由 pip 选择兼容版本，同文件名按 SHA-256 区分。含内部包的环境建议使用默认入口并锁定版本和摘要。
- 默认上游为 `https://pypi.org/simple/`，可用 `SHIPYARD_WHEELHOUSE_UPSTREAM` 指定 HTTPS Simple HTML 镜像源。只接受带 SHA-256 的非撤回 Wheel，上游文件须与索引同源，官方 PyPI 另允许 files.pythonhosted.org。上游重定向和源码构建均不支持。首次下载大包可调高 pip 的 `--timeout`。
- pip 选中的文件由平台校验并入库后再下载，链接中的摘要为实际 Wheel 的 SHA-256。缓存重建件和源码构建件只供受管锁定依赖使用，不会以原始 Wheel 的身份出现在 pip 索引中。
- 只使用该源时，清除客户端额外配置的 `extra-index-url`、`find-links`，并避免在依赖中指定外部直链。客户端网络限制由使用方控制。

### Python 平台配置模式

项目参数选择「Python 容器」及 `shipyard-python-start.sh` 后，本地工作台只保留打包命令、制品路径和云端项目绑定，启动脚本参数模板留空。平台自动传入项目编码、资源包路径及工作根目录；不再在客户端重复维护环境差异。

| 参数 | 含义 | 默认行为 |
| --- | --- | --- |
| `PYTHON_IMAGE` | 服务器已加载的运行镜像 | 预装 PYWORK Python 3.11 运行镜像 |
| `SERVER_PORT` / `CONTAINER_PORT` | 主机与容器端口 | 均为 18120 |
| `BIND_ADDRESS` | 主机监听地址 | 127.0.0.1；需要远程访问时按网络策略配置 |
| `APP_COMMAND_JSON` | 容器启动命令字符串数组 | `["python","main.py"]` |
| `PYTHON_HEALTH_PATH` | 容器发布期间等待的 HTTP 就绪路径 | `/health` |
| `PYTHON_MOUNTS_JSON` | 资源挂载字符串数组，例如 `["/host/resource:/container/resource:ro"]` | `[]`；缺失的挂载源自动创建为目录，路径、归属及挂载冲突仍由脚本校验 |
| `PYTHON_ONLINE` | 服务更新是否允许联网补齐共享仓库缺失的依赖 | 服务值填写 `true` 或 `false` 时优先，留空继承依赖仓库设置。运行镜像须预先加载 |
| `PYWORK_CONTAINER_NAME` | 稳定容器名称 | 空则使用 `shipyard-<项目编码>`；迁移既有容器时保留其原名称并验证管理标签 |

Nacos 和其他业务环境变量继续在平台参数中维护，密码标记敏感，不写入本地打包命令、制品或 shell 参数。部署控制项不传入业务容器。仍兼容旧的显式 CLI 参数模式，但标准发布不要同时保留客户端部署参数，以免绕过平台默认启动参数。

## 服务运行管理

- 服务卡片提供「启动 / 停止」「工作空间」「日志」快捷按钮，右上角显示业务监看状态。健康检测、日志文件和高级运行关联位于「服务设置 → 运行与检测」。平台自身更新配置不开放运行管理。
- 工作空间入口自动打开文件管理。使用内置 Java 或 Python 脚本的服务定位到 `<工作根目录>/run/<服务编码>`。自定义服务使用命令工作目录，未填时使用部署目录。
- 可配置服务器绝对日志文件路径，优先显示该文件日志。未绑定文件的容器服务读取经过身份校验的当前容器日志。日志配置使用服务参数表的 `PROJECT_LOG_PATH` 行，仅供日志查看。
- 文件管理点击 `.log`（含大日志）进入只读实时预览，默认显示末尾 100 行，每 2 秒刷新；支持暂停/继续与滚回最新，关闭窗口停止请求，后台页面暂停轮询。文件每次最多读取末尾 128 KiB，自动跟随追加、清空和同名轮转；不全量加载日志。
- 使用统一账号会话；写操作携带 `X-CSRF-Token`，无需另设或填写运行管理令牌。旧令牌不能替代已启用的统一登录。
- 成功部署的脚本可单独输出 `SHIPYARD_PID=12345`、`SHIPYARD_CONTAINER_ID=<ID>` 或 `SHIPYARD_CONTAINER_NAME=my-app`。Docker 的完整 64 位 ID 输出也支持；普通日志数字不作为 PID。
- **未识别到唯一标识、实例校验失败或出现多个标识时，启动/停止均禁用，不沿用旧绑定；不影响部署结果。** 验证新绑定或再次部署成功识别后恢复。也可手动绑定已验证的 PID/容器名称。
- 运行绑定及失败关闭状态保存在 SQLite 的 `console_runtime_binding`，与发布配置一起备份；旧 `QUICK_DEPLOY_RUNTIME_STORE` 仅用于一次性导入。
- 容器保存稳定名称，每次读取解析实际完整 ID。已保存的旧 ID 在原实例仍可读取时自动转换；重新创建的同名容器只有具备 `io.pywork.managed=1` 且 `io.pywork.project` 与项目编码一致时才自动更新身份，否则禁止启停。每次操作仍使用实际完整 ID 并二次核验创建身份，不按名称批量停止。Docker CLI/daemon 需在平台进程内可用且有权限；容器内 PID 不等于宿主机 PID。
- 进程重新启动必须另配独立启动命令，不会重放部署命令；启动脚本应输出新 PID，并重定向后台标准输入输出。启动结果不明确会禁用启停，避免重复启动。
- 健康读取优先使用可选的本机 loopback HTTP 地址，否则使用 Docker HEALTHCHECK；单纯进程存活不代表业务正常。在“运行与检测”中单独保存检测配置（`PUT /api/v2/configs/{id}/runtime/health`），无需 PID 或容器 ID，不触发启停；允许先配置后发布，重新发布或解除运行关联时保留探针。容器名称/进程 PID 的手动关联收纳在高级设置中；当前容器 ID 只读展示。不跟随 HTTP 跳转。

## Vue 3 服务器工作台

- `/` 默认打开 Vue 3 控制台，原服务端工作台保留为 `/legacy`。桌面端 Tauri 前端保持独立，本轮不迁移。
- 概览保留负载、CPU、物理内存、Swap、挂载空间、网络累计/速率、磁盘 IO、运行时间与网卡信息；CPU/内存、网络和磁盘 IO 可切换趋势。
- 监控每次采集结束后延迟 3 秒再采集，保存最近 180 个内存样本（实际时间跨度含采样耗时，重启清空），不做持久化。页面离开或隐藏时停止无效刷新；接口读取缓存，不同步触发主机采集。页脚显示真实采样耗时。
- 项目页提供「项目」「服务」「部署资源」三个视图。项目可以批量创建服务，也可以关联已有服务。每个服务最多属于一个项目，仍可独立上传制品和发布；解除归属会保留服务及其历史。系统菜单包含「文件管理」「磁盘管理」「防火墙」「进程管理」。
- 磁盘管理提供设备型号、容量、分区、文件系统、挂载选项、可用空间、Inode、IO 速率/IOPS 和浏览文件入口。仅查看，不提供分区、格式化、挂载/卸载。
- 登录后，`GET /api/v2/system/overview` 和 `/metrics` 返回监控快照/历史；`/disks`、`/processes`、`/firewall` 使用同一会话。
- 浏览器使用 HttpOnly 会话 Cookie；CSRF 标识只保留在页面内存，刷新后从会话接口恢复。不在 localStorage 存储账号密码或模块令牌。
- Linux 上的 UFW 或 firewalld 处于活动状态且 Shipyard 具备相应系统权限时，默认允许管理防火墙规则。设置 `QUICK_DEPLOY_FIREWALL_WRITE_ENABLED=false` 可切换为只读。Windows 仅查看。不得拒绝 SSH 22 或面板端口，不启停全局防火墙，仅删除平台标记规则。firewalld 规则仅运行期生效；UFW 持久化。
- 进程页最多显示 500 项，可发送正常终止信号；再次核对 PID 创建身份，并保护平台自身、祖先及系统初始进程。CPU 是按逻辑核心归一化的进程生命周期平均值。
- 所有 `/api/` 接口和旧工作台均经过统一认证，启用账号同权。生产应配置 HTTPS 和可信网络边界。

### 单 JAR 构建与部署

控制台和 Java 服务统一部署。Vue 源码放在 `src/main/frontend/`，生产构建直接输出到 Java 的 `src/main/resources/static/console/`，Maven 将页面、JS、CSS 和字体一起打入 `target/shipyard-server.jar`，由 Spring Boot 同端口提供页面和 API。

构建机需要 Java 8、Maven 和 Node.js **22.12+**。在项目根目录执行：

```bash
mvn clean package
```

Maven 自动执行 `npm ci`、Vue 类型检查和生产构建，然后复制 Java resources 并生成可执行 JAR。生成的前端文件不纳入 Git，每次正常构建重新生成；`-DskipFrontend` 仅用于已有前端产物的后端开发，不适用于干净环境交付。

部署时只需更新 `target/shipyard-server.jar`，继续使用现有外部数据库、上传目录及环境配置，然后启动：

```bash
java -jar shipyard-server.jar
```

运行服务器只需要 Java 运行环境，无需安装 Node.js/npm，也无需运行 Vite 或另外发布一份前端目录。默认通过 `http://<服务器>:8210/` 或 `/console/` 打开控制台，API 使用同一地址的 `/api/`。反向代理如需使用，应同时转发 `/console/` 与 `/api/`；项目自带 Linux 测试镜像已配置这些路径。

### 本地前端开发

下列 Vite 命令仅用于本地开发和测试；生产部署使用上面的单 JAR 流程。

```bash
cd src/main/frontend
npm ci
npm run dev
npm test
npm run build
# 后端默认 http://127.0.0.1:8210，可用 SHIPYARD_API_TARGET 修改开发代理
# 已启动隔离测试服务且完成首次改密：设置 CONSOLE_URL、E2E_API_URL、E2E_USERNAME、E2E_PASSWORD 后运行 npm run test:e2e
# E2E 仅用于隔离环境，会创建/删除项目和账号，并验证文件写入及脚本安装
```

## 数据库管理与 SQL 执行器

新版控制台使用独立「数据库」菜单，分为「连接管理」和「SQL 执行器」两个页面。支持 MySQL、PostgreSQL 和 Oracle（Service Name / SID），通过服务器端 JDBC 直连，不需要另装数据库命令行客户端。连接、测试、查询和脚本执行使用统一登录及 CSRF 保护；即使关闭统一登录，也不会匿名开放此功能。

- 执行器支持最多 10 个 SQL 工作 Tab，每个 Tab 独立保存数据源、Schema、SQL、服务器脚本及执行结果。头部使用紧凑的「类型图标 + 数据源」和「数据库图标 + Schema」选择器，支持搜索、键盘选择和刷新 Schema；切换数据源后重新加载 Schema。SQL 和结果不写入浏览器持久存储。
- Schema 从真实连接读取，并在每次执行前校验、设置本次会话上下文：MySQL 使用 database/catalog，PostgreSQL 使用 schema/search_path，Oracle 使用 CURRENT_SCHEMA；切换上下文不会授予额外权限。
- SQL 编辑器集成 CodeMirror 6，支持语法高亮、基础 SQL 补全、撤销和 `Ctrl / ⌘ + Enter` 执行；选择文本时仅执行选中内容。
- 「服务器 SQL 脚本」可浏览当前服务器目录或输入完整 `.sql` 文件路径，先预览，再确认目标连接并执行；执行前重新计算摘要，文件已变化时拒绝执行。也可将本地 SQL 文件载入编辑器。
- 后台异步逐条执行，遇错即停，返回各语句的结果表格、影响行数、耗时、SQLState 及错误码，支持 CSV 导出与尽力取消。离开页面不取消任务，刷新可恢复当前浏览器会话中仍保留的各 Tab 任务，服务器结果保留期内有效；未执行 SQL 和文件预览刷新后不保留。
- 普通 DML 可选择整批事务，成功提交、失败尝试回滚；DDL、过程及显式事务控制不允许混入该模式。自动提交及 MySQL / Oracle 的 DDL 隐式提交不能靠取消撤销；提交断网会标记结果未知，需人工核查。
- UTF-8 脚本最大 2 MiB、每批最多 500 条；单条查询最多返回 5000 行，整批结果文本限 2 Mi 字符，单字段最多 4096 字符；超出会明确标识截断。单次只运行一批 SQL，执行超时可设 1–300 秒。结果仅保存在进程内，最多 10 批 / 30 分钟，平台重启后不保留。
- 支持 MySQL `DELIMITER`、PostgreSQL dollar-quoted 过程体、Oracle PL/SQL `/` 分隔块。不是 mysql/psql/SQL*Plus 命令行解释器：拒绝客户端指令、`COPY FROM STDIN` 和 MySQL `/*! ... */` 可执行条件注释，后者需先转换为普通 SQL。
- 连接从平台服务器发起，使用目标数据库账号实际权限；请只让可信运维人员登录，并使用最小权限账号和防火墙控制目标地址。TLS 可选禁用、优先、强制或完整校验，Oracle TCPS 使用 JVM 信任库。
- 连接密码 AES-GCM 加密，不回传浏览器。连接与密钥分别保存在 `console_database_connection`、`console_credential_key`；密钥与密文同库，**不等于数据库加密或密钥隔离**。数据库及备份必须限制为服务器运行账号可读。旧 `SHIPYARD_DATABASE_CONNECTIONS_STORE` 及 `.key.json` 只用于一次性导入。

本实现参考 DBX 的 SQL 编辑与结果区域交互，复用其 MySQL / PostgreSQL / Oracle SVG 类型图标（上游版本、Apache-2.0 许可和 NOTICE 保存在 `src/main/frontend/public/icons/database/`），不搬入其 Rust/Tauri 后端或完整客户端；仅集成轻量 CodeMirror 组件与官方 JDBC 驱动。平台配置使用 Shipyard 自身的 SQLite 关系表；不会自动升级任何外部业务数据库。

## 已知行为与限制

- 上传历史清理发生在文件上传后，每个部署配置保留最近 `5` 个有效制品，较早制品文件会被清理，数据库记录标记为已删除。
- 首页只展示最近 `10` 条部署记录，但 `GET /api/deployments` 会返回全部部署历史。
- 前端部署要求 ZIP 格式；配置的服务器保护文件在现网不存在时会阻止发布。
- 新版概览使用 OSHI 采集操作系统 CPU、物理内存、网络和磁盘指标，不以 JVM 堆代替服务器内存。首次速率或系统未提供的数据为不可用；容器部署只代表容器可见范围，不等同完整宿主机。旧版兼容页面保持原状态接口。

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


### 服务 SQL 仓库与版本制品

- 服务卡片提供 **SQL 仓库**。通过「关联 Schema」为当前服务批量关联数据库目标。仓库顶部可按名称搜索关联、翻页，并查看各目标的成功脚本数。勾选脚本后点击目标 Schema，可确认并按文件名顺序执行。平台默认跳过已成功的脚本，遇到失败时停止后续执行。执行结果按服务、脚本摘要、数据库目标保存。平台重启时将未完成任务标记为「中断，待核查」。
- SQL 正文保存在 `${SHIPYARD_RESOURCE_ROOT}/db/lib/<服务编码>/<脚本名>`。数据库记录文件名、摘要、大小及关联。同名同内容可重复导入，同名不同内容需改名后导入。服务已有 SQL 仓库或版本记录时，需保留用于定位资源目录的服务编码。执行 SQL 需要单独确认。
- 服务卡片提供 **版本发版**。选择服务资源包并填写版本号后，平台将资源包、脱敏 `project.json`、SQL 仓库脚本和带 SHA-256 的 `manifest.json` 打成 ZIP。Schema 关联与执行台账由各平台分别保存。版本制品独立于普通上传资源历史，可在版本列表中下载。
- 资源包与版本 ZIP 保存在 `${SHIPYARD_RESOURCE_ROOT}/artifact/<服务编码>/`。历史资源仍按原路径读取。
- 每个中心默认并行执行 3 个版本包下载任务，其余任务排队。可通过启动环境变量 `SHIPYARD_DEPENDENCY_EXPORT_CONCURRENCY` 调整并发数。
- 「发布」弹窗提供三种操作。JSON 创建服务，已有相同编码时拒绝导入。TAR 更新所选服务的代码包。ZIP 按服务编码登记版本，用户可在核对配置和 SQL 后选择仅登记、执行所选 SQL 或运行版本。
- 重复登记 ZIP 按服务 `code` 匹配。已有同名参数保留本地值及默认值，新参数从包中导入，源中删除的参数随配置更新删除。资源包追加，脚本增量加载。同一服务版本号对应不同 ZIP 时拒绝登记，重复登记同一 ZIP 时保留一条版本记录。
- 密码类参数值和默认值不会导出，首次导入后需要在目标环境补充。SQL 中若自行包含敏感字面量，会随脚本原文打包，请在发布前检查。
- `SHIPYARD_RESOURCE_ROOT` 默认 `${user.dir}`。生产环境应设为稳定绝对目录，并持久化其中的 `db/lib/` 与 `artifact/`；仅挂载平台 SQLite 文件不足以保留脚本和制品。Docker 默认 `/app` 时，除既有 `/app/db` 外还需持久化 `/app/artifact`。
- SQL 单文件上限 2 MiB，每批最多 100 个。ZIP 上传上限 500 MiB，解压总量上限 1 GiB，最多 1000 个条目。服务配置 JSON 上限 2 MiB。SQL 可能自动提交，执行前请备份并核对目标。
