//! Shared release jobs used by both Tauri and MCP. No caller-supplied shell commands.
use super::*;
use serde_json::{json, Value};
use std::collections::VecDeque;

pub(super) static STATE_LOCK: Mutex<()> = Mutex::new(());
const MAX_LOGS: usize = 2000;

pub(super) fn atomic_json(path: &Path, value: &impl Serialize) -> Result<(), String> {
    let directory = path.parent().ok_or("无效的配置路径")?;
    fs::create_dir_all(directory).map_err(|e| e.to_string())?;
    let mut temporary = tempfile::NamedTempFile::new_in(directory).map_err(|e| e.to_string())?;
    serde_json::to_writer_pretty(&mut temporary, value).map_err(|e| e.to_string())?;
    temporary.flush().map_err(|e| e.to_string())?;
    temporary.as_file().sync_all().map_err(|e| e.to_string())?;
    temporary.persist(path).map_err(|e| e.to_string())?;
    Ok(())
}

fn now() -> String {
    chrono::Utc::now().to_rfc3339_opts(chrono::SecondsFormat::Millis, true)
}
pub(super) fn terminal(state: &str) -> bool {
    matches!(state, "SUCCESS" | "FAILED" | "INTERRUPTED")
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct ReleaseRequest {
    pub project_id: String,
    pub center_id: String,
    pub request_id: String,
    #[serde(default)]
    pub branch: Option<String>,
    #[serde(default)]
    pub confirm_production: bool,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LogEntry {
    pub cursor: u64,
    pub time: String,
    pub stream: String,
    pub line: String,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReleaseJob {
    pub id: String,
    pub request_id: String,
    pub project_id: String,
    pub project_name: String,
    pub center_id: String,
    pub center_name: String,
    pub base_url: String,
    pub branch: Option<String>,
    pub state: String,
    pub phase: String,
    pub message: String,
    pub created_at: String,
    pub updated_at: String,
    pub task_id: Option<String>,
    pub artifact: Option<ArtifactInfo>,
    pub server_progress: Option<u64>,
    pub logs: VecDeque<LogEntry>,
    pub next_cursor: u64,
}
impl ReleaseJob {
    pub fn summary(&self) -> Value {
        let mut value = serde_json::to_value(self).expect("serializable release job");
        value.as_object_mut().unwrap().remove("logs");
        value["completed"] = json!(terminal(&self.state));
        value
    }
}

pub struct Service {
    pub directory: PathBuf,
    app: Option<AppHandle>,
    jobs: Mutex<Vec<ReleaseJob>>,
    _lease: File,
}
impl Service {
    pub fn new(directory: PathBuf, app: Option<AppHandle>) -> Result<Arc<Self>, String> {
        fs::create_dir_all(&directory).map_err(|e| e.to_string())?;
        let lease = fs::OpenOptions::new()
            .create(true)
            .truncate(false)
            .read(true)
            .write(true)
            .open(directory.join("workbench-runtime.lock"))
            .map_err(|e| e.to_string())?;
        lease
            .try_lock()
            .map_err(|_| "此配置目录已有工作台进程运行，请使用已启动的实例".to_string())?;
        let path = directory.join("release-jobs.json");
        let mut jobs: Vec<ReleaseJob> = if path.exists() {
            serde_json::from_str(&fs::read_to_string(path).map_err(|e| e.to_string())?)
                .map_err(|e| format!("读取发布任务失败: {e}"))?
        } else {
            vec![]
        };
        for job in &mut jobs {
            if !terminal(&job.state) && job.state != "UNKNOWN" {
                if job.task_id.is_some() {
                    job.state = "TRACKING_ERROR".into();
                    job.message = "工作台重启，正在恢复服务端状态跟踪".into();
                } else if job.phase == "upload" {
                    job.state = "UNKNOWN".into();
                    job.message =
                        "上传时工作台退出；发布中心可能已受理，请人工核实，禁止重复提交".into();
                } else {
                    job.state = "INTERRUPTED".into();
                    job.message = "工作台退出，本地打包任务已中断，未自动重新发布".into();
                }
            }
        }
        atomic_json(&directory.join("release-jobs.json"), &jobs)?;
        Ok(Arc::new(Self {
            directory,
            app,
            jobs: Mutex::new(jobs),
            _lease: lease,
        }))
    }
    pub fn state(&self) -> Result<WorkbenchState, String> {
        let _guard = STATE_LOCK.lock().map_err(|e| e.to_string())?;
        load_state_from_directory(&self.directory)
    }
    pub fn get(&self, id: &str) -> Result<ReleaseJob, String> {
        self.jobs
            .lock()
            .map_err(|e| e.to_string())?
            .iter()
            .find(|job| job.id == id)
            .cloned()
            .ok_or_else(|| "发布任务不存在".into())
    }
    pub fn list(&self) -> Result<Vec<Value>, String> {
        Ok(self
            .jobs
            .lock()
            .map_err(|e| e.to_string())?
            .iter()
            .rev()
            .map(ReleaseJob::summary)
            .collect())
    }
    fn save_jobs(&self, jobs: &[ReleaseJob]) -> Result<(), String> {
        atomic_json(&self.directory.join("release-jobs.json"), &jobs)
    }
    fn record(&self, job: &ReleaseJob) -> Result<(), String> {
        let _guard = STATE_LOCK.lock().map_err(|e| e.to_string())?;
        let mut state = load_state_from_directory(&self.directory)?;
        let record = ReleaseRecord {
            id: job.id.clone(),
            project_id: job.project_id.clone(),
            center_id: job.center_id.clone(),
            project_name: job.project_name.clone(),
            center_name: job.center_name.clone(),
            artifact_name: job
                .artifact
                .as_ref()
                .map(|a| a.artifact_name.clone())
                .unwrap_or_default(),
            git_branch: job
                .artifact
                .as_ref()
                .and_then(|a| a.git_branch.clone())
                .or_else(|| job.branch.clone()),
            git_commit: job.artifact.as_ref().and_then(|a| a.git_commit.clone()),
            base_url: Some(job.base_url.clone()),
            task_id: job.task_id.clone(),
            state: job.state.clone(),
            message: job.message.clone(),
            created_at: job.created_at.clone(),
        };
        state.releases.retain(|item| item.id != job.id);
        state.releases.insert(0, record);
        state.releases.truncate(200);
        atomic_json(&self.directory.join("shipyard-workbench.json"), &state)?;
        if let Some(app) = &self.app {
            let _ = app.emit("release-job", job.summary());
        }
        Ok(())
    }
    fn update(&self, id: &str, update: impl FnOnce(&mut ReleaseJob)) -> Result<ReleaseJob, String> {
        let mut jobs = self.jobs.lock().map_err(|e| e.to_string())?;
        let job = jobs
            .iter_mut()
            .find(|job| job.id == id)
            .ok_or("发布任务不存在")?;
        update(job);
        job.updated_at = now();
        let copy = job.clone();
        self.save_jobs(&jobs)?;
        self.record(&copy)?;
        Ok(copy)
    }
    fn log(&self, id: &str, line: String, stream: &str) {
        let result = (|| -> Result<(), String> {
            let mut jobs = self.jobs.lock().map_err(|e| e.to_string())?;
            let job = jobs
                .iter_mut()
                .find(|job| job.id == id)
                .ok_or("发布任务不存在")?;
            let cursor = job.next_cursor;
            job.next_cursor += 1;
            job.logs.push_back(LogEntry {
                cursor,
                time: now(),
                stream: stream.into(),
                line: line.chars().take(16384).collect(),
            });
            while job.logs.len() > MAX_LOGS {
                job.logs.pop_front();
            }
            let project_id = job.project_id.clone();
            if stream == "stage" && matches!(line.as_str(), "prepare" | "build" | "verify") {
                job.phase = line.clone();
            }
            self.save_jobs(&jobs)?;
            if let Some(app) = &self.app {
                let _ = app.emit(
                    "build-log",
                    BuildLog {
                        project_id,
                        line,
                        stream: stream.into(),
                    },
                );
            }
            Ok(())
        })();
        if let Err(error) = result {
            eprintln!("保存发布日志失败: {error}");
        }
    }
    pub fn logs(&self, id: &str, cursor: u64, limit: usize) -> Result<Value, String> {
        let job = self.get(id)?;
        let logs: Vec<_> = job
            .logs
            .iter()
            .filter(|log| log.cursor > cursor)
            .take(limit.clamp(1, 500))
            .collect();
        let next = logs.last().map(|log| log.cursor).unwrap_or(cursor);
        Ok(
            json!({"releaseId":id,"logs":logs,"nextCursor":next,"truncated": job.logs.front().is_some_and(|entry| cursor.saturating_add(1) < entry.cursor),"hasMore":next.saturating_add(1) < job.next_cursor,"completed":terminal(&job.state)}),
        )
    }
    pub fn start(self: &Arc<Self>, request: ReleaseRequest) -> Result<Value, String> {
        if request.request_id.trim().is_empty() || request.request_id.len() > 128 {
            return Err("requestId 必须为 1 至 128 字符，同次发布重试须复用".into());
        }
        {
            let jobs = self.jobs.lock().map_err(|e| e.to_string())?;
            if let Some(existing) = jobs.iter().find(|job| job.request_id == request.request_id) {
                return same_request(existing, &request);
            }
        }
        let state = self.state()?;
        let mut project = state
            .projects
            .iter()
            .find(|p| p.id == request.project_id)
            .cloned()
            .ok_or("项目不存在，请先查询 list_projects")?;
        let center = state
            .centers
            .iter()
            .find(|c| c.id == request.center_id)
            .cloned()
            .ok_or("发布中心不存在")?;
        let binding = project
            .bindings
            .as_ref()
            .and_then(|items| items.iter().find(|b| b.center_id == center.id))
            .cloned()
            .or_else(|| {
                (project.center_id == center.id && !project.deploy_config_code.is_empty()).then(
                    || ProjectBinding {
                        center_id: center.id.clone(),
                        deploy_config_code: project.deploy_config_code.clone(),
                        ..Default::default()
                    },
                )
            })
            .ok_or("该项目尚未绑定目标发布中心")?;
        if binding.deploy_config_code.trim().is_empty() {
            return Err("发布中心项目编码为空".into());
        }
        let deployment_args = render_arguments(
            &binding.deployment_argument_template,
            &binding.deployment_parameter_values,
        )?;
        if center.production && !request.confirm_production {
            return Err("生产发布必须先获得用户明确确认，再设置 confirmProduction=true".into());
        }
        if let Some(branch) = &request.branch {
            if !(project.worktree_enabled || project.source_mode == "branch") {
                return Err("指定分支必须先为项目启用独立工作树".into());
            }
            if branch.trim().is_empty() {
                return Err("分支不能为空".into());
            }
            project.git_branch = branch.trim().into();
            project.source_mode = "branch".into();
        }
        if project.source_mode == "branch" && project.git_branch.trim().is_empty() {
            return Err("请配置打包分支".into());
        }
        let script = match &project.build_command {
            Some(command) if !command.trim().is_empty() => ScriptPreset {
                id: project.id.clone(),
                name: "项目打包命令".into(),
                command: command.clone(),
                description: String::new(),
                file_path: None,
            },
            Some(_) => return Err("请配置打包命令".into()),
            None => state
                .scripts
                .iter()
                .find(|s| s.id == project.script_id)
                .cloned()
                .ok_or("请配置打包脚本")?,
        };
        let output = configured_artifact(Path::new(&project.root), &project.output_dir)?;
        validate_artifact_name(&project.artifact_name)?;
        if output.file_name().and_then(|name| name.to_str()) != Some(project.artifact_name.as_str())
        {
            return Err("制品文件名与输出路径不一致".into());
        }
        if !Path::new(&project.root).is_dir() {
            return Err("项目目录不可用".into());
        }
        let mut jobs = self.jobs.lock().map_err(|e| e.to_string())?;
        if let Some(existing) = jobs.iter().find(|job| job.request_id == request.request_id) {
            return same_request(existing, &request);
        }
        if jobs
            .iter()
            .any(|job| job.project_id == project.id && !terminal(&job.state))
        {
            return Err(
                "该项目仍有发布任务或结果待核实；请先查询原任务，禁止并行打包同一制品".into(),
            );
        }
        if state
            .releases
            .iter()
            .any(|record| record.project_id == project.id && !terminal(&record.state))
        {
            return Err("该项目存在未完成的历史发布，请先核实原任务".into());
        }
        let timestamp = now();
        let job = ReleaseJob {
            id: format!("mcp-{}", Uuid::new_v4()),
            request_id: request.request_id,
            project_id: project.id.clone(),
            project_name: project.name.clone(),
            center_id: center.id,
            center_name: center.name,
            base_url: center.base_url,
            branch: request.branch,
            state: "RUNNING".into(),
            phase: "prepare".into(),
            message: "准备代码与打包环境".into(),
            created_at: timestamp.clone(),
            updated_at: timestamp,
            task_id: None,
            artifact: None,
            server_progress: None,
            logs: VecDeque::new(),
            next_cursor: 1,
        };
        jobs.push(job.clone());
        if let Err(error) = self.save_jobs(&jobs).and_then(|_| self.record(&job)) {
            jobs.pop();
            return Err(error);
        }
        drop(jobs);
        let service = self.clone();
        let id = job.id.clone();
        tauri::async_runtime::spawn(async move {
            if let Err(error) = service
                .execute(
                    &id,
                    project,
                    script,
                    binding,
                    deployment_args,
                    state.worktree_root,
                )
                .await
            {
                service.log(&id, error.clone(), "error");
                let _ = service.update(&id, |job| {
                    if job.state != "UNKNOWN" {
                        job.state = "FAILED".into();
                    }
                    job.message = error;
                });
            }
        });
        Ok(job.summary())
    }
    async fn execute(
        self: &Arc<Self>,
        id: &str,
        project: Project,
        script: ScriptPreset,
        binding: ProjectBinding,
        args: String,
        worktree_root: String,
    ) -> Result<(), String> {
        let service = self.clone();
        let release_id = id.to_string();
        let directory = self.directory.join("artifacts");
        let managed = if worktree_root.trim().is_empty() {
            self.directory
                .join("worktrees")
                .to_string_lossy()
                .into_owned()
        } else {
            worktree_root
        };
        let log = Arc::new(move |line, stream: &str| service.log(&release_id, line, stream));
        let artifact = tauri::async_runtime::spawn_blocking(move || {
            package_project_with_options(
                project,
                script,
                &directory,
                RunOptions {
                    managed_worktree_root: managed,
                    ..Default::default()
                },
                log,
            )
        })
        .await
        .map_err(|e| e.to_string())??;
        let job = self.update(id, |job| {
            job.artifact = Some(artifact.clone());
            job.phase = "upload".into();
            job.message = "制品校验通过，正在上传".into();
        })?;
        let remote = match release_artifact(
            job.base_url.clone(),
            artifact.artifact_path,
            binding.deploy_config_code,
            Some(args),
            artifact.sha256,
            artifact.zip_bytes,
        )
        .await
        {
            Ok(value) => value,
            Err(error) => {
                self.update(id, |job| {
                    job.state = "UNKNOWN".into();
                    job.message = format!("发布受理结果待确认，禁止重复提交: {error}");
                })?;
                return Err(format!("发布受理结果待确认，请先在中心核实: {error}"));
            }
        };
        let task = remote
            .get("taskId")
            .and_then(Value::as_str)
            .filter(|id| !id.is_empty());
        let Some(task) = task else {
            self.update(id, |job| {
                job.state = "UNKNOWN".into();
                job.message = "中心未返回任务 ID，禁止重复提交，请在中心核实".into();
            })?;
            return Ok(());
        };
        self.update(id, |job| {
            job.task_id = Some(task.into());
            job.phase = "deploy".into();
            job.message = "发布中心已受理，正在部署".into();
        })?;
        let service = self.clone();
        let owned = id.to_string();
        let stream = tauri::async_runtime::spawn(async move {
            if let Err(error) = service.stream_logs(&owned).await {
                service.log(&owned, error, "warning");
            }
        });
        self.monitor(id).await;
        stream.abort();
        Ok(())
    }
    pub async fn resume(self: &Arc<Self>) {
        let jobs = self
            .jobs
            .lock()
            .map(|jobs| jobs.clone())
            .unwrap_or_default();
        for job in jobs {
            let _ = self.record(&job);
            if !terminal(&job.state) && job.task_id.is_some() {
                let service = self.clone();
                tauri::async_runtime::spawn(async move {
                    service.monitor(&job.id).await;
                });
            }
        }
    }
    async fn monitor(self: &Arc<Self>, id: &str) {
        loop {
            let Ok(job) = self.get(id) else {
                return;
            };
            let Some(task) = job.task_id else {
                return;
            };
            match get_deployment_task(job.base_url, task).await {
                Ok(value) => {
                    let state = value
                        .get("state")
                        .and_then(Value::as_str)
                        .unwrap_or("RUNNING");
                    let message = value
                        .get("error")
                        .and_then(Value::as_str)
                        .filter(|m| !m.is_empty())
                        .or_else(|| value.get("message").and_then(Value::as_str))
                        .unwrap_or(state);
                    let done = terminal(state);
                    if state != job.state || message != job.message {
                        self.log(id, message.into(), "deployment");
                    }
                    if let Err(error) = self.update(id, |job| {
                        job.state = state.into();
                        job.message = message.into();
                        job.server_progress = value.get("progress").and_then(Value::as_u64);
                    }) {
                        eprintln!("发布状态持久化失败: {error}");
                        return;
                    }
                    if done {
                        return;
                    }
                }
                Err(error) => {
                    if job.state != "TRACKING_ERROR" {
                        self.log(id, error.clone(), "warning");
                    }
                    let _ = self.update(id, |job| {
                        job.state = "TRACKING_ERROR".into();
                        job.message = format!("部署可能仍在执行，正在重连: {error}");
                    });
                }
            }
            tokio::time::sleep(Duration::from_secs(2)).await;
        }
    }
    async fn stream_logs(&self, id: &str) -> Result<(), String> {
        let job = self.get(id)?;
        let task = job.task_id.ok_or("尚无服务端任务")?;
        let mut url = api_url(&job.base_url, "api/deploy/progress")?;
        url.path_segments_mut().map_err(|_| "无效地址")?.push(&task);
        let mut response = Client::builder()
            .connect_timeout(Duration::from_secs(10))
            .timeout(Duration::from_secs(3600))
            .build()
            .map_err(|e| e.to_string())?
            .get(url)
            .header("Accept", "text/event-stream")
            .send()
            .await
            .map_err(|e| e.to_string())?;
        if !response.status().is_success()
            || !response
                .headers()
                .get("content-type")
                .and_then(|v| v.to_str().ok())
                .is_some_and(|s| s.starts_with("text/event-stream"))
        {
            return Err("服务端日志不可用，继续查询任务状态".into());
        }
        let mut decoder = deployment_events::Decoder::default();
        while let Some(chunk) = response.chunk().await.map_err(|e| e.to_string())? {
            for (kind, data) in decoder.push(&chunk)? {
                if data
                    .get("taskId")
                    .and_then(Value::as_str)
                    .is_some_and(|id| id != task)
                {
                    continue;
                }
                if kind == "log" {
                    self.log(
                        id,
                        data.get("line")
                            .or_else(|| data.get("message"))
                            .and_then(Value::as_str)
                            .map(String::from)
                            .unwrap_or_else(|| data.to_string()),
                        "server",
                    );
                }
                if let Some(app) = &self.app {
                    let _ = app.emit(
                        "deployment-event",
                        json!({"releaseId":id,"kind":kind,"data":data}),
                    );
                }
            }
        }
        Ok(())
    }
}

fn same_request(existing: &ReleaseJob, request: &ReleaseRequest) -> Result<Value, String> {
    if existing.project_id != request.project_id
        || existing.center_id != request.center_id
        || existing.branch != request.branch
    {
        return Err("requestId 已用于其他发布参数，不能复用".into());
    }
    Ok(existing.summary())
}

// Match parameters.ts POSIX quoting rules. Templates stay developer-controlled;
// MCP never accepts command fragments or parameter-value overrides.
pub(super) fn render_arguments(
    template: &str,
    values: &HashMap<String, String>,
) -> Result<String, String> {
    let chars: Vec<char> = template.chars().collect();
    let mut result = String::new();
    let mut quote = None;
    let mut escaped = false;
    let mut i = 0;
    while i < chars.len() {
        if !escaped && chars[i..].starts_with(&['{', '{']) {
            let tail: String = chars[i + 2..].iter().collect();
            let end = tail.find("}}").ok_or("参数占位符格式应为 {{NAME}}")?;
            let name = &tail[..end];
            if !name
                .chars()
                .next()
                .is_some_and(|c| c.is_ascii_alphabetic() || c == '_')
                || !name.chars().all(|c| c.is_ascii_alphanumeric() || c == '_')
            {
                return Err("参数占位符格式应为 {{NAME}}".into());
            }
            let value = values
                .get(name)
                .filter(|v| !v.trim().is_empty())
                .ok_or_else(|| format!("请填写发布参数 {name}"))?;
            if value.contains('\0') {
                return Err(format!("发布参数 {name} 不能包含空字符"));
            }
            match quote {
                Some('\'') => result.push_str(&value.replace('\'', "'\"'\"'")),
                Some('"') => {
                    for c in value.chars() {
                        if matches!(c, '\\' | '`' | '$' | '"') {
                            result.push('\\');
                        }
                        result.push(c);
                    }
                }
                _ => {
                    if value
                        .chars()
                        .all(|c| c.is_ascii_alphanumeric() || "_./:@=+,-".contains(c))
                    {
                        result.push_str(value);
                    } else {
                        result.push('\'');
                        result.push_str(&value.replace('\'', "'\"'\"'"));
                        result.push('\'');
                    }
                }
            }
            i += 2 + name.chars().count() + 2;
            continue;
        }
        let c = chars[i];
        result.push(c);
        i += 1;
        if escaped {
            escaped = false;
            continue;
        }
        if c == '\\' && quote != Some('\'') {
            escaped = true;
            continue;
        }
        if matches!(c, '\'' | '"') && (quote.is_none() || quote == Some(c)) {
            quote = if quote.is_some() { None } else { Some(c) };
        }
    }
    if quote.is_some() || escaped {
        return Err("发布参数模板的引号或转义未闭合".into());
    }
    Ok(result.trim().into())
}
#[tauri::command]
pub async fn start_release(
    runtime: tauri::State<'_, Arc<super::mcp::Runtime>>,
    request: ReleaseRequest,
) -> Result<Value, String> {
    runtime.service.start(request)
}
#[tauri::command]
pub fn get_release(
    runtime: tauri::State<'_, Arc<super::mcp::Runtime>>,
    release_id: String,
) -> Result<Value, String> {
    Ok(runtime.service.get(&release_id)?.summary())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn arguments_match_shell_quoting() {
        let v = HashMap::from([("NAME".into(), "O'Reilly $(id)".into())]);
        assert_eq!(
            render_arguments("--name {{NAME}}", &v).unwrap(),
            "--name 'O'\"'\"'Reilly $(id)'"
        );
        assert_eq!(
            render_arguments("--name \"{{NAME}}\"", &v).unwrap(),
            "--name \"O'Reilly \\$(id)\""
        );
        assert!(render_arguments("{{MISSING}}", &v).is_err());
        assert!(render_arguments("'broken", &v).is_err());
    }
    #[test]
    fn cursor_detects_pruning() {
        let temp = tempfile::tempdir().unwrap();
        let service = Service::new(temp.path().into(), None).unwrap();
        let mut job:ReleaseJob=serde_json::from_value(json!({"id":"a","requestId":"r","projectId":"p","projectName":"p","centerId":"c","centerName":"c","baseUrl":"http://127.0.0.1","branch":null,"state":"RUNNING","phase":"build","message":"","createdAt":"","updatedAt":"","taskId":null,"artifact":null,"serverProgress":null,"logs":[],"nextCursor":4})).unwrap();
        job.logs.push_back(LogEntry {
            cursor: 3,
            time: now(),
            stream: "stdout".into(),
            line: "hello".into(),
        });
        service.jobs.lock().unwrap().push(job);
        let logs = service.logs("a", 0, 10).unwrap();
        assert_eq!(logs["truncated"], true);
        assert_eq!(logs["nextCursor"], 3);
    }
}
