# 前端部署平台改造方案

## 1. 改造原则

本次只增强 `FRONTEND` 部署路径，现有 `BACKEND` 部署的“复制部署包 -> 执行启动命令”流程保持不变。

确定的产品决策：

1. 上传支持显式传入并校验 `configId`。
2. 本期不增加 Token、用户权限或鉴权逻辑。
3. ZIP 中保留 `config.js` 等环境文件，平台解压时负责过滤，并沿用服务器已有文件。
4. 增加异步任务状态查询，支持 SSE 断线后的状态恢复。
5. 前端部署采用预发布目录、校验、目录切换和失败回滚机制。

## 2. 范围边界

### 2.1 本期改造

- 前端配置增加服务器保护文件列表。
- 上传接口增加可选 `configId`，保持原调用兼容。
- 前端部署校验上传文件所属配置。
- 前端 ZIP 在临时目录安全展开，过滤保护文件。
- 把现网保护文件复制到新版本。
- 新版本校验通过后切换目录，失败时恢复旧版本。
- 同一前端发布目录串行部署。
- 持久化异步任务状态并提供查询接口。
- 修正发布历史长事务与失败记录可能回滚的问题。

### 2.2 明确不改

- 后端包复制方式。
- 后端命令执行器与命令占位符。
- 后端部署配置校验规则。
- 现有页面不传 `configId` 时的文件名正则匹配流程。
- 用户、角色、Token 和权限体系。

## 3. 目标代码结构

当前 `DeployHistoryServiceImpl` 同时承担参数校验、前后端文件操作、命令执行和历史写入。建议只抽出新的前端部署执行器，不重写稳定的后端逻辑。

```text
DeploymentTaskService
        |
DeploymentOrchestrator
        |-- BACKEND --> existing backend deployment path
        |
        +-- FRONTEND --> FrontendDeploymentService
                           |-- FrontendArchiveValidator
                           |-- FrontendReleaseManager
                           +-- protected-file merge / switch / rollback

DeploymentTaskRepository  <-- persistent task state
DeployHistoryService      <-- short database transactions only
```

建议新增：

```text
service/frontend/
├── FrontendDeploymentService.java
├── FrontendArchiveValidator.java
├── FrontendReleaseManager.java
├── FrontendDeployResult.java
└── FrontendDeployLockManager.java
```

`DeployHistoryServiceImpl` 的分流保持清晰：

```java
if (deployType == DeployConfig.DeployType.FRONTEND) {
    frontendDeploymentService.deploy(context, progressListener, outputListener);
    return;
}

deployBackendPackage(...); // 保持现有实现
```

除进入前端服务所需的调用外，不对 `deployBackendPackage`、后端命令执行或复制逻辑做顺手重构。

## 4. 数据模型改造

### 4.1 前端保护文件

在 `deploy_config` 增加字段：

```sql
ALTER TABLE deploy_config
ADD COLUMN frontend_preserve_paths TEXT NOT NULL DEFAULT '["config.js"]';
```

字段存储 JSON 数组，例如：

```json
["config.js", "static/config.js"]
```

约束：

- 仅 `deploy_type=FRONTEND` 时读取和校验。
- 使用 JSON 解析器读写，不使用逗号拆分。
- 路径相对 ZIP 根目录和 `deployPath`。
- 只接受普通相对路径，不接受绝对路径、盘符、空路径、`.`、`..`。
- 保存时把 `\\` 转为 `/` 并去除开头 `/`。
- 比较时采用大小写不敏感的规范化键，避免 Windows 下通过大小写变体覆盖保护文件。
- 首版使用精确路径，不开放 glob，避免规则过宽导致关键资源未发布。

为了兼容历史数据，新增字段默认保护根目录 `config.js`。配置页面只在前端部署类型下展示“服务器保护文件”，后端配置不展示也不使用该字段。

### 4.2 持久化异步任务

新增 `deployment_task`：

```sql
CREATE TABLE IF NOT EXISTS deployment_task (
    task_id TEXT PRIMARY KEY,
    file_id INTEGER NOT NULL,
    config_id INTEGER NOT NULL,
    file_name TEXT NOT NULL,
    state TEXT NOT NULL,
    progress INTEGER NOT NULL DEFAULT 0,
    message TEXT,
    error TEXT,
    deployment_id INTEGER,
    create_time TIMESTAMP NOT NULL,
    update_time TIMESTAMP NOT NULL,
    finish_time TIMESTAMP
);
```

状态限定为：

```text
PENDING -> RUNNING -> SUCCESS
                   -> FAILED
                   -> INTERRUPTED
```

