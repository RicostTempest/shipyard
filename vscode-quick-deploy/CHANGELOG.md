# Change Log

## 0.5.0

- 对接 Shipyard 新平台，统一插件名称和 Windsoft 发布身份。
- 通过能力协商选择 `/api/v2`，解析统一 `code/message/data` 响应。
- 配置、上传、异步部署与任务查询支持新平台，保留旧平台接口适配。
- 覆盖平台上下文路径、旧版能力声明和协商失败场景。

## 0.4.1

- 支持新增、编辑和删除多个命名平台地址，删除前提示仍以该平台为默认项的项目。
- 部署中心新增平台下拉框，项目的 `platformProfile` 作为默认选项且部署前可切换。
- 工具入口移至部署中心标题栏齿轮按钮，并集中提供平台管理、最近部署和项目初始化。
- 命令面板执行构建或部署时会让用户选择平台，并记录实际使用的平台。
- 构建发布异常按阶段抛出，错误弹窗展示最近的构建或平台输出，并可打开完整日志。

## 0.3.0

- 部署中心新增“历史 ZIP 部署”按钮，可选择本地已有压缩包直接上传发布。
- 历史包发布继续执行文件名规则、FRONTEND 类型和生产环境确认校验。

## 0.2.1

- 部署配置编码改为平台必填项。
- 禁止配置编码包含空格或使用纯数字。
- 插件项目不再接受 `deployConfigId` 替代编码，初始化向导、JSON Schema 与运行时校验同步收紧编码规则。

## 0.2.0

- 新增 `deployConfigCode` 人工可读配置编码，编码存在时优先使用。
- 保留 `deployConfigId` 兼容旧项目，纯数字引用由平台降级解析。
- 配置预检、制品上传和异步部署统一使用前端专用 API。
- 部署面板将“配置 ID”升级为“配置标识”，展示实际使用的 code 或兼容 ID。
- 初始化向导默认创建 `deployConfigCode` 配置。

## 0.1.0

- 新增 Activity Bar Shipyard 部署中心。
- 新增项目概览、构建部署按钮、任务进度和实时日志面板。
- 新增部署面板刷新、配置编辑和平台设置入口。
- 保留命令面板、状态栏和 Output Channel 兼容入口。
- Initial MVP with cross-platform build execution and ZIP packaging.
- Added explicit configuration upload, asynchronous deployment, SSE logs and task-status fallback.
- Added project initialization, platform profiles, production confirmation and latest-task query.