平台启动时将遗留的 `PENDING/RUNNING` 更新为 `INTERRUPTED`，消息写为“平台重启导致任务中断，未确认发布完成”。不能在重启后把未知结果误报为成功。

任务记录建议保留 7 天，再由定时清理任务删除；内存中的 SSE emitter 和日志缓存仍可短期清理，但不再决定任务是否可查询。

### 4.3 数据迁移方式

当前项目依靠 `schema.sql` 加 `DatabaseMigrationRunner` 处理既有 SQLite 数据库。本期沿用该机制，降低引入 Flyway 对现网启动流程的影响：

1. `schema.sql` 更新全新安装的完整表结构。
2. `DatabaseMigrationRunner` 通过 `PRAGMA table_info` 幂等增加 `frontend_preserve_paths`。
3. 幂等创建 `deployment_task` 表及必要索引。
4. 启动迁移前备份 `db/deploy.db`，迁移失败则阻止应用继续启动。
5. 为旧的前端配置回填 `["config.js"]`，后端配置字段保留默认值但永不读取。

后续数据库结构继续扩展时再单独迁移到 Flyway，不与这次发布链路改造捆绑。

## 5. API 改造

### 5.1 上传接口

保持路径不变，新增可选参数：

```http
POST /api/files?configId=12
Content-Type: multipart/form-data

file=<frontend.zip>
```

兼容规则：

| 调用方式 | 行为 |
| --- | --- |
| 未传 `configId` | 完全沿用现有文件名正则匹配逻辑 |
| 传入 `configId` | 按 ID 获取配置，校验文件名匹配该配置后保存 |
| 前端配置 | 额外要求文件扩展名为 `.zip`，并校验 ZIP 可读取 |
| 后端配置 | 不增加新的文件类型或内容校验 |

明确校验顺序：

1. `configId` 存在。
2. 配置存在。
3. 文件名完整匹配该配置的 `filePattern`。
4. 若为前端配置，验证 `.zip` 及 ZIP 基本结构。
5. 保存文件并写入 `uploaded_file.config_id`。

服务层增加重载，保留现有调用：

```java
UploadedFile saveFile(MultipartFile file);
UploadedFile saveFile(MultipartFile file, Long configId);
```

### 5.2 部署配置接口

现有配置接口增加字段：

```json
{
  "id": 12,
  "deployType": "FRONTEND",
  "frontendPreservePaths": ["config.js", "static/config.js"]
}
```

后端实体数据库字段可以保存 JSON 字符串，对外 DTO 使用字符串数组，避免把数据库序列化形式泄漏给客户端。

### 5.3 异步任务查询

新增：

```http
GET /api/deploy/tasks/{taskId}
```

响应继续使用现有 `DeploymentTaskStatus`：

```json
{
  "taskId": "...",
  "fileId": 31,
  "configId": 12,
  "fileName": "admin-web.zip",
  "state": "RUNNING",
  "progress": 65,
  "message": "正在校验前端预发布目录",
  "completed": false,
  "deploymentId": null,
  "error": null
}
```

SSE 接口保持不变。客户端优先订阅 SSE；断线、超时或重新打开 VS Code 后，使用查询接口获取最终状态。

### 5.4 部署前的 `configId` 校验

只在前端分支新增强校验：

```text
config.deployType == FRONTEND
uploadedFile.configId == request.configId
uploadedFile.name matches config.filePattern
uploadedFile is readable ZIP
```

任一条件不满足则在文件系统变更前失败。后端分支保持当前行为，避免改变既有后端发布结果。

## 6. 前端 ZIP 安全展开

### 6.1 两遍处理

不再直接用 `ZipInputStream` 一边读取一边写正式目录。使用 `ZipFile` 对 ZIP 做两遍处理：

第一遍只校验和建立条目清单：

- ZIP 非空。
- 入口数、单文件大小、总展开大小和压缩比在限制内。
- 没有绝对路径、盘符、`..` 越界、NUL 字符。
- 规范化后的条目路径不重复。
- 文件与目录路径不冲突。
- 保护文件允许出现在 ZIP 中，但标记为 `SKIPPED_PROTECTED`。

第二遍只向预发布目录展开已通过校验的普通条目：

- 每个目标路径再次执行 `normalize + startsWith(stagingRoot)` 校验。
- 遇到保护文件不写入，只记录日志。
- 不跟随预发布目录中的符号链接。
- 任何异常只删除预发布目录，不接触现网目录。

建议限制先配置为：最多 20,000 个条目、最大 2 GB 展开总量、单文件最大 500 MB、最大压缩比 100；最终值放到 `application.yml`，便于按部署规模调整。

### 6.2 保护文件处理

假设配置为：

```json
["config.js", "static/config.js"]
```

处理顺序：

1. 检查现网目录中每个保护文件是否存在、是否为普通文件且可读。
2. ZIP 中遇到同路径条目时跳过，不写入预发布目录。
3. ZIP 其他内容展开完成后，从现网目录复制保护文件到预发布目录相同位置。
4. 对复制结果计算 SHA-256，与现网源文件比较，确保内容未变化。
5. 日志记录保护文件路径和摘要，不记录文件内容。

正式目录根部 `config.js` 不存在时识别为首次部署。首次部署不跳过保护路径，而是要求 ZIP 包含全部保护文件并用其初始化正式目录；后续部署继续从现网复制保护文件。如果已有 `config.js`，但其他保护文件缺失或不可读，仍终止部署，避免意外覆盖已有环境配置。

## 7. 预发布、切换与回滚

### 7.1 目录约定

以 `/srv/www/admin` 为 `deployPath`：

```text
/srv/www/
├── admin/                              # 当前线上目录
├── .admin.DEP123.staging/              # 本次预发布目录
└── .admin.DEP123.backup/               # 切换后的上一版本
```

预发布和备份必须与目标目录位于同一父目录，确保目录移动发生在同一文件系统。禁止把文件系统根目录、盘符根目录或父目录不可写的路径配置为前端 `deployPath`。

### 7.2 发布步骤

```text
参数/ZIP校验
    -> 获取 deployPath 锁
    -> 检查保护文件
    -> 创建 staging
    -> 解压普通文件，跳过 ZIP 内保护文件
    -> 从 current 复制保护文件到 staging
    -> 校验 staging
    -> current 移动为 backup
    -> staging 移动为 current
    -> 执行前端后置命令
    -> 成功：保留 backup，记录 SUCCESS
    -> 失败：恢复 backup，记录 FAILED
```

目录移动前必须关闭所有 ZIP 和文件流，尤其避免 Windows 文件锁导致切换失败。

### 7.3 回滚规则

- `staging -> current` 失败：立即把 `backup -> current`。
- 后置命令失败：将失败版本移出，再把 `backup -> current`，发布记为失败。
- 恢复旧目录失败：任务状态使用 `FAILED`，错误信息明确标记“自动回滚失败，需要人工处理”，并保留 staging/backup 现场。
- 切换成功后默认保留最近 2 个备份，清理动作在发布主流程完成后执行，清理失败只告警，不改变成功状态。
- 发布启动时先清理同一配置遗留且明确已过期的 staging；不能删除无法确认归属的目录。

目录改名方案可以显著缩短切换窗口，但不是跨平台意义上的单指令原子替换。若生产服务器为 Linux，下一阶段推荐将 Nginx 根目录指向稳定的 `current` 符号链接，并通过原子替换链接实现真正的版本切换；该迁移需要单独安排，不能在本期自动改变现有 Nginx 配置。

## 8. 并发与事务

### 8.1 部署锁

锁的键使用规范化后的 `deployPath`，而不是仅用 `configId`，防止两条配置指向同一目录时并发覆盖。

首版平台为单实例 SQLite，可使用进程内 `ConcurrentHashMap<Path, ReentrantLock>`：

- 获取失败立即返回“该目录已有部署任务”。
- `finally` 中释放锁。
- 文件系统操作、后置命令、回滚全部位于锁范围内。

如果未来部署平台改成多实例，必须改为数据库锁或分布式锁。

### 8.2 数据库短事务

不能让文件解压和命令执行处于一个长数据库事务中。建议拆为：

1. 短事务创建 `deployment_task(PENDING)`。
2. 短事务更新任务为 `RUNNING`。
3. 无数据库事务执行文件系统发布。
4. 短事务写入/更新 `deploy_history` 和任务最终状态。
5. 短事务更新上传文件状态。

当前 `createDeployment` 在带回滚的事务中捕获异常、插入失败历史后再次抛出异常，失败记录存在随事务回滚的风险。本次应通过上述拆分修复，并补充失败历史持久化测试。

## 9. 进度与日志

建议前端任务进度：

| 进度 | 状态 |
| --- | --- |
| 5% | 任务已创建 |
| 10% | 校验配置和上传文件 |
| 20% | 等待/获得目录锁 |
| 30% | 校验 ZIP 条目 |
| 45% | 展开到预发布目录 |
| 60% | 合并并校验保护文件 |
| 70% | 校验预发布目录 |
| 80% | 切换正式目录 |
| 90% | 执行后置命令 |
| 100% | 成功或失败回滚完成 |

日志至少包含：任务 ID、配置 ID、部署 ID、源 ZIP、目标目录、被过滤的保护路径、切换结果、后置命令退出码和回滚结果。不得输出 `config.js` 内容。

## 10. 异常处理矩阵

| 异常阶段 | 现网目录是否变化 | 处理 |
| --- | --- | --- |
| configId/文件校验失败 | 否 | 任务失败，直接返回 |
| ZIP 清单校验失败 | 否 | 删除 staging |
| 解压失败 | 否 | 删除 staging |
| 首次部署且 ZIP 包含全部保护文件 | 否 | 使用 ZIP 初始化保护文件 |
| 已有 config.js 但其他保护文件不存在 | 否 | 终止部署 |
| staging 校验失败 | 否 | 删除 staging |
| current 改名失败 | 可能否 | 保留现场，终止 |
| staging 切换失败 | 可能 | 恢复 backup |
| 后置命令失败 | 是 | 自动回滚 backup |
| 自动回滚失败 | 是且状态不确定 | 保留现场并提示人工处理 |
| 历史写入失败 | 文件可能已切换 | 重试写入，任务标记需人工核验，不能误报普通成功 |

## 11. 测试与回归保护

### 11.1 后端部署回归基线

改造前先为以下稳定行为补测试，改造后逐项保持：

- 后端文件复制到 `deployPath/原文件名`。
- 同名后端文件覆盖。
- 后端命令与现有执行器选择保持一致。
- 后端命令占位符解析保持一致。
- 后端部署成功/失败状态与日志保持一致。
- 未传上传 `configId` 时仍按文件名正则匹配。

这组测试是前端改造不得越过的回归边界。

### 11.2 前端核心测试

- 显式 `configId` 正确、缺失、不存在、文件名不匹配。
- 上传文件所属配置与部署配置不一致时，在文件操作前失败。
- ZIP 中包含 `config.js`，发布后线上内容与发布前完全一致。
- 多个保护文件、嵌套路径和大小写变体。
- 正式目录无 `config.js` 时采用 ZIP 内保护文件完成首次部署。
- 首次部署 ZIP 缺少任一保护文件时部署失败。
- Zip Slip、重复条目、空 ZIP、超限条目和 ZIP bomb 防护。
- 新 ZIP 不含旧资源时，切换后旧资源不再残留。
- 解压、切换、后置命令各阶段故障注入与回滚。
- 同一 `deployPath` 并发发布只能有一个进入执行。
- SSE 断开后可通过任务查询获取状态。
- 平台重启后遗留任务变为 `INTERRUPTED`。
- 失败部署历史不会因事务回滚而丢失。

### 11.3 环境验证

- 使用临时目录完成 Windows 文件切换测试。
- 使用临时目录完成 macOS/Linux 文件切换测试。
- 在与生产相同的文件系统、运行用户和 Nginx 读取方式下做预发布演练。
- 使用真实大小前端 ZIP 做耗时、磁盘空间和失败恢复测试。

## 12. 实施顺序

### 阶段 A：回归护栏

1. 补后端部署现有行为测试。
2. 补失败历史事务测试。
3. 固化当前 API 响应与 SSE 事件测试。

### 阶段 B：配置与上传

1. 数据库增加 `frontend_preserve_paths`。
2. 前端配置页面增加保护文件编辑。
3. 上传接口支持可选 `configId`。
4. 前端 ZIP 和配置归属校验。

### 阶段 C：前端发布执行器

1. 抽出 `FrontendDeploymentService`。
2. 完成 ZIP 两遍校验与 staging 解压。
3. 完成保护文件复制和摘要校验。
4. 完成目录锁、切换、备份和失败回滚。
5. 保持后端部署方法不变并跑完整回归。

### 阶段 D：任务可靠性

1. 增加 `deployment_task` 持久化。
2. 增加任务状态查询接口。
3. 拆分数据库短事务。
4. 增加启动中断收口与任务清理。

### 阶段 E：发布演练

1. 备份 SQLite 数据库和前端部署目录。
2. 在测试环境执行首次目录切换与自动回滚演练。
3. 验证 `config.js` 内容和摘要不变。
4. 验证 Nginx 持续读取与缓存行为。
5. 小范围上线平台后，再开始 VS Code 插件对接。

## 13. 验收标准

1. 后端部署回归测试全部通过，部署行为没有变化。
2. 前端上传可显式绑定配置，错误 `configId` 无法进入部署。
3. ZIP 必须可以包含 `config.js`，部署后服务器原文件内容不变。
4. 前端新版本在 staging 完整校验后才进入正式目录。
5. 切换或后置命令失败时自动恢复上一版本。
6. 同一发布目录不能并发部署。
7. SSE 断线后仍可查询任务最终状态。
8. 平台重启不会把中断任务误报成功。
9. 成功和失败历史均可靠落库。
10. staging、backup 和任务记录具有明确、可验证的清理策略。
